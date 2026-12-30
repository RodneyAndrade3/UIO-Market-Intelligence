"""Collect per-service JaCoCo data without changing Gradle dependencies or strict locks."""

import argparse
import hashlib
from http.client import HTTPException
import os
from pathlib import Path
import re
import shutil
import subprocess
import time
from urllib.request import urlopen
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
TEMPLATE = Path(__file__).with_name("jacoco.init.gradle")
VERSION = "0.8.14"
TOOLS = {
    "agent": ("runtime", "3fb76eea65f81bd9415202bab34b6571728841dff1ab8e6bbe81adc2e299face"),
    "cli": ("nodeps", "811c7f8c6b358c5d68a8973cfa867f6892be7a671b697a4b13c4b447e6daf75c"),
}


def verify(tool, data):
    if hashlib.sha256(data).hexdigest() != TOOLS[tool][1]:
        raise ValueError(f"JaCoCo {tool} SHA-256 mismatch")


def download(tool):
    artifact = "org.jacoco." + tool
    filename = f"{artifact}-{VERSION}-{TOOLS[tool][0]}.jar"
    url = f"https://repo.maven.apache.org/maven2/org/jacoco/{artifact}/{VERSION}/{filename}"
    for attempt in range(3):
        try:
            with urlopen(url, timeout=45) as response:
                data = response.read(2 * 1024 * 1024)
            verify(tool, data)
            return data
        except (OSError, HTTPException):
            if attempt == 2:
                raise
            time.sleep(5 * (attempt + 1))


def prepare(project, work, init):
    # Never merge a previous job's execution data or override an existing init script.
    work.mkdir()
    for tool in TOOLS:
        (work / f"{tool}.jar").write_bytes(download(tool))
    script = TEMPLATE.read_text(encoding="utf-8").replace("@PROJECT@", project.as_uri())
    script = script.replace("@WORK@", work.as_uri()).replace("@AGENT_SHA256@", TOOLS["agent"][1])
    init.parent.mkdir(parents=True, exist_ok=True)
    with init.open("x", encoding="utf-8") as output:
        output.write(script)
    (work / "installed").write_text(hashlib.sha256(init.read_bytes()).hexdigest(), encoding="ascii")


def report(project, work, init):
    if hashlib.sha256(init.read_bytes()).hexdigest() != (work / "installed").read_text(encoding="ascii"):
        raise ValueError("The temporary JaCoCo init script has changed")
    init.unlink()
    executions = sorted(work.glob("*.exec"))
    if not executions or any(not path.stat().st_size for path in executions):
        raise ValueError("Missing or empty JaCoCo execution data")
    compiled = project / "build/classes/java/main"
    classes = work / "classes"
    # Filter report inputs, never the build tree. Include Flyway Java migrations.
    for path in compiled.rglob("*.class"):
        relative = path.relative_to(compiled)
        if not relative.is_relative_to("ec/uio/contracts"):
            target = classes / relative
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(path, target)
    if not classes.is_dir():
        raise ValueError("Missing handwritten service classes")
    cli = work / "cli.jar"
    verify("cli", cli.read_bytes())
    output = work / "report"
    output.mkdir()
    xml = output / "jacoco.xml"
    subprocess.run(["java", "-jar", cli, "report", *executions, "--classfiles", classes,
                    "--sourcefiles", project / "src/main/java", "--name", project.name,
                    "--html", output / "html", "--xml", xml], check=True, timeout=180)
    if not (output / "html/index.html").stat().st_size or not xml.stat().st_size:
        raise ValueError("Missing JaCoCo reports")
    lines = ET.parse(xml).find("./counter[@type='LINE']")
    if lines is None or int(lines.get("covered", "0")) <= 0:
        raise ValueError("No service lines were covered")
    shutil.copytree(output, project / "build/reports/jacoco", dirs_exist_ok=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("prepare", "report"))
    parser.add_argument("service")
    args = parser.parse_args()
    project = ROOT / "services" / args.service
    if not re.fullmatch("[a-z][a-z0-9-]*", args.service) or not (project / "build.gradle").is_file():
        parser.error("Expected a Java service directory name")
    if not os.environ.get("RUNNER_TEMP"):
        parser.error("RUNNER_TEMP is required")
    gradle = Path(os.environ.get("GRADLE_USER_HOME") or Path.home() / ".gradle")
    name = "uio-jacoco-" + args.service
    work = Path(os.environ["RUNNER_TEMP"]).resolve() / name
    init = gradle / "init.d" / f"{name}.gradle"
    if args.action == "prepare":
        prepare(project, work, init)
    else:
        report(project, work, init)


if __name__ == "__main__":
    main()
