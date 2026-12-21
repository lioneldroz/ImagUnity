#!/usr/bin/env python3
"""Publie la configuration centrale des box A et B du banc d'essai (docker-compose.yml).

Les box n'ont plus de configuration DICOM locale : émetteurs, routes, PACS de restitution, AET et priorité viennent
de la configuration centrale, signée par le responsable. Ce script la prépare pour chaque box, la fait signer par
l'outil du responsable (DirectoryAdmin, jar du service d'annuaire) et la publie, puis attend que chaque box
l'applique. À lancer une fois les box enrôlées (README, § « Mise en route du banc »), et de nouveau après un
changement de ce script.

    export IMAGUNITY_PHRASE_ORGANISATION=<phrase de passe de la clé du responsable>
    python3 deploy/banc-essai/configurer.py --cles organisation.json

Configuration publiée :
- box A : Orthanc A (source et destination) ; IU_TO_B vers la box B ; sur IU_AUTO, scanners du CHU et IRM vers la
  box B (routage par champ, et dépôts STOW-RS avec campagne/compose.routage.yml) ; séries THORAX en priorité 1 ;
- box B : Orthanc B (source et destination) ; IU_TO_A vers la box A.

Comptes et mots de passe d'essai de cet environnement de test uniquement.
"""

import argparse
import base64
import json
import os
import subprocess
import sys
import time
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
DIRECTORY_JAR = ROOT / "backend/directory-server/target/imagunity-directory.jar"
LAUNCHER = "org.springframework.boot.loader.launch.PropertiesLauncher"
JAVA = os.environ.get("JAVA", str(Path(os.environ.get("JAVA_HOME", "/usr")) / "bin" / "java"))
ANNUAIRE = "http://localhost:8090"
COMPTE = "responsable:essai-synthetique"
CONSOLE = "operateur:essai-synthetique"
BOX = {"A": "http://localhost:8081", "B": "http://localhost:8082"}


def http(method, url, account, body=None):
    request = urllib.request.Request(url, method=method, data=None if body is None else json.dumps(body).encode())
    request.add_header("Authorization", "Basic " + base64.b64encode(account.encode()).decode())
    with urllib.request.urlopen(request, timeout=30) as response:
        return json.loads(response.read() or b"null")


def dicom(box_ids):
    """Bloc DICOM de chaque box : nœud Orthanc du site, routes sortantes vers l'autre box, restitution à Orthanc."""
    def orthanc(site):
        return {"name": f"orthanc-{site}", "aet": f"ORTHANC_{site.upper()}", "host": f"orthanc-{site}",
                "port": 4242, "source": True, "destination": True}
    return {
        "A": {"aet": "IMAGUNITY_A", "nodes": [orthanc("a")],
              "outgoing": [
                  {"name": "vers-b", "calledAet": "IU_TO_B", "to": [box_ids["B"]]},
                  {"name": "scanner-chu", "calledAet": "IU_AUTO",
                   "and": {"Modality": "CT", "InstitutionName": "CHU*"}, "to": [box_ids["B"]]},
                  {"name": "irm", "calledAet": "IU_AUTO", "and": {"Modality": "MR"}, "to": [box_ids["B"]]}],
              "incoming": [{"name": "vers-orthanc-a", "to": ["orthanc-a"]}]},
        "B": {"aet": "IMAGUNITY_B", "nodes": [orthanc("b")],
              "outgoing": [{"name": "vers-a", "calledAet": "IU_TO_A", "to": [box_ids["A"]]}],
              "incoming": [{"name": "vers-orthanc-b", "to": ["orthanc-b"]}]},
    }


PRIORITY_A = {"default": 5, "rules": [{"name": "thorax", "priority": 1,
                                       "and": {"Modality": "CT", "SeriesDescription": "*THORAX*|*POUMON*"}}]}


def admin(work, *args):
    command = [JAVA, "-Dstdout.encoding=UTF-8", "-cp", str(DIRECTORY_JAR),
               "-Dloader.main=com.imagunity.directory.DirectoryAdmin", LAUNCHER, *args]
    done = subprocess.run(command, cwd=work, env=dict(os.environ, LANG="C.UTF-8", IMAGUNITY_ANNUAIRE_COMPTE=COMPTE),
                          capture_output=True, text=True)
    if done.returncode != 0:
        raise SystemExit(f"DirectoryAdmin {args[0]} : {done.stdout}{done.stderr}")
    return done.stdout


def configure(keys, work):
    if not DIRECTORY_JAR.is_file():
        raise SystemExit(f"Outil du responsable absent : construire d'abord {DIRECTORY_JAR.relative_to(ROOT)}")
    if "IMAGUNITY_PHRASE_ORGANISATION" not in os.environ:
        raise SystemExit("IMAGUNITY_PHRASE_ORGANISATION : phrase de passe de la clé du responsable, attendue")
    keys = keys.resolve()
    box_ids = {site: http("GET", f"{url}/api/v1/directory", CONSOLE)["boxId"] for site, url in BOX.items()}
    # Organisation de la clé publique remise à l'annuaire et aux box (README, étape 1).
    organization = json.loads((HERE / "annuaire/organisation.pub.json").read_text())["organization"]
    published = http("GET", f"{ANNUAIRE}/directory/v1/configurations", COMPTE)["configurations"]
    sequence = max([json.loads(d["payload"])["sequence"] for d in published] or [0])
    blocks = dicom(box_ids)
    applied = {}
    for site in BOX:
        sequence += 1
        draft = {"type": "imagunity.configuration", "suite": "IU1", "organization": organization,
                 "target": {"all": False, "boxes": [box_ids[site]]}, "sequence": sequence,
                 "issuedAt": datetime.now(timezone.utc).isoformat().replace("+00:00", "Z"),
                 "author": "banc d'essai", "comment": f"configuration de la box {site}", "dicom": blocks[site]}
        if site == "A":
            draft["priority"] = PRIORITY_A
        (work / f"brouillon-{sequence}.json").write_text(json.dumps(draft, ensure_ascii=False))
        admin(work, "configuration-signer", "--cles", str(keys), "--brouillon", f"brouillon-{sequence}.json",
              "--sortie", f"configuration-{sequence}.json", "--confirmer")
        admin(work, "configuration-publier", "--annuaire", ANNUAIRE, "--configuration", f"configuration-{sequence}.json")
        print(f"Box {site} : configuration n° {sequence} signée et publiée")
        applied[site] = sequence
    deadline = time.monotonic() + 180
    for site, number in applied.items():
        while http("GET", f"{BOX[site]}/api/v1/configuration", CONSOLE).get("sequence") != number:
            if time.monotonic() > deadline:
                raise SystemExit(f"Box {site} : configuration n° {number} pas appliquée après 3 minutes")
            time.sleep(2)
        print(f"Box {site} : configuration n° {number} appliquée")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--cles", type=Path, required=True, help="clé du responsable (organisation.json)")
    parser.add_argument("--dossier", type=Path, default=Path.cwd(),
                        help="dossier des brouillons et documents signés (par défaut : le dossier courant)")
    args = parser.parse_args()
    args.dossier.mkdir(parents=True, exist_ok=True)
    configure(args.cles, args.dossier.resolve())
    return 0


if __name__ == "__main__":
    sys.exit(main())
