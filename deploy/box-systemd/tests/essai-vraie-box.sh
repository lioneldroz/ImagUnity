#!/bin/sh
# Essai des mises à jour avec la vraie box, sous systemd : une version dont la migration de la base échoue, retour à la
# précédente avec ses données, puis version corrigée. Complète essai-mise-a-jour.sh (fausse box, tous les cas).
#   sh essai-vraie-box.sh <dossier>
# <dossier> : préparé par preparer-essai.sh. À lancer en root sur une machine d'essai avec systemd, polkit, curl et
# Java 25 (sur Rocky Linux 10 en CI : essai-vraie-box-rocky.sh) : la box y est installée.
set -eu
ESSAI=$(cd "${1:?dossier préparé par preparer-essai.sh}" && pwd)
JAVA=${IMAGUNITY_JAVA:-java}
export LANG=C.UTF-8
DONNEES=/var/lib/imagunity-box
ETUDE=1.2.826.0.1.3680043.8.498.1
T=$(mktemp -d)
echec() {
    echo "ÉCHEC : $*" >&2
    journalctl --no-pager -n 120 -u 'imagunity-*' >&2 || true
    exit 1
}
ok() { echo "ok : $*"; }
api() { curl -s --max-time 5 -u operateur:essai "http://127.0.0.1:8080/api/v1/$1" || true; }
retenue() { grep -o '"sequence":[0-9]*' /var/lib/imagunity-maj/etat.json | cut -d: -f2; }
fin_de_surveillance() {
    for _ in $(seq 1 300); do
        case "$(systemctl show --property=ActiveState --value imagunity-box-essai.service)" in
            inactive | failed) return 0 ;;
        esac
        sleep 1
    done
    echec "surveillance toujours en cours"
}
resultat() { systemctl show --property=Result --value imagunity-box-essai.service; }
# sql <base sans .mv.db> <requête> : base fermée, sous le compte de la box.
sql() {
    runuser -u imagunity -- "$JAVA" -cp /tmp/h2-essai.jar org.h2.tools.Shell -url "jdbc:h2:file:$1;IFEXISTS=TRUE" \
        -user sa -password "" -sql "$2" 2>&1
}
installer_version() {
    for f in imagunity-box.jar imagunity-box.jar.manifeste.json; do
        install -m 0644 -o imagunity-maj -g imagunity-maj "$ESSAI/$1/$f" /var/lib/imagunity-maj/depot/
    done
    systemctl start imagunity-box-maj.service || echec "mise à jour vers la version n° $1 refusée"
    fin_de_surveillance
}
# sur_la_version <numéro> : la box répond sur cette version, avec le transfert d'origine dans son historique.
sur_la_version() {
    api box | grep -q "\"releaseSequence\":$1[,}]" || echec "version n° $1 attendue : $(api box)"
    [ "$(retenue)" = "$1" ] || echec "version n° $1 non retenue : $(retenue)"
    [ "$1" = 1 ] && [ -z "${REMPLIE:-}" ] || api transfers | grep -q "$ETUDE" || echec "historique perdu : $(api transfers)"
}

echo "== Installation de la vraie box"
tar -xzf "$ESSAI"/imagunity-box-*.tar.gz -C "$T"
sh "$T"/imagunity-box-*/installer.sh >/dev/null
rm -r "$T"
install -m 0644 "$ESSAI/h2.jar" /tmp/h2-essai.jar
install -m 0644 "$ESSAI/editeur.pub.json" "$ESSAI/organisation.pub.json" /etc/imagunity/
# Annuaire obligatoire : responsable fictif (installation-rocky.sh), service injoignable.
cat > /etc/imagunity/box.env <<EOF
IMAGUNITY_BOX_NAME=box-essai
SERVER_ADDRESS=127.0.0.1
IMAGUNITY_DICOM_BIND_ADDRESS=127.0.0.1
IMAGUNITY_HTTP_PORT=8080
IMAGUNITY_DICOM_PORT=11112
IMAGUNITY_DATA_DIR=$DONNEES
IMAGUNITY_CONSOLE_PASSWORD=essai
IMAGUNITY_DIRECTORY_URL=http://127.0.0.1:9
IMAGUNITY_DIRECTORY_ORGANIZATION_KEY=/etc/imagunity/organisation.pub.json
IMAGUNITY_DIRECTORY_ORGANIZATION_CODE=PBAU-XI7K-JC4H-LQQU-WJ3U-UHRN
IMAGUNITY_RELEASE_KEY=/etc/imagunity/editeur.pub.json
IMAGUNITY_RELEASE_CODE=$(cat "$ESSAI/empreinte.txt")
IMAGUNITY_RELEASE_DIR=/var/lib/imagunity-maj
IMAGUNITY_RELEASE_BUNDLED=/opt/imagunity/imagunity-box.jar
IMAGUNITY_JAVA=$JAVA
IMAGUNITY_MAJ_ATTENTE=60
IMAGUNITY_MAJ_PAUSE=1
EOF
systemctl start imagunity-box.service || echec "box non démarrée"
fin_de_surveillance
sur_la_version 1
ok "box démarrée"

systemctl stop imagunity-box.service
sql "$DONNEES/imagunity" "INSERT INTO transfer (id, study_uid, called_aet, destination, state, size_bytes, created_at, updated_at)
    VALUES (RANDOM_UUID(), '$ETUDE', 'ESSAI', 'box-b', 'ACKNOWLEDGED', 1, NOW(), NOW())" | grep -q "Update count: 1" \
    || echec "transfert d'essai non inscrit"
systemctl start imagunity-box.service
fin_de_surveillance
REMPLIE=oui
sur_la_version 1
ok "historique : un transfert"

runuser -u imagunity -- cat /var/lib/imagunity-maj/lanceur/en-place.json | grep -q '"sequence":1,.*"base":1' \
    || echec "lanceur d'origine signé, n° 1 attendu : $(cat /var/lib/imagunity-maj/lanceur/en-place.json)"
ok "lanceur d'origine signé, lisible de la box"

echo "== Version n° 2, dont la migration de la base échoue"
installer_version 2
[ "$(resultat)" = exit-code ] || echec "retour en arrière sans alerte : $(resultat)"
sur_la_version 1
grep -q '"sequence":2' /var/lib/imagunity-maj/ecartees.json || echec "version n° 2 non écartée"
sql "$DONNEES/base-ecartee/imagunity" "SELECT COUNT(etude) FROM transfer" | grep -q "^0 *$" \
    || echec "la version n° 2 n'a pas changé la base : essai sans valeur"
ok "retour seul à la version n° 1, avec le schéma et l'historique d'avant"

echo "== Version n° 3, corrigée"
installer_version 3
[ "$(resultat)" = success ] || echec "version n° 3 non confirmée : $(resultat)"
sur_la_version 3
systemctl stop imagunity-box.service
sql "$DONNEES/imagunity" "SELECT study_uid FROM essai" | grep -q "$ETUDE" || echec "migration de la version n° 3 absente"
rm /tmp/h2-essai.jar
ok "version n° 3 confirmée : base migrée, historique gardé"
echo "== Mises à jour de la vraie box : tout est conforme"
