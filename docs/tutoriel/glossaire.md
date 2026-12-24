# Glossaire

[Sommaire du tutoriel](README.md)

| Mot | En une phrase |
|---|---|
| **Accusé** | Message signé du destinataire : « examen vérifié et remis au PACS ». |
| **AET** | Nom d'une machine dans le monde DICOM, par exemple `PACS_NORD`. |
| **Annonce** | Message chiffré et signé qui prévient le destinataire et lui dit où retirer les morceaux. |
| **Annuaire** | Liste des box de confiance, dont chaque fiche est signée par le responsable. |
| **Appairage** | Mise en relation de deux box déjà enrôlées. |
| **Box** | Petit serveur placé dans chaque établissement, entre le PACS et Internet. |
| **Capacité** | Droit d'ouvrir un casier précis, prouvé par une clé et non par une identité. |
| **C-ECHO** | Test de liaison entre deux machines DICOM. |
| **C-STORE** | Envoi d'une image d'une machine DICOM à une autre. |
| **Chiffrement de bout en bout** | Seuls l'émetteur et le destinataire peuvent lire, pas les intermédiaires. |
| **Clé privée, clé publique** | Deux clés liées : la première reste secrète, la seconde se distribue. |
| **Clé de fraîcheur** | Clé déléguée pour 30 jours, qui permet à l'annuaire de prouver qu'il est à jour. |
| **Code d'enrôlement** | Code à usage unique qui prouve qu'une box est bien celle attendue. |
| **Configuration centrale** | Réglages DICOM d'une box, écrits et signés par le responsable. |
| **Console** | Page web de la box, pour suivre les transferts. |
| **DICOM** | Format et langage communs de l'imagerie médicale. |
| **Empreinte** | Code court calculé à partir d'un fichier ou d'une clé, pour vérifier qu'il n'a pas changé. |
| **Enrôlement** | Admission d'une box dans l'organisation, par la signature du responsable. |
| **Entrée** | Fiche d'une box dans l'annuaire. |
| **Étude, série, instance** | L'examen, un groupe d'images de l'examen, une image. |
| **Fédération** | Échanges entre deux organisations qui se sont reconnues mutuellement. |
| **Groupe** | Étiquette donnée à des box, pour les viser ensemble. |
| **Hors bande** | Par un autre canal que le réseau : téléphone, courrier, en personne. |
| **IU-FILE, IU-MSG** | Les deux services du relais : les casiers à morceaux, les boîtes aux lettres. |
| **IU-T** | Protocole de transport d'ImagUnity, entre les box et le relais. |
| **`IU1`** | Ensemble des méthodes de cryptographie utilisées par ImagUnity. |
| **Lanceur** | Programme qui vérifie la signature du logiciel de la box avant de le démarrer. |
| **Manifeste** | Liste des images d'un paquet, avec l'empreinte de chacune. |
| **Modalité** | Type d'appareil ou d'examen : `CT` pour le scanner, `MR` pour l'IRM. |
| **Morceau** | Fragment d'un paquet chiffré, déposé sur le relais. |
| **Organisation** | Ensemble des établissements placés sous un même responsable. |
| **PACS** | Serveur où un hôpital range ses images médicales. |
| **Paquet** | Tout ou partie d'un examen, compressé puis chiffré. |
| **Pare-feu** | Barrière qui filtre ce qui entre et sort d'un réseau. |
| **Partenaire** | Box avec laquelle la vôtre est appairée ; ou, dans l'outil du responsable, organisation reconnue. |
| **Port entrant** | Porte ouverte dans le pare-feu pour laisser entrer des connexions. ImagUnity n'en demande aucune depuis Internet. |
| **Post-quantique** | Conçu pour résister à un futur ordinateur quantique. |
| **Relais** | Serveur qui garde les colis chiffrés sans pouvoir les lire. |
| **Responsable** | Personne qui détient la clé de l'organisation. |
| **Restitution** | Remise de l'examen reçu au PACS du destinataire. |
| **Révocation** | Retrait définitif de la confiance accordée à une box. |
| **Route** | Règle qui dit où va un examen, selon son origine et ses étiquettes. |
| **Signature** | Preuve de l'auteur d'un document, que tout le monde peut vérifier. |
| **Site central** | Serveur de l'organisation qui héberge le relais et l'annuaire. |
| **STOW-RS** | Dépôt d'images DICOM par le web. |
| **TPM** | Puce de sécurité qui protège les clés de la box contre la copie. |
