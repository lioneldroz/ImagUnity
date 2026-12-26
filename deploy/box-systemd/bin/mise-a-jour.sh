#!/bin/sh
# Mise à jour automatique, lancée par imagunity-box-maj.timer sous le compte imagunity-maj (aucun root) : télécharge
# et vérifie une version plus récente (serveur IMAGUNITY_UPDATE_URL, ou dépôt manuel), sans l'exécuter. S'il y en a
# une, redémarre la box (droit accordé par la règle polkit 50-imagunity-maj.rules, pour ce seul service), qui la
# revérifie au démarrage (choisir.sh) et la met à l'essai. Le verdict revient à surveiller.sh
# (imagunity-box-essai.service). Un transfert en cours reprend après le redémarrage, au morceau près.
set -eu
# shellcheck source=deploy/box-systemd/bin/sante.sh
. "$(dirname "$0")/sante.sh"
JAVA=${IMAGUNITY_JAVA:-java}
# shellcheck disable=SC2086 # options de la JVM (magasin de certificats d'une autorité interne…)
RESULTAT=$("$JAVA" ${IMAGUNITY_JAVA_OPTS:-} -jar /opt/imagunity/imagunity-release.jar telecharger)
NUMERO=$(printf '%s\n' "$RESULTAT" | cut -f2)
case "$RESULTAT" in
    nouvelle*)
        echo "Version n° $NUMERO prête : redémarrage de la box"
        systemctl --no-ask-password restart imagunity-box.service
        echo "Version n° $NUMERO démarrée ; verdict dans journalctl -u imagunity-box-essai"
        ;;
    a-jour*)
        # Une box à jour mais en panne ne passe pas inaperçue : l'échec de ce service la signale chaque nuit.
        for _ in 1 2 3 4 5 6 7 8 9 10 11 12; do
            if box_repond; then
                echo "Box à jour (n° $NUMERO), en bonne santé"
                exit 0
            fi
            if box_arretee; then
                echo "Box à jour (n° $NUMERO), arrêtée"
                exit 0
            fi
            sleep "${IMAGUNITY_MAJ_PAUSE:-5}"
        done
        echo "Box à jour (n° $NUMERO), mais elle ne répond pas : voir journalctl -u imagunity-box" >&2
        exit 1
        ;;
    *)
        echo "Réponse inattendue du lanceur : $RESULTAT" >&2
        exit 1
        ;;
esac
