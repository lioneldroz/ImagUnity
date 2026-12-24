# Modules du backend

Le backend est un projet Maven de 17 modules. Cette page dit ce que contient chacun, de quoi il dépend et dans quel logiciel il est livré. En cas d'écart, les `pom.xml` font foi.

## Vue d'ensemble

Une flèche va d'un module vers celui dont il se sert. Pour rester lisible, le schéma ne montre pas les liens déjà visibles par un autre chemin : la box se sert aussi du transport, par exemple, mais elle l'atteint par `orchestration`. Les dépendances complètes sont dans le tableau.

```mermaid
flowchart TD
    subgraph logiciels["Logiciels"]
        app["app<br>box"]
        relay["relay<br>relais"]
        server["directory-server<br>annuaire"]
        admin["directory-admin<br>outil du responsable"]
        release["release<br>lanceur, outil de l'éditeur"]
    end
    subgraph box["Box seulement"]
        api
        orchestration
        persistence
        dicom
        packaging
        transport
    end
    subgraph communs["Partagés"]
        configuration
        protocol
        rules
        directory
        domain
    end

    app --> api
    app --> persistence
    api --> orchestration
    api --> dicom
    api --> configuration
    orchestration --> packaging
    orchestration --> transport
    transport --> protocol
    persistence --> directory
    persistence --> domain
    dicom --> domain
    packaging --> domain

    relay --> protocol
    server --> configuration
    server -. livré avec .-> admin
    admin --> directory
    release --> directory
    release --> domain

    configuration --> rules
    configuration --> directory
    protocol --> directory
    protocol --> domain
    rules --> domain
```

## Contenu et dépendances

| Module | Contenu | Dépend de |
|---|---|---|
| `domain` | Modèle métier : examens, transferts, partenaires, machine à états | aucun module |
| `directory` | Annuaire signé : identités, entrées, vérification, cryptographie, clés protégées (phrase de passe, TPM) | aucun module |
| `rules` | Moteur de règles DICOM : conditions, priorité, routage | `domain` |
| `protocol` | Formats IU-T partagés par la box et le relais | `domain`, `directory` |
| `configuration` | Règles en vigueur, tirées de la configuration centralisée signée | `domain`, `rules`, `directory` |
| `packaging` | Paquets : archive, compression sans perte, empreintes, découpage par série | `domain` |
| `dicom` | Réception (C-STORE, STOW-RS) et restitution DICOM | `domain` |
| `transport` | Port de transport et adaptateur IU-T | `domain`, `directory`, `protocol` |
| `persistence` | État des transferts et partenaires (H2) | `domain`, `directory` |
| `orchestration` | Orchestrateur des transferts : envoi, réception, reprise, appairage | `domain`, `directory`, `packaging`, `transport` |
| `api` | API REST et flux d'événements de la console | `domain`, `directory`, `rules`, `configuration`, `dicom`, `transport`, `orchestration` |
| `app` | Assemblage de la box, console comprise | `api`, `persistence` et tous les modules de la box |
| `relay` | Relais IU-T | `domain`, `directory`, `protocol` |
| `directory-server` | Service d'annuaire de l'organisation | `directory`, `rules`, `configuration` ; livre `directory-admin` |
| `directory-admin` | Outil du responsable : ligne de commande et interface locale | `directory` |
| `release` | Lanceur de la box et outil de l'éditeur | `domain`, `directory` |
| `scenarios` | Essais de bout en bout avec une box, un relais et un annuaire réels ; rien n'est livré | `app`, `relay`, `directory-server` |

## Ce qui est livré

| Fichier | Module | Se lance sur |
|---|---|---|
| `imagunity-box.jar` | `app` | la box |
| `imagunity-release.jar` | `release` | la box (lanceur), le poste de l'éditeur |
| `imagunity-relay-exec.jar` | `relay` | le site central (image Docker) |
| `imagunity-directory.jar` | `directory-server` | le site central (image Docker) ; le poste du responsable, pour son outil |

## Règles à garder

- **`domain` et `directory` ne dépendent d'aucun autre module.**
- **Spring reste dans les applications** (`app`, `relay`, `directory-server`), dans `api` et dans `persistence`. Les autres modules s'essaient sans démarrer d'application.
- **L'outil du responsable n'est livré qu'avec l'annuaire**, jamais avec la box ni avec le relais. Un essai de chaque application le contrôle (`AdminToolDeliveryTest`).
- **Un module déclare tous ceux que son code utilise**, même s'il les obtiendrait par un autre.
- **Chaque module respecte seul les seuils de couverture** (95 % des lignes, 75 % des branches) : un code s'essaie dans son propre module.
