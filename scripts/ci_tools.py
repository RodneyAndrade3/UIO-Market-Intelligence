"""Install checksum-verified CI tools; no package manager or cloud credentials."""

import hashlib
import io
import os
from pathlib import Path
import platform
import tarfile
import time
import urllib.error
import urllib.request
import zipfile


TOOLS = {
    "kubeconform": (
        "https://github.com/yannh/kubeconform/releases/download/v0.7.0/",
        {
            "Linux": ("kubeconform-linux-amd64.tar.gz", "c31518ddd122663b3f3aa874cfe8178cb0988de944f29c74a0b9260920d115d3"),
            "Windows": ("kubeconform-windows-amd64.zip", "9cb75551d81c909c2241ab383ced2be68363b5bfb15fd989badcc5a63bea5d7e"),
        },
    ),
    "actionlint": (
        "https://github.com/rhysd/actionlint/releases/download/v1.7.11/",
        {
            "Linux": ("actionlint_1.7.11_linux_amd64.tar.gz", "900919a84f2229bac68ca9cd4103ea297abc35e9689ebb842c6e34a3d1b01b0a"),
            "Windows": ("actionlint_1.7.11_windows_amd64.zip", "5414b7124a91f4b5abee62e5c9d84802237734f8d15b9b7032732a32c3ebffa3"),
        },
    ),
    "gitleaks": (
        "https://github.com/gitleaks/gitleaks/releases/download/v8.30.0/",
        {
            "Linux": ("gitleaks_8.30.0_linux_x64.tar.gz", "79a3ab579b53f71efd634f3aaf7e04a0fa0cf206b7ed434638d1547a2470a66e"),
            "Windows": ("gitleaks_8.30.0_windows_x64.zip", "54fe94f644b832dd08e8c3a5915efb3bfa862386d59fb27ca0792cb687a83573"),
        },
    ),
}


def main():
    if platform.machine().lower() not in ("amd64", "x86_64"):
        raise SystemExit("CI tools currently support x64 Linux/Windows only")
    destination = Path(".local/tools").resolve()
    destination.mkdir(parents=True, exist_ok=True)
    for tool, (base_url, assets) in TOOLS.items():
        filename, checksum = assets[platform.system()]
        url = base_url + filename
        try:
            download = urllib.request.urlopen(url, timeout=60)
        except urllib.error.HTTPError as error:
            if error.code != 618:
                raise
            # GitHub returned an expired signed release redirect. Fetch a fresh one.
            error.close()
            download = urllib.request.urlopen(f"{url}?download={time.time_ns()}", timeout=60)
        with download as response:
            data = response.read()
        if hashlib.sha256(data).hexdigest() != checksum:
            raise SystemExit(f"Checksum mismatch: {tool}")
        executable = tool + (".exe" if platform.system() == "Windows" else "")
        if filename.endswith(".zip"):
            with zipfile.ZipFile(io.BytesIO(data)) as archive:
                binary = archive.read(executable)
        else:
            with tarfile.open(fileobj=io.BytesIO(data), mode="r:gz") as archive:
                binary = archive.extractfile(executable).read()
        path = destination / executable
        path.write_bytes(binary)
        path.chmod(0o755)
        print(f"Installed checksum-verified {tool}: {path}")
    if os.environ.get("GITHUB_PATH"):
        with open(os.environ["GITHUB_PATH"], "a", encoding="utf-8") as output:
            output.write(str(destination) + "\n")


if __name__ == "__main__":
    main()
