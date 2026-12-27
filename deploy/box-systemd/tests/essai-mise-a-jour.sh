#!/bin/sh
# Essai des mises à jour automatiques sous un vrai systemd (CI, workflow « CI », tâche « Installations ») : une fausse box,
# signée par une clé d'essai, passe d'une version qui marche à une version qui ne démarre pas, puis à une version corrigée.
#   sudo sh essai-mise-a-jour.sh <java>
# <java> : chemin de l'exécutable de Java 25 (JDK), lisible de tous. Le lanceur doit être construit (backend/release).
# À lancer en root sur une machine d'essai : fausse-box.sh y installe la box.
set -eu
ICI=$(cd "$(dirname "$0")" && pwd)
# shellcheck source=deploy/box-systemd/tests/fausse-box.sh
. "$ICI/fausse-box.sh"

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
