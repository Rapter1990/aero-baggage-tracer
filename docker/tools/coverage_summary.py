"""Prints the JaCoCo coverage of every module as a Markdown table, for the CI job summary.

    python3 docker/tools/coverage_summary.py >> "$GITHUB_STEP_SUMMARY"

It only reports. The build fails below the threshold through each module's jacoco:check, and the
table leaves out the same classes as that check, so the two agree.
"""
import csv
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]


def excluded(pom):
    """The classes the module's pom.xml leaves out of its gate, as dotted names."""
    if not pom.exists():
        return set()
    paths = re.findall(r"<exclude>([\w/$]+)\.class</exclude>", pom.read_text(encoding="utf-8"))
    return {path.replace("/", ".") for path in paths}


def counts(report, left_out):
    totals = dict.fromkeys(("LINE_MISSED", "LINE_COVERED", "BRANCH_MISSED", "BRANCH_COVERED"), 0)
    with report.open(encoding="utf-8", newline="") as handle:
        for row in csv.DictReader(handle):
            if f"{row['PACKAGE']}.{row['CLASS']}" in left_out:
                continue
            for column in totals:
                totals[column] += int(row[column])
    return totals


def percent(totals, counter):
    covered = totals[f"{counter}_COVERED"]
    all_ = covered + totals[f"{counter}_MISSED"]
    return f"{100 * covered / all_:.1f} %" if all_ else "n/a"


def row(name, totals):
    return f"| {name} | {percent(totals, 'LINE')} | {percent(totals, 'BRANCH')} |"


def table(root):
    reports = sorted(root.glob("*/target/site/jacoco/jacoco.csv"))
    if not reports:
        return "### Coverage\nNo JaCoCo report was written."
    lines = ["### Coverage", "| Module | Lines | Branches |", "|---|---:|---:|"]
    total = {}
    for report in reports:
        name = report.relative_to(root).parts[0]
        module = counts(report, excluded(root / name / "pom.xml"))
        lines.append(row(name, module))
        total = {key: total.get(key, 0) + value for key, value in module.items()}
    lines.append(row("**Total**", total))
    return "\n".join(lines)


if __name__ == "__main__":
    print(table(Path(sys.argv[1]) if len(sys.argv) > 1 else ROOT))
