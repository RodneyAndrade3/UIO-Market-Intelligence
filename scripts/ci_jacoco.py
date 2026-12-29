"""Publish JaCoCo line and branch coverage and gate changed Java code on pull requests."""
import argparse
from dataclasses import dataclass
import os
from pathlib import Path
import re
import subprocess
import xml.etree.ElementTree as ET


class CoverageError(ValueError):
    """A safe explanation to include in the workflow summary."""


@dataclass
class Coverage:
    lines: int = 0
    covered_lines: int = 0
    branches: int = 0
    covered_branches: int = 0

    def add(self, line):
        self.lines += 1
        self.covered_lines += line[0]
        self.branches += line[1]
        self.covered_branches += line[2]

    def passes(self):
        # Compare exact counts. A zero denominator has no executable changes to gate.
        return self.covered_lines * 100 >= self.lines * 80 and self.covered_branches * 100 >= self.branches * 70

    def row(self, label):
        def cell(hits, total):
            return f"{hits}/{total} ({100 * hits / total:.2f}%)" if total else "N/A"

        return f"| {label} | {cell(self.covered_lines, self.lines)} | {cell(self.covered_branches, self.branches)} |"


def read_report(report):
    root = ET.parse(report).getroot()
    total = Coverage()
    files = {}
    for package in root.findall("package"):
        for source in package.findall("sourcefile"):
            path = (package.attrib["name"] + "/" + source.attrib["name"]).lstrip("/")
            if path in files:
                raise CoverageError("Duplicate JaCoCo source file")
            files[path] = {}
            for node in source.findall("line"):
                nr, mi, ci, mb, cb = (int(node.attrib[key]) for key in ("nr", "mi", "ci", "mb", "cb"))
                if nr <= 0 or min(mi, ci, mb, cb) < 0 or nr in files[path] or (mi + ci == 0 and mb + cb):
                    raise CoverageError("Invalid JaCoCo line")
                if mi + ci:
                    # JaCoCo considers a partially executed line covered.
                    files[path][nr] = (int(ci > 0), mb + cb, cb)
                    total.add(files[path][nr])
    if root.tag != "report" or not total.lines:
        raise CoverageError("Missing executable JaCoCo source lines")
    for kind, count, hits in (("LINE", total.lines, total.covered_lines),
                              ("BRANCH", total.branches, total.covered_branches)):
        counter = root.find(f"counter[@type='{kind}']")
        if counter is not None and (int(counter.attrib["missed"]), int(counter.attrib["covered"])) != (count - hits, hits):
            raise CoverageError("JaCoCo totals disagree with source lines")
    return files, total


def changed_lines(source, base):
    if not re.fullmatch("[a-f0-9]{40}", base):
        raise CoverageError("Expected a full pull request base commit")
    prefix = source.as_posix()
    diff = subprocess.run([
        "git", "-c", "core.quotePath=false", "diff", "--no-color", "--no-ext-diff", "--no-textconv",
        "--no-prefix", "--find-renames", "--diff-filter=ACMR", "--relative=" + prefix, "-U0",
        "--inter-hunk-context=0", base, "HEAD", "--", f":(glob){prefix}/**/*.java",
    ], check=True, capture_output=True, encoding="utf-8").stdout
    result = {}
    sections = re.split(r"(?m)^diff --git .+\n", diff)
    if sections[0]:
        raise CoverageError("Invalid Git diff")
    for section in sections[1:]:
        header, *hunks = re.split(r"(?m)^@@ ", section)
        if not hunks:
            # Pure renames and mode changes introduce no lines.
            if (header.startswith("similarity index 100%\nrename from ")
                    or re.fullmatch(r"old mode \d+\nnew mode \d+\n", header)):
                continue
            raise CoverageError("Missing Java diff hunks")
        new = re.search(r"(?m)^\+\+\+ (.+?\.java)\t?$", header)
        if not new or Path(new[1]).is_absolute() or ".." in Path(new[1]).parts:
            raise CoverageError("Invalid Java diff path")
        for hunk in hunks:
            match = re.match(r"-\d+(?:,\d+)? \+(\d+)(?:,(\d+))? @@", hunk)
            if not match or int(match[2] or 1) != sum(line.startswith("+") for line in hunk.split("\n")):
                raise CoverageError("Invalid Java diff hunk")
            start, count = int(match[1]), int(match[2] or 1)
            if count and not start:
                raise CoverageError("Invalid new line number")
            if count:
                result.setdefault(new[1], set()).update(range(start, start + count))
    return result


def declaration_only(path):
    # Do not exempt default methods, initializers or nested classes in an interface.
    text = path.read_text(encoding="utf-8")
    # A Unicode escape may expand into Java syntax before comments are removed.
    if r"\u" in text:
        return False
    text = re.sub(r'(?s)"(?:\\.|[^"\\])*"|/\*.*?\*/|//[^\n]*',
                  lambda token: '""' if token[0].startswith('"') else "", text)
    if path.name == "package-info.java":
        return not re.search(r"[{}]|\b(class|interface|record|enum)\b", text)
    return bool(re.fullmatch(r"[^{}]*\binterface\s+\w+[^{};]*\{[^{}=]*\}\s*", text))


def changed_coverage(source, files, changes):
    coverage = Coverage()
    for path, numbers in changes.items():
        lines = files.get(path)
        if not lines:
            if declaration_only(source / path):
                continue
            raise CoverageError("Changed Java source missing from JaCoCo")
        for nr in numbers:
            if nr in lines:
                coverage.add(lines[nr])
    return coverage


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("service")
    service = parser.parse_args(argv).service
    if not re.fullmatch(r"[a-z][a-z0-9-]*", service):
        parser.error("Invalid service name")
    project = Path("services") / service
    source = project / "src/main/java"
    rows = [f"### JaCoCo coverage for `{service}`", ""]
    passed = False
    try:
        files, total = read_report(project / "build/reports/jacoco/jacoco.xml")
        rows.extend(["| Scope | Lines | Branches |", "| --- | ---: | ---: |", total.row("Total")])
        base = os.getenv("JACOCO_BASE_SHA")
        event = os.getenv("GITHUB_EVENT_NAME")
        if event in ("pull_request", "pull_request_target") or (base and event != "push"):
            changes = changed_lines(source, base or "")
            changed = changed_coverage(source, files, changes)
            passed = changed.passes()
            rows.extend([changed.row("Changed executable code"), "",
                         "Changed code requires 80% line coverage and 70% branch coverage. N/A means no applicable code.",
                         "**Passed**" if passed else "**Failed**"])
        else:
            passed = True
            rows.extend(["", "Totals only. No pull request comparison."])
    except (OSError, ValueError, KeyError, ET.ParseError, subprocess.CalledProcessError) as error:
        detail = str(error) if isinstance(error, CoverageError) else type(error).__name__
        rows.extend(["", f"**Failed** — could not verify JaCoCo evidence or the Git comparison ({detail})."])
    markdown = "\n".join(rows) + "\n"
    print(markdown)
    if os.getenv("GITHUB_STEP_SUMMARY"):
        with Path(os.environ["GITHUB_STEP_SUMMARY"]).open("a", encoding="utf-8") as summary:
            summary.write(markdown + "\n")
    return 0 if passed else 1


if __name__ == "__main__":
    raise SystemExit(main())
