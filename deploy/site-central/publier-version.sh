#!/bin/sh
# Publie une version signée de la box sur le serveur de mises à jour du site central, après vérification :
#   sh publier-version.sh <dossier> <canal> [<part>]                canal : pilote ou general
#   sh publier-version.sh --lanceur <dossier> <canal> [<part>]      le lanceur des box, et non la box
# <part> : part des box qui prennent la version, de 0 à 100 (100 par défaut).
# <dossier> contient imagunity-box.jar, imagunity-box.jar.manifeste.json et imagunity-release.jar (dossier « box »
# d'une livraison signée, ou mises-a-jour/pilote pour promouvoir la version pilote vers « general »). Avec --lanceur :
# imagunity-release.jar et imagunity-release.jar.manifeste.json (même dossier, ou mises-a-jour/pilote/lanceur).
# Vérifie la signature avec config/editeur.pub.json (empreinte EMPREINTE_EDITEUR du .env) et la présence de la
# version dans le registre (deploy/livraison/registre-versions.json, ou registre-lanceurs.json), puis dépose le jar, et seulement ensuite le
# manifeste (latest.json) : une box ne voit jamais un manifeste sans son jar. Pour élargir ensuite le déploiement ou le
# suspendre : deployer.sh.
set -eu
ICI=$(cd "$(dirname "$0")" && pwd)
NOM=Version
FICHIER=imagunity-box.jar
PRODUIT=imagunity-box
REGISTRE="$ICI/../livraison/registre-versions.json"
LANCEUR=
if [ "${1:-}" = --lanceur ]; then
    shift
    NOM=Lanceur
    FICHIER=imagunity-release.jar
    PRODUIT=imagunity-lanceur
    REGISTRE="$ICI/../livraison/registre-lanceurs.json"
    LANCEUR=--lanceur
fi
SOURCE=$(cd "${1:?dossier de la version}" && pwd)
CANAL=${2:?canal : pilote ou general}
case "$CANAL" in pilote|general) ;; *) echo "Canal inconnu : $CANAL (pilote ou general)" >&2; exit 1 ;; esac
PART=${3:-100}
PART_DONNEE=${3:+oui}
case "$PART" in *[!0-9]* | ????*) PART=-1 ;; esac
if [ "$PART" -lt 0 ] || [ "$PART" -gt 100 ]; then echo "Part des box attendue : de 0 à 100" >&2; exit 1; fi
CLE="$ICI/config/editeur.pub.json"
for f in "$SOURCE/$FICHIER" "$SOURCE/$FICHIER.manifeste.json" "$SOURCE/imagunity-release.jar" \
        "$CLE" "$REGISTRE" "$ICI/.env"; do
    [ -f "$f" ] || { echo "Absent : $f" >&2; exit 1; }
done
ATTENDUE=$(sed -n 's/^EMPREINTE_EDITEUR=//p' "$ICI/.env")
[ -n "$ATTENDUE" ] || { echo "EMPREINTE_EDITEUR absente du .env" >&2; exit 1; }

# La version doit figurer au registre, avec le même numéro et la même empreinte. Contrôlé en premier : un lanceur altéré
# n'est jamais exécuté ici, pas même pour se vérifier.
VERSION=$(sed -n 's/.*\\"version\\":\\"\([^\\]*\)\\".*/\1/p' "$SOURCE/$FICHIER.manifeste.json")
NUMERO=$(sed -n 's/.*\\"sequence\\":\([0-9]*\).*/\1/p' "$SOURCE/$FICHIER.manifeste.json")
NOM_JAR=$(sed -n 's/.*\\"name\\":\\"\([^\\]*\)\\".*/\1/p' "$SOURCE/$FICHIER.manifeste.json")
EMPREINTE_JAR=$(sha256sum "$SOURCE/$FICHIER" | cut -d' ' -f1)
if ! tr -d ' \n' < "$REGISTRE" | grep -qF "\"version\":\"$VERSION\",\"sequence\":$NUMERO,\"sha256\":\"$EMPREINTE_JAR\""; then
    echo "$NOM $VERSION (n° $NUMERO) : absent du registre, ou d'une autre empreinte : signer avec --registre, " \
        "commiter le registre, puis « git pull » ici" >&2
    exit 1
fi

# Outil de l'éditeur : Java de la machine, sinon celui de l'image du relais, présente sur le site central (rien à
# télécharger).
IMAGE_JAVA="imagunity/relay:$(sed -n 's/^IMAGUNITY_VERSION=//p' "$ICI/.env" | grep . || echo local)"
lanceur() {
    if command -v java >/dev/null 2>&1; then
        LANG=C.UTF-8 java -jar "$SOURCE/imagunity-release.jar" "$@"
    else
        # Sous le compte de l'appelant : l'image tourne sans privilège, et une livraison posée par root dans un
        # dossier fermé ne lui serait pas lisible. Rien n'est écrit, et le conteneur n'a pas de réseau.
        docker run --rm --network none --user "$(id -u):$(id -g)" -e LANG=C.UTF-8 -v "$SOURCE":/version:ro \
            -v "$CLE":/cle/editeur.pub.json:ro --entrypoint java "$IMAGE_JAVA" \
            -jar /version/imagunity-release.jar "$@"
    fi
}
if command -v java >/dev/null 2>&1; then CHEMIN_CLE="$CLE"; MANIFESTE="$SOURCE/$FICHIER.manifeste.json"; JAR="$SOURCE/$FICHIER"
else CHEMIN_CLE=/cle/editeur.pub.json; MANIFESTE=/version/$FICHIER.manifeste.json; JAR=/version/$FICHIER; fi

EMPREINTE=$(lanceur empreinte --cle-publique "$CHEMIN_CLE" | sed 's/.* : //')
[ -n "$EMPREINTE" ] || { echo "Clé de l'éditeur illisible ($CLE), ou Java indisponible (image $IMAGE_JAVA)" >&2; exit 1; }
NORMALISE() { printf '%s' "$1" | tr -d ' -' | tr '[:lower:]' '[:upper:]'; }
if [ "$(NORMALISE "$EMPREINTE")" != "$(NORMALISE "$ATTENDUE")" ]; then
    echo "Clé de l'éditeur inattendue : $EMPREINTE au lieu de $ATTENDUE" >&2
    exit 1
fi
lanceur verifier --produit "$PRODUIT" --cle-publique "$CHEMIN_CLE" --manifeste "$MANIFESTE" --artefact "$JAR"

CIBLE="$ICI/mises-a-jour/$CANAL${LANCEUR:+/lanceur}"
mkdir -p "$CIBLE"
# Même version publiée de nouveau, sans part donnée : le déploiement en cours (part, pause) est gardé.
DEPLOIEMENT_GARDE=
if [ -z "$PART_DONNEE" ] && grep -qs "\"sequence\":$NUMERO," "$CIBLE/deploiement.json"; then DEPLOIEMENT_GARDE=oui; fi
if [ "$SOURCE" != "$CIBLE" ]; then
    cp "$SOURCE/$FICHIER" "$CIBLE/.$NOM_JAR.nouveau" && mv "$CIBLE/.$NOM_JAR.nouveau" "$CIBLE/$NOM_JAR"
    cp "$SOURCE/$FICHIER.manifeste.json" "$CIBLE/.manifeste.nouveau"
    # Pour promouvoir ensuite cette version depuis ce dossier.
    [ -n "$LANCEUR" ] || cp "$SOURCE/imagunity-release.jar" "$CIBLE/imagunity-release.jar"
    cp "$SOURCE/$FICHIER.manifeste.json" "$CIBLE/$FICHIER.manifeste.json"
    # Déploiement avant le manifeste : aucune box ne prend la version avant de savoir si c'est son tour.
    if [ -z "$DEPLOIEMENT_GARDE" ]; then
        printf '{"sequence":%s,"percentage":%s,"paused":false}\n' "$NUMERO" "$PART" > "$CIBLE/.deploiement.nouveau"
        mv "$CIBLE/.deploiement.nouveau" "$CIBLE/deploiement.json"
    fi
    mv "$CIBLE/.manifeste.nouveau" "$CIBLE/latest.json"
    echo "$NOM $VERSION (n° $NUMERO), publication sur le canal « $CANAL »"
else
    echo "$NOM $VERSION (n° $NUMERO) déjà en place sur le canal « $CANAL »"
fi
# shellcheck disable=SC2086 # option absente ou --lanceur
sh "$ICI/deployer.sh" $LANCEUR "$CANAL"
