#!/bin/sh
# Lancé par imagunity-box-choix.service, sous le compte imagunity-maj, avant chaque démarrage de la box : le lanceur
# vérifie la signature de l'éditeur sur chaque version, refuse les retours en arrière, puis écrit son choix dans
# $RUNTIME_DIRECTORY/choix, pour demarrer.sh.
set -eu
# shellcheck disable=SC2086 # options de la JVM, séparées par des espaces
exec "${IMAGUNITY_JAVA:-java}" ${IMAGUNITY_JAVA_OPTS:-} -jar /opt/imagunity/imagunity-release.jar choisir --essai
