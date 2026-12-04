"""Structure tests of the GitHub Actions workflows (standard library only).

    python -m unittest discover -s docker/tools -p "test_*.py"

The workflows cannot run here, so these tests read them as text and prove the rules that matter:
nothing is published or deployed unless the quality gate passed (AT-23), and a failed smoke test
rolls back (AT-24). The parser is deliberately small: it knows the two-space layout used in
.github/workflows and nothing more.
"""

import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
WORKFLOWS = ROOT / ".github" / "workflows"


def read(name):
    return (WORKFLOWS / name).read_text(encoding="utf-8")


def jobs(text):
    """Maps each job name (a two-space key under `jobs:`) to its block of text."""
    match = re.search(r"^jobs:\s*$", text, re.M)
    assert match, "no jobs: section"
    blocks, name = {}, None
    for line in text[match.end():].splitlines():
        key = re.match(r"^  ([A-Za-z0-9_-]+):\s*$", line)
        if key:
            name = key.group(1)
            blocks[name] = []
        elif name is not None:
            blocks[name].append(line)
    return {job: "\n".join(lines) for job, lines in blocks.items()}


def needs(block):
    inline = re.search(r"^    needs:\s*\[(.*?)\]\s*$", block, re.M)
    if inline:
        return {item.strip() for item in inline.group(1).split(",") if item.strip()}
    single = re.search(r"^    needs:\s*([A-Za-z0-9_-]+)\s*$", block, re.M)
    if single:
        return {single.group(1)}
    listed = re.search(r"^    needs:\s*\n((?:      - .*\n?)+)", block, re.M)
    if listed:
        return {line.strip()[2:].strip() for line in listed.group(1).splitlines()}
    return set()


def ancestors(all_jobs, name, seen=None):
    seen = set() if seen is None else seen
    for parent in needs(all_jobs[name]):
        if parent not in seen:
            seen.add(parent)
            if parent in all_jobs:
                ancestors(all_jobs, parent, seen)
    return seen


class CiWorkflowTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.text = read("ci.yml")
        cls.jobs = jobs(cls.text)

    def test_is_reusable_and_runs_on_pull_requests(self):
        self.assertIn("workflow_call:", self.text)
        self.assertIn("simulate_gate_failure", self.text)
        pr = read("pr.yml")
        self.assertIn("pull_request:", pr)
        self.assertIn("./.github/workflows/ci.yml", pr)

    def test_never_uses_pull_request_target(self):
        for name in ("ci.yml", "pr.yml", "main.yml"):
            self.assertNotIn("pull_request_target", read(name), name)

    def test_quality_gate_builds_formats_tests_and_waits_for_sonar(self):
        gate = self.jobs["quality-gate"]
        self.assertIn("java-version: 25", gate)
        self.assertIn("spotless:check", gate)
        self.assertIn("verify", gate)
        self.assertIn("sonar-maven-plugin", gate)
        self.assertIn("-Dsonar.qualitygate.wait=true", gate)
        self.assertIn("SONAR_TOKEN", gate)

    def test_the_sonar_token_is_not_visible_to_the_tests(self):
        gate = self.jobs["quality-gate"]
        tests_step = gate.split("Build, unit and integration tests")[1].split("SonarQube analysis")[0]
        self.assertNotIn("SONAR_TOKEN", tests_step)

    def test_quality_gate_fails_closed(self):
        gate = self.jobs["quality-gate"]
        self.assertNotIn("continue-on-error", gate)
        # A missing token must fail the job, not skip the analysis.
        self.assertRegex(gate, r"SONAR_TOKEN.*\n(?:.*\n)*?.*exit 1")

    def test_quality_gate_can_be_made_to_fail_on_purpose(self):
        gate = self.jobs["quality-gate"]
        self.assertIn("inputs.simulate_gate_failure", gate)

    def test_publishes_test_and_coverage_reports(self):
        gate = self.jobs["quality-gate"]
        self.assertIn("upload-artifact", gate)
        self.assertIn("surefire-reports", gate)
        self.assertIn("failsafe-reports", gate)
        self.assertIn("jacoco", gate)
        self.assertIn("GITHUB_STEP_SUMMARY", gate)

    def test_images_are_built_and_scanned_only_after_the_gate(self):
        images = self.jobs["images"]
        self.assertIn("quality-gate", needs(images))
        for service in (
            "api-gateway",
            "identity-service",
            "journey-service",
            "risk-streams-service",
            "recovery-service",
            "capacity-service",
            "search-service",
            "notification-service",
            "discovery-server",
            "config-server",
        ):
            self.assertIn(service, images)
        self.assertIn("trivy", images.lower())
        self.assertIn("exit-code: 1", images)

    def test_dependency_and_secret_scanning(self):
        scan = self.jobs["security-scan"]
        self.assertIn("trivy", scan.lower())
        self.assertIn("vuln", scan)
        self.assertIn("secret", scan)
        self.assertIn("exit-code: 1", scan)
        self.assertIn("dependency-review-action", scan)

    def test_tooling_tests_run(self):
        self.assertIn("unittest discover", self.jobs["tooling-tests"])

    def test_permissions_are_read_only_by_default(self):
        self.assertRegex(self.text, r"(?m)^permissions:\s*\n  contents: read\s*$")
        self.assertNotIn("contents: write", self.text)
        self.assertNotIn("packages: write", self.text)


class MainWorkflowTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.text = read("main.yml")
        cls.jobs = jobs(cls.text)

    def test_runs_on_main_and_by_hand(self):
        self.assertRegex(self.text, r"push:\s*\n\s+branches:\s*\[main\]")
        self.assertIn("workflow_dispatch:", self.text)

    def test_AT_23_nothing_is_published_or_deployed_unless_the_gate_passed(self):
        ci = self.jobs["ci"]
        self.assertIn("./.github/workflows/ci.yml", ci)
        for name in ("publish", "deploy", "release-tag", "promote"):
            self.assertIn("ci", ancestors(self.jobs, name), f"{name} must depend on ci")
            block = self.jobs[name]
            self.assertNotIn("always()", block, f"{name} must not run after a failed gate")
            self.assertNotIn("failure()", block, f"{name} must not run after a failed gate")
            self.assertNotIn("continue-on-error", block)

    def test_a_manual_run_on_another_branch_publishes_nothing(self):
        for name in ("version", "publish", "deploy", "release-tag", "promote"):
            self.assertIn("github.ref == 'refs/heads/main'", self.jobs[name], name)

    def test_release_tags_are_not_reused_by_a_rerun(self):
        self.assertIn("GITHUB_RUN_ATTEMPT", self.jobs["version"])

    def test_the_registry_must_be_ghcr(self):
        self.assertIn("validate_release.py", self.jobs["version"])

    def test_AT_23_deploy_waits_for_the_published_images(self):
        self.assertIn("publish", needs(self.jobs["deploy"]))

    def test_gate_failure_can_be_simulated_from_the_run_dialog(self):
        self.assertIn("simulate_gate_failure", self.text)
        self.assertIn("simulate_gate_failure: ${{ inputs.simulate_gate_failure", self.jobs["ci"])

    def test_versioned_tags_and_configurable_registry(self):
        publish = self.jobs["publish"]
        self.assertIn("vars.REGISTRY", self.text)
        self.assertIn("ghcr.io", self.text)
        self.assertIn("push: true", publish)
        self.assertIn("docker/login-action", publish)
        self.assertIn("aerotrace-${{ matrix.service }}", publish)
        self.assertIn("needs.version.outputs.tag", publish)
        self.assertIn("version", ancestors(self.jobs, "publish"))

    def test_only_the_publish_and_tag_steps_get_write_permissions(self):
        self.assertRegex(self.text, r"(?m)^permissions:\s*\n  contents: read\s*$")
        self.assertIn("packages: write", self.jobs["publish"])
        self.assertNotIn("packages: write", self.jobs["version"])
        self.assertNotIn("packages: write", self.jobs["deploy"])

    def test_AT_24_deploy_smoke_tests_and_rolls_back(self):
        deploy = self.jobs["deploy"]
        self.assertIn("docker/tools/deploy.py", deploy)
        self.assertIn("--previous-tag", deploy)
        self.assertIn("rollback_drill", self.text)
        self.assertIn("--drill", deploy)

    def test_the_release_tag_is_created_only_after_a_good_deploy(self):
        tag = self.jobs["release-tag"]
        self.assertIn("deploy", needs(tag))
        self.assertIn("contents: write", tag)
        self.assertNotIn("checkout", tag)  # no project code runs with the write token
        self.assertNotIn("contents: write", self.jobs["deploy"])
        self.assertIn("persist-credentials: false", self.jobs["deploy"])
        self.assertNotIn("always()", tag)

    def test_latest_moves_only_after_a_good_deploy(self):
        self.assertNotIn(":latest", self.jobs["publish"])
        self.assertNotIn("cache-from", self.jobs["publish"])
        promote = self.jobs["promote"]
        self.assertIn("deploy", needs(promote))
        self.assertIn(":latest", promote)
        self.assertNotIn("always()", promote)

    def test_secrets_come_from_github_secrets_only(self):
        for name in ("ci.yml", "main.yml", "pr.yml"):
            text = read(name)
            self.assertNotRegex(text, r"(?i)(password|token)\s*:\s*['\"]?[A-Za-z0-9_\-]{12,}['\"]?\s*$")
            self.assertNotRegex(text, r"ghp_[A-Za-z0-9]{20,}")


if __name__ == "__main__":
    unittest.main()
