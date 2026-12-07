"""Every business rule (BR-xx) and acceptance scenario (AT-xx) names an automated test (backlog #21).

Run: python -m unittest discover -s docker/tools -p "test_*.py"
"""
import pathlib
import re
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]
REQUIREMENTS = ROOT / "docs" / "requirements"

JAVA_TESTS = {p: p.read_text(encoding="utf-8") for p in ROOT.glob("*/src/test/java/**/*.java")}
PYTHON_TESTS = {
    p: p.read_text(encoding="utf-8")
    for p in (ROOT / "docker" / "tools").glob("test_*.py")
    if p.name != "test_traceability.py"
}


def declared_ids(file_name):
    text = (REQUIREMENTS / file_name).read_text(encoding="utf-8")
    return re.findall(r"^\| ((?:AT|BR)-\d\d) +\|", text, re.MULTILINE)


def tagged_ids():
    """Ids that start a JUnit @DisplayName, or are part of a Python test name (test_AT_23_...)."""
    ids = set()
    for source in JAVA_TESTS.values():
        ids.update(re.findall(r'@DisplayName\(\s*"((?:AT|BR)-\d\d)\b', source))
    for source in PYTHON_TESTS.values():
        ids.update(f"{kind}-{number}" for kind, number in re.findall(r"def test_(AT|BR)_(\d\d)_", source))
    return ids


def traceability_rows():
    text = (REQUIREMENTS / "TRACEABILITY.md").read_text(encoding="utf-8")
    rows = {}
    for line in text.splitlines():
        match = re.match(r"\| ((?:AT|BR)-\d\d) \|[^|]*\|(.*)\|$", line)
        if match:
            rows[match.group(1)] = match.group(2).strip()
    return rows


class TraceabilityTest(unittest.TestCase):
    ids = declared_ids("BUSINESS_RULES.md") + declared_ids("ACCEPTANCE_TESTS.md")

    def test_requirement_documents_are_read(self):
        self.assertEqual(8 + 24, len(self.ids))

    def test_every_rule_and_scenario_has_a_test_named_after_it(self):
        self.assertEqual([], sorted(set(self.ids) - tagged_ids()))

    def test_every_rule_and_scenario_has_a_filled_traceability_row(self):
        rows = traceability_rows()
        unfilled = [i for i in self.ids if not rows.get(i) or "not tagged" in rows[i]]
        self.assertEqual([], unfilled)

    def test_the_traceability_table_names_only_tests_that_exist(self):
        known = {p.stem for p in JAVA_TESTS}
        for source in PYTHON_TESTS.values():
            known.update(re.findall(r"^class (\w+Test)\b", source, re.MULTILINE))
        named = {name for row in traceability_rows().values() for name in re.findall(r"`(\w+Test)`", row)}
        self.assertEqual([], sorted(named - known))


if __name__ == "__main__":
    unittest.main()
