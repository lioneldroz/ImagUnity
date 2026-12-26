#!/bin/sh
# Fonctions communes à surveiller.sh et mise-a-jour.sh : la box répond-elle, est-elle arrêtée ? À inclure (« . »), pas à
# lancer. Lit SERVER_ADDRESS et IMAGUNITY_HTTP_PORT (box.env).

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
