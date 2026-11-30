"""Sends a duplicate and a late scan through the gateway and checks what the journey keeps.

    python docker/tools/demo.py

Every run registers a new bag, and the scan times are relative to now, so it can be repeated.
"""

import secrets
from datetime import timedelta

from aerotrace import (
    GATEWAY,
    bearer,
    call,
    check,
    expect,
    journey,
    now,
    register_bag,
    run,
    token,
    wait_for_eureka,
    wait_for_gateway,
)

# Older than the journey-service's default JOURNEY_LATE_EVENT_GRACE of 10 minutes.
LATE_BY = timedelta(minutes=30)


def scan(agent, key, bag_tag, checkpoint, sequence, scanned_at, retry_unsure=True):
    status, body = call(
        "POST",
        f"{GATEWAY}/api/v1/scans",
        {
            "protocol": "BARCODE",
            "payload": {
                "bagTag": bag_tag,
                "airport": "IST",
                "checkpoint": checkpoint,
                "sequence": sequence,
                "scannedAt": scanned_at.strftime("%Y-%m-%dT%H:%M:%S+00:00"),
            },
        },
        bearer(agent, **{"Idempotency-Key": key}),
        retry_unsure,
    )
    return expect(f"{checkpoint} scan", status, body, 202)


def new_bag(agent):
    for _ in range(5):
        bag_tag = f"98{secrets.randbelow(10**8):08d}"
        if register_bag(agent, bag_tag):
            return bag_tag
    raise SystemExit("FAILED: no free bag tag found")


def main():
    print("Waiting for every service in Eureka ...")
    wait_for_eureka()

    agent = token("dummy.agent")
    wait_for_gateway(agent)
    bag_tag = new_bag(agent)
    run_id = secrets.token_hex(8)
    print(f"Bag {bag_tag}")

    print("1. A scan, then the same scan again with the same Idempotency-Key (duplicate)")
    scanned_at = now() - timedelta(minutes=1)
    # Sent once only: a hidden retry would turn this first answer into the duplicate one.
    first = scan(agent, f"demo-{run_id}-1", bag_tag, "CHECK_IN", 1, scanned_at, retry_unsure=False)
    again = scan(agent, f"demo-{run_id}-1", bag_tag, "CHECK_IN", 1, scanned_at)
    check(first["duplicate"] is False, "the first send is not a duplicate")
    check(again["duplicate"] is True, "the second send is answered 202 with duplicate: true")
    check(again["scanId"] == first["scanId"], "both answers name the same scan")
    seen = journey(agent, bag_tag)
    check(len(seen["history"]) == 1, "the audit history has one row")
    check(seen["latestState"]["scanId"] == first["scanId"], "the journey changed once")
    state_before = seen["latestState"]

    print(f"2. A scan whose event time is {int(LATE_BY.total_seconds() // 60)} minutes old (late)")
    late = scan(agent, f"demo-{run_id}-2", bag_tag, "SORTING", 2, now() - LATE_BY)
    # lateEvent is how the API shows the LATE_EVENT flag of BR-06.
    check(late["lateEvent"] is True, "it is accepted and flagged late (lateEvent: true)")
    seen = journey(agent, bag_tag)
    rows = [row for row in seen["history"] if row["scanId"] == late["scanId"]]
    check(len(seen["history"]) == 2 and len(rows) == 1, "it is kept in the audit history")
    check(rows[0]["lateEvent"] is True, "its audit row is flagged late")
    check(rows[0]["applied"] is False, "it was not applied to the journey")
    check(seen["latestState"] == state_before, "the journey state is unchanged")

    print("Demo passed.")


if __name__ == "__main__":
    run(main)
