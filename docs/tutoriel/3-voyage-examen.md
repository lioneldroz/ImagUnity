# 3. Le voyage d'un examen

Précédent : [Les composants](2-composants.md) · [Sommaire](README.md) · Suivant : [Les cas d'usage](4-cas-usages.md)

Suivons un scanner du thorax, de l'hôpital Nord à l'hôpital Sud. Les deux box sont déjà installées, acceptées et configurées ([comment ?](4-cas-usages.md#accueillir-un-nouvel-établissement)).

```mermaid
sequenceDiagram
    participant PN as PACS Nord
    participant BN as Box Nord
    participant R as Relais
    participant BS as Box Sud
    participant PS as PACS Sud

    PN->>BN: 1. envoie les images (DICOM)
    Note over BN: 2. choisit le destinataire<br>3. emballe<br>4. chiffre pour le Sud
    BN->>R: 5. dépose l'annonce
    BN->>R: 5. dépose les morceaux
    BS->>R: 6. relève l'annonce
    BS->>R: 6. retire les morceaux
    Note over BS: 7. vérifie et déchiffre
    BS->>PS: 8. remet les images (DICOM)
    BS->>R: 9. dépose l'accusé
    BN->>R: 9. relève l'accusé
```

## Étape par étape

### 1. Le PACS envoie, la box rassemble

Le PACS envoie les images une par une. Aucun message ne dit « c'était la dernière » : la box attend donc **30 secondes** sans nouvelle image pour considérer l'examen complet.

*Dans la console :* **Reçu du PACS**.

### 2. La box choisit le destinataire

Elle compare les étiquettes de chaque image (type d'examen, établissement…) à ses **routes**, dans l'ordre. La première qui correspond s'applique. Ici : « les scanners vont à l'hôpital Sud ».

Si aucune route ne correspond, l'image est **refusée** au PACS. Un refus visible vaut mieux qu'un examen qui disparaît.

### 3. La box emballe

Elle compresse les images **sans rien perdre**, et joint un **manifeste** : la liste de toutes les images, avec l'**empreinte** de chacune. Une empreinte est un code calculé à partir du contenu ; changer un seul pixel la change entièrement.

Un gros examen est réparti en plusieurs paquets de 900 Mo au plus.

*Dans la console :* **Empaqueté**.

### 4. La box chiffre

Elle vérifie la fiche de la box Sud dans l'annuaire, puis chiffre le paquet avec la clé publique qui s'y trouve. Même la box Nord ne pourrait plus ouvrir ce paquet chiffré : seule la box Sud a la clé privée qui correspond.

### 5. La box dépose et prévient

Le paquet chiffré est coupé en **morceaux** (de 256 Kio à 8 Mio), rangés dans les casiers du relais. La box dépose aussi une **annonce** dans la boîte aux lettres de la box Sud : un message chiffré et signé qui dit où sont les morceaux, avec les clés pour les retirer.

L'annonce part **dès le début du dépôt** : la box Sud peut commencer à télécharger pendant que la box Nord dépose encore.

*Dans la console :* **Annoncé**. L'étape « Déposé » est cochée en même temps, même si les derniers morceaux partent encore.

### 6. La box Sud vient chercher

La box Sud relève sa boîte aux lettres en permanence. Elle vérifie que l'annonce vient bien d'une box de confiance, puis télécharge les morceaux.

### 7. La box Sud vérifie tout

Elle vérifie l'empreinte de chaque morceau, puis du paquet, déchiffre, et contrôle enfin chaque image d'après le manifeste. À la moindre différence, rien de ce paquet n'est remis au PACS.

### 8. La box Sud restitue

Elle envoie les images au PACS Sud, d'après ses propres routes de réception. Pour le PACS, c'est un envoi DICOM comme un autre.

*Dans la console du Sud :* **Restituée**.

### 9. L'accusé revient

La box Sud dépose un accusé signé dans la boîte aux lettres de la box Nord. Il ne dit pas seulement « téléchargé », mais « **vérifié et remis au PACS** ». Les morceaux sont effacés du relais.

*Dans la console du Nord :* **Confirmé**. Le voyage est terminé.

## Lire les états dans la console

**Côté envoi**

```mermaid
flowchart LR
    A["Reçu du PACS"] --> B["Empaqueté"] --> C["Déposé"] --> D["Annoncé"] --> E["Confirmé"]
```

| État | Ce que ça veut dire | Que faire |
|---|---|---|
| Reçu du PACS, Empaqueté | La box travaille | Rien |
| Annoncé | Le Sud est prévenu, on attend son accusé | Rien ; après 30 minutes, la console signale « Accusé en retard » |
| **Confirmé** | L'examen est dans le PACS du Sud | Rien, c'est fini |
| **En échec** | Le motif est affiché | Corriger la cause, puis « Relancer » |

Un envoi peut échouer à n'importe quelle étape avant « Confirmé ».

**Côté réception** : Annoncée → Paquets restitués → Restituée → Accusé envoyé.

## Combien de temps ?

Pendant la [campagne de tests](../historique/phase8-campagne.md#7-campagne-rejouée-sur-iu-t), un examen de 100 images (50 Mo) a fait l'aller, accusé compris, en 10 à 13 secondes, dont 5 d'attente de fin d'examen (30 par défaut). Tout tournait sur une seule machine : dans la réalité, c'est surtout votre connexion Internet qui fixe la durée.

Suivant : [Les cas d'usage](4-cas-usages.md)
