"""The coverage table of the CI job summary (backlog #21).

Run: python -m unittest discover -s docker/tools -p "test_*.py"
"""
import tempfile
import unittest
from pathlib import Path

import coverage_summary

HEADER = (
    "GROUP,PACKAGE,CLASS,INSTRUCTION_MISSED,INSTRUCTION_COVERED,"
    "BRANCH_MISSED,BRANCH_COVERED,LINE_MISSED,LINE_COVERED\n"
)


def report(root, module, *rows):
    folder = Path(root) / module / "target" / "site" / "jacoco"
    folder.mkdir(parents=True)
    (folder / "jacoco.csv").write_text(HEADER + "".join(row + "\n" for row in rows), encoding="utf-8")


class CoverageSummaryTest(unittest.TestCase):
    def test_sums_the_classes_of_each_module_and_totals_them(self):
        with tempfile.TemporaryDirectory() as root:
            report(root, "b-service", "b,p,One,0,0,1,3,10,30", "b,p,Two,0,0,0,0,0,10")
            report(root, "a-module", "a,p,One,0,0,0,0,5,15")

            lines = coverage_summary.table(Path(root)).splitlines()

        self.assertEqual("| a-module | 75.0 % | n/a |", lines[3])
        self.assertEqual("| b-service | 80.0 % | 75.0 % |", lines[4])
        self.assertEqual("| **Total** | 78.6 % | 75.0 % |", lines[5])

    def test_leaves_out_the_classes_the_modules_gate_leaves_out(self):
        with tempfile.TemporaryDirectory() as root:
            report(root, "a-service", "a,com.a,AApplication,0,0,0,0,2,1", "a,com.a,Rule,0,0,0,0,0,4")
            (Path(root) / "a-service" / "pom.xml").write_text(
                "<exclude>org.hibernate:*</exclude>\n<exclude>com/a/AApplication.class</exclude>\n",
                encoding="utf-8",
            )

            lines = coverage_summary.table(Path(root)).splitlines()

        self.assertEqual("| a-service | 100.0 % | n/a |", lines[3])

    def test_says_so_when_there_is_no_report(self):
        with tempfile.TemporaryDirectory() as root:
            self.assertIn("No JaCoCo report", coverage_summary.table(Path(root)))


if __name__ == "__main__":
    unittest.main()
