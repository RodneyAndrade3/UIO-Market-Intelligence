"""Download locked upstream charts and render locally. This command has no cluster access."""
import argparse
import hashlib
import json
import re
from pathlib import Path
import subprocess
import tempfile
import time
import urllib.error
import urllib.request

ROOT = Path(__file__).resolve().parent


def csi_permissions(rendered):
    documents = rendered.split("\n---")
    matches = [i for i, document in enumerate(documents) if re.search(r"^kind: CSIDriver$", document, re.M)]
    if len(matches) != 1 or "fsGroupPolicy:" in documents[matches[0]]:
        raise ValueError("Review the CSI ownership overlay against the changed chart.")
    index = matches[0]
    documents[index] = documents[index].replace("\nspec:\n", "\nspec:\n  fsGroupPolicy: File\n", 1)
    if "fsGroupPolicy: File" not in documents[index]:
        raise ValueError("CSI ownership overlay could not be rendered.")
    return "\n---".join(documents)


def download(entry):
    try:
        response = urllib.request.urlopen(entry["url"], timeout=30)
    except urllib.error.HTTPError as error:
        if error.code != 618:
            raise
        error.close()
        response = urllib.request.urlopen(entry["url"] + "?fresh=" + str(time.time_ns()), timeout=30)
    with response:
        archive = response.read()
    if hashlib.sha256(archive).hexdigest() != entry["sha256"]:
        raise ValueError("Upstream chart checksum mismatch")
    return archive


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--helm", default="helm")
    parser.add_argument("--vpc-id", required=True)
    parser.add_argument("--output", type=Path, required=True, help="Ignored local render directory")
    args = parser.parse_args()
    if not args.vpc_id.startswith("vpc-"):
        parser.error("Supply the reviewed QA VPC ID or a synthetic fixture.")
    args.output.mkdir(parents=True, exist_ok=True)
    for name, entry in json.loads((ROOT / "controllers.json").read_text()).items():
        values = dict(entry["values"])
        if name == "load-balancer":
            values["vpcId"] = args.vpc_id
        with tempfile.TemporaryDirectory() as directory:
            chart = Path(directory) / (name + ".tgz")
            config = Path(directory) / "values.json"
            chart.write_bytes(download(entry))
            config.write_text(json.dumps(values))
            rendered = subprocess.run([args.helm, "template", name, str(chart), "--namespace", "kube-system",
                                       "--kube-version", "1.35.0", "--include-crds", "--values", str(config)],
                                      check=True, capture_output=True, text=True).stdout
        if name == "secrets":
            rendered = csi_permissions(rendered)
        (args.output / (name + ".yaml")).write_text(rendered)
        print(f"Verified and rendered {name} {entry['version']}")


if __name__ == "__main__":
    main()
