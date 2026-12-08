"""Load test of the running stack: 100 scans/s for 2 minutes while the read APIs are queried.

    python docker/tools/load_test.py

Standard library only. Everything goes through the gateway with the dev agent account. The stack
must run with the raised gateway rate limit of docker/performance.compose.yml, because the whole
load comes from one caller. docs/performance.md has the method, the limits and the results.

Exit code 0 means every limit was met; 1 means one was not, or the test could not run.
"""

import argparse
import collections
import http.client
import json
import math
import os
import platform
import secrets
import subprocess
import sys
import threading
import time
import urllib.parse
from concurrent.futures import ThreadPoolExecutor

import aerotrace
from aerotrace import GATEWAY, Failure, bearer, check, register_bag, token

Sample = collections.namedtuple("Sample", "kind offset latency done status ok")
Step = collections.namedtuple("Step", "bag checkpoint airport sequence")

# The trip of aerotrace.itinerary() (IST -> FRA -> LHR). The checkpoints of a leg only move forward,
# so the risk-streams-service rejects nothing and no scanner anomaly is raised.
FIRST_LEG = (
    ("CHECK_IN", "IST"),
    ("SORTING", "IST"),
    ("TRANSFER", "IST"),
    ("LOADED", "IST"),
    ("ARRIVED", "FRA"),
)
SECOND_LEG = (
    ("SORTING", "FRA"),
    ("TRANSFER", "FRA"),
    ("LOADED", "FRA"),
    ("ARRIVED", "LHR"),
    ("CLAIM", "LHR"),
)
TRIP = FIRST_LEG + SECOND_LEG

READ_KINDS = ("read journey", "search by tag", "search by airport")

P95_READ_LIMIT = 0.400  # seconds
RATE_TOLERANCE = 0.99  # of the offered scan rate that must be accepted within the window
FAILURE_LIMIT = 0.001  # of the requests of the measured window


def scan_step(index, bags):
    """The index-th scan: the bags take turns, so one bag's scans are far apart in time."""
    turn, bag = divmod(index, bags)
    checkpoint, airport = TRIP[min(turn, len(TRIP) - 1)]
    return Step(bag, checkpoint, airport, turn + 1)


def leg_of(step):
    return 1 if step.sequence <= len(FIRST_LEG) else 2


def arrivals(rate, seconds):
    """When each request is due, in seconds from the start."""
    return [number / rate for number in range(round(rate * seconds))]


def run_open_model(schedule, workers):
    """Sends (offset, kind, call) at its time whether or not earlier calls have answered.

    The latency of a sample is counted from the time it was due, not from the time it was sent, so a
    stall of the system (or of this script) shows in the numbers instead of slowing the load down.
    call() returns (HTTP status, whether the answer was the expected one).
    """
    samples = []
    start = time.perf_counter()

    def one(offset, kind, call):
        try:
            status, ok = call()
        except Exception:  # noqa: BLE001 (a failed request is a result, not a crash)
            status, ok = None, False
        done = time.perf_counter() - start
        samples.append(Sample(kind, offset, done - offset, done, status, ok))

    with ThreadPoolExecutor(max_workers=workers) as pool:
        for offset, kind, call in sorted(schedule, key=lambda item: item[0]):
            delay = start + offset - time.perf_counter()
            if delay > 0:
                time.sleep(delay)
            pool.submit(one, offset, kind, call)
    return samples


class Client:
    """One kept-alive connection per thread, as a device or a screen would hold."""

    def __init__(self, base_url):
        url = urllib.parse.urlsplit(base_url)
        secure = url.scheme == "https"
        self._type = http.client.HTTPSConnection if secure else http.client.HTTPConnection
        self._host = url.netloc
        self._local = threading.local()

    def request(self, method, path, body, headers):
        """Returns (status, parsed JSON or None).

        A connection the server has closed meanwhile is replaced and the request sent once more:
        safe here, because reads change nothing and every scan carries an Idempotency-Key.
        """
        data = None if body is None else json.dumps(body).encode()
        sent = {"Accept": "application/json", **headers}
        if data is not None:
            sent["Content-Type"] = "application/json"
        while True:
            connection = getattr(self._local, "connection", None)
            reused = connection is not None
            if not reused:
                connection = self._type(self._host, timeout=30)
                self._local.connection = connection
            try:
                connection.request(method, path, data, sent)
                response = connection.getresponse()
                raw = response.read()
            except (OSError, http.client.HTTPException) as error:
                connection.close()
                self._local.connection = None
                if reused and not isinstance(error, TimeoutError):
                    continue
                raise
            try:
                return response.status, json.loads(raw) if raw else None
            except ValueError:
                return response.status, None


def percentile(values, rank):
    """Nearest rank: the smallest value that at least rank percent of the values do not exceed."""
    ordered = sorted(values)
    return ordered[max(0, math.ceil(rank / 100 * len(ordered)) - 1)]


def _summary(samples):
    latencies = [sample.latency for sample in samples]
    summary = {
        "count": len(samples),
        "failed": sum(not sample.ok for sample in samples),
        "statuses": dict(collections.Counter(str(sample.status) for sample in samples)),
    }
    if latencies:
        summary.update(
            {f"p{rank}": percentile(latencies, rank) * 1000 for rank in (50, 95, 99)},
            max=max(latencies) * 1000,
        )
    return summary


def evaluate(samples, rate, warmup, duration, lost_scans):
    """The numbers of the measured window (the warm-up is left out) and whether they pass."""
    measured = [sample for sample in samples if sample.offset >= warmup]
    kinds = {
        kind: _summary([sample for sample in measured if sample.kind == kind])
        for kind in ("scan", *READ_KINDS)
    }
    scans = [sample for sample in measured if sample.kind == "scan"]
    # If answers fall behind, the last one arrives after the window and the rate drops with it.
    window = max([duration, *(sample.done - warmup for sample in scans)])
    accepted_rate = sum(sample.ok for sample in scans) / window

    checks = []

    def add(name, value, passed):
        checks.append({"name": name, "value": value, "passed": bool(passed)})

    add(
        f"accepted scans/s >= {rate * RATE_TOLERANCE:g}",
        f"{accepted_rate:.1f}",
        accepted_rate >= rate * RATE_TOLERANCE,
    )
    for kind in READ_KINDS:
        p95 = kinds[kind].get("p95")
        add(
            f"P95 {kind} < {P95_READ_LIMIT * 1000:.0f} ms",
            "no samples" if p95 is None else f"{p95:.0f} ms",
            p95 is not None and p95 < P95_READ_LIMIT * 1000,
        )
    failed = sum(not sample.ok for sample in measured)
    add(
        f"failed requests <= {FAILURE_LIMIT:.1%}",
        f"{failed} of {len(measured)}",
        measured and failed <= len(measured) * FAILURE_LIMIT,
    )
    add("accepted scans missing from the journeys = 0", str(lost_scans), lost_scans == 0)
    return {
        "rate": rate,
        "warmup": warmup,
        "duration": duration,
        "accepted_rate": accepted_rate,
        "kinds": kinds,
        "checks": checks,
        "passed": all(item["passed"] for item in checks),
    }


def report(results, machine):
    """The results as Markdown, ready for docs/performance.md."""
    lines = [
        f"Result: **{'PASS' if results['passed'] else 'FAIL'}** ({results['rate']:g} scans/s,"
        f" {results['duration']:g} s measured after {results['warmup']:g} s warm-up)",
        "",
        "| Request | Count | Failed | P50 ms | P95 ms | P99 ms | Max ms |",
        "|---------|------:|-------:|-------:|-------:|-------:|-------:|",
    ]
    for kind, numbers in results["kinds"].items():
        times = " | ".join(
            f"{numbers[key]:.0f}" if key in numbers else "-" for key in ("p50", "p95", "p99", "max")
        )
        lines.append(f"| {kind} | {numbers['count']} | {numbers['failed']} | {times} |")
    lines += ["", "| Limit | Measured | |", "|-------|----------|-|"]
    for item in results["checks"]:
        verdict = "PASS" if item["passed"] else "FAIL"
        lines.append(f"| {item['name']} | {item['value']} | {verdict} |")
    lines += ["", "| Machine | |", "|---------|-|"]
    lines += [f"| {name} | {value} |" for name, value in machine.items()]
    return "\n".join(lines) + "\n"


def _output_of(*command):
    try:
        done = subprocess.run(command, capture_output=True, text=True, timeout=30, check=True)
    except (OSError, subprocess.SubprocessError):
        return "unknown"
    return done.stdout.strip()


def describe_machine():
    docker = _output_of(
        "docker", "info", "--format", "{{.ServerVersion}}|{{.NCPU}}|{{.MemTotal}}"
    ).split("|")
    engine = "unknown"
    if len(docker) == 3:
        engine = f"{docker[0]}, {docker[1]} CPUs, {int(docker[2]) / 2**30:.1f} GiB"
    return {
        "Date (UTC)": aerotrace.iso(aerotrace.now()),
        "Commit": _output_of("git", "rev-parse", "--short", "HEAD"),
        "Operating system": platform.platform(),
        "Processor": platform.processor() or "unknown",
        "Logical CPUs": os.cpu_count(),
        "Docker engine": engine,
        "Python": platform.python_version(),
    }


def _check_rate_limit(client, headers):
    for _ in range(60):
        status, _ = client.request("GET", "/api/v1/bags/0000000000/journey", None, headers)
        if status == 429:
            raise Failure(
                "the gateway rate limit is still the default; start the stack with"
                " -f docker-compose.yml -f docker/performance.compose.yml"
            )


def _register(count):
    agent = token("dummy.agent")
    base = 9_500_000_000 + secrets.randbelow(4_000) * 100_000
    tags = [str(base + number) for number in range(count)]
    with ThreadPoolExecutor(max_workers=16) as pool:
        new = list(pool.map(lambda tag: register_bag(agent, tag), tags))
    if not all(new):
        raise Failure("some bag tags of this run were taken already; run it again")
    return tags


def _wait_for_search(client, headers, tags, seconds=300):
    deadline = time.monotonic() + seconds
    for tag in tags[-20:]:
        while True:
            status, body = client.request("GET", f"/api/v1/search/bags?bagTag={tag}", None, headers)
            if status == 200 and body["data"]["items"]:
                break
            if time.monotonic() > deadline:
                raise Failure(f"the search index does not have the new bags (HTTP {status})")
            time.sleep(2)


def _schedule(options, client, headers, tags, run_id, accepted):
    def scan_call(index):
        step = scan_step(index, len(tags))
        tag = tags[step.bag]

        def call():
            status, _ = client.request(
                "POST",
                "/api/v1/scans",
                {
                    "protocol": "BARCODE",
                    "payload": {
                        "bagTag": tag,
                        "airport": step.airport,
                        "checkpoint": step.checkpoint,
                        "sequence": step.sequence,
                        "scannedAt": aerotrace.now().strftime("%Y-%m-%dT%H:%M:%S+00:00"),
                    },
                },
                {**headers, "Idempotency-Key": f"load-{run_id}-{index}"},
            )
            if status == 202:
                accepted.append(tag)
            return status, status == 202

        return call

    def read_call(number):
        kind = READ_KINDS[number % len(READ_KINDS)]
        tag = tags[secrets.randbelow(len(tags))]
        path = {
            "read journey": f"/api/v1/bags/{tag}/journey",
            "search by tag": f"/api/v1/search/bags?bagTag={tag}",
            "search by airport": "/api/v1/search/bags?airport=FRA&size=20",
        }[kind]

        def call():
            status, body = client.request("GET", path, None, headers)
            data = (body or {}).get("data") or {}
            # An empty answer is cheap, so it does not count as a good read.
            found = data.get("bagTag") == tag if kind == "read journey" else data.get("items")
            return status, status == 200 and bool(found)

        return kind, call

    total = options.warmup + options.duration
    schedule = [
        (offset, "scan", scan_call(index))
        for index, offset in enumerate(arrivals(options.rate, total))
    ]
    schedule += [
        (offset, *read_call(number))
        for number, offset in enumerate(arrivals(options.read_rate, total))
    ]
    return schedule


def _lost_scans(client, headers, accepted):
    """How many accepted scans are not in the journey history of their bag."""
    expected = collections.Counter(accepted)

    def missing(tag):
        status, body = client.request("GET", f"/api/v1/bags/{tag}/journey", None, headers)
        if status != 200:
            raise Failure(f"read journey {tag} after the load: HTTP {status}")
        return max(0, expected[tag] - len(body["data"]["history"]))

    with ThreadPoolExecutor(max_workers=16) as pool:
        return sum(pool.map(missing, expected))


def _arguments(argv):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--rate", type=float, default=100, help="scans per second (100)")
    parser.add_argument("--duration", type=float, default=120, help="measured seconds (120)")
    parser.add_argument("--warmup", type=float, default=30, help="seconds left out first (30)")
    parser.add_argument("--read-rate", type=float, default=30, help="reads per second (30)")
    parser.add_argument("--workers", type=int, default=64, help="requests in flight at most (64)")
    parser.add_argument("--output", help="write the report (Markdown) to this file")
    options = parser.parse_args(argv)
    for name in ("rate", "duration", "read_rate", "workers"):
        if getattr(options, name) <= 0:
            parser.error(f"--{name.replace('_', '-')} must be greater than 0")
    if options.warmup < 0:
        parser.error("--warmup must not be negative")
    return options


def run_load_test(options):
    print("Waiting for the stack ...")
    aerotrace.wait_for_eureka()
    agent = token("dummy.agent")
    aerotrace.wait_for_gateway(agent)
    client = Client(GATEWAY)
    _check_rate_limit(client, bearer(agent))

    scans = len(arrivals(options.rate, options.warmup + options.duration))
    bags = max(1, math.ceil(scans / len(TRIP)))
    print(f"Registering {bags} bags ...")
    tags = _register(bags)
    _wait_for_search(client, bearer(agent), tags)
    check(True, f"{bags} bags are registered and searchable")

    # A new token right before the load: it outlives the run (15 minutes).
    headers = bearer(token("dummy.agent"))
    accepted = []
    schedule = _schedule(options, client, headers, tags, secrets.token_hex(6), accepted)
    print(
        f"Sending {options.rate:g} scans/s and {options.read_rate:g} reads/s for"
        f" {options.warmup:g} + {options.duration:g} s ..."
    )
    samples = run_open_model(schedule, options.workers)

    print("Checking that every accepted scan is in its journey ...")
    lost = _lost_scans(client, bearer(token("dummy.agent")), accepted)
    return evaluate(samples, options.rate, options.warmup, options.duration, lost)


def main(argv=None):
    options = _arguments(argv)
    try:
        results = run_load_test(options)
    except (Failure, OSError, http.client.HTTPException) as failure:
        print(f"LOAD TEST COULD NOT RUN: {failure}", file=sys.stderr)
        return 1
    text = report(results, describe_machine())
    print("\n" + text)
    if options.output:
        with open(options.output, "w", encoding="utf-8", newline="\n") as file:
            file.write(text)
    return 0 if results["passed"] else 1


if __name__ == "__main__":
    sys.exit(main())
