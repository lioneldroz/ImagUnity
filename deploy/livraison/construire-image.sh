#!/bin/sh
# Construit une image Docker, avec trois essais au plus. La compilation, commune au relais et à l'annuaire et réutilisée
# pour la seconde image, télécharge Maven et les dépendances depuis Maven Central, qui refuse par moments (HTTP 429,
# trop de requêtes) : l'attente s'allonge entre deux essais.
#
# Usage : construire-image.sh <arguments de docker build>
# Attentes, en secondes : ATTENTES (« 60 180 » par défaut).
set -eu

essai=1
for attente in ${ATTENTES:-60 180}; do
    if docker build "$@"; then
        exit 0
    fi
    echo "Construction en échec (essai $essai) : nouvel essai dans $attente s" >&2
    sleep "$attente"
    essai=$((essai + 1))
done
# Dernier essai : son code de retour est celui du script.
docker build "$@"
