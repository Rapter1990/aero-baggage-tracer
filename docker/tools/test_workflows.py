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


def read(name="ci-cd.yml"):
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


SERVICES = (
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
)
RELEASE_JOBS = ("version", "publish", "deploy", "release-tag", "promote")
GATE_JOBS = {"verify", "scan", "tooling-tests", "images"}


class WorkflowTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.text = read()
        cls.jobs = jobs(cls.text)

    # ---- triggers and permissions

    def test_runs_on_pull_requests_main_pushes_and_by_hand(self):
        self.assertRegex(self.text, r"push:\s*\n\s+branches:\s*\n\s+- main")
        self.assertRegex(self.text, r"pull_request:\s*\n\s+branches:\s*\n\s+- main")
        self.assertIn("workflow_dispatch:", self.text)

    def test_a_docs_only_push_to_main_does_not_release(self):
        push = re.search(r"(?ms)^  push:\s*\n(.*?)^  pull_request:", self.text).group(1)
        ignored = re.findall(r'(?m)^      - "(.+)"$', push.split("paths-ignore:")[1])
        self.assertEqual(ignored, ["docs/**", "**/*.md"])
        # Pull requests keep every check, and what the deploy reads is never ignored.
        pull_request = re.search(r"(?ms)^  pull_request:\s*\n(.*?)^  workflow_dispatch:", self.text).group(1)
        self.assertNotIn("paths-ignore", pull_request)
        for read_by_deploy in ("docker/", "observability/", "docker-compose", ".github/"):
            self.assertFalse([path for path in ignored if path.startswith(read_by_deploy)], read_by_deploy)

    def test_every_action_is_pinned_to_a_commit_sha(self):
        # A floating tag can be moved or removed: trivy-action@0.28.0 vanished and broke every scan,
        # and dependency-review-action has no `v4` tag at all. A SHA stays what it was reviewed as.
        uses = re.findall(r"uses: (\S+)", self.text)
        self.assertTrue(uses)
        for ref in uses:
            self.assertRegex(ref, r"^[\w.-]+/[\w.-]+@[0-9a-f]{40}$", ref)

    def test_never_uses_pull_request_target(self):
        self.assertNotIn("pull_request_target", self.text)

    def test_permissions_are_read_only_by_default(self):
        self.assertRegex(self.text, r"(?m)^permissions:\s*\n  contents: read\s*$")

    def test_write_permissions_are_per_job_and_minimal(self):
        # Images go to Docker Hub with its own login, so no job needs write access to GitHub packages
        # or contents: the release tag is created with the token's own scope.
        for name in self.jobs:
            self.assertNotIn(": write", self.jobs[name], name)
            self.assertNotIn("packages:", self.jobs[name], name)

    # ---- the verify job: format, tests, coverage, SonarQube gate

    def test_verify_formats_tests_and_runs_the_sonar_gate(self):
        verify = self.jobs["verify"]
        self.assertIn("java-version: '25'", verify)
        self.assertIn("spotless:check", verify)
        self.assertIn("mvn -B -ntp verify", verify)
        self.assertIn("sonar-maven-plugin", verify)
        self.assertIn("-Dsonar.qualitygate.wait=true", verify)
        self.assertNotIn("continue-on-error", verify)

    def test_sonarqube_runs_as_a_container_not_an_external_server(self):
        verify = self.jobs["verify"]
        self.assertIn("docker compose -f docker-compose-local.yml up -d sonarqube", verify)
        self.assertIn("SONAR_URL: http://localhost:9000", self.text)
        self.assertNotIn("secrets.SONAR", self.text)
        for name, prefix in (("docker-compose-local.yml", "sonarqube-local"), ("docker-compose.yml", "sonarqube")):
            compose = (ROOT / name).read_text(encoding="utf-8")
            service = compose.split(chr(10) + "  sonarqube:" + chr(10))[1].split(chr(10) + "volumes:")[0]
            self.assertIn("image: sonarqube:community", service, name)
            self.assertIn("pull_policy: always", service, name)
            self.assertIn('"9000:9000"', service, name)  # plain mapping, see the compose notes
            self.assertIn(f"{prefix}-data:/opt/sonarqube/data", service, name)
            self.assertIn(f"{prefix}-extensions:/opt/sonarqube/extensions", service, name)
            self.assertIn("- aerotrace", service, name)
            self.assertIn("profiles:", service, name)  # not part of the standard startup
            self.assertRegex(compose, rf"(?m)^  {prefix}-data:\s*$")
            self.assertRegex(compose, rf"(?m)^  {prefix}-extensions:\s*$")

    def test_the_tests_run_once_before_sonarqube_exists(self):
        verify = self.jobs["verify"]
        self.assertEqual(verify.count("mvn -B -ntp verify"), 1)
        self.assertLess(verify.index("mvn -B -ntp verify"), verify.index("up -d sonarqube"))

    def test_the_sonar_password_and_token_are_made_per_run_and_masked(self):
        verify = self.jobs["verify"]
        self.assertIn("openssl rand", verify)
        # SonarQube refuses a password without upper case, lower case, a digit and a special character.
        self.assertIn('NEW_PASSWORD="Aa1!$(openssl rand', verify)
        self.assertEqual(verify.count("::add-mask::"), 2)
        self.assertNotRegex(verify, r"password=[A-Za-z0-9!]{8,}\"?\s")  # no literal password
        self.assertNotIn("-Dsonar.token", verify)  # the scanner reads SONAR_TOKEN from the environment

    def test_the_gate_cannot_be_skipped_by_a_missing_setting(self):
        # The server is made in the job, so there is nothing to be missing: the Sonar steps have
        # no `if:` other than the result export, which runs after the gate.
        verify = self.jobs["verify"]
        gate = verify.split("name: SonarQube analysis and quality gate")[1].split("- name:")[0]
        self.assertNotIn("if:", gate)

    def test_the_gate_can_be_made_to_fail_on_purpose(self):
        self.assertIn("inputs.simulate_gate_failure", self.jobs["verify"])

    def test_publishes_test_coverage_and_sonar_reports(self):
        verify = self.jobs["verify"]
        self.assertIn("upload-artifact", verify)
        self.assertIn("surefire-reports", verify)
        self.assertIn("failsafe-reports", verify)
        self.assertIn("jacoco", verify)
        self.assertIn("sonarqube-results", verify)
        self.assertIn("GITHUB_STEP_SUMMARY", verify)

    def test_the_coverage_per_module_is_in_the_job_summary_even_when_tests_fail(self):
        verify = self.jobs["verify"]
        self.assertRegex(
            verify,
            r"if: \$\{\{ !cancelled\(\) \}\}\s*\n\s+run: python3 docker/tools/coverage_summary\.py >> \"\$GITHUB_STEP_SUMMARY\"",
        )

    def test_sonarqube_is_stopped_even_when_the_gate_fails(self):
        self.assertRegex(self.jobs["verify"], r"if: always\(\)\s*\n\s+run: docker compose -f docker-compose-local.yml rm -sf sonarqube")

    def test_the_workflow_never_wipes_compose_volumes(self):
        self.assertNotIn("down -v", self.text)

    # ---- scans, tooling tests, image builds

    def test_dependency_and_secret_scanning(self):
        scan = self.jobs["scan"]
        self.assertIn("trivy", scan.lower())
        self.assertIn("vuln,secret", scan)
        self.assertIn("exit-code: 1", scan)
        self.assertIn("dependency-review-action", scan)

    def test_the_secret_scan_has_one_narrow_documented_exception(self):
        self.assertIn("trivyignores: .trivyignore.yaml", self.jobs["scan"])
        ignore = (ROOT / ".trivyignore.yaml").read_text(encoding="utf-8")
        entries = re.findall(r"(?m)^  - id: (\S+)", ignore)
        self.assertEqual(entries, ["private-key"])  # one rule, nothing else
        paths = re.findall(r'(?m)^      - "(.+)"$', ignore)
        self.assertEqual(paths, ["identity-service/src/main/resources/keys/private.pem"])
        for path in paths:
            self.assertNotIn("*", path)  # an exact file, never a pattern
            self.assertTrue((ROOT / path).is_file(), "stale exception: the file is gone")
        self.assertIn("Hardened Docker Compose defaults", ignore)  # it names its follow-up
        self.assertIn("statement:", ignore)
        self.assertNotIn("vulnerabilities:", ignore)  # no CVE is ignored

    def test_tooling_tests_run(self):
        self.assertIn("unittest discover", self.jobs["tooling-tests"])

    def test_images_are_built_and_scanned_only_after_the_gate(self):
        images = self.jobs["images"]
        self.assertIn("verify", needs(images))
        for service in SERVICES:
            self.assertIn(service, images)
        self.assertIn("push: false", images)
        self.assertIn("trivy", images.lower())
        self.assertIn("exit-code: 1", images)

    # ---- AT-23: nothing is published or deployed unless everything passed

    def test_AT_23_every_release_job_depends_on_the_whole_gate(self):
        for name in RELEASE_JOBS:
            self.assertTrue(GATE_JOBS <= ancestors(self.jobs, name), f"{name} must follow the gate")

    def test_AT_23_a_failed_gate_cannot_be_bypassed(self):
        for name in RELEASE_JOBS:
            block = self.jobs[name]
            self.assertNotIn("always()", block, name)
            self.assertNotIn("failure()", block, name)
            self.assertNotIn("continue-on-error", block, name)
            self.assertNotIn("cancelled()", block, name)

    def test_AT_23_deploy_waits_for_the_published_images(self):
        self.assertIn("publish", needs(self.jobs["deploy"]))

    def test_only_main_releases_never_pull_requests_or_other_branches(self):
        for name in RELEASE_JOBS:
            self.assertIn("github.ref == 'refs/heads/main'", self.jobs[name], name)
            self.assertIn("github.event_name != 'pull_request'", self.jobs[name], name)

    def test_the_release_does_not_trust_a_pull_request_value(self):
        for name in RELEASE_JOBS:
            self.assertNotIn("github.head_ref", self.jobs[name])

    # ---- publishing

    def test_versioned_tags_pushed_to_docker_hub(self):
        publish = self.jobs["publish"]
        self.assertIn("secrets.DOCKERHUB_USERNAME", publish)
        self.assertIn("secrets.DOCKER_PASSWORD", publish)
        self.assertNotIn("ghcr.io", self.text.replace("# ", ""))
        self.assertIn("push: true", publish)
        self.assertIn("docker/login-action", publish)
        self.assertIn("/aerotrace-${{ matrix.service }}", publish)
        self.assertIn("needs.version.outputs.tag", publish)
        self.assertIn("validate_release.py", self.jobs["version"])

    def test_release_tags_are_not_reused_by_a_rerun(self):
        self.assertIn("GITHUB_RUN_ATTEMPT", self.jobs["version"])

    def test_latest_moves_only_after_a_good_deploy(self):
        self.assertNotIn(":latest", self.jobs["publish"])
        self.assertNotIn("cache-from", self.jobs["publish"])
        promote = self.jobs["promote"]
        self.assertIn("deploy", needs(promote))
        self.assertIn(":latest", promote)

    # ---- AT-24: smoke test and rollback

    def test_AT_24_deploy_smoke_tests_and_rolls_back(self):
        deploy = self.jobs["deploy"]
        self.assertIn("docker/tools/deploy.py", deploy)
        self.assertIn("--previous-tag", deploy)
        self.assertIn("rollback_drill", self.text)
        self.assertIn("--drill", deploy)

    def test_the_release_tag_is_created_only_after_a_good_deploy(self):
        tag = self.jobs["release-tag"]
        self.assertIn("deploy", needs(tag))
        self.assertNotIn("checkout", tag)  # no project code runs with the write token
        self.assertIn("persist-credentials: false", self.jobs["deploy"])

    # ---- secrets and injection

    def test_secrets_come_from_github_secrets_only(self):
        self.assertNotRegex(self.text, r"ghp_[A-Za-z0-9]{20,}")
        allowed = {"DOCKERHUB_USERNAME", "DOCKER_PASSWORD", "AERO_BAGGAGE_TRACER_GITHUB_TOKEN"}
        used = set(re.findall(r"secrets\.([A-Z_]+)", self.text))
        self.assertEqual(used, allowed)

    def test_the_release_tag_uses_the_project_token(self):
        self.assertIn("secrets.AERO_BAGGAGE_TRACER_GITHUB_TOKEN", self.jobs["release-tag"])

    def test_no_secret_is_passed_through_job_outputs(self):
        # GitHub drops an output that contains a secret, so each job reads the secret itself.
        self.assertNotIn("outputs.registry", self.text)
        for name in ("publish", "deploy", "promote"):
            self.assertIn("secrets.DOCKERHUB_USERNAME", self.jobs[name], name)

    def test_inputs_and_outputs_reach_shell_only_through_env(self):
        for name, block in self.jobs.items():
            for run in re.findall(r"run: \|\n((?:\s{10}.*\n?)+)", block):
                self.assertNotRegex(run, r"\$\{\{\s*(inputs|needs|github\.head_ref|matrix)", name)


if __name__ == "__main__":
    unittest.main()
