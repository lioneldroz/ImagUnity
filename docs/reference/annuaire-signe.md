# Annuaire signé

> Objectif (pilote, priorité 1 du [plan](../historique/plan-de-realisation.md)) : savoir **qui est qui** entre les box d'une organisation. Chaque box est enrôlée par le responsable de l'organisation, qui signe son entrée ; les box vérifient ces signatures avant d'échanger et refusent une box révoquée. Conforme au § 9 de la [spécification IU-T](specification-protocole.md), et utilisable dès maintenant avec le transport SimpleX.
> Statut : **toutes les étapes faites** (A, B, C1, C2a, C2b) : socle cryptographique, outil du responsable, service d'annuaire, intégration dans la box, appairage par l'annuaire, annonces et accusés signés. Clés privées chiffrées par phrase de passe (§ 9) ; le support matériel attend la prise en charge de ML-DSA par les TPM et HSM. Les entrées publient aussi les clés de chiffrement des box : voir le [chiffrement applicatif](chiffrement-applicatif.md).

## 1. Principes

```
           Responsable de l'organisation (clé hors ligne)
                 │ signe les entrées (enrôlement, révocation)
                 ▼
  Box A ───lit───► Annuaire (publie les entrées signées) ◄───lit─── Box B
    │                                                               │
    └── vérifie la signature avec la clé du responsable, épinglée ──┘
        à l'installation après vérification hors bande de son empreinte
```

- **L'annuaire n'est pas de confiance.** Il ne fait que publier des entrées signées par le responsable. Un annuaire compromis ne peut ni créer une box, ni changer ses clés. Il ne peut pas faire revenir une entrée remplacée (§ 3). Il peut en revanche **retenir** des entrées : une nouvelle box n'est pas vue (déni de service), mais surtout une **révocation retenue** laisse la box révoquée active jusqu'à la fin de validité de son entrée encore connue. D'où une validité courte (90 jours par défaut), renouvelée par le responsable, et la surveillance de la date de dernière lecture réussie de l'annuaire (console, onglet Annuaire). Une liste de révocation datée et signée fait partie des suites possibles (pré-audit, constat C2).
- **La clé du responsable** est la racine de confiance. Elle reste hors ligne, chez le responsable. Chaque box l'**épingle** à l'installation, après avoir vérifié son empreinte courte par un autre canal (téléphone, papier, QR code).
- **Chaque box a sa propre identité** : une paire de clés de signature générée dans la box, et qui ne la quitte jamais (TPM ou élément sécurisé pour le pilote).
- **Cryptographie** : uniquement des primitives standard du JDK 25. La suite `IU1` signe en double avec Ed25519 (RFC 8032) et ML-DSA-65 (FIPS 204, résistant au calcul quantique), et les deux signatures doivent être valides.

## 2. Formats

### 2.1 Document signé

Toute pièce signée (demande d'enrôlement, entrée de box) a la même enveloppe :

```json
{
  "payload": "{\"suite\":\"IU1\",\"boxId\":\"…\", …}",
  "signatures": { "suite": "IU1", "ed25519": "<base64>", "mlDsa65": "<base64>" }
}
```

La signature porte sur les **octets UTF-8 exacts** du texte `payload`. Celui-ci n'est relu qu'après vérification. Ce choix évite toute canonicalisation du JSON, source classique d'erreurs.

### 2.2 Entrée de box

```json
{
  "suite": "IU1",
  "organization": "chu-exemple",
  "boxId": "3f6c…",
  "displayName": "CHU Exemple — imagerie",
  "signingKeys": { "ed25519": "<X.509 base64>", "mlDsa65": "<X.509 base64>" },
  "encryptionKeys": { "x25519": "<X.509 base64>", "mlKem768": "<X.509 base64>" },
  "transport": { "simplex": "<adresse de contact SimpleX>" },
  "serial": 1,
  "validFrom": "2026-11-12T00:00:00Z",
  "validUntil": "2027-11-12T00:00:00Z",
  "revoked": false, "revokedAt": null, "revocationReason": null,
  "groups": ["imagerie-nord", "urgences"],
  "protocols": ["iu1.0"]
}
```

- `serial` augmente à chaque nouvelle émission pour la même box (renouvellement, changement d'adresse, révocation) : seule l'entrée de numéro le plus haut compte.
- La **révocation** est une entrée signée de numéro supérieur, avec `revoked: true`.
- `groups` : groupes de la box pour la [configuration centralisée](configuration-centralisee.md), fixés par le responsable (`enroler --groupes imagerie-nord,urgences`) ; minuscules, chiffres et tirets, 16 au plus. Absent quand la box n'a pas de groupe : les entrées sans groupe restent identiques. Pour changer les groupes d'une box, réémettre son entrée avec un numéro supérieur.
- `protocols` : versions du protocole que parle la box ([spécification, § 4.4](specification-protocole.md)). Absent des entrées antérieures, qui parlent `iu1.0` : elles restent identiques.
- `encryptionKeys` porte les clés de chiffrement de la box (X25519 et ML-KEM-768). Les paquets qui lui sont destinés sont chiffrés pour elles ([chiffrement applicatif](chiffrement-applicatif.md)). Le champ est absent des entrées antérieures, qui sont à réémettre.

### 2.3 Demande d'enrôlement

La box produit une demande signée **par ses propres clés** : identifiant, nom proposé, clés publiques de signature et de chiffrement, adresse de transport, date. Cette signature prouve qu'elle détient les clés privées correspondantes. Le responsable vérifie cette preuve, puis confirme hors bande l'empreinte de la box avec son installateur avant de signer l'entrée.

### 2.4 Empreinte courte

L'empreinte d'une clé hybride est le SHA-256 de `IU1`, puis des deux clés publiques. Pour la lire au téléphone, ses 120 premiers bits sont écrits en base 32 par groupes de quatre, par exemple `K7QF-2MZD-XA4N-…` (6 groupes).

## 3. Règles de vérification (côté box)

Une entrée n'est retenue que si :

1. ses deux signatures sont valides avec la clé épinglée du responsable ;
2. sa suite est `IU1` et son organisation est celle de la box ;
3. son numéro n'est pas inférieur au plus haut déjà vu pour cette box. Sinon, c'est un **retour en arrière**, qui est refusé et signalé : un annuaire compromis pourrait sinon resservir l'entrée d'avant une révocation ;
4. et, pour l'échanger avec une box, la date courante est dans `[validFrom, validUntil)` et l'entrée n'est pas révoquée.

Le résultat est l'un des états suivants : `ACTIVE`, `REVOKED`, `EXPIRED` ou `NOT_YET_VALID`. Une signature invalide, une autre organisation ou un retour en arrière sont des **erreurs de sécurité**, pas des états.

## 4. Outil du responsable (étape A)

L'outil est en ligne de commande, et le responsable l'exécute sur un poste qui garde sa clé hors ligne :

| Commande | Effet |
|---|---|
| `organisation-creer --organisation <id> --cles <fichier>` | Génère la clé du responsable (fichier privé, droits 600) et sa clé publique `<fichier>.pub.json` ; affiche l'empreinte courte |
| `empreinte --cle-publique <fichier>` | Affiche l'empreinte courte d'une clé publique d'organisation |
| `box-demande --cles <fichier> --box-id <uuid> --nom <nom> [--simplex <adresse>] --sortie <fichier>` | Côté box, en attendant l'étape C : génère l'identité de la box si besoin (clés de signature, et clés de chiffrement dans `<fichier>.chiffrement`) et produit une demande signée |
| `enroler --cles <clé organisation> --demande <fichier> [--validite-jours 90] [--serie 1] --sortie <fichier>` | Vérifie la preuve de possession, affiche l'empreinte de la box à confirmer hors bande, puis signe l'entrée |
| `revoquer --cles <clé organisation> --entree <fichier> --motif <texte> --sortie <fichier>` | Émet l'entrée révoquée (numéro + 1) |
| `verifier --cle-publique <fichier> --entree <fichier>` | Vérifie une entrée et affiche son état |
| `proteger --cles <fichier> [--box]` | Chiffre par phrase de passe une clé existante en clair (§ 9) |

L'outil (module `backend/directory-admin`) est livré dans le jar du service d'annuaire et se lance depuis ce jar :

```bash
cd backend && sh ./mvnw -q -DskipTests -pl directory-server -am package
LANG=C.UTF-8 java -cp directory-server/target/imagunity-directory.jar -Dloader.main=com.imagunity.directory.DirectoryAdmin \
    org.springframework.boot.loader.launch.PropertiesLauncher <commande> …
```

Le terminal doit être en UTF-8 (`LANG=C.UTF-8` ou équivalent). Sinon, la JVM décode mal les arguments accentués, par exemple un nom de box avec « — ».

Exemple : l'organisation reçoit l'empreinte `TVF3-WIAA-CQ6V-MZGC-HKTQ-5WEH`, et la box `FI55-3QYO-MVFX-OFXI-CNEK-NQ77`. Après révocation, `verifier` affiche `REVOKED` et sort avec le code 1. Une entrée pèse environ 7,5 Ko, à cause de la clé et de la signature ML-DSA-65.

Les clés privées sont stockées en PKCS#8 dans un fichier JSON, en droits 600, **chiffrées par phrase de passe** (§ 9).

## 5. Service d'annuaire (étape B)

Module `directory-server` : une application Spring Boot autonome, sur **PostgreSQL** (Flyway), servie sur le port 8090.

| Requête | Accès | Réponse |
|---|---|---|
| `GET /directory/v1/organization` | libre | organisation, clé publique et empreinte courte du responsable (pour information : chaque box épingle sa copie, vérifiée hors bande) |
| `GET /directory/v1/entries` | libre, ou réservée (§ 5 quater) | entrée courante (numéro le plus haut) de chaque box ; avec `?since=<curseur>`, seulement celles publiées depuis, et le curseur suivant |
| `GET /directory/v1/entries/{boxId}` | libre | entrée courante d'une box ; 404 si inconnue |
| `GET /directory/v1/entries/{boxId}/history` | libre, ou comptes seulement (§ 5 quater) | toutes ses entrées, par numéro croissant |
| `POST /directory/v1/entries` | compte du responsable (HTTP Basic) | 201 publiée, 200 déjà publiée à l'identique, 409 retour en arrière ou autre entrée sous le même numéro, 422 entrée invalide (signature, organisation, format) |

- **Clé épinglée** : au démarrage, le service recalcule l'empreinte courte de la clé publique installée (`IMAGUNITY_DIRECTORY_ORGANIZATION_KEY`) et la compare à `IMAGUNITY_DIRECTORY_ORGANIZATION_CODE`, vérifiée hors bande avec le responsable (site central : `EMPREINTE_RESPONSABLE`). Absente ou différente, il refuse de démarrer, en affichant l'empreinte trouvée. Comme au relais et dans les box : un fichier remplacé en chemin, ou celui d'une autre organisation, se voit dès l'installation.
- **Le service revérifie** chaque dépôt avec la clé publique de l'organisation (`IMAGUNITY_DIRECTORY_ORGANIZATION_KEY`). C'est une défense en profondeur : les box revérifient tout, le service n'étant pas de confiance.
- **Historique** : chaque entrée publiée est gardée, une ligne par box et par numéro.
- **Lecture libre par défaut** : les entrées sont signées et ne contiennent que des clés publiques, des noms et des adresses de transport. La lecture réservée (§ 5 quater) évite qu'un inconnu dresse la carte des établissements.
- **Compte de dépôt** : `IMAGUNITY_DIRECTORY_PUBLISHER_USER` (par défaut `responsable`) et `IMAGUNITY_DIRECTORY_PUBLISHER_PASSWORD`, en clair ou haché `{bcrypt}`. Sans mot de passe, il est généré au démarrage et écrit dans `IMAGUNITY_DIRECTORY_GENERATED_PASSWORD_FILE` (par défaut `./mot-de-passe-depot.txt`), lisible du seul compte du service ; jamais dans les journaux.
- **Publication** depuis l'outil du responsable : `publier --annuaire <url> --entree <fichier>`. Le compte passe par `IMAGUNITY_ANNUAIRE_COMPTE=utilisateur:mot-de-passe`, plutôt que par l'option `--compte` qui est visible dans la liste des processus.
- **Compose** : services `directory` et `directory-db` du Compose de base, avec la clé publique de l'organisation dans `deploy/banc-essai/annuaire/organisation.pub.json`.

Vérifié en réel sur PostgreSQL 17 :
- migration appliquée, deux box publiées, publication en double « déjà publiée » ;
- révocation publiée, puis retour en arrière refusé (409) et dépôt sans compte refusé (401) ;
- entrée relue depuis l'annuaire, puis revérifiée `ACTIVE` avec la clé épinglée ;
- historique complet en base.

Le service fonctionne aussi dans le Compose. Les tests automatisés tournent sur H2 en mode PostgreSQL.

## 5 bis. Enrôlement automatique par code d'enrôlement

Pour éviter de faire circuler les demandes et de comparer les empreintes au téléphone (guide du responsable, [§ 2](../guides/guide-responsable.md#2-les-tâches-courantes-du-responsable)) :

- **Code d'enrôlement** (`EnrollmentCode`) : 20 caractères base32 (100 bits aléatoires), tiré par le responsable (`code-creer`) et gardé dans son fichier des codes (droits 600), avec le nom et les groupes prévus pour la box. Il est transmis hors bande à l'installateur, qui le recopie dans `IMAGUNITY_DIRECTORY_ENROLLMENT_CODE`. À usage unique, expiré après 30 jours par défaut.
- **Demande transmise** (`EnrollmentSubmission`) : tant qu'elle n'est pas dans l'annuaire, la box dépose à chaque lecture `POST /directory/v1/enrollment-requests` sa demande signée (preuve de possession), l'**identifiant** du code (`SHA-256("imagunity-enrolement-id:" ‖ code)`, 128 bits, qui ne révèle pas le code) et une **preuve** : `HMAC-SHA256(clé = SHA-256("imagunity-enrolement-cle:" ‖ code), contenu signé de la demande)`.
- **Service d'annuaire** : il ne connaît pas les codes et ne peut ni vérifier ni fabriquer une preuve. Il vérifie la preuve de possession, refuse une box déjà active (409), garde une demande par box (la plus récente), plafonne le nombre de demandes (500, puis 429), les efface à la publication de l'entrée ou après 14 jours. La lecture (`GET`) est réservée au compte du responsable, et au réseau d'administration par Caddy.
- **Outil du responsable** (`enroler-attente`) : il retrouve le code par son identifiant, vérifie la preuve en temps constant, refuse un code expiré ou déjà utilisé, signe l'entrée avec le nom et les groupes du code (numéro suivant si la box a déjà une entrée), la publie, puis marque le code comme utilisé, avec l'empreinte de la clé de signature de la box. Un code utilisé ne reste recevable que pour la même box, avec les mêmes clés, et si son entrée publiée (vérifiée avec la clé de l'organisation) n'est pas révoquée. Un tiers qui obtient le code ne fait donc pas enrôler ses propres clés sous l'identifiant d'une box, et un code ne réintègre jamais une box révoquée.
- **Ce que cela change pour la sécurité** : rien pour la signature, qui reste hors ligne. La preuve du code remplace la comparaison d'empreinte : un tiers qui dépose une fausse demande au nom d'un établissement n'a pas le code, et sa demande est laissée de côté. Celui qui obtiendrait le code avant l'installateur pourrait faire enrôler sa propre box sous ce nom : d'où un code à usage unique, de courte validité, transmis hors bande. Une demande sans code reste traitée à la main, après comparaison de l'empreinte.
- **Interface locale** (`interface`) : serveur HTTP de l'outil du responsable, lié à `127.0.0.1`, qui sert une page de validation des demandes. Jeton de 256 bits tiré au démarrage, transmis dans le fragment de l'adresse et exigé dans l'en-tête `X-Jeton` (comparaison en temps constant) ; en-tête `Host` vérifié contre le rebinding DNS ; `Content-Security-Policy: default-src 'self'; frame-ancestors 'none'`, `no-store`. À chaque validation, la demande est relue dans l'annuaire et réexaminée comme par `enroler-attente`, et l'empreinte affichée doit correspondre ; sans code, la comparaison d'empreinte doit avoir été cochée. La clé déchiffrée peut être gardée en mémoire, au plus 15 minutes sans usage. Renouvellement et révocation relisent l'entrée publiée, la revérifient avec la clé de l'organisation (une entrée signée par une autre clé est ignorée) et publient l'entrée de numéro suivant ; la révocation exige un motif et le nom de la box recopié à l'identique.
- **Refus** : `DELETE /directory/v1/enrollment-requests/{boxId}` (compte du responsable, réseau d'administration par Caddy) masque la demande ; les envois suivants de cette box sont refusés (409) pendant 30 jours, puis le refus est effacé.
- **Renouvellement** (`renouveler`) : réémet avec le numéro suivant, depuis l'entrée publiée elle-même, les entrées actives qui expirent bientôt (mêmes clés, adresses et groupes).

## 5 ter. Preuve de fraîcheur

Une entrée signée dit ce qui était vrai au moment de sa signature, pas qu'elle est toujours la dernière. Un annuaire, un réseau ou un relais d'annuaire peut resservir une ancienne entrée et retenir une révocation (constat C2 du pré-audit). La preuve de fraîcheur le rend visible :

- **Délégation** (`freshness-key`) : le responsable signe, pour 30 jours (90 au plus), l'autorisation d'une clé en ligne à dater l'état de son annuaire (`fraicheur-deleguer`). Numéro croissant à chaque renouvellement.
- **Preuve** (`freshness`) : la clé déléguée signe `{organisation, date, plus haut numéro de chaque box, plus haut numéro de chaque reconnaissance}`. Le service la re-signe dès que l'état change, et au moins toutes les 10 minutes. Il la sert sur `GET /directory/v1/freshness`, et relaie celle de chaque partenaire sur `GET /directory/v1/partners/{empreinte}/freshness`.
- **Vérification** (box et relais, `LocalDirectory`) : délégation signée par la clé épinglée du responsable (ou celle du partenaire, tirée de sa reconnaissance), de la même organisation, valable à la date de la preuve ; preuve signée par la clé déléguée, pas dans le futur (5 minutes d'avance tolérées), pas plus ancienne que la précédente, et dont la délégation n'a pas été signée avant celle de la précédente (une clé remplacée ne sert plus). Elle est gardée dans le cache.
- **Entrée en retard** : si la preuve annonce pour une box un numéro plus élevé que l'entrée reçue, cette box devient inutilisable jusqu'à réception de l'entrée annoncée. Même règle pour une reconnaissance annoncée plus récente que celle reçue. La preuve est lue **avant** les entrées : plus ancienne qu'elles, elle ne signale aucune entrée à tort.
- **Annuaire figé** : une fois une preuve reçue d'une organisation, si la dernière a plus de 48 h (`IMAGUNITY_DIRECTORY_FRESHNESS_MAX_AGE`, `IMAGUNITY_RELAY_DIRECTORY_FRESHNESS_MAX_AGE` ; 0 : jamais), les échanges avec ses box s'arrêtent, avec le motif. Un annuaire qui n'a jamais publié de preuve n'arrête rien (compatibilité).
- **Contrôle par le responsable** : `fraicheur-verifier` vérifie la preuve servie et la compare aux entrées et reconnaissances publiées.
- **Limite** : la clé de fraîcheur est en ligne. Si le service d'annuaire lui-même est compromis, il peut signer des preuves qui omettent une révocation, au plus pendant la validité de la délégation. `fraicheur-verifier`, lancé régulièrement depuis le poste du responsable, le détecte. La clé déléguée ne peut signer ni entrée ni reconnaissance.

## 5 quater. Lecture par différence et lecture réservée

Étape 4 de la [note sur la fédération](federation-organisations.md#7-étapes-suivantes).

**Lecture par différence.** Chaque entrée publiée, et chaque entrée de partenaire relayée, reçoit un numéro d'ordre croissant (`seq`, migration V7). `GET /directory/v1/entries?since=N` et `GET /directory/v1/partners/{empreinte}/entries?since=N` ne renvoient que les entrées courantes publiées ou changées après le curseur `N`, avec le curseur suivant (`"cursor"`). Sans `since`, la réponse est la liste complète, sans curseur, comme avant. Le curseur est lu avant les entrées : une publication concurrente est relue la fois suivante, jamais perdue.

Le client (`DirectoryClient`, box, relais, service d'annuaire pour ses partenaires) garde un curseur pour ses entrées et un par partenaire. Il refait une lecture complète au premier passage, au moins toutes les 24 heures, et dès que la preuve de fraîcheur (§ 5 ter) annonce une box absente ou plus récente que celle reçue (`LocalDirectory.incomplete()`). Une entrée n'est jamais retirée de la vue locale par une lecture partielle : une révocation est une nouvelle entrée, qui arrive comme les autres. À 10 000 box, une lecture toutes les 5 minutes passe d'environ 75 Mo à quelques Ko.

**Lecture réservée.** Avec `IMAGUNITY_DIRECTORY_RESTRICTED_READ=true`, les listes ne se lisent plus librement :

| Requête | Qui la lit |
|---|---|
| `GET /organization`, `GET /freshness`, `GET /entries/{boxId}` | tout le monde (une box qui s'enrôle lit sa propre entrée) |
| `GET /entries` | comptes, box actives, service d'annuaire d'un partenaire reconnu |
| `GET /recognitions`, `GET /configurations`, `GET /partners/…` | comptes, box actives |
| `GET /entries/{boxId}/history` | comptes |

- **Comptes** : celui du responsable, et un compte de lecture pour les relais (`IMAGUNITY_DIRECTORY_READER_USER`, par défaut `lecteur`, et `IMAGUNITY_DIRECTORY_READER_PASSWORD` ; côté relais `IMAGUNITY_RELAY_DIRECTORY_ACCOUNT=lecteur:<mot de passe>`). L'outil du responsable et l'interface locale lisent avec le compte du responsable (`IMAGUNITY_ANNUAIRE_COMPTE`) quand il est connu.
- **Lecture signée d'une box** : en-têtes `IU-Lecteur` (identifiant de la box), `IU-Lecture-Heure` (secondes Unix) et `IU-Lecture-Signature` (Ed25519 et ML-DSA-65, en base64, séparés par un point) sur `"IU1-lecture\n" ‖ lecteur ‖ "\n" ‖ chemin et paramètres ‖ "\n" ‖ heure`. Le service revérifie l'entrée courante de la box avec la clé de l'organisation, exige qu'elle soit active, et vérifie la signature avec sa clé, à 5 minutes près. Pas d'anti-rejeu : une lecture rejouée ne donne que ce que ce lecteur pouvait déjà lire, et seulement pendant 5 minutes.
- **Lecture signée d'un partenaire** : lecteur `organisation:<empreinte de la clé du responsable>`, signé par la **clé de fraîcheur** de son annuaire. Le service la vérifie avec la délégation de la dernière preuve du partenaire qu'il a relayée (§ 5 ter), tant que l'accord est actif. Un partenaire ne lit que la liste des entrées. Il faut donc qu'il publie une preuve de fraîcheur ; son annuaire la lit librement sur `GET /freshness`, puis signe ses lectures dès le cycle suivant.
- **Box pas encore enrôlée** : refusée sur la liste (401), elle lit sa propre entrée (`GET /entries/{boxId}`) et voit ainsi son enrôlement.
- **Mise en service** : mettre à jour toutes les box et tous les relais (et leur donner le compte de lecture), et les annuaires des partenaires (clé de fraîcheur installée), puis activer l'option. Une ancienne box, qui ne signe pas ses lectures, cesse de voir l'annuaire.
- **Refus** : 401, avec `WWW-Authenticate: Basic`. Un compte au mauvais mot de passe est refusé même sur une lecture publique, comme avant.

## 5 quinquies. Versions du protocole

Étape 5 de la [note sur la fédération](federation-organisations.md#7-étapes-suivantes) ; règles d'échange au [§ 4.4 de la spécification](specification-protocole.md).

- **Annonce par la box** : sa demande d'enrôlement porte `"protocols"`, les versions de son logiciel (`Protocols.SUPPORTED`, aujourd'hui `["iu1.0"]`). Ses comptes rendus de configuration aussi, signés par elle.
- **Entrée** : à l'enrôlement, le responsable recopie les versions de la demande. Au renouvellement (`renouveler`, ou le bouton de l'interface locale), l'outil lit le **dernier compte rendu signé** de la box (`GET /directory/v1/configurations/reports/{boxId}`, compte du responsable ; migration V8), le vérifie avec la clé de l'entrée, et reporte ses versions. Sans compte rendu, l'entrée garde les siennes. Une box mise à jour annonce donc ses nouvelles versions au renouvellement suivant de son entrée ; pour aller plus vite, renouveler son entrée à la main.
- **Box** : avant l'appairage, l'envoi et à la réception, elle cherche la plus haute version commune entre son logiciel et l'entrée de l'autre box (de l'organisation ou d'un partenaire) et refuse s'il n'y en a pas. La console affiche la version retenue quand une box en annonce plusieurs.
- **Compatibilité** : les entrées, demandes et comptes rendus se lisent en ignorant les champs inconnus (§ 6.7 de la note sur la fédération). Mettre à jour l'annuaire et l'outil du responsable avant les box : un ancien annuaire refuserait les comptes rendus d'une box qui annonce ses versions.

## 6. Intégration dans la box (étape C1)

Obligatoire : sans service d'annuaire ni clé du responsable, la box refuse de démarrer. L'ancien réglage `IMAGUNITY_DIRECTORY_ENABLED` est retiré ; une box encore réglée à `false` refuse de démarrer et l'indique.

| Réglage | Rôle |
|---|---|
| `IMAGUNITY_DIRECTORY_URL` | service d'annuaire de l'organisation |
| `IMAGUNITY_DIRECTORY_ORGANIZATION_KEY` | clé publique du responsable (`.pub.json`) |
| `IMAGUNITY_DIRECTORY_ORGANIZATION_CODE` | son empreinte courte, **vérifiée hors bande** avec le responsable puis recopiée ici. Si elle ne correspond pas à la clé installée, la box **refuse de démarrer** et affiche l'empreinte de la clé |
| `IMAGUNITY_DIRECTORY_SYNC_INTERVAL` | intervalle de lecture de l'annuaire (5 min par défaut) |

- **Identité de la box** : générée au premier démarrage (`data/identite-box.json`, droits 600, et son identifiant dans `.id`), puis relue.
- **Enrôlement** : la console propose « Télécharger la demande d'enrôlement » (`GET /api/v1/directory/enrollment-request`). La demande est signée par la box. Le responsable l'enrôle avec son outil, vérifie avec l'installateur l'empreinte affichée des deux côtés, puis publie l'entrée.
- **Synchronisation** : au démarrage, puis à intervalle régulier. Chaque entrée est revérifiée avec la clé épinglée ; un retour en arrière est refusé, car les numéros vus sont gardés en base. Les entrées sont gardées en cache, si bien que la box fonctionne même si l'annuaire est injoignable.
- **Liaison des partenaires**, par une poignée de main signée en défi-réponse :

  ```
  A → B : hello {boxId: A, challenge: cA}
  B → A : proof {boxId: B, challenge: cA, signature de B sur « IU1-hello, cA, B, A »}
  ```

  A vérifie que `cA` est le défi qu'il a envoyé à ce contact, que B est actif dans l'annuaire et que la signature est valide avec la clé de B publiée dans l'annuaire. Le contact SimpleX est alors **lié** à la box B. La preuve couvre le défi frais de A et les deux identifiants : une autre box ne peut pas la rejouer. La poignée de main est relancée après chaque synchronisation pour les partenaires pas encore liés.
- **Contrôle d'accès** : on n'envoie qu'à un partenaire lié dont la box est active (sinon le transfert passe en échec avec le motif), et l'on ne reçoit que d'un tel partenaire (fichiers et annonces ignorés et journalisés). Les motifs de refus :
  - « Partenaire « box-b » pas encore vérifié par l'annuaire » ;
  - « Box du partenaire « box-b » révoquée dans l'annuaire » ;
  - « Entrée d'annuaire … expirée » ;
  - « Box … absente de l'annuaire ».
- **Console** : carte « Annuaire de l'organisation » (identité, empreinte, demande d'enrôlement, dernière synchronisation, box connues et leur état), et état vérifié ou révoqué de chaque partenaire.

![Carte Annuaire de la console (box A, données d'essai)](../images/annuaire-console.png)

**Compose** : depuis la bascule sur IU-T (étape 5 de la [spécification](specification-protocole.md)), l'annuaire est activé dans les deux box du Compose de base : il n'est plus facultatif.

```bash
export IMAGUNITY_DIRECTORY_ORGANIZATION_CODE=<empreinte vérifiée hors bande>
docker compose up -d
```

**Vérifié en réel**, avec deux box, les relais SimpleX, l'annuaire et PostgreSQL :
1. Avant l'enrôlement, le transfert est refusé : « pas encore vérifié par l'annuaire ».
2. Les box sont enrôlées à partir de leur demande téléchargée sur la console. Les empreintes affichées par l'outil du responsable sont exactement celles des consoles des box.
3. Environ 10 s après la publication, chaque box a lié son partenaire.
4. Le transfert réussit : 100 instances identiques sur 100, accusé en 12,6 s.
5. Après la révocation de B, la box A la voit à la synchronisation suivante, et le transfert est refusé : « révoquée dans l'annuaire ».

## 7. Appairage par l'annuaire (étape C2a)

Plus d'invitation à transmettre à la main entre deux box de l'organisation :

```
Box A (console)                         Annuaire                      Box B
  « Appairer box-b » ──connexion à l'adresse publiée de B───────────────► demande de contact
                                                                          acceptée → partenaire provisoire « attente-3 »
  ◄────────────── poignée de main signée (défi-réponse, § 6) ──────────────►
  partenaire « box-b » lié à la box B                                    « attente-3 » lié à A, renommé « box-a »
```

- **Adresse publiée** : la demande d'enrôlement contient l'adresse de contact SimpleX durable de la box, créée au premier besoin. Le responsable la signe avec le reste de l'entrée, si bien qu'elle ne peut pas être substituée par l'annuaire.
- **Côté demandeur (A)** : la console liste les box de l'organisation. Pour une box active et joignable, l'opérateur choisit un nom local (proposé à partir du nom d'annuaire) et clique « Appairer » (`POST /api/v1/directory/boxes/{boxId}/pair`). Sont refusés : cette box elle-même, une box inactive, une box sans adresse, une box déjà appairée.
- **Côté appelé (B)** :
  - la demande de contact est acceptée, et la connexion enregistrée comme partenaire **provisoire** `attente-<n>`, autorisé à rien ;
  - une fois la poignée de main vérifiée, il prend le nom de la box dans l'annuaire (`box-a` ; `CHU Exemple — box a` donnerait `chu-exemple-box-a`), avec un suffixe si le nom est pris ;
  - un contact en double vers une box déjà liée est oublié ;
  - un provisoire jamais vérifié est oublié au bout d'une heure.
- **Nommage** : enrôler les box sous un nom court (par exemple `box-a`) donne les mêmes noms des deux côtés, ceux qu'utilisent les routes DICOM (`destination`).

**Vérifié en réel** sur une pile neuve (aucun appairage préalable) :
1. Les box sont enrôlées avec leur adresse.
2. Un clic dans la console de A suffit : les deux côtés sont **liés et vérifiés en 3 s**, et B a nommé son partenaire `box-a` d'après l'annuaire.
3. Le transfert réussit : 100 instances identiques sur 100, accusé en 12,5 s.
4. Une seconde connexion à l'adresse de B n'aboutit pas : le client SimpleX la reconnaît comme un contact existant.

## 8. Annonces et accusés signés (étape C2b)

Avec l'annuaire, les messages de signalisation passent à l'enveloppe **version 2** :

```json
{"type": "imagunity.transfer.announce", "version": 2, "boxId": "<box émettrice>",
 "payload": "{…annonce ou accusé, texte JSON exact…}",
 "signature": {"suite": "IU1", "ed25519": "…", "mlDsa65": "…"}}
```

- La box émettrice signe « `IU1-msg`, type, `payload` » avec ses clés.
- Le destinataire n'accepte le message que si `boxId` est la box à laquelle ce contact est lié, et si la signature est valide avec la clé de cette box **publiée dans l'annuaire**. Un message non signé (version 1), signé par une autre box ou falsifié est refusé et journalisé.
- Le résultat est la **non-répudiation** : l'émetteur ne peut pas nier avoir annoncé un examen, ni le destinataire l'avoir accusé (§ 8.4 de la spécification).
- La forme gardée en base reste non signée (version 1).
- La signature ajoute environ 4,5 Ko par message, à cause de ML-DSA-65. C'est sans effet sur les annonces courantes, mais une annonce de plusieurs milliers de paquets dépasserait la taille d'un message SimpleX (environ 15 Ko) : il faudra alors découper l'annonce.

**Vérifié en réel** :
- transfert entre box appairées par l'annuaire réussi : 100 instances identiques sur 100, accusé en 11,8 s ;
- dans la base du client SimpleX de B, l'annonce et l'accusé échangés sont en version 2, signés respectivement par A et par B ;
- une annonce non signée, envoyée par le canal de A hors de la box A, est refusée par B (« message non signé »), et aucun transfert n'est créé.

**Démarrage** : la vue locale de l'annuaire (entrées vérifiées, gardées en base) est chargée **avant** l'orchestration et le rattrapage des messages reçus pendant l'arrêt. Les versions précédentes la chargeaient après : un accusé arrivé pendant l'arrêt d'une box était alors refusé, faute d'entrée pour son émetteur, et le transfert restait « annoncé ». Vérifié en réel : A est arrêtée juste après l'annonce, B restitue l'étude et confirme pendant l'arrêt, puis l'accusé est accepté 8 s après le redémarrage de A. Une box absente de la vue locale est désormais signalée comme telle (« box absente de la vue locale de l'annuaire »), et plus comme une « signature invalide ».

## 9. Protection des clés privées

Les clés privées (responsable et box) sont **chiffrées par phrase de passe**, avec uniquement des primitives standard du JDK :

| Élément | Choix |
|---|---|
| Dérivation de la clé de chiffrement | PBKDF2-HMAC-SHA256, 600 000 itérations, sel aléatoire de 16 octets |
| Chiffrement | AES-256-GCM, nonce aléatoire de 12 octets |
| Données associées | « `IU1-cle` » et l'empreinte de la clé publique : un chiffré transplanté sous une autre clé publique ne s'ouvre pas |
| Phrase de passe | 12 caractères au moins |

Le fichier garde la clé publique en clair, avec la protection (`protection` : algorithmes, paramètres, sel, nonce, chiffré). Une phrase de passe incorrecte ou un fichier altéré sont refusés : « Phrase de passe incorrecte, ou fichier de clé altéré ». Les fichiers en clair antérieurs restent lisibles et peuvent être chiffrés sur place, en remplaçant le fichier d'un coup et en gardant les droits 600.

**Outil du responsable** :
- la phrase de passe vient de `IMAGUNITY_PHRASE_ORGANISATION` (clé du responsable) ou de `IMAGUNITY_PHRASE_BOX` (clé de box créée par l'outil) ; sinon elle est saisie au terminal, deux fois à la création ;
- `--sans-phrase` crée une clé en clair, sur choix explicite et avec un avertissement ;
- `proteger --cles <fichier> [--box]` chiffre une clé existante ;
- utiliser une clé en clair affiche un avertissement.

**Box** :
- la phrase de passe vient de `IMAGUNITY_DIRECTORY_IDENTITY_PASSPHRASE_FILE`, de préférence un **secret Docker** monté hors du volume de données, ou de `..._PASSPHRASE` ;
- l'identité est créée chiffrée ;
- une identité existante en clair est **chiffrée sur place** au démarrage suivant, avec le même identifiant de box ;
- une identité protégée sans phrase, ou avec une mauvaise phrase, empêche la box de démarrer, avec un message explicite ;
- sans phrase de passe, rien ne change, mais un avertissement est journalisé.

Dans le Compose, les phrases passent en secrets `phrase-box-a` et `phrase-box-b` (fichiers `annuaire/phrase-box-x.txt`, non versionnés).

**Ce que cela protège, et ce que cela ne protège pas.** La phrase de passe protège la clé sur les copies du disque : sauvegardes, volume extrait, disque remplacé. Elle ne protège pas d'un attaquant qui contrôle la box en fonctionnement, car la clé est alors en mémoire. Elle ne protège pas non plus si la phrase est stockée à côté de la clé, d'où le secret monté à part.

**Support matériel.** Les clés sont hybrides (Ed25519 et ML-DSA-65). Or les TPM et les HSM courants ne savent pas encore conserver de clé ML-DSA via PKCS#11. Le passage au matériel attend leur prise en charge ; l'interface `KeyFiles` est le point de remplacement.

**Vérifié en réel** :
- les box en service, dont les identités étaient en clair, ont été redémarrées avec leur secret : identité chiffrée sur place, **même identifiant**, partenaires toujours vérifiés, transfert réussi (100/100) ;
- redémarrée sans secret, la box B refuse de démarrer (« Identité de la box protégée par phrase de passe… ») ;
- avec une mauvaise phrase de passe, elle refuse aussi (« Phrase de passe incorrecte… »).

## 10. Reste pour le pilote

- **Support matériel** : pour la box, fait par scellement dans le TPM ([cles-tpm.md](cles-tpm.md)) ; pour le responsable, carte à puce ou HSM dès qu'ils prendront en charge ML-DSA.
- **Lecture de l'annuaire** réservée aux box enrôlées (requêtes signées), si l'organisation le souhaite.
- **Annonces de très gros examens** : découpage au-delà de la taille d'un message.
- Chiffrement applicatif : fait, voir [chiffrement-applicatif.md](chiffrement-applicatif.md).
