"""The parent POM pins the libraries whose HIGH or CRITICAL CVEs the CI scans reported (standard library only).

    python -m unittest discover -s docker/tools -p "test_*.py"

Each entry is the first fixed version Trivy named. A pin that drops below it, or is removed, would
make the `images` job fail again on a clean checkout, so it is caught here first.
"""

import re
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
NS = {"m": "http://maven.apache.org/POM/4.0.0"}

# (groupId, artifactId): first fixed version
FIXED = {
    ("org.apache.tomcat.embed", "tomcat-embed-core"): "11.0.29",
    ("org.apache.tomcat.embed", "tomcat-embed-el"): "11.0.29",
    ("org.apache.tomcat.embed", "tomcat-embed-websocket"): "11.0.29",
    ("org.apache.kafka", "kafka-clients"): "4.2.2",
    ("org.apache.kafka", "kafka-streams"): "4.2.2",
    ("org.apache.kafka", "kafka-streams-test-utils"): "4.2.2",
    ("org.apache.httpcomponents.client5", "httpclient5"): "5.6.4",
    ("org.apache.httpcomponents.core5", "httpcore5"): "5.4.3",
    ("org.apache.httpcomponents.core5", "httpcore5-h2"): "5.4.3",
    ("at.yawk.lz4", "lz4-java"): "1.11.4",
    ("org.xerial.snappy", "snappy-java"): "1.1.10.9",
    ("com.google.guava", "guava"): "33.7.2",
}


def numbers(version):
    return tuple(int(part) for part in re.findall(r"\d+", version.split("-")[0]))


class DependencyPinsTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        root = ET.parse(ROOT / "pom.xml").getroot()
        cls.properties = {
            element.tag.split("}")[1]: (element.text or "").strip()
            for element in root.find("m:properties", NS)
        }
        cls.managed = {}
        for dep in root.findall("m:dependencyManagement/m:dependencies/m:dependency", NS):
            key = (dep.find("m:groupId", NS).text, dep.find("m:artifactId", NS).text)
            version = dep.find("m:version", NS)
            if version is not None:
                cls.managed[key] = version.text.strip()

    def resolve(self, value):
        match = re.fullmatch(r"\$\{(.+)\}", value)
        return self.properties[match.group(1)] if match else value

    def test_every_vulnerable_library_is_managed_at_or_above_its_fix(self):
        for key, fixed in FIXED.items():
            self.assertIn(key, self.managed, f"{key} is not pinned in the parent POM")
            version = self.resolve(self.managed[key])
            self.assertGreaterEqual(numbers(version), numbers(fixed), f"{key}: {version} < {fixed}")

    def test_guava_stays_the_jre_flavour(self):
        self.assertTrue(self.resolve(self.managed[("com.google.guava", "guava")]).endswith("-jre"))


if __name__ == "__main__":
    unittest.main()
