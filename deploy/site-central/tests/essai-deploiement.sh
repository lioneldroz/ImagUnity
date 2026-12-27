#!/bin/sh
# Essai de la publication et du déploiement par vagues (publier-version.sh, deployer.sh), dans un dossier temporaire :
#   sh deploy/site-central/tests/essai-deploiement.sh
# Avec le vrai lanceur (backend/release/target/imagunity-release.jar, à construire avant) et le java du PATH.
set -eu
export LANG=C.UTF-8 # messages de Java accentués, lus plus bas
ICI=$(cd "$(dirname "$0")" && pwd)
RACINE=$(cd "$ICI/../../.." && pwd)
LANCEUR="$RACINE/backend/release/target/imagunity-release.jar"
T=$(mktemp -d)
trap 'rm -rf "$T"' EXIT
SC="$T/deploy/site-central"
mkdir -p "$SC/config" "$T/deploy/livraison"
cp "$ICI/../publier-version.sh" "$ICI/../deployer.sh" "$SC/"
echec() { echo "ÉCHEC : $1" >&2; exit 1; }
# attendu <canal> <contenu de deploiement.json>
attendu() { [ "$(cat "$SC/mises-a-jour/$1/deploiement.json")" = "$2" ] || echec "$1 : $2 attendu, $(cat "$SC/mises-a-jour/$1/deploiement.json") lu"; }
refuse() { if sh "$@" >/dev/null 2>&1; then echec "accepté à tort : $*"; fi; }
publier() { sh "$SC/publier-version.sh" "$@" >/dev/null || echec "publication refusée : $*"; }
deployer() { sh "$SC/deployer.sh" "$@" || echec "déploiement refusé : $*"; }

java -jar "$LANCEUR" cle-creer --editeur Essai --cles "$T/editeur.json" --sans-phrase \
    | grep -o '[A-Z2-7]\{4\}\(-[A-Z2-7]\{4\}\)\{5\}' | sed 's/^/EMPREINTE_EDITEUR=/' > "$SC/.env"
cp "$T/editeur.json.pub.json" "$SC/config/editeur.pub.json"
echo '{"versions":[]}' > "$T/deploy/livraison/registre-versions.json"
SOMMES=
for n in 1 2; do
    mkdir "$T/$n"
    echo "logiciel $n" > "$T/$n/imagunity-box.jar"
    cp "$LANCEUR" "$T/$n/"
    java -jar "$LANCEUR" signer --cles "$T/editeur.json" --artefact "$T/$n/imagunity-box.jar" --version "0.$n.0" \
        --sequence $n >/dev/null
    SOMMES="$SOMMES${SOMMES:+,}{\"version\":\"0.$n.0\",\"sequence\":$n,\"sha256\":\"$(sha256sum "$T/$n/imagunity-box.jar" | cut -d' ' -f1)\"}"
done
echo "{\"versions\":[$SOMMES]}" > "$T/deploy/livraison/registre-versions.json"

refuse "$SC/deployer.sh" general 5            # rien de publié
publier "$T/1" pilote
attendu pilote '{"sequence":1,"percentage":100,"paused":false}'
for part in 101 -1 5% 1000; do refuse "$SC/publier-version.sh" "$SC/mises-a-jour/pilote" general "$part"; done
publier "$SC/mises-a-jour/pilote" general 5
attendu general '{"sequence":1,"percentage":5,"paused":false}'
echo "ok : publication à une part des box"

deployer general pause
attendu general '{"sequence":1,"percentage":5,"paused":true}'
publier "$SC/mises-a-jour/pilote" general     # même version : pause gardée
attendu general '{"sequence":1,"percentage":5,"paused":true}'
deployer general reprise
attendu general '{"sequence":1,"percentage":5,"paused":false}'
deployer general pause
deployer general 25                           # donner une part reprend le déploiement
attendu general '{"sequence":1,"percentage":25,"paused":false}'
for ordre in 101 abc 5% -1; do refuse "$SC/deployer.sh" general "$ordre"; done
refuse "$SC/deployer.sh" autre 5
attendu general '{"sequence":1,"percentage":25,"paused":false}'
deployer general | grep -q "0.1.0 (n° 1).*25 % des box" || echec "état du déploiement"
echo "ok : part, pause, reprise"

deployer general pause
publier "$T/2" general 10                     # version suivante : nouveau déploiement
attendu general '{"sequence":2,"percentage":10,"paused":false}'
rm "$SC/mises-a-jour/general/deploiement.json"
deployer general | grep -q "0.2.0 (n° 2).*100 % des box" || echec "canal d'avant les vagues"
echo '<html>' > "$SC/mises-a-jour/general/deploiement.json"
refuse "$SC/deployer.sh" general pause
deployer general 50
attendu general '{"sequence":2,"percentage":50,"paused":false}'
echo "== Lanceur"
# De la signature avec son registre jusqu'à ce qu'une box le lise : rien n'est tapé à la main.
cp "$ICI/../../livraison/registre-lanceurs.json" "$T/deploy/livraison/"
mkdir "$T/l1"
# Copie du lanceur en version livrable, sans -SNAPSHOT.
python3 - "$LANCEUR" "$T/l1/imagunity-release.jar" <<'PY'
import re, sys, zipfile
with zipfile.ZipFile(sys.argv[1]) as source, zipfile.ZipFile(sys.argv[2], "w") as cible:
    for f in source.infolist():
        contenu = source.read(f)
        if f.filename == "META-INF/MANIFEST.MF":
            contenu = re.sub(rb"(Implementation-Version: )\S+", rb"\g<1>1.0.0", contenu)
        cible.writestr(f, contenu)
PY
refuse "$SC/publier-version.sh" --lanceur "$T/l1" pilote          # pas encore signé
java -jar "$LANCEUR" signer --cles "$T/editeur.json" --artefact "$T/l1/imagunity-release.jar" \
    --produit imagunity-lanceur --registre "$T/deploy/livraison/registre-lanceurs.json" >/dev/null
publier --lanceur "$T/l1" pilote
attendu pilote/lanceur '{"sequence":1,"percentage":100,"paused":false}'
attendu pilote '{"sequence":1,"percentage":100,"paused":false}'
publier --lanceur "$SC/mises-a-jour/pilote/lanceur" general 5
deployer --lanceur general pause
attendu general/lanceur '{"sequence":1,"percentage":5,"paused":true}'
attendu general '{"sequence":2,"percentage":50,"paused":false}'   # la box suit son propre déploiement
deployer --lanceur general | grep -q "Lanceur 1.0.0 (n° 1).*SUSPENDU" || echec "état du déploiement du lanceur"
# Un manifeste de box n'est pas celui d'un lanceur, et un lanceur altéré n'est pas exécuté pour se vérifier.
mkdir "$T/l2" "$T/l3"
cp "$T/l1/imagunity-release.jar" "$T/l2/"
cp "$T/1/imagunity-box.jar.manifeste.json" "$T/l2/imagunity-release.jar.manifeste.json"
refuse "$SC/publier-version.sh" --lanceur "$T/l2" pilote
cp "$T"/l1/* "$T/l3/"
echo altéré >> "$T/l3/imagunity-release.jar"
sh "$SC/publier-version.sh" --lanceur "$T/l3" pilote 2>&1 | grep -q "absent du registre" || echec "lanceur altéré non refusé"
echo "ok : signé, publié, promu et suspendu, indépendamment de la box"

python3 -m http.server --bind 127.0.0.1 --directory "$SC/mises-a-jour" 18082 >/dev/null 2>&1 &
SERVEUR=$!
trap 'kill $SERVEUR; rm -rf "$T"' EXIT
for _ in $(seq 1 20); do curl -s -o /dev/null http://127.0.0.1:18082/ && break; sleep 0.5; done
IMAGUNITY_RELEASE_KEY="$T/editeur.json.pub.json" IMAGUNITY_RELEASE_CODE=$(sed 's/.*=//' "$SC/.env") \
    IMAGUNITY_UPDATE_URL=http://127.0.0.1:18082/general java -jar "$LANCEUR" interroger --complet > "$T/lu" 2>&1 \
    || echec "box : $(cat "$T/lu")"
grep -q "imagunity-lanceur 1.0.0 (n° 1)" "$T/lu" || echec "lanceur non lu par la box : $(cat "$T/lu")"
echo "ok : une box lit et vérifie le lanceur publié"
echo "== Déploiement par vagues : tout est conforme"
