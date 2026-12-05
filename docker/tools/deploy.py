"""Deploys a published image tag with Docker Compose, smoke tests it and rolls back if it fails.

    python docker/tools/deploy.py deploy   --registry <docker hub user> --tag 0.0.1.7 [--previous-tag 0.0.1.6]
    python docker/tools/deploy.py rollback --registry <docker hub user> --tag 0.0.1.6

`deploy` starts the AeroTrace services from the images of the tag (no build), waits until Compose
reports them healthy and runs smoke.py. If that fails and --previous-tag is given, it redeploys that
tag and smoke tests it too, then still exits 1: the new tag failed. `rollback` is the same
redeploy-and-smoke on its own, for a rollback decided by a person.

--drill fails the new tag on purpose (without running its smoke test) so the rollback can be
demonstrated on a healthy build. Standard library only; needs Docker with Compose v2.
"""

import argparse
import os
import re
import subprocess
import sys

import smoke

SERVICES = [
    "discovery-server",
    "config-server",
    "identity-service",
    "journey-service",
    "recovery-service",
    "capacity-service",
    "search-service",
    "notification-service",
    "risk-streams-service",
    "api-gateway",
    # The smoke test reads metrics through Grafana; Prometheus and the collector come up as its dependencies.
    "grafana",
]

TAG = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")
REGISTRY = re.compile(r"^[a-z0-9][a-z0-9.:-]*(/[a-z0-9._-]+)*$")
WAIT_SECONDS = "900"


class RollbackFailed(Exception):
    """The previous tag did not come up healthy either: a person has to look."""


def compose_up(command, env):
    return subprocess.run(command, env={**os.environ, **env}, check=False).returncode


def _up(tag, registry, compose):
    command = [
        "docker", "compose", "up", "-d", "--no-build",
        "--wait", "--wait-timeout", WAIT_SECONDS, *SERVICES,
    ]
    env = {"REGISTRY": registry, "TAG": tag, "AEROTRACE_PULL_POLICY": "always"}
    print(f"Deploying {registry}/aerotrace-*:{tag}")
    try:
        return compose(command, env) == 0
    except OSError as error:  # docker is not installed or cannot be started
        print(f"docker compose could not be run: {error}", file=sys.stderr)
        return False


def _validate(tag, registry, previous=None):
    for value in (tag, previous):
        if value is not None and not TAG.fullmatch(value):
            raise ValueError(f"not a plain image tag: {value!r}")
    if not REGISTRY.fullmatch(registry or ""):
        raise ValueError(f"not a registry path (no scheme, no spaces): {registry!r}")


def _healthy(tag, registry, compose, smoke_test):
    if not _up(tag, registry, compose):
        print(f"docker compose could not bring {tag} up healthy", file=sys.stderr)
        return False
    try:
        smoke_test()
    except Exception as failure:  # noqa: BLE001 - any crash of the smoke test is a failed smoke test
        print(f"Smoke test of {tag} failed: {failure!r}", file=sys.stderr)
        return False
    return True


def rollback(tag, registry, compose, smoke_test):
    """Redeploys `tag`, smoke tests it; returns 0, or raises RollbackFailed."""
    _validate(tag, registry)
    print(f"Rolling back to {tag}")
    if not _healthy(tag, registry, compose, smoke_test):
        raise RollbackFailed(f"the rollback to {tag} did not come up healthy")
    print(f"Rolled back to {tag}: smoke test passed")
    return 0


def deploy(tag, registry, previous_tag, compose, smoke_test, drill=False):
    """Returns 0 when `tag` is deployed and smoke tested, 1 when it is not (rolled back if possible)."""
    _validate(tag, registry, previous_tag)
    if drill:
        print("Drill: the new tag is treated as failed, whatever its smoke test would say")
        _up(tag, registry, compose)
    elif _healthy(tag, registry, compose, smoke_test):
        print(f"Deployed {tag}: smoke test passed")
        return 0
    if previous_tag:
        rollback(previous_tag, registry, compose, smoke_test)
    else:
        print("No previous tag to roll back to", file=sys.stderr)
    return 1


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    parser.add_argument("action", choices=["deploy", "rollback"])
    parser.add_argument("--registry", required=True)
    parser.add_argument("--tag", required=True)
    parser.add_argument("--previous-tag")
    parser.add_argument("--drill", action="store_true")
    args = parser.parse_args(argv)
    try:
        if args.action == "rollback":
            return rollback(args.tag, args.registry, compose_up, smoke.run_smoke)
        return deploy(args.tag, args.registry, args.previous_tag or None, compose_up,
                      smoke.run_smoke, args.drill)
    except (ValueError, RollbackFailed) as error:
        print(f"FAILED: {error}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
