#!/bin/sh
# Lancé par systemd sous le compte imagunity : démarre la version choisie et vérifiée par le lanceur
# (imagunity-box-choix.service, sous le compte imagunity-maj, juste avant).
set -eu
CHOIX=$(cat "${IMAGUNITY_CHOIX:-/run/imagunity-choix/choix}")
JAR=$(printf '%s\n' "$CHOIX" | cut -f1)
VERSION=$(printf '%s\n' "$CHOIX" | cut -f2)
NUMERO=$(printf '%s\n' "$CHOIX" | cut -f3)
CONFIRMEE=$(printf '%s\n' "$CHOIX" | cut -f4)
CONFIRMEE=${CONFIRMEE:-$NUMERO}
# Dernière version écartée après un essai manqué (0 et - : aucune) : la box l'annonce dans son compte rendu.
ECARTEE=$(printf '%s\n' "$CHOIX" | cut -f5)
VERSION_ECARTEE=$(printf '%s\n' "$CHOIX" | cut -f6)
# Phrase de passe des clés de la box : transmise par systemd (LoadCredential), lisible de ce seul service.
if [ -n "${CREDENTIALS_DIRECTORY:-}" ] && [ -f "$CREDENTIALS_DIRECTORY/phrase-box" ]; then
    export IMAGUNITY_DIRECTORY_IDENTITY_PASSPHRASE_FILE="$CREDENTIALS_DIRECTORY/phrase-box"
fi
JAVA=${IMAGUNITY_JAVA:-java}
# Version à l'essai : la base est copiée avant ; version écartée : elle est remise en place. Sous le compte de la box, le
# seul à pouvoir lire ses données. Le lanceur n'est lancé que s'il y a quelque chose à faire.
if [ "$NUMERO" -gt "$CONFIRMEE" ] || [ -d "${IMAGUNITY_DATA_DIR:-}/base-avant-essai" ]; then
    # shellcheck disable=SC2086 # options de la JVM, séparées par des espaces
    "$JAVA" ${IMAGUNITY_JAVA_OPTS:-} -jar /opt/imagunity/imagunity-release.jar preparer-base --numero "$NUMERO" \
        --confirmee "$CONFIRMEE"
fi
# shellcheck disable=SC2086 # options de la JVM, séparées par des espaces
exec "$JAVA" ${IMAGUNITY_JAVA_OPTS:-} -Dimagunity.release.version="$VERSION" \
    -Dimagunity.release.sequence="$NUMERO" -Dimagunity.release.rejected-sequence="${ECARTEE:-0}" \
    -Dimagunity.release.rejected-version="${VERSION_ECARTEE:--}" -jar "$JAR"
