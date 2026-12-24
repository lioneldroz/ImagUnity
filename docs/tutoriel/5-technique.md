# 5. Sous le capot

Précédent : [Les cas d'usage](4-cas-usages.md) · [Sommaire](README.md) · Suivant : [Essayer soi-même](6-essayer.md)

Ce chapitre explique les mécanismes, du plus simple au plus technique. Il donne les idées ; les documents de [référence](../README.md#référence--comment-ça-marche) donnent les octets.

## 1. DICOM en deux minutes

DICOM est la langue commune de l'imagerie médicale. C'est à la fois un **format de fichier** et une façon de **se parler** entre machines.

Un examen est rangé comme un classeur :

```
Étude      « Scanner thoracique du 12 mars »
├── Série  « Sans injection »      → image 1, image 2, image 3…
└── Série  « Avec injection »      → image 1, image 2, image 3…
```

Chaque image (une **instance**) porte des **étiquettes** : `Modality` (`CT` pour un scanner, `MR` pour une IRM), `StudyDescription`, `InstitutionName`… Les routes et les priorités s'appuient dessus.

| Mot | Sens |
|---|---|
| **AET** | Le nom d'une machine DICOM, par exemple `PACS_NORD` |
| **C-ECHO** | « Tu m'entends ? », pour tester la liaison |
| **C-STORE** | « Voici une image, range-la » |
| **STOW-RS** | La même chose, par le web |

## 2. Les trois outils de la cryptographie

ImagUnity n'invente aucune cryptographie : il assemble des méthodes standard. Trois idées suffisent.

### L'empreinte : détecter un changement

Un calcul (SHA-256) transforme n'importe quel fichier en un code court. Le même fichier donne toujours le même code ; un fichier modifié en donne un autre.

**Sert à** vérifier que rien n'a changé en route.

### Le chiffrement : cacher

Chaque box a deux clés liées. La **clé publique** est comme un cadenas ouvert distribué à tout le monde : chacun peut fermer une boîte avec. La **clé privée** est la seule clé qui l'ouvre, et ne quitte pas la box.

**Sert à** ce que seul le destinataire lise l'examen.

### La signature : prouver qui parle

C'est l'inverse : on signe avec sa clé **privée**, et tout le monde vérifie avec la clé **publique**. Personne d'autre ne peut fabriquer cette signature.

**Sert à** prouver qu'une annonce vient de la box Nord, ou qu'une fiche vient du responsable.

### Pourquoi deux méthodes à la fois ?

Un ordinateur quantique pourrait un jour casser les méthodes classiques. Quelqu'un pourrait enregistrer des données aujourd'hui pour les déchiffrer dans dix ans. ImagUnity associe donc une méthode classique et une méthode conçue pour résister au quantique :

| Pour | Classique | Résistante au quantique | Règle |
|---|---|---|---|
| Chiffrer | X25519 | ML-KEM-768 | Il faudrait casser **les deux** pour lire |
| Signer | Ed25519 | ML-DSA-65 | **Les deux** signatures doivent être valides |

Le contenu lui-même est chiffré en AES-256-GCM, avec une clé neuve pour chaque paquet. L'ensemble porte un nom : la **suite `IU1`**.

→ [Chiffrement applicatif](../reference/chiffrement-applicatif.md)

## 3. D'où vient la confiance

Tout part d'une seule clé, celle du responsable :

```mermaid
flowchart TD
    O["Clé du responsable<br>hors ligne"]
    O -- "signe" --> E["Fiche de chaque box"]
    O -- "signe" --> C["Configuration de chaque box"]
    O -- "signe" --> P["Reconnaissance d'un partenaire"]
    O -- "délègue pour 30 jours" --> F["Clé de fraîcheur"]
    F -- "signe" --> D["Preuve que l'annuaire est à jour"]
    E -- "contient" --> K["Clés publiques de la box"]
    K -- "permettent de vérifier" --> M["Annonces et accusés de la box"]
```

Chaque box reçoit la clé publique du responsable à l'installation, vérifiée grâce à l'empreinte dictée. À partir de là, elle vérifie tout elle-même.

Et si quelqu'un prend le contrôle…

| …de | Il peut | Il ne peut pas |
|---|---|---|
| l'annuaire | Cacher des fiches | En fabriquer, ni en modifier |
| le relais | Effacer ou retenir des colis, voir qui dépose, quand et combien | Lire un examen, ni en glisser un faux |
| la connexion Internet | Couper | Lire ni modifier sans que ça se voie |
| une box en marche | Agir au nom de cette box jusqu'à sa révocation | Se faire passer pour une autre |
| **la clé du responsable** | **Fabriquer de fausses fiches** | C'est le point critique : d'où la clé hors ligne |

→ [Annuaire signé](../reference/annuaire-signe.md) · [Modèle de menace, § 3.3](../reference/specification-protocole.md)

## 4. Les clés de la box et le TPM

Le **TPM** est une petite puce de sécurité soudée dans l'ordinateur. Les fichiers de clés de la box sont chiffrés par un secret que seule cette puce peut rendre. Disque volé ou sauvegarde copiée : les clés restent illisibles ailleurs.

En contrepartie, si la puce est perdue, les clés le sont aussi. Il n'existe pas de copie : on enrôle une nouvelle box. À défaut de TPM, une phrase de passe protège les clés.

→ [Clés et TPM](../reference/cles-tpm.md)

## 5. Du dossier d'images au morceau chiffré

```mermaid
flowchart LR
    A["Images DICOM"] --> B["Archive .tar<br>+ manifeste"] --> C["Compression zstd<br>.tar.zst"] --> D["Chiffrement<br>.tar.zst.iu1"] --> E["Morceaux<br>de taille égale"]
```

- **Pourquoi compresser avant de chiffrer ?** Une donnée chiffrée ressemble à du hasard, et le hasard ne se compresse pas.
- **Pourquoi des morceaux ?** Après une coupure, on ne refait que le morceau perdu. Leur taille s'adapte au débit : petits sur une ligne lente, grands sur une ligne rapide.
- **Pourquoi tous de la même taille ?** Le dernier est complété par du remplissage, pour ne pas révéler au relais la taille exacte de l'examen.

→ [Format des paquets](../historique/phase3-empaquetage.md)

## 6. Le protocole IU-T

IU-T est la façon dont box et relais se parlent. Ce sont des requêtes HTTPS ordinaires, ce qui passe partout où le web passe.

| Étape | Requête | Preuve demandée |
|---|---|---|
| Réserver un casier | `POST /iu/v1/chunks` | Signature de la box, vérifiée d'après l'annuaire |
| Déposer un morceau | `PUT /iu/v1/chunks/{senderId}` | Clé de dépôt de ce morceau |
| Prévenir | `POST /iu/v1/queues/{sendId}/messages` | Signature de la box |
| Relever ses messages | `GET /iu/v1/queues/{recvId}/messages?wait=30` | Clé de sa boîte aux lettres |
| Retirer un morceau | `GET /iu/v1/chunks/{recipientId}` | Clé de retrait, reçue dans l'annonce |
| « C'est pris » | `POST /iu/v1/chunks/{recipientId}/ack` | Clé de retrait |

**La clé de casier.** Pour retirer, on ne dit pas qui on est : on prouve qu'on a la clé de ce casier-là. C'est ce que la spécification appelle une *capacité*. Le relais n'a donc pas besoin de savoir à qui le colis est destiné.

**L'attente longue.** Comment la box est-elle prévenue sans que le relais l'appelle ? Elle demande « j'ai du courrier ? » et le relais garde la question ouverte jusqu'à 30 secondes. Si un message arrive, il répond tout de suite ; sinon la box repose la question.

**L'anti-rejeu.** Chaque requête est datée et numérotée. Copiée et renvoyée plus tard, elle est refusée. Conséquence pratique : l'horloge des box doit être juste, à 5 minutes près.

→ [Spécification du protocole](../reference/specification-protocole.md)

## 7. Pourquoi rien ne se perd

- **La box note avant d'agir.** Chaque étape est enregistrée sur disque. Au redémarrage, elle relit et continue.
- **Un message n'est effacé du relais qu'une fois enregistré** par le destinataire.
- **Un message reçu deux fois n'est traité qu'une fois**, grâce à son identifiant.
- **Le relais a perdu un morceau ?** L'émetteur vérifie toutes les 5 minutes et le renvoie.
- **Une seule fin heureuse :** l'accusé signé du destinataire.

Les états d'un envoi, tels que le code les nomme :

```mermaid
stateDiagram-v2
    [*] --> RECEIVED
    RECEIVED --> PACKAGED
    PACKAGED --> ANNOUNCED
    ANNOUNCED --> ACKNOWLEDGED
    ACKNOWLEDGED --> [*]
    RECEIVED --> FAILED
    PACKAGED --> FAILED
    ANNOUNCED --> FAILED
    FAILED --> PACKAGED : Relancer
```

Il existe aussi `UPLOADED` (« Déposé »), entre `PACKAGED` et `ANNOUNCED` : il servait quand l'annonce attendait la fin du dépôt.

→ [`TransferState.java`](../../backend/domain/src/main/java/com/imagunity/domain/transfer/TransferState.java)

## 8. Se repérer dans le code

Le backend est découpé en modules : chacun a un seul métier. Voici ceux que traverse un examen.

| Étape du voyage | Module | Son métier |
|---|---|---|
| Recevoir du PACS, restituer | `dicom` | Parler DICOM et STOW-RS |
| Choisir destinataire et priorité | `rules`, `configuration` | Appliquer les règles signées |
| Emballer, déballer | `packaging` | Archive, compression, manifeste |
| Chiffrer, signer | `crypto` | La suite `IU1` et la garde des clés |
| Déposer, retirer | `transport`, `protocol` | Parler IU-T |
| Vérifier qui est qui | `directory` | Lire l'annuaire et contrôler les signatures |
| Enchaîner les étapes | `orchestration` | Le chef d'orchestre : états, reprises, accusés |
| Se souvenir | `persistence` | La base de la box |
| Montrer | `api` et `frontend/` | La console |

Les autres logiciels ont leur module : `relay` (relais), `directory-server` (annuaire), `directory-admin` (outil du responsable), `release` (lanceur). `domain` contient le vocabulaire commun, `app` assemble la box, `scenarios` les essais de bout en bout.

**Par où commencer à lire ?** Par [`SendOrchestrator.java`](../../backend/orchestration/src/main/java/com/imagunity/orchestration/SendOrchestrator.java) pour l'envoi et [`ReceiveOrchestrator.java`](../../backend/orchestration/src/main/java/com/imagunity/orchestration/ReceiveOrchestrator.java) pour la réception.

→ [Modules du backend](../reference/modules.md)

Suivant : [Essayer soi-même](6-essayer.md)
