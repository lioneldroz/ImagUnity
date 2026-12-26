#!/bin/sh
# Surveille chaque démarrage de la box (imagunity-box-essai.service, compte imagunity-maj, aucun root) et rend le
# verdict sur une version à l'essai :
# - la box répond sans interruption pendant 30 secondes : version confirmée, plus de retour possible ;
# - elle ne répond pas dans le délai (IMAGUNITY_MAJ_ATTENTE, 600 s par défaut) : version écartée, et box redémarrée sur
#   la précédente, avec sa base d'avant l'essai (demarrer.sh).
# Hors essai, une box qui ne répond pas est seulement signalée. Un échec de ce script déclenche l'alerte du site.
set -eu
# shellcheck source=deploy/box-systemd/bin/sante.sh
. "$(dirname "$0")/sante.sh"
JAVA=${IMAGUNITY_JAVA:-java}
CHOIX=${IMAGUNITY_CHOIX:-/run/imagunity-choix/choix}
DELAI=${IMAGUNITY_MAJ_ATTENTE:-600}
PAUSE=${IMAGUNITY_MAJ_PAUSE:-5}
SIGNALEE="$RUNTIME_DIRECTORY/signalee"

lanceur() {
    # shellcheck disable=SC2086 # options de la JVM, séparées par des espaces
    "$JAVA" ${IMAGUNITY_JAVA_OPTS:-} -jar /opt/imagunity/imagunity-release.jar "$@"
}

# Version démarrée et version confirmée, d'après choisir.sh.
lire_choix() {
    NUMERO=$(cut -f3 "$CHOIX" 2>/dev/null || true)
    CONFIRMEE=$(cut -f4 "$CHOIX" 2>/dev/null || true)
    case "$NUMERO" in '' | *[!0-9]*) NUMERO=0 ;; esac
    case "$CONFIRMEE" in '' | *[!0-9]*) CONFIRMEE=$NUMERO ;; esac
}

# Attend que la box réponde. 0 : elle répond ; 1 : délai dépassé ; 2 : arrêtée volontairement, pas de verdict.
attendre() {
    lire_choix
    suivie=$NUMERO
    debut=$(secondes)
    reponses=0
    arrets=0
    while [ $(($(secondes) - debut)) -lt "$DELAI" ]; do
        lire_choix
        if [ "$NUMERO" != "$suivie" ]; then
            # Box redémarrée entre-temps sur une autre version : le délai repart pour celle-ci.
            suivie=$NUMERO
            debut=$(secondes)
            reponses=0
        fi
        if box_repond; then
            reponses=$((reponses + 1))
            arrets=0
            if [ "$reponses" -ge 6 ]; then return 0; fi
        else
            reponses=0
            if box_arretee; then arrets=$((arrets + 1)); else arrets=0; fi
            if [ "$arrets" -ge 3 ]; then return 2; fi
        fi
        sleep "$PAUSE"
    done
    return 1
}

verdict=0
attendre || verdict=$?
if [ "$verdict" = 2 ]; then
    echo "Box arrêtée : surveillance terminée, sans verdict"
    exit 0
fi

if [ "$verdict" = 0 ]; then
    rm -f "$SIGNALEE"
    if [ "$NUMERO" -gt "$CONFIRMEE" ]; then
        for reste in 2 1 0; do
            if lanceur confirmer --numero "$NUMERO"; then break; fi
            # Pas retenue (disque plein…) : l'essai reste ouvert, et reprendra au prochain démarrage.
            [ "$reste" -gt 0 ] || { echo "Version n° $NUMERO en bonne santé, mais non retenue" >&2; exit 1; }
            sleep "$PAUSE"
        done
    fi
    echo "Box en bonne santé sur la version n° $NUMERO"
    exit 0
fi

if [ "$NUMERO" -gt "$CONFIRMEE" ]; then
    ECARTEE=$NUMERO
    echo "La box ne répond pas sur la version n° $ECARTEE : retour à la version précédente" >&2
    lanceur ecarter --numero "$ECARTEE"
    systemctl --no-ask-password restart imagunity-box.service
    if attendre; then
        echo "Version n° $ECARTEE écartée : box revenue à la version n° $NUMERO, en bonne santé" >&2
    else
        echo "Version n° $ECARTEE écartée, mais la box ne répond pas non plus sur la version n° $NUMERO :" \
            "voir journalctl -u imagunity-box" >&2
    fi
    exit 1
fi

# Hors essai. systemd relance sans fin une box qui s'arrête aussitôt, donc cette surveillance aussi : une seule alerte,
# jusqu'à ce que la box réponde de nouveau. La mise à jour de la nuit la rappelle chaque jour.
echo "La box ne répond pas (version n° $NUMERO) : voir journalctl -u imagunity-box" >&2
if [ -e "$SIGNALEE" ]; then exit 0; fi
: > "$SIGNALEE"
exit 1
