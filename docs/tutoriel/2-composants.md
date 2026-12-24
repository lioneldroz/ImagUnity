# 2. Les composants, un par un

Précédent : [L'idée](1-idee.md) · [Sommaire](README.md) · Suivant : [Le voyage d'un examen](3-voyage-examen.md)

## Vue d'ensemble

![Les composants d'ImagUnity : une box dans chaque établissement, le relais et l'annuaire sur le site central, le responsable qui signe hors ligne](../images/guide-responsable/composants.svg)

Il y a trois lieux : les **établissements** (une box chacun), le **site central** (le relais et l'annuaire) et le **poste du responsable** (la clé qui certifie tout).

| Composant | En une phrase | Où | S'il s'arrête |
|---|---|---|---|
| [Box](#la-box) | Le guichet de l'établissement | Dans chaque établissement | Cet établissement n'échange plus ; les colis l'attendent sur le relais |
| [Relais](#le-relais) | Le bureau de poste aveugle | Site central | Les envois attendent une quinzaine de minutes et reprennent seuls ; au-delà, ils sont à relancer |
| [Annuaire](#lannuaire) | La liste certifiée des box, et leurs règles | Site central | Les box continuent un temps avec leur dernière copie |
| [Outil du responsable](#loutil-du-responsable) | Le tampon officiel | Poste du responsable | Rien ne s'arrête, mais rien ne peut plus être certifié |
| [Console](#la-console) | Le tableau de bord de la box | Servie par la box | Elle s'arrête avec la box |
| [Lanceur](#le-lanceur) | Le vigile des mises à jour | Avec la box | La box ne démarre pas |

---

## La box

**L'image.** Le guichet postal de l'hôpital. On lui confie un examen, elle s'occupe de tout. Quand un colis arrive pour l'hôpital, elle va le chercher, l'ouvre, vérifie son contenu et le remet au bon service.

**Ce qu'elle fait à l'envoi**
1. Elle reçoit l'examen du PACS, qui la voit comme une destination DICOM ordinaire.
2. Elle choisit le destinataire d'après les routes fixées par le responsable.
3. Elle emballe l'examen, le chiffre, le dépose sur le relais et prévient le destinataire.

**Ce qu'elle fait à la réception**
1. Elle relève sa boîte aux lettres sur le relais.
2. Elle télécharge le colis, le vérifie et le déchiffre.
3. Elle remet l'examen au PACS et renvoie un accusé.

**Ce qu'il faut savoir**
- Elle porte toute la sécurité : ses clés sont créées chez elle et n'en sortent pas.
- Elle note chaque étape sur son disque. Après un redémarrage, elle reprend où elle en était.
- Tant que le responsable n'a pas publié sa configuration DICOM, elle refuse tout examen et n'en restitue aucun. C'est voulu.

**La technique.** Une application Java 25 et Spring Boot (`imagunity-box.jar`), avec une petite base H2. Elle écoute le DICOM sur le port 11112 et la console sur le port 8080, **sur le réseau de l'hôpital seulement**. En production, elle tourne sous Rocky Linux 10, sans droits d'administrateur. → [Installation d'une box](../guides/installation-box-rocky10.md)

---

## Le relais

**L'image.** Un bureau de poste dont les employés ne peuvent ni ouvrir les colis, ni lire les lettres.

**Ce qu'il fait.** Deux services :

| Service | Contient | Comme |
|---|---|---|
| **IU-FILE** | Les morceaux des examens chiffrés | Les casiers à colis |
| **IU-MSG** | Les messages chiffrés : annonces, accusés | Les boîtes aux lettres |

**Ce qu'il faut savoir**
- **Pour déposer**, il faut être une box certifiée et active dans l'annuaire.
- **Pour retirer**, il faut présenter la bonne clé de casier. Le relais ne demande pas qui vous êtes : il n'a pas à le savoir.
- Un morceau est effacé dès qu'il est retiré, ou quand sa durée de séjour est écoulée.
- On peut installer plusieurs relais : si l'un tombe, les autres suffisent.

**La technique.** Une application Spring Boot, sous Docker, avec une base PostgreSQL. Les morceaux sont sur disque, ou dans un stockage compatible S3. → [Spécification IU-T, § 6 et 8](../reference/specification-protocole.md)

---

## L'annuaire

**L'image.** Un panneau d'affichage où chaque fiche porte le tampon officiel du responsable. Celui qui tient le panneau peut décrocher une fiche, mais pas en fabriquer une fausse : il n'a pas le tampon.

**Ce qu'il publie**
- Une **fiche par box**, appelée *entrée* : nom, clés publiques, adresse de sa boîte aux lettres, groupes, dates de validité.
- Les **révocations** : les box à qui on ne fait plus confiance.
- La **configuration** de chaque box : appareils DICOM, routes, priorités.

**Ce qu'il faut savoir**
- **L'annuaire n'est pas cru sur parole.** Chaque box vérifie elle-même la signature de chaque document.
- Une entrée est valable **90 jours** par défaut. Il faut la renouveler.
- Chaque entrée porte un numéro qui ne fait qu'augmenter : on ne peut pas ressortir une vieille fiche.
- Une **preuve de fraîcheur** montre que l'annuaire est à jour. Une fois qu'une box en a reçu une, elle arrête ses échanges si la dernière a plus de 48 heures.

**La technique.** Un service Spring Boot, sous Docker, avec une base PostgreSQL, et une page d'administration à l'adresse `/admin/`. → [Annuaire signé](../reference/annuaire-signe.md)

---

## L'outil du responsable

**L'image.** Le tampon officiel, rangé dans un coffre. Tout ce qui fait autorité dans le réseau est tamponné ici.

**Ce qu'il fait**
- Créer l'organisation et sa clé.
- Accueillir les box, les renouveler, les révoquer.
- Écrire et signer la configuration de chaque box.
- Signer un accord avec une autre organisation.

![Tableau de bord de l'interface du responsable](../images/guide-responsable/23-tableau-de-bord.png)

**Ce qu'il faut savoir**
- La **clé de l'organisation** ne quitte jamais ce poste. Ni l'annuaire ni les box ne la voient.
- C'est l'élément le plus précieux du réseau. Volée, elle permettrait de fabriquer de fausses fiches ; perdue, plus rien ne peut être certifié. Il faut la sauvegarder sur un support séparé, et ranger la phrase de passe ailleurs.

**La technique.** Un programme livré avec l'annuaire. Il s'utilise en ligne de commande, ou par une page web qui ne répond que sur ce poste. → [Guide du responsable](../guides/guide-responsable.md)

---

## La console

**L'image.** Le suivi de colis, en direct.

![Console de la box, page Activité](../images/console-box-activite.png)

| Page | On y trouve |
|---|---|
| **Activité** | Ce qui demande votre attention, les chiffres clés, les derniers transferts |
| **Envois** | Les examens partis, leur étape, et le bouton « Relancer » pour ceux en échec |
| **Réceptions** | Les examens arrivés, et ceux qui attendent un PACS arrêté |
| **Partenaires** | Les box avec lesquelles on échange |
| **Configuration** | Les règles appliquées et l'état des appareils DICOM, en lecture seule |

Une box neuve n'ouvre que la page **Mise en service**, jusqu'à ce que le responsable l'ait acceptée.

**La technique.** Une application React et TypeScript, servie par la box. Les changements arrivent en direct du serveur (SSE), sans recharger la page.

---

## Le lanceur

**L'image.** Un vigile à l'entrée : il ne laisse démarrer que le logiciel signé par l'éditeur, et jamais une version plus ancienne que la dernière utilisée.

**Pourquoi refuser l'ancien ?** Parce qu'une ancienne version peut contenir une faille déjà corrigée. La remettre en place serait une façon de la rouvrir.

**La technique.** Un petit programme (`imagunity-release.jar`), séparé de la box. Chaque nuit, un service télécharge la nouvelle version s'il y en a une ; elle est vérifiée avant de démarrer. → [Mises à jour signées](../reference/mises-a-jour-signees.md)

---

## Qui parle à qui

```mermaid
flowchart TB
    subgraph nord["Hôpital Nord"]
        PN["PACS"]
        BN["Box Nord"]
    end
    subgraph sud["Hôpital Sud"]
        PS["PACS"]
        BS["Box Sud"]
    end
    subgraph central["Site central"]
        R["Relais"]
        A["Annuaire"]
    end
    O["Outil du responsable"]

    PN <-- "DICOM" --> BN
    PS <-- "DICOM" --> BS
    BN -- "HTTPS" --> R
    BS -- "HTTPS" --> R
    BN -- "HTTPS" --> A
    BS -- "HTTPS" --> A
    R -- "vérifie qui dépose" --> A
    O -- "publie ce qu'il a signé" --> A
```

Deux absences comptent autant que les flèches : **aucune flèche entre les deux box**, et **aucune flèche du site central vers un hôpital**.

Suivant : [Le voyage d'un examen](3-voyage-examen.md)
