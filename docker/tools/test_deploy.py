"""Tests of deploy.py and smoke.py with a fake docker and a fake smoke test (standard library only).

    python -m unittest discover -s docker/tools -p "test_*.py"
"""

import re
import unittest
from pathlib import Path

import deploy
import smoke


class FakeCompose:
    """Records every `docker compose` call as (tag, command) instead of running it."""

    def __init__(self):
        self.calls = []

    def __call__(self, command, env):
        self.calls.append((env["TAG"], command))
        return 0


class DeployTest(unittest.TestCase):
    def setUp(self):
        self.compose = FakeCompose()
        self.smoked = []

    def smoke_ok(self):
        self.smoked.append("ok")

    def smoke_fails_for(self, bad_tag):
        def check():
            tag = self.compose.calls[-1][0]
            self.smoked.append(tag)
            if tag == bad_tag:
                raise smoke.SmokeFailure(f"gateway is down on {tag}")

        return check

    def test_deploys_the_tag_from_the_registry_without_building(self):
        result = deploy.deploy("1.2", "ghcr.io/acme", None, self.compose, self.smoke_ok)
        self.assertEqual(result, 0)
        tag, command = self.compose.calls[0]
        self.assertEqual(tag, "1.2")
        self.assertEqual(command[:3], ["docker", "compose", "up"])
        self.assertIn("--no-build", command)
        self.assertIn("--wait", command)
        self.assertIn("api-gateway", command)

    def test_passes_registry_tag_and_pull_policy_in_the_environment(self):
        seen = {}

        def compose(command, env):
            seen.update(env)
            return 0

        deploy.deploy("1.2", "ghcr.io/acme", None, compose, self.smoke_ok)
        self.assertEqual(seen["REGISTRY"], "ghcr.io/acme")
        self.assertEqual(seen["TAG"], "1.2")
        self.assertEqual(seen["AEROTRACE_PULL_POLICY"], "always")

    def test_AT_24_a_failed_smoke_test_rolls_back_to_the_previous_tag(self):
        result = deploy.deploy(
            "1.3", "ghcr.io/acme", "1.2", self.compose, self.smoke_fails_for("1.3")
        )
        self.assertEqual(result, 1)
        self.assertEqual([tag for tag, _ in self.compose.calls], ["1.3", "1.2"])
        self.assertEqual(self.smoked, ["1.3", "1.2"])

    def test_AT_24_the_rollback_is_smoke_tested_too(self):
        def always_fails():
            raise smoke.SmokeFailure("down")

        with self.assertRaises(deploy.RollbackFailed):
            deploy.deploy("1.3", "ghcr.io/acme", "1.2", self.compose, always_fails)

    def test_a_failed_smoke_test_without_a_previous_tag_just_fails(self):
        result = deploy.deploy(
            "1.0", "ghcr.io/acme", None, self.compose, self.smoke_fails_for("1.0")
        )
        self.assertEqual(result, 1)
        self.assertEqual([tag for tag, _ in self.compose.calls], ["1.0"])

    def test_a_failed_compose_up_counts_as_a_failed_deploy_and_rolls_back(self):
        calls = []

        def compose(command, env):
            calls.append(env["TAG"])
            return 1 if env["TAG"] == "1.3" else 0

        result = deploy.deploy("1.3", "ghcr.io/acme", "1.2", compose, self.smoke_ok)
        self.assertEqual(result, 1)
        self.assertEqual(calls, ["1.3", "1.2"])

    def test_AT_24_the_drill_fails_the_new_tag_on_purpose(self):
        result = deploy.deploy(
            "1.3", "ghcr.io/acme", "1.2", self.compose, self.smoke_ok, drill=True
        )
        self.assertEqual(result, 1)
        self.assertEqual([tag for tag, _ in self.compose.calls], ["1.3", "1.2"])
        # The drill fails only the new tag: the rolled-back one is really smoke tested.
        self.assertEqual(self.smoked, ["ok"])

    def test_a_crash_of_the_smoke_test_still_rolls_back(self):
        def crashes():
            if self.compose.calls[-1][0] == "1.3":
                raise KeyError("latestState")

        result = deploy.deploy("1.3", "ghcr.io/acme", "1.2", self.compose, crashes)
        self.assertEqual(result, 1)
        self.assertEqual([tag for tag, _ in self.compose.calls], ["1.3", "1.2"])

    def test_docker_missing_counts_as_a_failed_deploy(self):
        def no_docker(command, env):
            raise FileNotFoundError("docker")

        self.assertEqual(
            deploy.deploy("1.3", "ghcr.io/acme", None, no_docker, self.smoke_ok), 1
        )

    def test_main_exits_2_when_the_rollback_target_is_not_healthy_either(self):
        original = (deploy.compose_up, smoke.run_smoke)
        deploy.compose_up = lambda command, env: 0

        def down():
            raise smoke.SmokeFailure("down")

        smoke.run_smoke = down
        try:
            code = deploy.main(
                ["deploy", "--registry", "ghcr.io/acme", "--tag", "1.3", "--previous-tag", "1.2"]
            )
        finally:
            deploy.compose_up, smoke.run_smoke = original
        self.assertEqual(code, 2)

    def test_the_services_include_everything_the_smoke_test_reads(self):
        compose = (Path(__file__).resolve().parents[2] / "docker-compose.yml").read_text(
            encoding="utf-8"
        )
        defined = set(re.findall(r"(?m)^  ([a-z0-9-]+):\s*$", compose))
        for service in deploy.SERVICES:
            self.assertIn(service, defined)
        # smoke.py reads metrics through Grafana (its Prometheus data source) and the gateway.
        self.assertIn("grafana", deploy.SERVICES)
        self.assertIn("api-gateway", deploy.SERVICES)

    def test_rollback_command_redeploys_the_given_tag(self):
        self.assertEqual(
            deploy.rollback("1.2", "ghcr.io/acme", self.compose, self.smoke_ok), 0
        )
        self.assertEqual([tag for tag, _ in self.compose.calls], ["1.2"])

    def test_rejects_a_tag_that_is_not_a_plain_version(self):
        for bad in ("", "1.2; rm -rf /", "$(id)", "a b", "../x", "1.2" + chr(10)):
            with self.assertRaises(ValueError, msg=bad):
                deploy.deploy(bad, "ghcr.io/acme", None, self.compose, self.smoke_ok)

    def test_rejects_a_registry_with_a_scheme_or_spaces(self):
        for bad in ("", "https://ghcr.io/acme", "ghcr.io/ac me"):
            with self.assertRaises(ValueError, msg=bad):
                deploy.deploy("1.2", bad, None, self.compose, self.smoke_ok)


class SmokeTest(unittest.TestCase):
    def test_prometheus_answer_with_a_sample_is_accepted(self):
        body = {"status": "success", "data": {"result": [{"value": [1, "42"]}]}}
        self.assertEqual(smoke.sample_value(body), 42.0)

    def test_prometheus_answer_without_samples_is_refused(self):
        body = {"status": "success", "data": {"result": []}}
        with self.assertRaises(smoke.SmokeFailure):
            smoke.sample_value(body)

    def test_prometheus_error_is_refused(self):
        with self.assertRaises(smoke.SmokeFailure):
            smoke.sample_value({"status": "error"})
        with self.assertRaises(smoke.SmokeFailure):
            smoke.sample_value(None)


if __name__ == "__main__":
    unittest.main()


class ValidateReleaseTest(unittest.TestCase):
    def test_accepts_plain_values(self):
        import validate_release

        self.assertEqual(validate_release.problems("0.0.1.7", "0.0.1.6", "ghcr.io/acme"), [])
        self.assertEqual(validate_release.problems("0.0.1.7-r2", "", "ghcr.io/acme"), [])

    def test_refuses_newlines_injected_outputs_and_other_registries(self):
        import validate_release

        for args in (
            ("1.0\nregistry=docker.io/evil", "", "ghcr.io/acme"),
            ("1.0", "1.0\n", "ghcr.io/acme"),
            ("1.0", "", "docker.io/acme"),
            ("1.0", "", "ghcr.io/acme\nx"),
            ("", "", "ghcr.io/acme"),
        ):
            self.assertTrue(validate_release.problems(*args), args)
