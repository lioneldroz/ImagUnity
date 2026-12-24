#!/bin/sh
# Télécharge la version de Maven du projet, si elle manque. Maven Central refuse parfois un téléchargement, et mvnw
# abandonne au premier refus : on réessaie, de plus en plus tard. Une fois en place, Maven réessaie de lui-même.
cd "$(dirname "$0")/.." || exit 1
for attente in 15 45 90 0; do
    sh ./mvnw -v && exit 0
    [ "$attente" = 0 ] && break
    echo "Maven non obtenu : nouvel essai dans $attente s" >&2
    sleep "$attente"
done
echo "Maven non obtenu après quatre essais" >&2
exit 1
