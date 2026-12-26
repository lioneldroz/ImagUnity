# Essayer la box sur une vraie machine Rocky Linux 10

> À faire une fois avant la première livraison, puis à chaque nouvelle version majeure de Rocky Linux. La CI déroule déjà l'installation et les mises à jour de la vraie box sur Rocky Linux 10 avec systemd, dans un conteneur. Il reste ici ce qu'un conteneur ne montre pas : SELinux, les redémarrages, une coupure de courant, un vrai PACS et le TPM.

| Partie | Ce qu'elle demande | Durée environ |
|---|---|---|
| A. Essai automatique | Une machine **jetable** (virtuelle ou non), sans site central | 30 min |
| B. Box pilote | Une machine définitive, le site central, un PACS d'essai, une version signée | Une demi-journée, puis une nuit |

## A. Essai automatique, sur une machine jetable

**La machine est à réinstaller ensuite.** L'essai y met une clé d'éditeur sans phrase de passe et un mot de passe connu de tous. Ne pas l'employer sur une box en service.

**1. Préparer le dossier**, sur un poste de développement (Linux, JDK 25, `unzip`), depuis la racine du dépôt :

```bash
(cd backend && sh ./mvnw -B -ntp -DskipTests -Dconsole.skip=true -pl app,release -am package)
sh deploy/box-systemd/tests/preparer-essai.sh /tmp/essai-box
scp -r /tmp/essai-box root@<machine>:/root/essai-box
```

**2. Lancer l'essai**, en root sur la machine :

```bash
dnf -y update && dnf -y install tar curl polkit audit java-25-openjdk-headless
getenforce                                   # attendu : Enforcing
mkdir -p /etc/imagunity
printf '#!/bin/sh\nlogger -t imagunity "ALERTE $1"\n' > /etc/imagunity/alerte && chmod 0755 /etc/imagunity/alerte
sh /root/essai-box/essai-vraie-box.sh /root/essai-box
```

La dernière ligne doit être « Mises à jour de la vraie box : tout est conforme ». Sinon, le script affiche « ÉCHEC » et le journal des services.

**3. Contrôler ce que le script ne regarde pas :**

| Contrôle | Commande | Attendu |
|---|---|---|
| SELinux n'a rien refusé | `ausearch -m avc -ts today` | `<no matches>` |
| L'alerte est partie | `journalctl -t imagunity` | Une ligne « ALERTE imagunity-box-essai.service » |
| La box repart avec la machine | `systemctl enable imagunity-box && reboot`, puis `curl -s http://127.0.0.1:8080/actuator/health` | `"UP"` |
| Sur la bonne version | `curl -s -u operateur:essai http://127.0.0.1:8080/api/v1/box` | `"releaseSequence":3` |
| Rien n'est refusé au démarrage de la machine | `ausearch -m avc -ts boot` | `<no matches>` |

## B. Box pilote, avec le site central

Installer la box avec le [guide d'installation](installation-box-rocky10.md), TPM compris (§ 7), sur le canal `pilote`. L'enrôler, l'appairer, et publier sa configuration DICOM. Il faut ensuite une version signée plus récente que celle installée ([livraison](livraison.md)).

| N° | Essai | Attendu |
|---|---|---|
| 1 | Envoyer un examen du PACS d'essai vers une autre box | Même nombre d'images à l'arrivée |
| 2 | Redémarrer la machine | La box revient seule, toujours enrôlée : les clés scellées dans le TPM sont relues |
| 3 | Publier la version à 0 % (`publier-version.sh … pilote 0`), puis `systemctl start imagunity-box-maj` | Le journal dit que la box attend une vague suivante ; la version ne change pas |
| 4 | Passer à 100 % (`deployer.sh pilote 100`), lancer un long envoi depuis le PACS, puis `systemctl start --no-block imagunity-box-maj` | « Réception DICOM en cours » dans le journal ; l'examen arrive entier ; la box redémarre une minute après |
| 5 | Dans les 30 secondes qui suivent ce redémarrage, **couper le courant**, puis rallumer | La box repart sur la nouvelle version, qui est confirmée ; l'historique est entier |
| 6 | Regarder la page d'administration de l'annuaire | Nouvelle version affichée dans la colonne « Logiciel » |
| 7 | Laisser passer une nuit | `systemctl list-timers imagunity-box-maj.timer` montre un passage ; pas d'alerte |
| 8 | `ausearch -m avc -ts this-week` | `<no matches>` |

Suivre les essais 3 à 5 avec :

```bash
journalctl -f -u imagunity-box-maj -u imagunity-box-choix -u imagunity-box-essai -u imagunity-box
```

Pour l'essai 5, la coupure doit être franche (prise, ou arrêt forcé de la machine virtuelle), pas un arrêt propre. S'il est trop tard et que la version est déjà confirmée, l'essai reste utile, mais ne montre plus la reprise d'un essai interrompu.

## Garder une trace

Noter la date, la version de Rocky (`cat /etc/rocky-release`), de Java et de la box, le modèle du TPM, et le résultat de chaque ligne. En cas d'échec, joindre :

```bash
journalctl --no-pager --since today -u 'imagunity-*' > essai-journal.txt
ausearch -m avc -ts today > essai-selinux.txt
```

Relire `essai-journal.txt` avant de l'envoyer : il peut contenir des noms de machines ou des identifiants d'examens.
