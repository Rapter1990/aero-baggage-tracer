"""Checks tracing and logging on the running stack (issue #19).

    python docker/tools/trace_check.py

AT-20: registers a bag through the gateway and finds one Tempo trace that holds the gateway, the
journey-service, the Kafka send of the outbox relay and the search-service consumer.
AT-21: finds a log line of the journey-service in Loki with that trace's id.

Tempo and Loki are read through Grafana (GRAFANA_URL, GRAFANA_ADMIN_USER, GRAFANA_ADMIN_PASSWORD;
the defaults are those of docker-compose.yml). Exits non-zero if a check fails.
"""

import base64
import json
import os
import secrets
import time
import urllib.error
import urllib.parse
import urllib.request

from aerotrace import check, register_bag, run, token, wait_for_eureka, wait_for_gateway

GRAFANA = os.environ.get("GRAFANA_URL", "http://localhost:3000").rstrip("/")
GRAFANA_USER = os.environ.get("GRAFANA_ADMIN_USER", "admin")
GRAFANA_PASSWORD = os.environ.get("GRAFANA_ADMIN_PASSWORD", "grafana")
WAIT_SECONDS = 90


def grafana(path):
    auth = base64.b64encode(f"{GRAFANA_USER}:{GRAFANA_PASSWORD}".encode()).decode()
    request = urllib.request.Request(GRAFANA + path, headers={"Authorization": "Basic " + auth})
    try:
        with urllib.request.urlopen(request, timeout=30) as response:
            return json.load(response)
    except urllib.error.HTTPError as error:
        raise SystemExit(f"FAILED: {error.code} for {path}: {error.read()[:300].decode()}")


def tempo(path):
    return grafana("/api/datasources/proxy/uid/tempo/" + path)


def loki(path):
    return grafana("/api/datasources/proxy/uid/loki/loki/" + path)


def new_bag(agent):
    for _ in range(5):
        bag_tag = f"97{secrets.randbelow(10**8):08d}"
        if register_bag(agent, bag_tag):
            return bag_tag
    raise SystemExit("FAILED: no free bag tag found")


def spans_by_service(trace):
    found = {}
    for batch in trace.get("batches", []):
        service = next(
            a["value"]["stringValue"]
            for a in batch["resource"]["attributes"]
            if a["key"] == "service.name"
        )
        for scope in batch.get("scopeSpans", []):
            for span in scope["spans"]:
                found.setdefault(service, set()).add(span["name"])
    return found


def complete(spans):
    return (
        "api-gateway" in spans
        and any("bags" in name for name in spans.get("journey-service", ()))
        and "outbox publish" in spans.get("journey-service", ())
        and any(name.startswith("index ") for name in spans.get("search-service", ()))
    )


def find_trace(since):
    query = '{ resource.service.name = "journey-service" && name =~ "http post /api/v1/bags" }'
    deadline = time.time() + WAIT_SECONDS
    last = {}
    while time.time() < deadline:
        found = tempo(
            "api/search?" + urllib.parse.urlencode({"q": query, "start": int(since) - 30, "end": int(time.time()) + 60, "limit": 20})
        )
        for hit in found.get("traces", []):
            if int(hit["startTimeUnixNano"]) / 1e9 < since:
                continue  # an earlier request, not the bag registered above
            spans = spans_by_service(tempo("api/traces/" + hit["traceID"]))
            last = spans
            if complete(spans):
                return hit["traceID"].zfill(32), spans
        time.sleep(3)
    print("  spans of the last trace found:", {k: sorted(v) for k, v in last.items()})
    return None, last


def main():
    print("Waiting for every service in Eureka ...")
    wait_for_eureka()
    agent = token("dummy.agent")
    wait_for_gateway(agent)

    since = time.time() - 5
    bag_tag = new_bag(agent)
    print(f"Registered bag {bag_tag} through the gateway")

    print("AT-20: one trace through gateway, journey-service, Kafka send and consumer")
    trace_id, spans = find_trace(since)
    check(trace_id is not None, "a trace holds the gateway, the journey-service, the Kafka send and the search-service consumer")
    print(f"  trace {trace_id}: " + ", ".join(f"{k} ({len(v)} span names)" for k, v in sorted(spans.items())))

    print("AT-21: a log line in Loki with the trace's id")
    deadline = time.time() + WAIT_SECONDS
    lines = []
    while time.time() < deadline and not lines:
        result = loki(
            "api/v1/query_range?"
            + urllib.parse.urlencode(
                {
                    "query": '{service_name=~"journey-service"} | trace_id="%s" |= "Registered a bag"' % trace_id,
                    "limit": 20,
                    "start": int((since - 60) * 1e9),
                }
            )
        )
        lines = [v for stream in result["data"]["result"] for v in stream["values"]]
        if not lines:
            time.sleep(3)
    check(lines, f"Loki has the registration log line of that request, with trace_id {trace_id}")
    print(f"  {len(lines)} matching log line(s)")


if __name__ == "__main__":
    run(main)
