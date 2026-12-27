#!/bin/sh
# Essai du remplacement du lanceur sous un vrai systemd (CI, workflow « CI », tâche « Installations ») : un lanceur qui
# marche, puis des lanceurs en panne, chacun à une étape différente. La box doit toujours répondre.
#   sudo sh essai-lanceur.sh <java>
# <java> : chemin de l'exécutable de Java 25 (JDK), lisible de tous. Le lanceur doit être construit (backend/release).
# À lancer en root sur une machine d'essai : fausse-box.sh y installe la box.
set -eu
ICI=$(cd "$(dirname "$0")" && pwd)
# shellcheck source=deploy/box-systemd/tests/fausse-box.sh
. "$ICI/fausse-box.sh"

LANCEURS=/var/lib/imagunity-maj/lanceur
SITE=$T/site
ORIGINE=/opt/imagunity/imagunity-release.jar

# Lanceur en panne à une étape, et qui confie les autres à celui d'origine.
cat > "$T/Panne.java" <<'JAVA'
public class Panne {
    public static void main(String[] args) throws Exception {
        String[] panne = new String(Panne.class.getResourceAsStream("/panne").readAllBytes()).strip().split(" ");
        if (args[0].equals(panne[0])) {
            if (panne[1].equals("fige")) {
                Thread.sleep(3_600_000);
            }
            System.exit(3);
        }
        var commande = new java.util.ArrayList<>(java.util.List.of(System.getProperty("java.home") + "/bin/java", "-jar",
                "/opt/imagunity/imagunity-release.jar"));
        commande.addAll(java.util.List.of(args));
        System.exit(new ProcessBuilder(commande).inheritIO().start().waitFor());
    }
}
JAVA
"$JDK/javac" -d "$T/panne" "$T/Panne.java"
mkdir -p "$SITE/lanceur"

# publier <numéro> [<commande> plante|fige] : sans panne, c'est le vrai lanceur.
publier() {
    JAR=$SITE/lanceur/lanceur-$1.jar
    if [ $# = 1 ]; then
        cp "$ORIGINE" "$JAR"
        python3 -c 'import sys, zipfile; zipfile.ZipFile(sys.argv[1], "a").writestr("essai", sys.argv[2])' "$JAR" "$1"
    else
        echo "$2 $3" > "$T/panne/panne"
        "$JDK/jar" --create --file "$JAR" --main-class Panne -C "$T/panne" .
    fi
    $OUTIL signer --cles "$T/editeur.json" --artefact "$JAR" --version "1.$1" --sequence "$1" \
        --produit imagunity-lanceur --sortie "$SITE/lanceur/latest.json" >/dev/null
}
en_place() { grep -o '"sequence":[0-9]*' "$LANCEURS/etat.json" | cut -d: -f2; }
journal() { journalctl --no-pager -u 'imagunity-box*' | grep -q "$1" || echec "absent du journal : $1"; }
nuit() {
    systemctl start imagunity-box-maj.service || echec "mise à jour refusée"
    fin_de_surveillance
}
# ecarte <numéro> : ce lanceur est écarté avec une alerte, celui en place le reste, et la box répond.
ecarte() {
    [ "$(resultat imagunity-box-essai.service)" = exit-code ] || echec "lanceur n° $1 écarté sans alerte"
    grep -q "\"sequence\":$1," "$LANCEURS/ecartees.json" || echec "lanceur n° $1 non écarté"
    [ "$(en_place)" = 1 ] || echec "lanceur n° 1 attendu : $(en_place)"
    [ "$(versions)" = "0.1.0 -" ] || echec "la box ne répond plus : $(versions)"
}

cp "$T/1/imagunity-box.jar" "$SITE/"
cp "$T/1/imagunity-box.jar.manifeste.json" "$SITE/latest.json"
python3 -m http.server --bind 127.0.0.1 --directory "$SITE" 18081 >/dev/null 2>&1 &
SERVEUR=$!
trap 'kill $SERVEUR' EXIT
cat >> /etc/imagunity/box.env <<EOF
IMAGUNITY_UPDATE_URL=http://127.0.0.1:18081
IMAGUNITY_MAJ_CALME=0
EOF

systemctl start imagunity-box.service || echec "box non démarrée"
fin_de_surveillance
[ "$(versions)" = "0.1.0 -" ] || echec "version 0.1.0 attendue : $(versions)"
ok "box démarrée par le lanceur d'origine"

echo "== Lanceur n° 1, qui marche"
publier 1
nuit
[ "$(resultat imagunity-box-essai.service)" = success ] || echec "alerte pour un lanceur qui marche"
[ "$(en_place)" = 1 ] || echec "lanceur n° 1 non confirmé"
[ "$(versions)" = "0.1.0 -" ] || echec "la box ne répond plus : $(versions)"
ok "téléchargé, essayé et confirmé"

# Ce que la box, sous son propre compte, peut annoncer au site central.
annonce() {
    runuser -u imagunity -- cat "$LANCEURS/en-place.json" | grep -q "$1" \
        || echec "annonce de la box, $1 attendu : $(cat "$LANCEURS/en-place.json")"
}
annonce '"version":"1.1","sequence":1,"rejectedSequence":0,"base":1,"serverReadAt":'

echo "== Lanceur n° 2, qui plante en choisissant la version de la box"
publier 2 choisir plante
nuit
ecarte 2
annonce '"sequence":1,"rejectedVersion":"1.2","rejectedSequence":2'
DEPART=$(systemctl show --property=ActiveEnterTimestampMonotonic --value imagunity-box.service)
nuit
[ "$(systemctl show --property=ActiveEnterTimestampMonotonic --value imagunity-box.service)" = "$DEPART" ] \
    || echec "lanceur écarté essayé de nouveau"
ok "écarté dans le même démarrage, et pas repris la nuit suivante"

echo "== Lanceur n° 3, qui se fige en surveillant la box"
publier 3 surveiller fige
nuit
ecarte 3
journal "sa surveillance de la box ne se termine pas"
ok "arrêté et écarté"

echo "== Lanceur n° 4, qui ne lit plus le serveur de mises à jour"
publier 4 interroger plante
nuit
ecarte 4
ok "écarté, alors que la box marche"

# essai_inscrit <numéro> <démarrage> : attend que l'essai soit inscrit, pendant que le lanceur est figé.
essai_inscrit() {
    for _ in $(seq 1 60); do
        grep -q "\"sequence\":$1,\"starts\":$2,\"chosen\":false" "$LANCEURS/essai.json" 2>/dev/null && return 0
        sleep 0.5
    done
    echec "essai n° $2 du lanceur n° $1 non inscrit avant de commencer"
}

echo "== Lanceur n° 5, tué avec l'amorce (mémoire épuisée, par exemple)"
publier 5 choisir fige
systemctl start --no-block imagunity-box-maj.service
essai_inscrit 5 1
systemctl kill --signal=KILL imagunity-box-choix.service
for _ in $(seq 1 30); do
    [ "$(versions)" = "0.1.0 -" ] && break
    sleep 1
done
fin_de_surveillance
ecarte 5
ok "écarté, et box relancée sans intervention"

echo "== Lanceur n° 6, trois coupures de courant pendant l'essai"
publier 6 choisir fige
# Une coupure arrête aussi la surveillance : elle ne se lance pas pendant ces trois démarrages.
SANS_SURVEILLANCE=/run/systemd/system/imagunity-box-essai.service.d
mkdir -p "$SANS_SURVEILLANCE"
printf '[Unit]\nConditionPathExists=/jamais\n' > "$SANS_SURVEILLANCE/coupure.conf"
systemctl daemon-reload
systemctl start --no-block imagunity-box-maj.service
for n in 1 2 3; do
    essai_inscrit 6 $n
    systemctl kill --signal=KILL imagunity-box-choix.service
    sleep 2
    [ $n = 3 ] || systemctl start --no-block imagunity-box.service
done
rm -r "$SANS_SURVEILLANCE"
systemctl daemon-reload
systemctl start imagunity-box.service || echec "box non démarrée après trois essais interrompus"
fin_de_surveillance
ecarte 6
ok "écarté au démarrage suivant"

echo "== Version 0.2.0 de la box, qui ne démarre pas, avec le lanceur n° 1"
deposer 2
nuit
[ "$(resultat imagunity-box-essai.service)" = exit-code ] || echec "retour en arrière sans alerte"
[ "$(versions)" = "0.1.0 0.2.0" ] || echec "retour à la version 0.1.0 attendu : $(versions)"
ok "le lanceur installé ramène la box à la version précédente"

echo "== Lanceur n° 7, corrigé, puis altéré sur le disque"
publier 7
nuit
[ "$(en_place)" = 7 ] || echec "lanceur n° 7 non confirmé"
[ ! -e "$LANCEURS/versions/1" ] || echec "ancien lanceur non supprimé"
echo altéré >> "$LANCEURS/versions/7/lanceur-7.jar"
systemctl restart imagunity-box.service || echec "box non démarrée avec un lanceur altéré"
fin_de_surveillance
[ "$(versions)" = "0.1.0 0.2.0" ] || echec "la box ne répond plus : $(versions)"
journal "Lanceur n° 7 absent ou altéré"
nuit
cmp "$SITE/lanceur/lanceur-7.jar" "$LANCEURS/versions/7/lanceur-7.jar" || echec "lanceur altéré non remplacé"
ok "lanceur d'origine en attendant, puis nouveau téléchargement"
rm -r "$T"
echo "== Remplacement du lanceur : tout est conforme"
