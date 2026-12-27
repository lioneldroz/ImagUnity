#!/bin/sh
# Prépare les essais de la vraie box sur Rocky Linux 10 (installation-rocky.sh, essai-vraie-box.sh) : clé d'éditeur
# d'essai, box signée avec elle, archive d'installation, et deux versions suivantes qui changent le schéma de la base.
# Les jars doivent être construits (backend/app, backend/release). Demande un JDK (commande jar).
#   sh deploy/box-systemd/tests/preparer-essai.sh <dossier>
# Puis : docker run --rm -v <dossier>:/essai:ro rockylinux/rockylinux:10 sh /essai/installation-rocky.sh
set -eu
ICI=$(cd "$(dirname "$0")" && pwd)
RACINE=$(cd "$ICI/../../.." && pwd)
DOSSIER=${1:?dossier de l\'essai}
mkdir -p "$DOSSIER/box"
DOSSIER=$(cd "$DOSSIER" && pwd)
cp "$RACINE/backend/app/target/imagunity-box.jar" "$RACINE/backend/release/target/imagunity-release.jar" "$DOSSIER/box/"
OUTIL="java -jar $DOSSIER/box/imagunity-release.jar"
# Clé d'essai sans phrase de passe : elle ne sert qu'à cet essai, et n'est jamais celle de l'éditeur.
$OUTIL cle-creer --editeur "Essai CI" --cles "$DOSSIER/editeur.json" --sans-phrase \
    | grep -o '[A-Z2-7]\{4\}\(-[A-Z2-7]\{4\}\)\{5\}' > "$DOSSIER/empreinte.txt"
cp "$DOSSIER/editeur.json.pub.json" "$DOSSIER/editeur.pub.json"
VERSION=$(unzip -p "$DOSSIER/box/imagunity-box.jar" META-INF/MANIFEST.MF | sed -n 's/^Implementation-Version: //p' | tr -d '\r')
$OUTIL signer --cles "$DOSSIER/editeur.json" --artefact "$DOSSIER/box/imagunity-box.jar" --version "$VERSION" --sequence 1
$OUTIL signer --cles "$DOSSIER/editeur.json" --artefact "$DOSSIER/box/imagunity-release.jar" --version "$VERSION" \
    --sequence 1 --produit imagunity-lanceur
(cd "$DOSSIER" && sh "$RACINE/deploy/box-systemd/construire-archive.sh" "$DOSSIER/box")
mv "$RACINE/imagunity-box-$VERSION.tar.gz" "$DOSSIER/"
cp "$ICI/installation-rocky.sh" "$ICI/essai-vraie-box.sh" "$DOSSIER/"

# Versions suivantes : la même box, avec une migration de la base en plus.
#   n° 2 : change le schéma au point que la version n° 1 ne le lirait plus, efface l'historique, puis échoue ;
#   n° 3 : la version corrigée, dont la migration réussit.
# version_suivante <numéro> : ajoute au jar les fichiers de $DOSSIER/<numéro>/BOOT-INF, puis signe.
version_suivante() {
    cp "$DOSSIER/box/imagunity-box.jar" "$DOSSIER/$1/imagunity-box.jar"
    jar --update --file "$DOSSIER/$1/imagunity-box.jar" -C "$DOSSIER/$1" BOOT-INF
    rm -r "$DOSSIER/$1/BOOT-INF"
    $OUTIL signer --cles "$DOSSIER/editeur.json" --artefact "$DOSSIER/$1/imagunity-box.jar" --version "$VERSION-essai$1" \
        --sequence "$1"
}
mkdir -p "$DOSSIER/2/BOOT-INF/classes/db/migration" "$DOSSIER/3/BOOT-INF/classes/db/migration"
cat > "$DOSSIER/2/BOOT-INF/classes/db/migration/V9001__essai.sql" <<'SQL'
DELETE FROM transfer;
ALTER TABLE transfer ALTER COLUMN study_uid RENAME TO etude;
SQL
echo "ALTER TABLE table_absente ADD COLUMN essai INT;" > "$DOSSIER/2/BOOT-INF/classes/db/migration/V9002__essai.sql"
echo "CREATE TABLE essai AS SELECT study_uid FROM transfer;" > "$DOSSIER/3/BOOT-INF/classes/db/migration/V9001__essai.sql"
version_suivante 2
version_suivante 3
# Pour lire et remplir la base, box arrêtée.
unzip -p "$DOSSIER/box/imagunity-box.jar" 'BOOT-INF/lib/h2-*.jar' > "$DOSSIER/h2.jar"
# Annuaire obligatoire : clé publique d'un responsable fictif (celle des tests de la box, sans clé privée gardée).
cp "$RACINE/backend/app/src/test/resources/annuaire/organisation.pub.json" "$DOSSIER/"
echo "Essai prêt : $DOSSIER (empreinte de la clé d'essai : $(cat "$DOSSIER/empreinte.txt"))"
