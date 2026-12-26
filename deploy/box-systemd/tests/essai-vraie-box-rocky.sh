#!/bin/sh
# Lance essai-vraie-box.sh sur Rocky Linux 10 avec son propre systemd, dans un conteneur Docker (CI, workflow « CI »,
# tâche « Installations ») :
#   sh essai-vraie-box-rocky.sh <dossier>            dossier préparé par preparer-essai.sh
# Conteneur privilégié, que systemd demande pour isoler les services : à réserver à une machine d'essai. SELinux et le
# TPM n'y sont pas essayés.
set -eu
DOSSIER=$(cd "${1:?dossier préparé par preparer-essai.sh}" && pwd)
NOM=essai-vraie-box
trap 'docker rm -f "$NOM" >/dev/null 2>&1 || true' EXIT
docker run -d --name "$NOM" --privileged --cgroupns=private -e container=docker --tmpfs /run -v "$DOSSIER:/essai:ro" \
    rockylinux/rockylinux:10 sh -c '
        dnf -y -q install systemd polkit util-linux tar findutils curl-minimal java-25-openjdk-headless || exit 1
        exec /usr/sbin/init' >/dev/null
pret=
for _ in $(seq 1 90); do
    case "$(docker exec "$NOM" systemctl is-system-running 2>/dev/null || true)" in
        running | degraded) pret=oui; break ;;
    esac
    [ "$(docker inspect -f '{{.State.Running}}' "$NOM")" = true ] || break
    sleep 2
done
if [ -z "$pret" ]; then
    docker logs --tail 50 "$NOM" >&2
    echo "ÉCHEC : systemd non démarré dans le conteneur Rocky Linux 10" >&2
    exit 1
fi
docker exec "$NOM" sh -c 'cat /etc/rocky-release; systemctl --version | head -1; java -version 2>&1 | head -1'
docker exec "$NOM" sh /essai/essai-vraie-box.sh /essai
