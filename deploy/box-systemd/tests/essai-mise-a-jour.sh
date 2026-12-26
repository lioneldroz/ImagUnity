#!/bin/sh
# Essai des mises à jour automatiques sous un vrai systemd (CI, workflow « CI », tâche « Installations ») : une fausse box,
# signée par une clé d'essai, passe d'une version qui marche à une version qui ne démarre pas, puis à une version corrigée.
#   sudo sh essai-mise-a-jour.sh <java>
# <java> : chemin de l'exécutable de Java 25 (JDK), lisible de tous. Le lanceur doit être construit (backend/release).
# À lancer en root sur une machine d'essai : la box y est installée (comptes, /opt/imagunity, unités systemd, polkit).
set -eu
JAVA=${1:?exécutable de Java 25}
ICI=$(cd "$(dirname "$0")" && pwd)
RACINE=$(cd "$ICI/../../.." && pwd)
JDK=$(dirname "$(readlink -f "$JAVA")")
T=$(mktemp -d)
PORT=18080
export LANG=C.UTF-8
echec() {
    echo "ÉCHEC : $*" >&2
    journalctl --no-pager -n 80 -u 'imagunity-*' >&2 || true
    exit 1
}
ok() { echo "ok : $*"; }

echo "== Fausse box"
# Elle écrit sa version dans la base, puis répond comme la vraie ; la version 0.2.0 s'arrête aussitôt.
cat > "$T/Boite.java" <<'JAVA'
import java.nio.file.*;

public class Boite {
    public static void main(String[] args) throws Exception {
        String version = System.getProperty("imagunity.release.version");
        Files.writeString(Path.of(System.getenv("IMAGUNITY_DATA_DIR"), "imagunity.mv.db"), version + "\n",
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        if (version.equals("0.2.0")) {
            System.exit(1);
        }
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",
                Integer.parseInt(System.getenv("IMAGUNITY_HTTP_PORT"))), 0);
        reponse(server, "/actuator/health", "{\"status\":\"UP\"}");
        reponse(server, "/versions", version + " " + System.getProperty("imagunity.release.rejected-version"));
        server.start();
        // Entrée DICOM : garde ouvertes les connexions reçues, jusqu'à ce que l'appareil les ferme.
        var dicom = new java.net.ServerSocket(Integer.parseInt(System.getenv("IMAGUNITY_DICOM_PORT")));
        while (true) {
            var appareil = dicom.accept();
            Thread.startVirtualThread(() -> {
                try (appareil) {
                    appareil.getInputStream().readAllBytes();
                } catch (java.io.IOException e) {
                    // appareil parti
                }
            });
        }
    }

    static void reponse(com.sun.net.httpserver.HttpServer server, String chemin, String texte) {
        server.createContext(chemin, e -> {
            e.sendResponseHeaders(200, texte.length());
            e.getResponseBody().write(texte.getBytes());
            e.close();
        });
    }
}
JAVA
"$JDK/javac" -d "$T/classes" "$T/Boite.java"
OUTIL="$JAVA -jar $RACINE/backend/release/target/imagunity-release.jar"
$OUTIL cle-creer --editeur "Essai" --cles "$T/editeur.json" --sans-phrase \
    | grep -o '[A-Z2-7]\{4\}\(-[A-Z2-7]\{4\}\)\{5\}' > "$T/empreinte"
for n in 1 2 3; do
    mkdir "$T/$n"
    echo "version $n" > "$T/classes/version"
    "$JDK/jar" --create --file "$T/$n/imagunity-box.jar" --main-class Boite -C "$T/classes" .
    $OUTIL signer --cles "$T/editeur.json" --artefact "$T/$n/imagunity-box.jar" --version "0.$n.0" --sequence $n >/dev/null
done

echo "== Installation de la version 0.1.0"
mkdir "$T/archive"
cp -R "$ICI/../bin" "$ICI/../systemd" "$ICI/../polkit" "$ICI/../installer.sh" "$ICI/../box.env.exemple" "$T/1"/* \
    "$RACINE/backend/release/target/imagunity-release.jar" "$T/archive/"
IMAGUNITY_JAVA=$JAVA sh "$T/archive/installer.sh" >/dev/null
install -m 0644 "$T/editeur.json.pub.json" /etc/imagunity/editeur.pub.json
install -m 0600 /dev/null /etc/imagunity/box.env
cat > /etc/imagunity/box.env <<EOF
SERVER_ADDRESS=127.0.0.1
IMAGUNITY_HTTP_PORT=$PORT
IMAGUNITY_DICOM_PORT=11112
IMAGUNITY_DATA_DIR=/var/lib/imagunity-box
IMAGUNITY_RELEASE_KEY=/etc/imagunity/editeur.pub.json
IMAGUNITY_RELEASE_CODE=$(cat "$T/empreinte")
IMAGUNITY_RELEASE_DIR=/var/lib/imagunity-maj
IMAGUNITY_RELEASE_BUNDLED=/opt/imagunity/imagunity-box.jar
IMAGUNITY_JAVA=$JAVA
IMAGUNITY_MAJ_ATTENTE=30
IMAGUNITY_MAJ_PAUSE=1
EOF

versions() { curl -s --max-time 5 "http://127.0.0.1:$PORT/versions" || true; }
retenue() { grep -o '"sequence":[0-9]*' /var/lib/imagunity-maj/etat.json | cut -d: -f2; }
resultat() { systemctl show --property=Result --value "$1"; }
fin_de_surveillance() {
    for _ in $(seq 1 90); do
        case "$(systemctl show --property=ActiveState --value imagunity-box-essai.service)" in
            inactive | failed) return 0 ;;
        esac
        sleep 1
    done
    echec "surveillance toujours en cours"
}
deposer() {
    for f in imagunity-box.jar imagunity-box.jar.manifeste.json; do
        install -m 0644 -o imagunity-maj -g imagunity-maj "$T/$1/$f" /var/lib/imagunity-maj/depot/
    done
}

systemctl start imagunity-box.service || echec "box non démarrée"
fin_de_surveillance
[ "$(versions)" = "0.1.0 -" ] || echec "version 0.1.0 attendue : $(versions)"
[ "$(retenue)" = 1 ] || echec "version n° 1 non retenue"
ok "box démarrée sur la version 0.1.0"

echo "== Version 0.2.0, qui ne démarre pas"
deposer 2
systemctl start imagunity-box-maj.service || echec "mise à jour refusée"
sleep 3
[ "$(retenue)" = 1 ] || echec "version à l'essai déjà retenue"
fin_de_surveillance
[ "$(resultat imagunity-box-essai.service)" = exit-code ] || echec "retour en arrière sans alerte"
[ "$(versions)" = "0.1.0 0.2.0" ] || echec "retour à la version 0.1.0 attendu : $(versions)"
[ "$(retenue)" = 1 ] || echec "version n° 1 attendue"
[ "$(sort -u /var/lib/imagunity-box/imagunity.mv.db)" = 0.1.0 ] || echec "base d'avant l'essai non remise en place"
grep -q 0.2.0 /var/lib/imagunity-box/base-ecartee/imagunity.mv.db || echec "base de l'essai perdue"
ok "retour seul à la version 0.1.0, avec sa base ; alerte donnée"

systemctl start imagunity-box-maj.service || echec "recherche suivante en échec"
[ "$(versions)" = "0.1.0 0.2.0" ] || echec "version écartée essayée de nouveau"
ok "version écartée non reprise"

echo "== Version 0.3.0, corrigée, pendant une réception DICOM"
deposer 3
python3 -c 'import socket, time; c = socket.create_connection(("127.0.0.1", 11112)); time.sleep(20)' &
sleep 1
systemctl start --no-block imagunity-box-maj.service
sleep 17
[ "$(versions)" = "0.1.0 0.2.0" ] || echec "box redémarrée pendant une réception"
journalctl --no-pager -u imagunity-box-maj | grep -q "Réception DICOM en cours" || echec "réception non détectée"
ok "redémarrage retardé pendant la réception"
wait
for _ in $(seq 1 40); do
    [ "$(systemctl show --property=ActiveState --value imagunity-box-maj.service)" = activating ] || break
    sleep 1
done
[ "$(resultat imagunity-box-maj.service)" = success ] || echec "mise à jour refusée"
fin_de_surveillance
[ "$(resultat imagunity-box-essai.service)" = success ] || echec "version 0.3.0 non confirmée"
[ "$(versions)" = "0.3.0 0.2.0" ] || echec "version 0.3.0 attendue : $(versions)"
[ "$(retenue)" = 3 ] || echec "version n° 3 non retenue"
systemctl restart imagunity-box.service
fin_de_surveillance
[ "$(versions)" = "0.3.0 -" ] || echec "version écartée non oubliée : $(versions)"
[ ! -e /var/lib/imagunity-box/base-avant-essai ] || echec "copie de la base non supprimée"
ok "version 0.3.0 confirmée"

echo "== Arrêt volontaire"
systemctl restart imagunity-box.service
systemctl stop imagunity-box.service
fin_de_surveillance
[ "$(resultat imagunity-box-essai.service)" = success ] || echec "alerte pour une box arrêtée volontairement"
systemctl start imagunity-box-maj.service || echec "recherche en échec, box arrêtée"
ok "pas d'alerte"
rm -r "$T"
echo "== Mises à jour automatiques : tout est conforme"
