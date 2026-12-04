"""Post-deploy smoke test of the running stack (standard library only).

    python docker/tools/smoke.py

Three checks, all through the published ports and the dev accounts like seed.py and demo.py:
  1. the gateway is up and routes (a login and two reads through it),
  2. scan processing works end to end (register a bag, send a scan, read the journey it changed),
  3. Grafana answers and its Prometheus data source has HTTP server metrics of the journey-service.

GRAFANA_URL, GRAFANA_ADMIN_USER and GRAFANA_ADMIN_PASSWORD select Grafana; the defaults are the
dev-only ones of docker-compose.yml. Exit code 0 means the stack is fit to serve; 1 means it is not.
"""

import base64
import json
import os
import secrets
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from datetime import timedelta

import aerotrace
from demo import scan
from aerotrace import GATEWAY, bearer, check, journey, now, register_bag, token, wait_for_gateway

GRAFANA = os.environ.get("GRAFANA_URL", "http://localhost:3000").rstrip("/")
GRAFANA_USER = os.environ.get("GRAFANA_ADMIN_USER", "admin")
GRAFANA_PASSWORD = os.environ.get("GRAFANA_ADMIN_PASSWORD", "grafana")

METRIC = 'sum(http_server_requests_milliseconds_count{service_name="journey-service"})'
# Prometheus scrapes on an interval: the first request of a fresh stack may not be in it yet.
METRIC_SECONDS = 150


class SmokeFailure(Exception):
    pass


def sample_value(body):
    """The first sample of a Prometheus instant query answer; anything else is a failure."""
    if not isinstance(body, dict) or body.get("status") != "success":
        raise SmokeFailure(f"Prometheus did not answer with success: {body!r:.200}")
    result = (body.get("data") or {}).get("result") or []
    if not result:
        raise SmokeFailure("Prometheus has no sample for the query")
    return float(result[0]["value"][1])


def grafana_get(path):
    credentials = f"{GRAFANA_USER}:{GRAFANA_PASSWORD}"
    request = urllib.request.Request(GRAFANA + path)
    request.add_header("Authorization", "Basic " + base64.b64encode(credentials.encode()).decode())
    with urllib.request.urlopen(request, timeout=20) as response:  # noqa: S310 (fixed http URL)
        return json.loads(response.read())


def check_gateway_and_scan():
    print("1. The gateway routes")
    agent = token("dummy.agent")
    wait_for_gateway(agent)

    print("2. A scan is processed end to end")
    for _ in range(5):
        bag_tag = f"97{secrets.randbelow(10**8):08d}"
        if register_bag(agent, bag_tag):
            break
    else:
        raise SmokeFailure("no free bag tag found")
    sent = scan(agent, f"smoke-{secrets.token_hex(8)}", bag_tag, "CHECK_IN", 1,
                now() - timedelta(minutes=1))
    seen = journey(agent, bag_tag)
    check(seen["latestState"]["scanId"] == sent["scanId"], "the journey shows the scan sent")
    check(len(seen["history"]) == 1, "the audit history has one row")


def check_grafana_metrics():
    print("3. Grafana serves metrics of the journey-service")
    try:
        health = grafana_get("/api/health")
    except (urllib.error.URLError, OSError, ValueError) as error:
        raise SmokeFailure(f"Grafana is not reachable at {GRAFANA}: {error}") from error
    check(health.get("database") == "ok", "Grafana reports a healthy database")
    query = urllib.parse.urlencode({"query": METRIC})
    path = f"/api/datasources/proxy/uid/prometheus/api/v1/query?{query}"
    deadline = time.monotonic() + METRIC_SECONDS
    while True:
        try:
            value = sample_value(grafana_get(path))
            if value > 0:
                break
            problem = "the request counter is still 0"
        except (SmokeFailure, urllib.error.URLError, OSError, ValueError) as error:
            problem = str(error)
        if time.monotonic() > deadline:
            raise SmokeFailure(f"no journey-service metrics in Grafana: {problem}")
        time.sleep(5)
    check(True, f"Prometheus has {int(value)} journey-service requests, read through Grafana")


def run_smoke():
    """Raises SmokeFailure on the first check that fails."""
    try:
        check_gateway_and_scan()
        check_grafana_metrics()
    except aerotrace.Failure as failure:
        raise SmokeFailure(str(failure)) from failure


def main():
    try:
        run_smoke()
    except SmokeFailure as failure:
        print(f"SMOKE FAILED: {failure}", file=sys.stderr)
        return 1
    print("Smoke test passed.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
