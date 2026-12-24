# 4. Les cas d'usage

Précédent : [Le voyage d'un examen](3-voyage-examen.md) · [Sommaire](README.md) · Suivant : [Sous le capot](5-technique.md)

Chaque fiche se lit seule : la situation, ce qu'il faut faire, ce qui se passe derrière.

| Mettre en place | Au quotidien | Quand ça va mal | Faire vivre le réseau |
|---|---|---|---|
| [Créer l'organisation](#créer-lorganisation) | [Envoyer un examen](#envoyer-un-examen) | [La box du destinataire est éteinte](#la-box-du-destinataire-est-éteinte) | [Renouveler les box](#renouveler-les-box) |
| [Accueillir un établissement](#accueillir-un-nouvel-établissement) | [Choisir le destinataire selon l'examen](#choisir-le-destinataire-selon-lexamen) | [Le relais ou Internet est coupé](#le-relais-ou-internet-est-coupé) | [Une box est volée](#une-box-est-volée) |
| [Relier la box à son PACS](#relier-la-box-à-son-pacs) | [Envoyer à plusieurs établissements](#envoyer-à-plusieurs-établissements) | [Le PACS du destinataire est arrêté](#le-pacs-du-destinataire-est-arrêté) | [Remplacer une box en panne](#remplacer-une-box-en-panne) |
| | [Faire passer l'urgent d'abord](#faire-passer-lurgent-dabord) | [Le PACS dit que l'envoi est refusé](#le-pacs-dit-que-lenvoi-est-refusé) | [Mettre à jour le logiciel](#mettre-à-jour-le-logiciel) |
| | [Ranger dans le bon PACS](#ranger-dans-le-bon-pacs) | [Un envoi est en échec](#un-envoi-est-en-échec) | [Échanger avec une autre organisation](#échanger-avec-une-autre-organisation) |

---

# Mettre en place

## Créer l'organisation

**Situation.** Plusieurs hôpitaux veulent échanger. Il faut une autorité commune : c'est l'organisation, représentée par son responsable. **À faire une seule fois.**

**Qui :** le responsable, avec l'exploitant du site central.

1. Le responsable ouvre son outil et crée l'organisation. Il choisit une phrase de passe d'au moins 16 caractères.
2. L'outil fabrique deux fichiers et une empreinte :

| Élément | Rôle | À qui le donner |
|---|---|---|
| Clé **privée** (`organisation.json`) | Le tampon officiel | **À personne.** À sauvegarder sur un support séparé |
| Clé **publique** (`organisation.json.pub.json`) | Permet de reconnaître le tampon | Au site central et à chaque box |
| **Empreinte** (`QZYY-WDJT-…`) | Vérifie que la clé publique est la bonne | De vive voix, à chaque installateur |

3. L'exploitant installe le relais et l'annuaire avec la clé publique et l'empreinte.
4. Le responsable délègue la **clé de fraîcheur**, à renouveler chaque mois.

> **Pourquoi dicter l'empreinte ?** Si quelqu'un remplace la clé publique en route, l'empreinte dictée au téléphone ne correspondra pas, et la box refusera de démarrer.

→ [Guide du responsable, § 2.1](../guides/guide-responsable.md#21-créer-la-clé-de-lorganisation-une-seule-fois) · [Installation du site central](../guides/installation-site-central-rocky10.md)

## Accueillir un nouvel établissement

**Situation.** L'hôpital Sud rejoint le réseau. Il faut être sûr que la box qui se présente est bien la sienne. C'est l'**enrôlement**.

```mermaid
sequenceDiagram
    participant O as Responsable
    participant I as Installateur
    participant B as Box Sud
    participant A as Annuaire

    O->>I: donne un code, au téléphone
    I->>B: recopie le code et démarre la box
    Note over B: crée ses clés
    B->>A: envoie sa demande et la preuve du code
    O->>A: lit la demande et vérifie la preuve
    O->>A: signe la fiche et la publie
    A-->>B: la box voit qu'elle est acceptée
```

1. **Responsable :** tirer un code d'enrôlement, onglet « Codes d'enrôlement ». Il sert une seule fois et expire après 30 jours.
2. **Responsable :** le donner à l'installateur de vive voix, avec les deux empreintes : celle de l'organisation et celle de l'éditeur.
3. **Installateur :** installer la box, recopier le code dans `/etc/imagunity/box.env`, démarrer.
4. **Responsable :** valider la demande, onglet « Demandes ».
5. La box se voit acceptée en quelques minutes et ouvre sa boîte aux lettres sur le relais.

Pas de code ? Le responsable peut accepter la box après avoir comparé son empreinte au téléphone avec l'installateur.

→ [Installation d'une box](../guides/installation-box-rocky10.md) · [Guide du responsable, § 2.2 à 2.5](../guides/guide-responsable.md#22-préparer-une-box--le-code-denrôlement)

## Relier la box à son PACS

**Situation.** La box est acceptée, mais elle refuse encore tous les examens : elle ne sait pas qui peut lui parler, ni où remettre ce qu'elle reçoit.

**Qui :** le responsable, onglet « Configuration des box ». Rien ne se règle sur la box.

![Onglet Configuration des box : appareils du site, envois et réceptions](../images/guide-responsable/22-configuration-box.png)

1. Donner un nom DICOM (**AET**) à la box, par exemple `IMAGUNITY_SUD`.
2. Déclarer les appareils du site. Une **source** a le droit d'envoyer à la box ; une **destination** reçoit les examens restitués. Un PACS est souvent les deux.
3. Ajouter les **envois** : de quel appareil, avec quel filtre, vers quelle box.
4. Ajouter les **réceptions** : de quelle box, avec quel filtre, vers quel PACS.
5. Essayer sur un **examen fictif** : la page dit quelle route serait suivie.
6. « Vérifier et signer ».

La box applique le tout sans redémarrer, et les box à joindre sont **appairées** (mises en relation) automatiquement.

**Côté PACS**, il reste à déclarer la box comme destination, et à l'autoriser à déposer des images.

→ [Guide du responsable, § 2.11](../guides/guide-responsable.md#211-configurer-les-box-depuis-linterface--nœuds-et-routes-dicom)

---

# Au quotidien

## Envoyer un examen

**Situation.** Un manipulateur de l'hôpital Nord veut transmettre un scanner à l'hôpital Sud.

1. Dans le PACS, choisir l'examen et l'envoyer vers la destination ImagUnity, comme vers n'importe quel appareil.
2. C'est tout. Le suivi est dans la console, page « Envois ».

L'envoi est terminé quand l'état est **Confirmé**. « Annoncé » veut dire que le destinataire n'a pas encore tout reçu.

**Le PACS préfère le web ?** Il peut aussi déposer par HTTP (**STOW-RS**), une fois un compte dédié créé sur la box. La suite est identique. → [Réception STOW-RS](../reference/stow-rs.md)

## Choisir le destinataire selon l'examen

**Situation.** Les scanners du CHU doivent aller au Sud, sans que le manipulateur ait à y penser.

La box lit les étiquettes de l'examen et applique la première route qui correspond :

| Filtre | Ce qu'il retient |
|---|---|
| `Modality=CT` | Les scanners |
| `Modality=CT; InstitutionName=CHU*` | Les scanners d'un établissement dont le nom commence par « CHU » |
| `StudyDescription=*THORAX*` | Les examens dont la description contient « THORAX » |
| `BodyPartExamined=CHEST\|THORAX` | L'un ou l'autre |
| `Modality=!SR` | Tout sauf les comptes rendus structurés |

**Piège classique : l'ordre.** Une route sans filtre prend tout. Placée en premier, elle empêche les suivantes de servir. Mettez-la en dernier.

**Autre piège :** un filtre sur la modalité s'applique image par image. Un examen qui mélange deux modalités peut donc être réparti entre deux destinataires. Pour garder l'examen entier, filtrez sur l'établissement ou la description de l'étude.

→ [Configuration centralisée, § 11](../reference/configuration-centralisee.md#11-nœuds-et-routes-dicom)

## Envoyer à plusieurs établissements

**Situation.** Une IRM doit être lue par deux équipes.

Cochez deux box dans la même route. La box crée **deux transferts indépendants**, chacun chiffré pour son destinataire, avec son propre suivi et son accusé. Si l'un échoue, l'autre n'est pas touché.

## Faire passer l'urgent d'abord

**Situation.** Un examen de quatre séries part sur une connexion lente. Le médecin n'a besoin que du thorax pour commencer.

Le responsable donne une **priorité** aux séries, de 1 (d'abord) à 9 (à la fin). La box place les séries prioritaires dans un premier paquet, que le destinataire remet à son PACS sans attendre la suite.

| Mesuré sur une liaison à 20 Mbit/s, 95 Mo | Sans règle | Avec la règle |
|---|---|---|
| Série du thorax disponible | 61,0 s | **13,3 s** |
| Examen complet | 61,6 s | 61,3 s |

L'examen n'arrive pas plus vite en entier : c'est l'utile qui arrive en premier.

→ [Priorité des séries](../reference/priorite-dicom.md)

## Ranger dans le bon PACS

**Situation.** L'hôpital Sud a un PACS pour les IRM et un autre pour le reste.

Deux **réceptions**, dans cet ordre :

1. `Modality=MR` → PACS IRM
2. sans filtre → PACS principal

C'est la box **qui reçoit** qui décide où ranger. L'émetteur n'a pas à connaître l'organisation interne du destinataire.

---

# Quand ça va mal

Premier réflexe : ouvrir la console, page **Activité**. Le bloc « À surveiller » nomme le problème.

| Vous voyez | Allez à |
|---|---|
| Accusé en retard | [La box du destinataire est éteinte](#la-box-du-destinataire-est-éteinte), ou [son PACS est arrêté](#le-pacs-du-destinataire-est-arrêté) |
| Examens en attente d'un PACS | [Le PACS du destinataire est arrêté](#le-pacs-du-destinataire-est-arrêté) |
| Envoi en échec | [Un envoi est en échec](#un-envoi-est-en-échec) |
| Rien dans la console, erreur dans le PACS | [Le PACS dit que l'envoi est refusé](#le-pacs-dit-que-lenvoi-est-refusé) |

## La box du destinataire est éteinte

**Ce qu'on voit.** L'envoi reste sur « Annoncé », puis « Accusé en retard » après 30 minutes.

**Que faire ?** Rien côté émetteur. Le colis attend sur le relais et la box le prendra en se rallumant. Prévenez l'autre établissement.

**La limite.** Les morceaux restent 72 heures par défaut. Au-delà, ils sont effacés : cliquez sur « Relancer » une fois la box rallumée.

## Le relais ou Internet est coupé

**Ce qu'on voit.** L'envoi n'avance plus.

**Que faire ?** Attendre. La box réessaie d'elle-même et reprend **au morceau près**. Une coupure de plus d'une quinzaine de minutes peut mettre l'envoi en échec : relancez-le une fois la connexion revenue.

**Pour l'éviter.** Installer un deuxième relais : la box dépose sur les deux, et le destinataire prend celui qui répond.

## Le PACS du destinataire est arrêté

**Ce qu'on voit.** Chez le destinataire : « En attente de PACS_SUD ». Chez l'émetteur : « Accusé en retard ».

**Que faire ?** Redémarrer le PACS. La box garde les examens et réessaie chaque minute pendant **24 heures** : ils partiront seuls. Passé ce délai, la réception échoue, l'émetteur en est informé et peut relancer.

**À ne pas confondre.** Un PACS qui répond mais **refuse** l'image, ou ne connaît pas la box, provoque un échec immédiat. Il faut corriger sa configuration, puis relancer.

## Le PACS dit que l'envoi est refusé

**Ce qu'on voit.** Une erreur dans le PACS, et aucun envoi dans la console.

La box a refusé l'examen à l'entrée. Les causes, de la plus fréquente à la plus rare :

| Cause | Solution |
|---|---|
| La configuration de la box n'est pas encore publiée | Le responsable la publie |
| Le PACS n'est pas déclaré comme source, ou envoie depuis une autre adresse | Corriger la fiche de l'appareil |
| L'AET appelé n'est pas celui de la box | Corriger la destination dans le PACS |
| Aucune route ne correspond à l'examen | Ajouter une route, ou un filtre plus large |
| La box destinataire n'est pas encore appairée | Attendre quelques minutes, vérifier qu'elle fonctionne |
| Le pare-feu bloque le port 11112 | L'ouvrir au PACS seulement |

L'outil du responsable montre les connexions refusées, et « Essayer sur un examen fictif » dit quelle route s'appliquerait.

## Un envoi est en échec

**Ce qu'on voit.** Une ligne rouge dans « À surveiller ». **Que faire ?**

1. Page « Envois », déplier l'examen, **lire le motif**.
2. Corriger la cause : c'est l'étape qui compte.
3. Cliquer sur « Relancer » : les mêmes paquets repartent, sans repasser par le PACS.

Si l'échec a eu lieu avant l'emballage, la box n'a rien à relancer et le dit : renvoyez alors l'examen depuis le PACS. Le bouton « Relancer » existe aussi pour un envoi dont l'accusé est en retard.

| Motif | Ce que ça veut dire | Que faire |
|---|---|---|
| Box « expirée » | Sa fiche n'est plus valable | Le responsable [la renouvelle](#renouveler-les-box), puis relancer |
| Box « révoquée » | Le responsable ne lui fait plus confiance | Ne pas insister, lui demander pourquoi |
| « Partenaire non appairé » | Les deux box ne sont pas en relation | Page « Partenaires », ou route à compléter |
| « Restitution non configurée », « Aucune route entrante ne correspond » | Le destinataire ne sait pas où ranger l'examen | Son responsable complète les réceptions, puis relancer |

---

# Faire vivre le réseau

## Renouveler les box

**Situation.** Une fiche d'annuaire est valable 90 jours. Expirée, la box ne peut plus échanger.

**Que faire ?** Dans l'outil du responsable, onglet « Box », les fiches qui expirent dans les 15 jours sont déjà cochées : cliquer sur « Renouveler la sélection ». À vérifier chaque semaine.

**Pourquoi si court ?** Si une révocation n'arrivait pas jusqu'à une box, la confiance s'éteindrait quand même d'elle-même.

## Une box est volée

**À faire tout de suite :** outil du responsable, onglet « Box », « Révoquer », donner le motif, recopier le nom de la box.

**Ce qui se passe.** À leur lecture suivante de l'annuaire, les autres box refusent tout échange avec elle, et le relais refuse ses dépôts.

**Ce que risque le voleur de trouver.** Des clés inutilisables hors de la machine, si elles sont protégées par sa puce de sécurité (**TPM**). Les colis déjà déposés pour cette box restent récupérables par elle jusqu'à leur expiration : raison de plus pour révoquer vite et garder une durée de séjour courte.

**La révocation est définitive.** Pour revenir, l'établissement installe une nouvelle box, avec un nouveau code.

## Remplacer une box en panne

On ne copie pas les clés d'une box : on la **remplace**. Installer une nouvelle box, l'[enrôler](#accueillir-un-nouvel-établissement) avec un nouveau code, la configurer (« Reprendre la configuration d'une autre box » fait gagner du temps), viser la nouvelle box dans les routes des autres établissements, puis révoquer l'ancienne. Les envois en cours vers l'ancienne box sont chiffrés pour elle seule : renvoyez ces examens depuis le PACS.

## Mettre à jour le logiciel

**Les box** se mettent à jour seules, la nuit, une fois le service activé. Elles n'acceptent qu'une version signée par l'éditeur. Un transfert en cours reprend après le redémarrage.

**Le site central** est mis à jour par son exploitant. L'ordre compte : **l'annuaire, puis le relais, puis les box**. Lire d'abord les [notes de version](../guides/notes-de-version.md).

**Une version pose problème ?** On ne revient pas en arrière : l'éditeur publie une correction avec un numéro plus élevé.

## Échanger avec une autre organisation

**Situation.** Le « chu-exemple » veut échanger avec une autre région, qui a son propre responsable, son annuaire et son relais. C'est la **fédération**.

1. Les deux responsables s'échangent leur clé publique et **comparent les empreintes de vive voix**.
2. **Chacun signe** une reconnaissance de l'autre, qui précise les groupes de box concernés, les relais autorisés et la durée.
3. Les box couvertes par l'accord se voient et échangent comme d'habitude.

**Trois règles à connaître**
- Il faut les **deux** signatures. Avec une seule, rien ne passe.
- Sans groupes désignés, rien ne passe non plus : tout est fermé par défaut.
- Les relais ne se parlent pas. La box émettrice prévient sur le relais du destinataire, qui vient chercher les morceaux sur le relais de l'émetteur.

→ [Guide du responsable, § 2.9](../guides/guide-responsable.md#29-échanger-avec-une-autre-organisation-fédération) · [Fédération](../reference/federation-organisations.md)

Suivant : [Sous le capot](5-technique.md)
