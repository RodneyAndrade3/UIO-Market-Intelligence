"""Prepare Java, web and Python coverage for QA. This script never invokes a scanner."""
import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET

from ci_jacoco import declaration_only, read_report
import jacoco_runner
from test_geography import gradle

ROOT = Path(__file__).resolve().parents[1]
OUTPUT = ROOT / ".local/sonar"


def tracked(pattern):
    files = subprocess.check_output(["git", "ls-files", "-z", "--", pattern], cwd=ROOT).decode("utf-8")
    return {path for path in files.split("\0") if path}


def validate_java(project):
    classes = project / "build/classes/java/main"
    files, totals = read_report(project / "build/reports/jacoco/jacoco.xml")
    if not totals.covered_lines or not files:
        raise ValueError(f"No Java line coverage for {project.name}")
    sources = project / "src/main/java"
    for path in sources.rglob("*.java"):
        if path.relative_to(sources).as_posix() not in files and not declaration_only(path):
            raise ValueError(f"Missing JaCoCo source for {project.name}: {path.name}")
    if not any((project / "build/classes/java/test").rglob("*.class")):
        raise ValueError(f"Missing test bytecode for {project.name}")
    for name, lines in files.items():
        if not lines:
            continue
        if not (sources / name).is_file():
            raise ValueError(f"Unknown JaCoCo source in {project.name}: {name}")
        binary = (classes / name).with_suffix(".class")
        with binary.open("rb") as stream:
            if stream.read(4) != b"\xca\xfe\xba\xbe":
                raise ValueError(f"Invalid Java bytecode for {project.name}: {name}")


def java(work):
    projects = sorted(path for path in (ROOT / "services").iterdir() if path.is_dir())
    if not projects:
        raise ValueError("No Java services found")
    for project in projects:
        if not (project / "build.gradle").is_file():
            raise ValueError(f"Missing Gradle build for {project.name}")
        # Use a private init script for this invocation. Leave the runner's global Gradle settings untouched.
        init = work / f"{project.name}.gradle"
        data = work / project.name
        jacoco_runner.prepare(project, data, init)
        gradle(project.name, "--init-script", str(init), "test")
        jacoco_runner.report(project, data, init)
        validate_java(project)


def normalize_lcov(web, source, destination):
    entries = source.read_text(encoding="utf-8").splitlines()
    reported = set()
    for index, line in enumerate(entries):
        if line.startswith("SF:"):
            local = (web / line[3:]).resolve()
            relative = local.relative_to(web)
            if not local.is_file() or not relative.is_relative_to("src"):
                raise ValueError("Invalid web coverage source")
            reported.add(relative)
            entries[index] = "SF:clients/web/" + relative.as_posix()
    expected = {path.relative_to(web) for path in (web / "src").rglob("*")
                if path.suffix in (".js", ".jsx") and not path.stem.endswith(".test") and path.name != "testSetup.js"}
    if not expected or expected - reported or not any(line.startswith("LH:") and int(line[3:]) > 0 for line in entries):
        raise ValueError(f"Missing web coverage for {len(expected - reported)} sources or no executed lines")
    destination.parent.mkdir(parents=True, exist_ok=True)
    destination.write_text("\n".join(entries) + "\n", encoding="utf-8")


def web(work):
    # Install the matching V8 provider in an isolated copy, preserving the checked-in package and lock files.
    project = work / "web"
    for path in tracked("clients/web/"):
        target = project / Path(path).relative_to("clients/web")
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(ROOT / path, target)
    lock = json.loads((project / "package-lock.json").read_text(encoding="utf-8"))
    version = lock["packages"]["node_modules/vitest"]["version"]

    def npm(*args):
        subprocess.run(["npm.cmd" if os.name == "nt" else "npm", *args], cwd=project, check=True)

    npm("ci", "--no-audit", "--no-fund")
    npm("install", "--no-audit", "--no-fund", "--no-save", f"@vitest/coverage-v8@{version}")
    for package in ("vitest", "@vitest/coverage-v8"):
        installed = project / "node_modules" / package / "package.json"
        if json.loads(installed.read_text(encoding="utf-8"))["version"] != version:
            raise ValueError("Vitest and V8 coverage must match the lockfile")
    npm("test", "--", "--coverage.enabled", "--coverage.provider=v8", "--coverage.reporter=lcovonly",
        "--coverage.include=src/**/*.{js,jsx}", "--coverage.exclude=src/**/*.test.{js,jsx}",
        "--coverage.exclude=src/testSetup.js")
    normalize_lcov(project, project / "coverage/lcov.info", OUTPUT / "web/lcov.info")


def python_suites(sources):
    # A staged QA branch can contain the baseline before any expansion probes.
    # Always run the baseline and require an offline suite for every installed probe.
    scripts = {Path(name).name for name in sources if Path(name).parent == Path("scripts")}
    offline = {name for name in scripts if name.startswith("test_") and name.endswith("_qa_offline.py")}
    required = {name[:-3] + "_offline.py" for name in scripts
                if name.startswith("test_") and name.endswith("_qa.py")}
    if required - offline:
        raise ValueError("Missing offline QA tests: " + ", ".join(sorted(required - offline)))
    yield "scripts", "ci_*_test.py"
    yield "infra/terraform/qa", "test_qa*acceptance.py"
    for name in sorted(offline):
        yield "scripts", name
    yield "infra/terraform/qa", "test_qa_release_*.py"


def python(work):
    sources = tracked("*.py")
    # Include unimported scripts, even in directories without __init__.py. Paths stay relative to the checkout.
    config = work / "coverage.ini"
    config.write_text("[run]\nsource = .\nrelative_files = True\nbranch = True\n"
                      "[report]\ninclude_namespace_packages = True\ninclude =\n    "
                      + "\n    ".join(sorted(sources)) + "\n", encoding="utf-8")
    env = dict(os.environ, COVERAGE_FILE=str(work / ".coverage"), COVERAGE_RCFILE=str(config))

    def coverage(*args):
        subprocess.run([sys.executable, "-m", "coverage", *args], cwd=ROOT, env=env, check=True)

    for directory, pattern in python_suites(sources):
        coverage("run", "--append", "-m", "unittest", "discover", "-s", directory, "-p", pattern)
    xml = work / "coverage.xml"
    coverage("xml", "-o", str(xml))
    root = ET.parse(xml).getroot()
    reported = {node.attrib["filename"] for node in root.iter("class")}
    if not sources or reported != sources or int(root.attrib["lines-covered"]) <= 0:
        raise ValueError(f"Invalid Python coverage, {len(sources - reported)} tracked paths missing")
    destination = OUTPUT / "python/coverage.xml"
    destination.parent.mkdir(parents=True, exist_ok=True)
    # The scan runs in a fresh checkout. Keep one portable source root even if coverage.py also adds an empty one.
    roots = root.find("sources")
    roots.clear()
    ET.SubElement(roots, "source").text = "."
    ET.ElementTree(root).write(destination, encoding="utf-8", xml_declaration=True)


def main():
    tasks = {"java": java, "web": web, "python": python}
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("component", choices=(*tasks, "all"), default="all", nargs="?")
    component = parser.parse_args().component
    OUTPUT.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=os.environ.get("RUNNER_TEMP") or OUTPUT) as folder:
        for name, prepare in tasks.items():
            if component in ("all", name):
                prepare(Path(folder).resolve())


if __name__ == "__main__":
    main()
