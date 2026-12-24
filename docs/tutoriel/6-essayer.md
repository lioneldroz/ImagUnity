# 6. Essayer soi-même

Précédent : [Sous le capot](5-technique.md) · [Sommaire](README.md) · [Glossaire](glossaire.md)

Trois façons d'essayer, de la plus simple à la plus complète. **Toujours avec des données fictives, jamais avec de vrais examens.**

| | Vous verrez | Il faut |
|---|---|---|
| [A. Regarder](#a-regarder) | Le voyage d'un examen, en vidéo | Rien |
| [B. Lancer un scénario automatique](#b-lancer-un-scénario-automatique) | Deux box échanger un examen, dans un terminal | JDK 25 |
| [C. Monter le banc d'essai](#c-monter-le-banc-dessai) | Deux hôpitaux complets sur votre machine | Docker, JDK 25, Python 3 et un peu de patience |

## A. Regarder

Le film [Le voyage d'un examen](../films/4-voyage-examen.mp4) dure moins de trois minutes. Les cinq autres sont [ici](../films/README.md).

## B. Lancer un scénario automatique

Le projet contient des essais qui montent, pour de vrai, une organisation entière en mémoire : deux box, un relais, un annuaire et deux PACS simulés.

```bash
cd backend
./mvnw test -pl scenarios -am -Dconsole.skip=true \
    -Dsurefire.failIfNoSpecifiedTests=false -Dtest='DicomTransferScenarioTest'
```

La première fois, Maven télécharge ses bibliothèques : comptez plusieurs minutes. À la fin, `BUILD SUCCESS` veut dire que les examens sont arrivés, images identiques et accusés reçus.

Changez le nom du test pour voir une autre situation :

| Test | Ce qu'il joue |
|---|---|
| `DicomTransferScenarioTest` | L'envoi normal |
| `RoutingScenarioTest` | Le choix du destinataire selon l'examen |
| `FailureScenarioTest` | PACS arrêté, box éteinte, relais coupé |
| `RevocationScenarioTest` | Box révoquée ou expirée |

→ [Tous les scénarios](../../backend/scenarios/README.md)

## C. Monter le banc d'essai

Le banc installe deux hôpitaux sur votre machine, chacun avec un vrai PACS libre (**Orthanc**). Suivez son [mode d'emploi](../../deploy/banc-essai/README.md), qui donne les commandes exactes. Voici le sens de chaque étape :

| Étape | Ce que vous faites en réalité |
|---|---|
| 1. Clé du responsable | Vous devenez le responsable : vous [créez l'organisation](4-cas-usages.md#créer-lorganisation) |
| 2. Phrases de passe, démarrage | Vous installez les box, le relais et l'annuaire |
| 3. Enrôlement | Vous [accueillez](4-cas-usages.md#accueillir-un-nouvel-établissement) les deux box |
| 4. Appairage | Vous mettez les deux box en relation |
| 5. Configuration centrale | Vous [reliez chaque box à son PACS](4-cas-usages.md#relier-la-box-à-son-pacs) |

> **Et la console ?** Construites par la commande simple du mode d'emploi, les box du banc n'ont que l'API, sans page web. Pour avoir la console, utilisez les images de la campagne de tests, comme l'explique le mode d'emploi.

### Votre premier envoi

1. Procurez-vous un examen DICOM **de test**, public ou anonymisé.
2. Ouvrez Orthanc A (http://localhost:8042) et chargez-y l'examen.
3. Envoyez l'étude vers `imagunity-b`.
4. Suivez l'envoi dans la console de la box A (http://localhost:8081), si elle est disponible.
5. Ouvrez Orthanc B (http://localhost:8043) : l'examen y est.

### Cassez quelque chose

C'est la meilleure façon de comprendre. Depuis `deploy/banc-essai` :

| Expérience | Commande | Ce que vous devez voir |
|---|---|---|
| Éteindre le destinataire | `docker compose stop box-b`, envoyer, puis `docker compose start box-b` | L'envoi attend sur « Annoncé », puis se termine seul |
| Couper le relais | `docker compose stop relay`, envoyer, puis `docker compose start relay` dans les minutes qui suivent | L'envoi part dès le retour du relais |
| Arrêter le PACS destinataire | `docker compose stop orthanc-b`, envoyer, puis `docker compose start orthanc-b` | L'examen attend dans la box B, puis arrive |

Avant d'arrêter la box B ou le relais, vérifiez qu'un premier envoi a bien abouti.

Pour tout effacer : `docker compose down -v`.

**Sous Windows, sans Docker**, des scripts existent aussi : [essai sur une station Windows](../../deploy/banc-essai/windows/README.md). Ils n'ont pas encore été essayés sur une vraie station.

## Et maintenant ?

| Pour… | Lisez |
|---|---|
| installer pour de bon | [Site central](../guides/installation-site-central-rocky10.md), puis [box](../guides/installation-box-rocky10.md) |
| gérer une organisation | [Guide du responsable](../guides/guide-responsable.md) |
| tout savoir du protocole | [Spécification IU-T](../reference/specification-protocole.md) |
| juger de la sécurité | [Dossier d'audit](../audit/dossier-audit.md) |
