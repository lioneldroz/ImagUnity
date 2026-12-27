#!/bin/sh
# Partie commune des essais sous un vrai systemd, incluse par essai-mise-a-jour.sh et essai-lanceur.sh avec le chemin de
# Java : fabrique une fausse box signée par une clé d'essai, en trois versions (la 0.2.0 ne démarre pas), et installe la
# première (comptes, /opt/imagunity, unités systemd, polkit). $ICI : dossier de ces essais.
JAVA=${1:?exécutable de Java 25}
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

# Remise à neuf après un essai précédent, jamais sur une vraie box.
if [ ! -e /opt/imagunity/essai ]; then
    # /opt/imagunity seul ne prouve rien : verifier-unites.sh y pose les scripts.
    for f in /opt/imagunity/imagunity-box.jar /etc/imagunity/box.env /var/lib/imagunity-box /var/lib/imagunity-maj; do
        [ ! -e "$f" ] || echec "une box est déjà installée ici ($f) : machine d'essai attendue"
    done
else
    systemctl stop imagunity-box.service imagunity-box-essai.service imagunity-box-maj.service
    rm -rf /opt/imagunity /var/lib/imagunity-box /var/lib/imagunity-maj /run/imagunity-choix /run/imagunity-essai
fi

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
touch /opt/imagunity/essai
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
