#!/bin/sh
# Fonctions communes à surveiller.sh et mise-a-jour.sh : la box répond-elle, est-elle arrêtée, reçoit-elle des
# examens ? À inclure (« . »), pas à lancer. Lit SERVER_ADDRESS, IMAGUNITY_HTTP_PORT et IMAGUNITY_DICOM_PORT (box.env).

# Vrai si la box répond et se dit en bonne santé.
box_repond() {
    # Adresse d'écoute de la box : une adresse IPv6 s'écrit entre crochets dans l'URL, et une écoute sur toutes les
    # adresses (0.0.0.0, ::) se joint par la boucle locale.
    hote=${SERVER_ADDRESS:-127.0.0.1}
    case "$hote" in
        0.0.0.0) hote=127.0.0.1 ;;
        ::) hote='[::1]' ;;
        *:*) hote="[$hote]" ;;
    esac
    curl -sf --max-time 5 "http://${hote}:${IMAGUNITY_HTTP_PORT:-8080}/actuator/health" | grep -q '"UP"'
}

# Vrai si la box a été arrêtée volontairement. Entre deux tentatives de démarrage, systemd la dit « activating » ;
# en échec, « failed » : ce ne sont pas des arrêts.
box_arretee() {
    case "$(systemctl show --property=ActiveState --value imagunity-box.service)" in
        inactive | deactivating) return 0 ;;
        *) return 1 ;;
    esac
}

# Secondes depuis le démarrage de la machine : insensible à une remise à l'heure de l'horloge.
secondes() { cut -d. -f1 /proc/uptime; }

# Nombre de connexions ouvertes vers l'entrée DICOM de la box : des envois en cours. La box ferme elle-même une
# association sans échange depuis 2 minutes. Lu dans /proc (local_address « adresse:port » en hexadécimal, état 01 :
# établie), sans droit particulier.
receptions() {
    port=$(printf '%04X' "${IMAGUNITY_DICOM_PORT:-11112}")
    cat /proc/net/tcp /proc/net/tcp6 2>/dev/null \
        | awk -v port="$port" '$4 == "01" { n = split($2, a, ":"); if (a[n] == port) total++ } END { print total + 0 }'
}
