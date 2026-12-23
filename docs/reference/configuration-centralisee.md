# Configuration centralisée des box

> Objectif : paramétrer chaque box (règles de priorité, règles de routage, puis d'autres réglages) depuis un serveur central de l'organisation, par une interface d'administration, au lieu de la configuration locale de chaque box.
> Statut : **fait, première version** (novembre 2026), vérifiée sur la pile Docker (§ 9). Décisions : signature par la **clé du responsable** (option C, § 3), périmètre **priorité et routage**, ciblage **toute l'organisation, des box ou des groupes de box** (groupes signés dans l'entrée d'annuaire, § 10), **interface d'administration** simple sur le service d'annuaire. Le reste de ce document garde le plan d'origine ; les questions encore ouvertes sont au § 8.

## 1. Principe

Le **service d'annuaire** est déjà le serveur central de l'organisation, et chaque box le lit régulièrement par connexion sortante ([annuaire signé](annuaire-signe.md)). La configuration y serait publiée de la même façon que les entrées de box :

```
Administrateur ──► interface d'administration ──► service d'annuaire (documents signés)
                                                         ▲
                       box A, box B… (lecture périodique, connexions sortantes seulement)
```

- **Documents de configuration signés**, publiés à côté des entrées d'annuaire : configuration d'une box ou d'un groupe de box.
- **Application par la box** à chaque synchronisation : vérification de la signature, de la cible et du numéro de version, puis application **sans redémarrage**. Document invalide (signature, règle incorrecte, version plus ancienne) : refusé, la configuration précédente reste en vigueur, l'incident est visible dans la console.
- **Rien de nouveau ne s'ouvre** sur les sites : la box tire sa configuration, le serveur ne pousse rien.

## 2. Document de configuration

```json
{
  "suite": "IU1",
  "organization": "chu-exemple",
  "target": { "boxes": ["<boxId>"], "groups": ["imagerie-nord"] },
  "sequence": 12,
  "issuedAt": "2027-01-15T10:00:00Z",
  "priority": {
    "default": 5,
    "rules": [
      { "name": "scanner-thorax", "priority": 1,
        "and": { "Modality": "CT", "SeriesDescription": "*THORAX*|*POUMON*" } },
      { "name": "localisateurs-en-dernier", "priority": 9,
        "or": { "ImageType": "*LOCALIZER*", "SeriesDescription": "*SCOUT*|*TOPO*" } }
    ]
  },
  "routing": { "aet": "IU_AUTO", "rules": [ … ] },
  "history": { "keepDays": 365, "purgeAt": "03:00" }
}
```

- Syntaxe des règles : `and` (tous les champs), `or` (un champ suffit), valeurs exactes, `*` et `?`, alternatives `|`, négation `!`.
- **Numéro de version croissant** par cible (`sequence`), comme les mises à jour signées : une box refuse un document plus ancien que celui qu'elle applique (pas de retour en arrière imposé par un serveur compromis).
- Signé sur ses octets exacts (suite IU1 : Ed25519 + ML-DSA-65), comme les entrées d'annuaire.
- **Préséance** : configuration centrale seulement (décidé, § 8) : sans bloc `priority`, toutes les séries ont la priorité 5 ; sans bloc `dicom`, la box n'accepte ni ne restitue rien.
- **`history`** : conservation de l'historique des transferts (§ 12).

## 3. Qui signe ? (décision à prendre d'abord)

La clé du responsable, qui signe l'annuaire, reste aujourd'hui **hors ligne**. Une interface web qui publie de la configuration suppose de choisir :

| Option | Principe | Avantages | Risques |
|---|---|---|---|
| **A. Clé de configuration déléguée** | Une clé dédiée, sur le serveur, autorisée par un document signé de la clé du responsable ; elle ne peut signer **que** de la configuration | Interface autonome, publication immédiate | Serveur compromis = configuration détournable (routage vers une box de l'organisation, priorités) ; à limiter par des garde-fous (§ 4) |
| **B. Signature dans le navigateur** | Clé de l'administrateur sur son poste (ou carte, clé matérielle) ; le serveur ne fait que stocker | Le serveur ne peut rien signer | Gestion des clés des administrateurs, prise en charge de ML-DSA dans le navigateur |
| **C. Validation en deux temps** | Édition et vérification dans l'interface, puis signature par le responsable (outil en ligne de commande, comme aujourd'hui) | Aucune clé en ligne | Publication moins immédiate |

Proposition de départ : **C** pour commencer (aucune clé en ligne, réutilise l'outil du responsable), puis **A** avec garde-fous si la fréquence des changements le justifie.

## 4. Garde-fous

- Le routage ne peut désigner **que des box actives de l'annuaire**, comme aujourd'hui : un document détourné ne peut pas envoyer d'examens hors de l'organisation.
- Journal d'audit côté serveur (qui a changé quoi, quand) et côté box (version appliquée, refus).
- Signalement dans la console de la box de tout changement de configuration, avec la version et son auteur.
- Retour à une version antérieure : nouvelle version (numéro supérieur) au contenu ancien, jamais un numéro plus petit.

## 5. Interface d'administration

- Liste des box et des groupes, configuration en vigueur et version appliquée par chaque box (remontée par la box lors de sa synchronisation, à prévoir).
- Édition des règles de priorité et de routage, avec **test d'une règle sur un exemple d'en-tête DICOM** (synthétique) avant publication.
- Ciblage : une box, un groupe, toute l'organisation.
- Historique des versions, comparaison, retour arrière.
- Comptes d'administration distincts du compte du responsable ; rôles (lecture, édition, publication).

## 6. Côté box

- Lecture de la configuration à chaque synchronisation de l'annuaire, vérification, application sans redémarrage (les règles sont déjà rechargeables).
- Console : configuration en vigueur, sa provenance (locale ou centrale), sa version, le dernier refus éventuel ; en lecture seule.
- Journaux : noms de règles et versions, jamais de valeurs lues dans les instances.

## 7. Étapes proposées

1. Décider de la signature (§ 3).
2. Format du document, vérification et application dans la box, avec tests et vecteurs.
3. Publication par l'outil du responsable (option C) et lecture par la box ; essai réel : changement de règles de priorité sans redémarrage.
4. Interface d'administration (édition, test, ciblage, historique).
5. Remontée de la version appliquée par chaque box ; console.
6. Option A (clé déléguée) si besoin.

## 8. Questions ouvertes

- ~~Groupes de box : définis dans l'annuaire ou dans le serveur de configuration ?~~ Décidé : dans l'entrée d'annuaire, signés par le responsable (§ 10).
- Autres réglages à centraliser : seuils, durées de séjour, taille de morceau, comptes de la console (à exclure ?).
- ~~Verrouillage local possible ou non.~~ Décidé : non. L'annuaire et la configuration centrale sont obligatoires, pour qu'aucune modification locale ne contourne la configuration du responsable.

## 9. Réalisé (première version)

![Interface d'administration](../images/configuration-centralisee-interface.png)

### Parcours

1. **Préparer** : interface du service d'annuaire, `https://<annuaire>/admin/` (compte du responsable). Elle montre les box, la version que chacune applique et son dernier refus, les versions publiées (« Reprendre comme brouillon »). On y édite les règles de priorité et de routage (JSON), on les **essaie sur un en-tête DICOM synthétique**, puis « Vérifier et préparer le document » produit le brouillon numéroté, règles vérifiées comme le fera la box.
2. **Signer** sur le poste du responsable, clé hors ligne :
   `DirectoryAdmin configuration-signer --cles organisation.json --brouillon brouillon-3.json --sortie configuration-3.json`. L'outil affiche un résumé **et le document exact** à signer, puis demande de taper « oui » : le brouillon vient de l'interface d'administration, qui peut être compromise, et le responsable relit ce qu'il signe vraiment (`--confirmer` pour un script, sans relecture). Numéro de version plafonné à 1 000 000 000 : un numéro démesuré bloquerait toutes les versions suivantes.
3. **Publier** : par l'interface (« Publier un document signé ») ou `DirectoryAdmin configuration-publier --annuaire <url> --configuration configuration-3.json`.
4. **Application** : chaque box visée lit les documents à sa synchronisation avec l'annuaire (`IMAGUNITY_DIRECTORY_SYNC_INTERVAL`), les vérifie et applique le plus récent **sans redémarrage** ; elle rend compte à l'annuaire (compte rendu signé par sa clé d'identité) et la console de la box affiche la version en vigueur.

### Règles appliquées

- **Document** : `type` (`imagunity.configuration`, qui le distingue d'une entrée de box), organisation, cible (`all` ou liste de box), numéro de version croissant pour l'organisation, date, auteur et motif (audit), bloc `priority` et/ou bloc `routing`. Un bloc absent ne laisse aucune règle de ce genre en vigueur (plus de configuration locale).
- **Service d'annuaire** : revérifie la signature du responsable et les règles ; refuse un numéro de version déjà dépassé (`409`). Il ne signe rien.
- **Box** : signature (clé épinglée), organisation, date, cible ; **jamais de retour en arrière** (un document plus ancien que celui appliqué est ignoré) ; un document dont une règle est invalide est **refusé**, la configuration en vigueur reste appliquée, le refus est visible dans la console et dans l'interface. Le document appliqué est gardé (`configuration-centrale.json`) et revérifié au démarrage, avec les 32 documents vérifiés les plus récents déjà vus. Quand la box n'est plus visée par le document appliqué (retirée d'un groupe), elle se replie sur le plus récent de ces documents qui la vise encore : un annuaire compromis ne peut pas lui en imposer un plus ancien en cachant les autres.
- **Préséance** : règles centrales seulement ; un bloc `priority` absent laisse toutes les séries à la priorité 5. **Pas de verrouillage local** : l'ancien réglage `IMAGUNITY_CENTRAL_CONFIGURATION=false` est retiré ; une box qui le porte encore refuse de démarrer et l'indique.
- **Routage central** (bloc `routing`) : remplacé par les routes sortantes du bloc `dicom` (§ 11) ; une box à jour ne l'applique plus.
- **Anti-CSRF** : les requêtes de l'interface qui calculent ou publient exigent l'en-tête `X-ImagUnity-Admin` ; politique de sécurité du contenu stricte (`default-src 'self'`).

### Vérifié en réel (pile Docker, novembre 2026)

Box 0.12.0, relais réparti, liaison bridée à 20 Mbit/s, scénario `priorite` de la campagne **sans aucune règle locale** (étude de 4 séries, 190 instances, la série THORAX arrivée en dernier) :

| Version centrale appliquée | Application | Série THORAX complète chez Orthanc B | Étude restituée |
|---|---|---|---|
| n° 1 : `thorax`, priorité 1 | ≈ 5 s après la publication, sur les deux box | **18,5 s** | 102,0 s |
| n° 2 : aucune règle (publiée ensuite, **sans redémarrer** les box) | ≈ 10 s | 95,8 s | 96,9 s |

190/190 instances identiques dans les deux cas ; republier la n° 1 après la n° 2 ne change rien (déjà publiée, plus ancienne pour les box). Résultats bruts : [n° 1](../../deploy/banc-essai/campagne/resultats/campagne-20261113-093336.json), [n° 2](../../deploy/banc-essai/campagne/resultats/campagne-20261113-093547.json).

### Pas encore fait

- Option A, clé de configuration déléguée (§ 3) ; réglages autres que priorité et routage.
- Éditeur de règles par formulaire (aujourd'hui : JSON, vérifié par le service).
- Comptes d'administration distincts du compte du responsable, rôles (§ 5).

## 10. Groupes de box

Un document peut viser des **groupes** (`"target": {"groups": ["imagerie-nord"]}`), seuls ou avec des box nommées.

- **Appartenance signée** : les groupes d'une box sont dans son [entrée d'annuaire](annuaire-signe.md), signée par le responsable : `DirectoryAdmin enroler … --groupes imagerie-nord,urgences`. Une box ne peut pas se déclarer d'un groupe, le service d'annuaire non plus.
- **Box ajoutée plus tard à un groupe** : elle reçoit la configuration du groupe à sa lecture suivante de l'annuaire, sans nouveau document. Une box **remise dans un groupe** reprend de même le document le plus récent qui la vise, même déjà appliqué avant son retrait, y compris après un redémarrage, s'il est parmi les 32 qu'elle garde. Une box sans configuration n'accepte en revanche aucun document plus ancien que le dernier appliqué si elle ne l'a jamais vu : un annuaire compromis ne peut pas en ressortir un.
- **Box retirée d'un groupe** (entrée réémise sans ce groupe) : si la version appliquée ne la vise plus, elle applique le document le plus récent qui la vise encore (par exemple une version pour toute l'organisation), sinon aucune (entrée DICOM fermée). Une entrée seulement indisponible (réémise mais pas encore reçue) ne retire rien : la configuration en vigueur reste appliquée jusqu'à la réception de l'entrée.
- **Interface** : groupes de chaque box dans le tableau ; cases « groupe … (n box) » pour la cible, d'après les box actives.
- **Mise à jour d'un parc** : les box et les relais antérieurs refusent une entrée qui porte des groupes (champ inconnu dans un document signé) et gardent alors l'entrée précédente de cette box. Mettre à jour le service d'annuaire, les relais et toutes les box **avant** d'attribuer des groupes.

*Vérifié en réel* (box 0.13.1) : n° 4 publiée pour `imagerie-nord` ; box-a placée dans le groupe l'applique, box-b reste sur la n° 2 (toute l'organisation) ; box-a retirée du groupe revient à la n° 2. Un relais non mis à jour écarte l'entrée de box-a avec groupes (journal « Entrée de l'annuaire écartée »), d'où l'ordre de mise à jour ci-dessus.

## 11. Nœuds et routes DICOM

Chaque box peut recevoir de l'organisation toute sa configuration DICOM : les nœuds de son site et ses routes. On la prépare, la signe et la publie depuis l'**interface du responsable**, onglet « Configuration des box » ([guide du responsable, § 2.11](../guides/guide-responsable.md#211-configurer-les-box-depuis-linterface-nœuds-et-routes-dicom)). La clé reste sur le poste du responsable.

### Document

Bloc `dicom` du document de configuration, à côté de `priority` et `routing` :

```json
"dicom": {
  "aet": "IMAGUNITY_NORD",
  "nodes": [
    { "name": "pacs-nord", "aet": "PACS_NORD", "host": "10.2.0.15", "port": 104, "source": true, "destination": true },
    { "name": "ct-urg", "aet": "CT_URG", "source": true },
    { "name": "pacs-irm", "aet": "PACS_IRM", "host": "10.2.0.16", "port": 11112, "destination": true }
  ],
  "outgoing": [
    { "name": "scanner-vers-sud", "from": ["ct-urg"], "and": { "Modality": "CT" }, "to": ["<identifiant de la box Sud>"] },
    { "name": "ancienne-destination", "calledAet": "IU_TO_B", "to": ["<identifiant de la box B>"] }
  ],
  "incoming": [
    { "name": "irm-du-sud", "from": ["<identifiant de la box Sud>"], "and": { "Modality": "MR" }, "to": ["pacs-irm"] },
    { "name": "reste", "to": ["pacs-nord"] }
  ]
}
```

- **Nœud** : nom (minuscules, chiffres, tirets), AET, rôles. Une **source** peut envoyer à la box. Si son adresse est donnée, l'association doit en venir. Une **destination** reçoit les examens restitués : adresse et port obligatoires. 64 nœuds et 64 routes de chaque sens au plus.
- **Route sortante** : d'une ou plusieurs sources (aucune : toutes), avec un AET appelé exigé ou non, et un filtre (`and`, `or`, même syntaxe que les règles), vers des **box désignées par leur identifiant d'annuaire**, de l'organisation ou d'un partenaire reconnu. La première route qui correspond s'applique. Une instance qu'aucune route ne prend est refusée : la source la garde en échec.
- **Route entrante** : d'une ou plusieurs box émettrices (aucune : toutes), avec un filtre, vers un ou plusieurs nœuds destinations. Chaque instance va aux PACS de la première route qui correspond. Sans route qui corresponde, rien n'est restitué et le transfert échoue, avec le motif renvoyé à l'émetteur.
- **AET de la box** (`aet`) : celui que les sources appellent, et sous lequel elle se présente aux PACS. Absent : la box n'accepte que les AET qu'exigent ses routes sortantes, et ne restitue rien (le transfert échoue en le disant) : le renseigner dans l'interface du responsable. Les AET appelés acceptés sont celui-ci et ceux qu'exigent les routes sortantes.

### Dans la box

- **Seule source de l'entrée DICOM** : émetteurs, AET appelés et routes ne viennent que du bloc `dicom`, appliqué sans redémarrage. Tant qu'aucune version appliquée n'en contient, la box refuse toute association (refus temporaire : le PACS réessaie) et tout dépôt STOW-RS (`503`). Les anciens réglages locaux (`IMAGUNITY_DICOM_ALLOWED_CALLING_AETS`, `IMAGUNITY_DICOM_ROUTES_*`, `IMAGUNITY_DICOM_ROUTING_AET`, `IMAGUNITY_DICOM_RULES_*`) sont ignorés, avec un avertissement au démarrage. L'ancien bloc `routing` n'est plus appliqué : la console le signale. Restent locaux : l'adresse et le port d'écoute, le dossier de réception, les limites techniques et le compte DICOMweb (un secret).
- **Restitution** : seulement aux PACS des routes entrantes, sous l'AET de la box. Sans route entrante qui correspond, le transfert reçu échoue avec la raison (« Restitution non configurée », « Aucune route entrante ne correspond ») et l'émetteur reçoit l'accusé d'échec ; il pourra relancer une fois la configuration publiée. Les anciens réglages `IMAGUNITY_PACS_HOST`, `…_PORT`, `…_AET` et `IMAGUNITY_BOX_AET` sont ignorés, avec un avertissement au démarrage.
- **Vérifications** : le service d'annuaire et la box vérifient tout (noms, AET, adresses, ports, rôles, mots-clés DICOM des filtres, identifiants de box). Avant la publication, l'annuaire refuse aussi un filtre qui n'aurait pas l'effet attendu : [champ inutilisable ou `!` mal placé](priorite-dicom.md#2-règles). Un document invalide est refusé en entier, la configuration en vigueur reste, le refus apparaît dans la console et dans l'interface du responsable.
- **Appairage automatique** : les box désignées par une route sortante et pas encore appairées le sont automatiquement, à la lecture de l'annuaire, si l'échange est permis (box active, accords, périmètre). Une box qui ne répond pas est redemandée toutes les 10 minutes, sans retarder les autres. Tant qu'une box n'est pas appairée, les instances pour elle sont refusées avec le motif « pas encore appairée ».
- **Essais des appareils** : la box essaie la connexion de chaque destination par un C-ECHO, sous son AET : tout de suite pour une destination nouvelle ou modifiée, puis toutes les 30 minutes. Elle note aussi, pour chaque source, la dernière association acceptée et la dernière refusée faute de venir de l'adresse déclarée (avec l'adresse d'origine). Ces constats partent dans son compte rendu signé (champ `nodes` : `echoAt`, `echoError`, `echoOkAt` — dernier succès tant que la destination ne change pas —, `receivedAt`, `refusedAt`, `refusedFrom`), envoyé dès qu'un état change et au moins une fois par heure ; aucune donnée de patient. L'interface du responsable les vérifie avec la clé de la box et les affiche par appareil ; un annuaire antérieur ignore le champ.
- **Vérifier maintenant** : le responsable peut demander à une box d'essayer tout de suite toutes ses destinations (lien « Vérifier maintenant » de l'interface du responsable, ou `DirectoryAdmin essai-connexion --cles organisation.json --annuaire <url> --box-id <uuid>`).
  - La demande (`imagunity.test.request` : organisation, box, identifiant, date) est **signée par la clé de l'organisation** et déposée dans l'annuaire (`POST /directory/v1/test-requests`, compte du responsable ; le service revérifie la signature et que la box est active).
  - L'annuaire **réveille la box** par son flux d'événements (`GET /directory/v1/events`, Server-Sent Events) : c'est la box qui ouvre ce flux, en sortie, avec ses lectures signées ; aucun port n'est ouvert sur le site. Le flux ne porte que des signaux (`essai` avec l'identifiant de la box, `publication` pour une entrée, une révocation, une configuration ou une reconnaissance) : la box relit alors l'annuaire et vérifie tout. Un signal faux ne fait qu'avancer une lecture ; un signal supprimé laisse la lecture périodique, toujours en place.
  - La box vérifie la demande (signature, organisation, box visée, date : 15 minutes au plus), ne la suit qu'une fois, essaie chaque destination par C-ECHO et rend compte aussitôt ; son compte rendu porte l'identifiant de la demande (`answered`), que l'interface attend.
  - Plusieurs instances du service d'annuaire : chacune repère les changements dans la base toutes les secondes, et réveille ses propres flux. Au plus 5 000 flux ouverts par instance ; un battement toutes les 25 s ; chaque flux est fermé au bout de 10 minutes et rouvert par la box. La box coupe un flux muet depuis 90 s, et rouvre un flux refusé ou coupé après un délai qui double jusqu'à 1 minute.
  - Effet secondaire : révocations, entrées et configurations sont prises en compte en quelques secondes, au lieu de la prochaine lecture périodique.
- **Console** : la carte « Configuration centralisée » liste les nœuds et les routes en vigueur, avec le dernier essai de connexion, le dernier envoi reçu et la dernière connexion refusée de chaque nœud.
- **Sécurité** : seul un document signé par la clé de l'organisation s'applique, sans retour en arrière possible. Un annuaire compromis ne peut ni créer ni modifier une route. Une source déclarée avec une adresse ne peut pas être imitée par un autre poste qui prendrait son AET.

### Un document par box

L'interface du responsable produit un document **pour une seule box**. Il reprend les règles de priorité du document qui s'appliquait à elle (pas l'ancien bloc `routing`, que les box n'appliquent plus). Une box n'applique qu'un document, le plus récent qui la vise.

**Garde-fous de publication** (interface du responsable, interface d'administration et service d'annuaire, au brouillon comme à la publication) :
- un document avec l'ancien bloc `routing` est refusé : décrire les routes dans le bloc `dicom` ;
- un bloc `dicom` sans AET de la box est refusé : la box ne pourrait rien restituer ;
- un document **pour un groupe ou pour toute l'organisation**, sans bloc `dicom`, est refusé s'il vise une box active dont le document en vigueur en a un : il le remplacerait, et la box refuserait tout envoi. Le message nomme les box concernées. Gérer alors les règles de priorité de ces box dans leur propre document, depuis l'interface du responsable.

Ces garde-fous évitent une erreur de manipulation ; ils ne protègent pas d'un service d'annuaire compromis, qui ne peut de toute façon publier que des documents signés par le responsable. L'interface d'administration du service d'annuaire montre et reprend le bloc `dicom` (champ JSON), pour ne pas le perdre.

*Vérifié en réel* (banc de fédération, deux organisations) : chaque responsable publie la configuration de sa box. A route son PACS vers la box de B. B restitue les séries `*CRANE*` venues de A à un second PACS, le reste au premier. Une étude de deux séries arrive série par série au bon PACS, accusé compris. Une source non déclarée est refusée dès l'association ([résultats](../../deploy/banc-essai/federation/resultats.md)).

## 12. Conservation de l'historique des transferts

Bloc `history` du document de configuration :

| Champ | Valeur |
|---|---|
| `keepDays` | jours de conservation après la dernière mise à jour d'un transfert, de 30 à 7300 (20 ans) ; obligatoire dans le bloc |
| `purgeAt` | heure de la purge quotidienne (`HH:mm`), heure de la box ; facultatif, `03:00` par défaut. Une box en conteneur est souvent à l'heure UTC |

Sans ce bloc, la box garde **365 jours** et purge à 3 h.

**Ce que la box efface**, au-delà de cette durée :

- les envois confirmés ou en échec, avec la liste de leurs instances, et les paquets qu'un échec gardait pour une relance ;
- les réceptions restituées ou en échec dont l'accusé est parti, et la liste de leurs paquets.

**Ce qu'elle n'efface jamais** : un transfert en cours, un accusé encore dû, les examens dans les PACS. Un envoi est aussi gardé tant qu'un envoi plus ancien de la même étude peut être relancé : la relance remettrait sinon chez le destinataire une version remplacée depuis. Un examen oublié que le PACS renvoie repart en entier, comme n'importe quel examen dont le transfert est terminé.

**Quand** : chaque jour à l'heure fixée, et une fois après chaque démarrage, car la box a pu être arrêtée à cette heure. Par lots de 100, avec un répit entre deux, pour ne pas retenir les transferts en cours. Le journal donne le nombre effacé. La place libérée sert aux transferts suivants ; le fichier de la base ne rétrécit pas aussitôt.

**Protections**, car l'historique effacé ne revient pas :

- sans configuration centrale appliquée, ou tant que l'annuaire n'a pas été relu depuis le démarrage, rien n'est effacé ; de même s'il est injoignable, et la purge a lieu à son retour ;
- l'annuaire refuse un document sans bloc `history` s'il remplace, pour une box active, un document qui en a un ;
- l'interface du responsable reprend la durée en vigueur, et avertit avant la signature si elle est raccourcie.

**Limite** : ce refus ne porte que sur la publication. Une box retirée d'un groupe quitte aussi le document de ce groupe : si celui qui la vise alors n'a pas de bloc `history`, elle revient à 365 jours. Fixer la durée dans le document de la box, ou dans celui de toute l'organisation, avant de changer ses groupes.
