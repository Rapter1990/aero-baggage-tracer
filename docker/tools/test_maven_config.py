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

    def test_downloads_are_retried_on_429_as_well_as_503(self):
        retried = self.properties()["aether.connector.http.retryHandler.serviceUnavailable"].split(",")
        self.assertIn("429", retried)
        self.assertIn("503", retried)

    def test_there_are_several_retries_with_a_back_off(self):
        properties = self.properties()
        self.assertGreaterEqual(int(properties["aether.connector.http.retryHandler.count"]), 4)
        self.assertGreater(int(properties["aether.connector.http.retryHandler.interval"]), 0)
        self.assertGreaterEqual(
            int(properties["aether.connector.http.retryHandler.intervalMax"]),
            int(properties["aether.connector.http.retryHandler.interval"]),
        )

    def test_the_image_builds_get_the_file(self):
        root = CONFIG.parents[1]
        ignored = (root / ".dockerignore").read_text(encoding="utf-8").split()
        self.assertNotIn(".mvn", ignored)


if __name__ == "__main__":
    unittest.main()
