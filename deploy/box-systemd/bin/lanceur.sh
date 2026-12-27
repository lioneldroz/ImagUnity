#!/bin/sh
# Exécute une commande du lanceur, sous le compte imagunity-maj, pour les services systemd de la box :
#   choisir --essai   imagunity-box-choix.service, avant chaque démarrage de la box
#   surveiller        imagunity-box-essai.service, après chaque démarrage
#   mettre-a-jour     imagunity-box-maj.service, chaque nuit
# Aucun root. La box, sous le compte imagunity, peut lire les versions mais ne peut modifier ni elles, ni le lanceur, ni
# l'état anti-retour (docs/guides/installation-box-rocky10.md).
set -eu
# shellcheck disable=SC2086 # options de la JVM (magasin de certificats d'une autorité interne…), séparées par des espaces
exec "${IMAGUNITY_JAVA:-java}" ${IMAGUNITY_JAVA_OPTS:-} -jar /opt/imagunity/imagunity-release.jar "$@"
