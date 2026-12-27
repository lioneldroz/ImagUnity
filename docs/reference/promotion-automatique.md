# Du canal pilote à toutes les box, d'après l'état du parc

> Statut : **proposition** (décembre 2026), rien n'est réalisé. Quatre décisions sont à prendre (§ 9).

## 1. Le problème

Aujourd'hui, une version avance à la main : publier sur `pilote`, attendre « quelques jours », regarder la page d'administration, publier sur `general` à 5 %, puis relancer `deployer.sh` à 25 % et à 100 % ([livrer une version](../guides/livraison.md)). Deux risques :

- **un oubli** : le déploiement reste à 5 %, et un correctif de sécurité n'arrive pas ;
- **un défaut vu trop tard** : personne ne regarde la page, et la vague suivante part alors que des box ont écarté la version.

## 2. Proposition

**L'annuaire donne un avis, le site central l'applique.**

```
box ── compte rendu signé ──► annuaire : avis « élargir », « attendre » ou « suspendre », et pourquoi
                                  │ lu sur la machine du site central, chaque matin
                                  ▼
                         avancer.sh ──► publier-version.sh, deployer.sh ──► mises-a-jour/<canal>/
```

- L'**annuaire** calcule l'avis : il a les comptes rendus. Il n'écrit rien sur le serveur de mises à jour, et n'y a toujours pas accès.
- **`avancer.sh`**, lancé par un timer systemd sur la machine du site central, applique l'avis avec les scripts existants. Leurs contrôles (signature, registre) restent donc obligatoires.
- Toute action manuelle reste possible, et **l'emporte** : une pause posée à la main n'est jamais levée par l'automate.

## 3. Ce que l'annuaire sait, et ce qui lui manque

| Information | Aujourd'hui |
|---|---|
| Version en marche, dernière écartée, lanceur, base | Oui, au moins une fois par heure |
| Dernière lecture du serveur de mises à jour | Oui, depuis D6, avec le nouveau lanceur |
| Box muette | Oui : date du dernier compte rendu |
| **Canal de la box** | **Non** : il n'est que dans son `box.env` |
| **Depuis quand** elle est sur cette version | **Non** : seul le dernier compte rendu est gardé |
| Version **confirmée**, ou encore à l'essai | **Non** : la box annonce la version qui tourne |
| Vague dont elle fait partie | Non, et l'annuaire ne peut pas le calculer : le tirage part du `machine-id`, qui ne quitte pas la box |

Il faut donc :

1. que la box annonce son **canal** : `pilote`, `general`, ou rien (autre adresse) ;
2. que l'annuaire garde la **date du premier compte rendu** de chaque box sur sa version actuelle. Une box compte comme **stable** après 24 h sur la version, avec un compte rendu récent : l'essai est alors fini depuis longtemps.

Une box antérieure, sous Docker ou d'un canal inconnu ne compte ni pour, ni contre. Elle apparaît à part, « non suivie ».

## 4. Les règles

Valeurs proposées, réglables dans le `.env` du site central.

| Passage | Conditions, toutes nécessaires |
|---|---|
| `pilote` → `general` à 5 % | Au moins **3 box pilotes stables** ; la version est sur le canal pilote depuis **7 jours** ; **aucune** box ne l'a écartée ; **accord d'une personne** (décision 1) |
| 5 % → 25 % → 100 % | **2 nuits** au moins à cette part ; au moins **une box stable** de plus qu'à la vague précédente ; aucune box ne l'a écartée |

| Alerte | Effet |
|---|---|
| **Une** box a écarté la version | Le déploiement n'avance plus. La cause peut être locale (disque plein) : une personne juge |
| **Deux** box l'ont écartée | **Suspension** automatique |
| Une box **se tait** plus de 24 h après avoir pris la version | Compte comme une version écartée |
| L'annuaire ne répond pas, ou l'avis est illisible | Rien ne change |

**Petit parc.** À 5 % de 10 box, la vague est souvent vide, et « une box stable de plus » n'arriverait jamais. Si, après 2 nuits, aucune box ne l'a prise alors que des box ont bien lu le serveur entre-temps, la vague est vide : on passe à la suivante.

**Une seule version à la fois.** Une version plus récente n'est pas promue tant que la précédente n'est pas à 100 % ou suspendue. Si la précédente est suspendue, la version corrigée prend sa place et repart à 5 %.

**Lanceur.** Mêmes règles, appliquées à son numéro. Il passe d'abord : la version de la box attend sur le canal `general` que le lanceur soit à 100 %, ou suspendu. En cas de panne, on sait lequel est en cause.

**Correctif de sécurité urgent.** `avancer.sh --urgent` retire les durées (7 jours, 2 nuits), pas les autres conditions. Le déploiement complet prend alors quelques nuits. Les commandes manuelles restent là pour aller plus vite.

## 5. Ce que ces règles ne voient pas

Une version peut démarrer, répondre, et pourtant **mal faire son travail** : transferts plus lents, examens mal routés. Le parc paraîtrait sain.

- C'est la raison de l'accord humain avant `general` : les sites pilotes disent si le service rendu est bon.
- L'annuaire reçoit déjà l'état des appareils DICOM du site (C-ECHO, dernière réception). Il sert à **avertir**, pas à bloquer : un PACS arrêté pour maintenance n'a rien à voir avec la version.
- Compter les transferts en échec serait un meilleur signal, mais demande une nouvelle donnée dans le compte rendu. À étudier plus tard, avec des mesures réelles.

## 6. Sécurité

- **Aucune version n'est acceptée en plus** : la box vérifie toujours la signature et le numéro. L'automate ne choisit que le moment.
- **Annuaire compromis** : il pourrait accélérer ou bloquer le déploiement d'une version déjà signée et publiée sur le canal pilote. Il ne peut ni en fabriquer une, ni sauter l'accord humain, enregistré hors de l'annuaire.
- **Box compromise** : ses comptes rendus sont signés, elle ne parle que pour elle. Elle peut au pire suspendre un déploiement avec une complice, ce qu'une personne voit et lève. C'est l'erreur dans le bon sens.
- **Accès** : l'avis est lu en local, avec un compte en lecture seule distinct de celui du responsable. Il n'est pas exposé hors du réseau d'administration.
- **Trace** : chaque décision est écrite dans un journal, avec sa raison et les chiffres du moment.

## 7. Ce que voit l'exploitant

- **Page d'administration** : un encart « Déploiement » par canal, avec la version, la part, les box stables, celles qui l'ont écartée, et la prochaine étape : « passage à 25 % demain matin », ou « en attente de votre accord ».
- **Accord** : une commande sur le site central, `avancer.sh --accord <version>`. L'accord vaut pour ce numéro seulement.
- **Alerte** en cas de suspension, ou d'accord attendu depuis plus de 3 jours : dans le journal, et par une commande au choix de l'exploitant, comme pour la box.
- **Mode à blanc**, par défaut à l'installation : `avancer.sh` écrit ce qu'il ferait, sans rien faire.

## 8. Réalisation proposée

| Étape | Contenu | Essai |
|---|---|---|
| E1 | La box annonce son canal ; l'annuaire garde la date d'arrivée sur la version | Tests Java, ancienne et nouvelle box |
| E2 | Calcul de l'avis, en lecture seule | Tests Java, règle par règle : petit parc, box muette, vague vide, deux versions |
| E3 | Encart « Déploiement » | Tests de la page, accessibilité comprise |
| E4 | `avancer.sh`, à blanc puis réel ; accord, urgence, journal, timer | `essai-deploiement.sh` étendu : du pilote à 100 %, et suspension |
| E5 | Guides, dossier d'audit | — |

E1 à E3 sont utiles seules : l'exploitant voit l'avis et agit à la main. Chaque étape peut être fusionnée seule. E1 demande une nouvelle version de la box : l'avis ne sera complet qu'une fois celle-ci déployée.

## 9. Décisions à prendre

| N° | Question | Recommandation |
|---|---|---|
| 1 | Garder l'accord d'une personne avant `general`, puis laisser les vagues avancer seules ? | **Oui**. Une seule décision par version, sur ce que l'automate ne voit pas (§ 5) |
| 2 | Suspendre seul dès deux box en échec, et ne jamais reprendre seul ? | **Oui** |
| 3 | 3 box pilotes, 7 jours, 2 nuits par vague ? | **Oui** pour commencer, à ajuster après les premières livraisons. Avec moins de 3 sites pilotes, baisser le premier chiffre |
| 4 | Laisser l'annuaire donner l'avis et la machine du site central l'appliquer, plutôt que tout faire dans l'annuaire ? | **Oui** : l'annuaire, joignable de l'extérieur, n'a pas à pouvoir écrire sur le serveur de mises à jour |
