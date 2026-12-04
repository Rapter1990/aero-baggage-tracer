"""Refuses a release tag, previous tag or registry that is not plain (standard library only).

    python docker/tools/validate_release.py <tag> <previous tag or ""> <registry>

Used by the version job of ci-cd.yml before the values reach later jobs. Exit code 1 on a bad value.
"""

import re
import sys

TAG = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
REGISTRY = re.compile(r"ghcr\.io/[a-z0-9][a-z0-9._-]*(/[a-z0-9._-]+)*")


def problems(tag, previous, registry):
    found = []
    if not TAG.fullmatch(tag):
        found.append(f"bad release tag {tag!r}")
    if previous and not TAG.fullmatch(previous):
        found.append(f"bad previous tag {previous!r}")
    if not REGISTRY.fullmatch(registry):
        found.append(f"bad registry {registry!r}: must be a ghcr.io path")
    return found


def main(argv):
    if len(argv) != 3:
        print("usage: validate_release.py <tag> <previous> <registry>", file=sys.stderr)
        return 2
    found = problems(*argv)
    for message in found:
        print(f"::error::{message}", file=sys.stderr)
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
