#!/bin/sh
# Conduit le déploiement de la version publiée sur un canal (publier-version.sh) :
#   sh deployer.sh <canal>              état du déploiement
#   sh deployer.sh <canal> <part>       part des box concernées, de 0 à 100 ; reprend un déploiement suspendu
#   sh deployer.sh <canal> pause        suspend : les box qui n'ont pas encore pris la version attendent
#   sh deployer.sh <canal> reprise      reprend à la même part
# Avec --lanceur avant le canal : même chose pour le lanceur des box, dont le déploiement est indépendant.
# Pris en compte par chaque box à sa recherche suivante (la nuit). Rien ne revient en arrière : une box déjà passée à la
# version la garde, même si la part est réduite.
set -eu
ICI=$(cd "$(dirname "$0")" && pwd)
NOM=Version
DOSSIER=
if [ "${1:-}" = --lanceur ]; then
    shift
    NOM=Lanceur
    DOSSIER=/lanceur
fi
CANAL=${1:?canal : pilote ou general}
ORDRE=${2:-}
case "$CANAL" in pilote | general) ;; *) echo "Canal inconnu : $CANAL (pilote ou general)" >&2; exit 1 ;; esac
CIBLE="$ICI/mises-a-jour/$CANAL$DOSSIER"
[ -f "$CIBLE/latest.json" ] || { echo "$NOM : rien de publié sur le canal « $CANAL »" >&2; exit 1; }
VERSION=$(sed -n 's/.*\\"version\\":\\"\([^\\]*\)\\".*/\1/p' "$CIBLE/latest.json")
NUMERO=$(sed -n 's/.*\\"sequence\\":\([0-9]*\).*/\1/p' "$CIBLE/latest.json")
[ -n "$NUMERO" ] || { echo "Manifeste illisible : $CIBLE/latest.json" >&2; exit 1; }

# Déploiement en place ; sans fichier (version publiée avant les vagues), toutes les box sont concernées.
PART=100
PAUSE=false
if [ -f "$CIBLE/deploiement.json" ]; then
    PART=$(sed -n 's/.*"percentage":\([0-9]*\).*/\1/p' "$CIBLE/deploiement.json")
    PAUSE=$(sed -n 's/.*"paused":\(true\|false\).*/\1/p' "$CIBLE/deploiement.json")
    if [ -z "$PART" ] || [ -z "$PAUSE" ]; then
        echo "Déploiement illisible : $CIBLE/deploiement.json (donner une part pour le réécrire)" >&2
        case "$ORDRE" in '' | pause | reprise) exit 1 ;; esac
    fi
fi

case "$ORDRE" in
    '') ;;
    pause) PAUSE=true ;;
    reprise) PAUSE=false ;;
    *[!0-9]* | ????*) echo "Ordre inconnu : $ORDRE (part de 0 à 100, pause ou reprise)" >&2; exit 1 ;;
    *)
        if [ "$ORDRE" -gt 100 ]; then echo "Part des box attendue : de 0 à 100" >&2; exit 1; fi
        PART=$ORDRE
        PAUSE=false
        ;;
esac
if [ -n "$ORDRE" ]; then
    printf '{"sequence":%s,"percentage":%s,"paused":%s}\n' "$NUMERO" "$PART" "$PAUSE" > "$CIBLE/.deploiement.nouveau"
    mv "$CIBLE/.deploiement.nouveau" "$CIBLE/deploiement.json"
fi
if [ "$PAUSE" = true ]; then
    echo "$NOM $VERSION (n° $NUMERO), canal « $CANAL » : SUSPENDU (à $PART % des box)"
else
    echo "$NOM $VERSION (n° $NUMERO), canal « $CANAL » : $PART % des box"
fi
