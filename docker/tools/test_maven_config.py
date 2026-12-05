"""Maven Central answers some downloads with HTTP 429 on shared CI runners; Maven retries only 503 by default.

    python -m unittest discover -s docker/tools -p "test_*.py"
"""

import unittest
from pathlib import Path

CONFIG = Path(__file__).resolve().parents[2] / ".mvn" / "maven.config"


class MavenConfigTest(unittest.TestCase):
    def properties(self):
        lines = CONFIG.read_text(encoding="utf-8").split()
        return dict(line[2:].split("=", 1) for line in lines if line.startswith("-D"))

    # Maven 3.9 (resolver 1.9, the CI runner) reads aether.connector.http.*; Maven 3.10 (resolver 2.0, the
    # maven:3 Docker image) reads aether.transport.http.* and ignores the first. Both must be set.
    PREFIXES = ("aether.connector.http.retryHandler.", "aether.transport.http.retryHandler.")

    def test_downloads_are_retried_on_429_as_well_as_503_for_both_resolvers(self):
        properties = self.properties()
        for prefix in self.PREFIXES:
            retried = properties[prefix + "serviceUnavailable"].split(",")
            self.assertIn("429", retried, prefix)
            self.assertIn("503", retried, prefix)

    def test_there_are_several_retries_with_a_back_off_for_both_resolvers(self):
        properties = self.properties()
        for prefix in self.PREFIXES:
            self.assertGreaterEqual(int(properties[prefix + "count"]), 4, prefix)
            self.assertGreater(int(properties[prefix + "interval"]), 0, prefix)
            self.assertGreaterEqual(
                int(properties[prefix + "intervalMax"]), int(properties[prefix + "interval"]), prefix
            )

    def test_the_image_builds_get_the_file(self):
        root = CONFIG.parents[1]
        ignored = (root / ".dockerignore").read_text(encoding="utf-8").split()
        self.assertNotIn(".mvn", ignored)


if __name__ == "__main__":
    unittest.main()
