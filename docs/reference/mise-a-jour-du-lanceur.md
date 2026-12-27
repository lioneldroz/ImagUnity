# Mise à jour du lanceur

> Statut : **réalisé** (décembre 2026, § 8), pas encore essayé sur une vraie machine. Publier un lanceur : [livrer une version, § 6](../guides/livraison.md#6-livrer-un-nouveau-lanceur).

## 1. Le problème

Le logiciel de la box se met à jour seul ([mises à jour signées](mises-a-jour-signees.md)). Le **lanceur** (`imagunity-release.jar`), les scripts et les services systemd, eux, ne changent qu'en relançant `installer.sh`, en root, sur chaque box. Une correction du mécanisme de mise à jour lui-même demande donc une intervention par box. Le retour automatique et les vagues en sont deux exemples.

## 2. Proposition : sans composant root

L'idée de départ était un service root qui installerait tout. **Il n'est pas nécessaire.** Voici sous quel compte tourne chaque pièce aujourd'hui :

| Pièce | Compte à l'exécution | Se mettrait à jour seule |
|---|---|---|
| Lanceur : choisir, télécharger, confirmer, écarter | `imagunity-maj` | **Oui** |
| Surveillance de la box, mise à jour de la nuit (des scripts jusqu'à l'étape D2) | `imagunity-maj` | **Oui** : dans le lanceur |
| `lanceur.sh` | `imagunity-maj` | Non : une ligne, qui appelle l'amorce |
| `demarrer.sh` | `imagunity` (la box) | Non : court et stable |
| Services systemd, règle polkit, comptes | root, à l'installation | Non |

Le lanceur n'a besoin d'être à root que pour une raison : personne ne doit pouvoir le remplacer par un faux. Une **signature vérifiée par une pièce à root** donne la même garantie, comme pour la box.

```
/opt/imagunity (root, lecture seule)            /var/lib/imagunity-maj (compte imagunity-maj)
  amorce ── vérifie la signature ──────────────►  lanceur/versions/<n°>/imagunity-lanceur.jar
  lanceur d'origine (dernier recours)                 │ vérifie la signature
                                                      ▼
                                                  versions/<n°>/imagunity-box.jar
```

L'**amorce** est la seule pièce figée. Elle choisit un lanceur, le vérifie, l'exécute, et juge s'il fonctionne. Elle ne télécharge rien : c'est le lanceur en place qui cherche le suivant. Plus elle est petite, moins elle aura à changer. Elle est dans le même fichier que le lanceur d'origine (`imagunity-release.jar amorcer …`, classe `Bootstrap`), qu'elle exécute directement ; les autres lanceurs tournent dans leur propre processus, qu'elle peut arrêter.

### Solutions écartées

| Solution | Pourquoi non |
|---|---|
| Service root qui installe une archive signée | La clé de l'éditeur donnerait root sur toutes les box. Aujourd'hui, elle ne donne que des comptes sans privilège |
| Paquet RPM et `dnf-automatic` | Même défaut, car les scripts d'un paquet tournent en root. En outre : signature GPG classique au lieu de la double signature, ni essai ni retour automatique, ni vagues. **À garder en réserve** pour les pièces root (§ 7) |
| Ne rien changer | Une intervention par box à chaque évolution du mécanisme |

## 3. Le paquet

- **Un seul fichier**, `imagunity-lanceur.jar`. Les quatre scripts sont devenus des commandes Java : une seule empreinte signée couvre tout, aucun script n'est exécuté depuis un dossier modifiable, et leur logique se teste comme le reste.
- **Même clé d'éditeur, produit distinct** : le manifeste porte `imagunity-lanceur`. L'amorce refuse un manifeste de box, et le lanceur un manifeste de lanceur.
- **Numéros propres**, avec leur registre (`deploy/livraison/registre-lanceurs.json`). Le lanceur change rarement ; il ne suit pas les versions de la box.
- **Publication** à côté de la box, dans `<canal>/lanceur/`, avec les mêmes outils (`publier-version.sh --lanceur`, `deployer.sh --lanceur`). Ses vagues et sa pause sont indépendantes de celles de la box.

## 4. Déroulement d'une nuit

1. Le lanceur en place cherche une version du lanceur, **puis** de la box. Il n'installe jamais les deux la même nuit : en cas de panne, on sait laquelle est en cause.
2. Un nouveau lanceur est téléchargé, vérifié et posé dans `lanceur/versions/<n°>/`. Il ne sert pas encore.
3. L'amorce le met **à l'essai**, au moment calme, sur la version de la box déjà confirmée.
4. Il est confirmé, ou écarté (§ 5).

## 5. Qui juge le lanceur ?

C'est le point délicat. Un lanceur défectueux ne peut pas se juger lui-même, et le pire cas n'est pas une box arrêtée : c'est une box **qui marche, mais ne se mettra plus jamais à jour**.

L'amorce exige donc trois preuves avant de confirmer un lanceur :

| Preuve | Ce qu'elle écarte |
|---|---|
| Il a choisi la version de la box attendue, et la box répond | Un lanceur qui empêche la box de démarrer |
| Il a mené la surveillance à son terme | Un lanceur qui ne saurait plus rendre de verdict |
| Il a lu et vérifié un manifeste sur le serveur de mises à jour | Un lanceur qui ne pourrait plus être remplacé |

- Si une étape échoue, ou dépasse son délai, l'amorce reprend **aussitôt** le lanceur précédent, dans le même démarrage. La box n'attend pas.
- Le lanceur en place choisit toujours la version de la box **en premier**. Si le nouveau échoue ensuite, le bon choix est déjà fait.
- L'essai est inscrit sur le disque **avant** de commencer. Après une coupure de courant, l'amorce sait qu'il était en cours ; au troisième essai interrompu, le lanceur est écarté.
- Si le serveur est injoignable pour les deux lanceurs, le nouveau n'est pas en cause : l'essai est repoussé à la nuit suivante.
- Pas d'essai tant qu'une nouvelle version **de la box** est à l'essai, ni la nuit si la box ne répond pas : un lanceur serait écarté pour une panne qui n'est pas la sienne, et la correction de la box attendrait.
- Un lanceur écarté n'est ni essayé ni téléchargé de nouveau ; il faut en publier un autre, de numéro supérieur, ou le déposer à la main dans `lanceur/depot/`.
- Le lanceur précédent reste sur le disque jusqu'à la confirmation, et le lanceur d'origine dans `/opt`.
- **Filet de sécurité** : un lanceur confirmé qui n'a réussi aucune recherche depuis 14 jours est signalé par l'alerte du site et au site central.

## 6. Sécurité

**Ce qui ne change pas** : aucun processus root ; la box ne peut modifier ni l'amorce, ni le lanceur, ni les versions ; un serveur compromis ne peut que retarder.

| Attaque | Aujourd'hui | Avec cette conception |
|---|---|---|
| Clé de l'éditeur volée | Code sous `imagunity` | Code sous `imagunity` **et** `imagunity-maj` ; pas root |
| Compte `imagunity-maj` compromis | Ne peut pas changer le lanceur. Peut remplacer une version entre sa vérification et le démarrage de la box | Même fenêtre, pour le lanceur aussi, sous ce même compte : pas de droit gagné, mais l'attaquant peut y rester jusqu'à la vérification suivante |
| Ancien lanceur, authentique mais vulnérable, remis en place | Impossible sans root | Refusé par un numéro croissant. Ce numéro est au compte `imagunity-maj` : un attaquant qui tient ce compte pourrait l'effacer |
| Lanceur altéré sur le disque | Sans objet | Écarté à la vérification ; le précédent ou celui d'origine prend le relais |

La deuxième et la troisième ligne sont le **prix** de cette conception. Elles supposent un compte `imagunity-maj` déjà compromis ; il n'exécute que du logiciel signé et lit surtout des données venues du serveur de mises à jour. Le dossier d'audit devra le dire.

**Contrat entre l'amorce et les lanceurs.** Une amorce ancienne exécutera des lanceurs récents. Ne doivent donc jamais changer : les commandes `choisir --essai`, `surveiller`, `mettre-a-jour` et `interroger [--complet]`, leurs codes de sortie, et les quatre premiers champs du fichier `choix`. Un lanceur qui y manquerait serait écarté à l'essai.

**Compatibilité.** Les fichiers d'état (`etat.json`, `ecartees.json`) étaient lus strictement : un champ inconnu les rendait illisibles, et un retour au lanceur précédent aurait été bloqué par ce que le nouveau avait écrit. Ils sont tolérants depuis l'étape D1. Il reste à vérifier en CI que le lanceur précédent relit l'état laissé par le nouveau : ce sera possible dès le premier lanceur livré, à garder comme point de comparaison.

## 7. Ce qui demandera encore une intervention

L'amorce, `demarrer.sh`, les services systemd, la règle polkit et les comptes. Pour que ce soit rare :
- les services appellent des commandes stables de l'amorce (`choisir`, `surveiller`, `mettre-a-jour`), et les délais se règlent dans le lanceur ;
- la box annonce au site central le numéro de cette **base** (`Bootstrap.BASE`, à augmenter quand un changement impose de réinstaller), et la page d'administration montre celles qui sont en retard ;
- si le parc grandit, un paquet RPM posé par l'exploitant peut remplacer `installer.sh`, sans changer cette conception.

Le lot « retour automatique » a ajouté un service, et le lot « vagues » a changé un délai : avec cette conception, le premier aurait encore demandé une intervention, pas le second.

**Annonce au site central.** L'amorce écrit le lanceur en place, le dernier écarté, la base et la dernière lecture du serveur dans `lanceur/en-place.json`. La box le relit à chaque compte rendu signé : un lanceur confirmé après le démarrage est annoncé sans attendre le suivant.

**Sous Docker**, rien ne change : le lanceur suit l'image.

## 8. Réalisation proposée

| Étape | Contenu | Essai |
|---|---|---|
| D1, **fait** | États tolérants aux champs inconnus | Tests Java, ancien et nouveau lanceur sur le même état |
| D2, **fait** | `choisir`, `surveiller`, `mise-a-jour`, `sante` passés en Java, sans changement de comportement | Essais systemd existants, inchangés |
| D3, **fait** | Amorce : choix, vérification, repli sur le précédent | Tests Java ; lanceur altéré, d'une autre clé, plus ancien |
| D4, **fait** | Essai du lanceur et ses trois preuves | `essai-lanceur.sh`, sous systemd : lanceur qui plante, se fige, ne lit plus le serveur ou est tué ; coupures pendant l'essai ; lanceur altéré |
| D5, **fait** | Signature, registre, publication, vagues | `essai-deploiement.sh` : de la signature à la lecture par une box |
| D6, **fait** | Version du lanceur et de la base au site central, guides, dossier d'audit | Tests Java et de la page d'administration, essais systemd |

Chaque étape laisse une box qui fonctionne et peut être fusionnée seule.

## 9. Décisions prises

Les quatre recommandations ont été retenues le 27 décembre 2026.

| N° | Question | Réponse |
|---|---|---|
| 1 | Se passer de composant root, et garder `installer.sh` pour les rares changements de la base ? | **Oui** |
| 2 | Passer les quatre scripts en Java ? | **Oui** : un seul fichier à signer |
| 3 | Même clé d'éditeur pour la box et le lanceur ? | **Oui** : une seconde clé, gardée au même endroit, ne protégerait guère plus |
| 4 | Le faire avant la première livraison ? | **Oui** : les box livrées avant devront toutes être reprises à la main pour recevoir l'amorce |
