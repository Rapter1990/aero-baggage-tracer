"""Seeds one sample journey and the recovery capacity of its legs. Safe to run again.

    python docker/tools/seed.py
"""

from aerotrace import (
    EXPORT_TOKEN,
    GATEWAY,
    JOURNEY,
    bearer,
    call,
    check,
    expect,
    journey,
    register_bag,
    run,
    token,
    wait_for_eureka,
    wait_for_gateway,
)

BAG_TAG = "9900000001"
SLOTS_PER_LEG = 5


def leg_ids(bag_tag):
    """The export is keyset-paged by bag tag: the page after the tag just below is this bag."""
    after = f"{int(bag_tag) - 1:010d}"
    status, body = call(
        "GET",
        f"{JOURNEY}/internal/v1/export/bags?after={after}&size=1",
        headers={"X-Service-Token": EXPORT_TOKEN},
    )
    items = expect("read the leg ids from the journey export", status, body, 200)["items"]
    if not items or items[0]["bagTag"] != bag_tag:
        raise SystemExit(f"FAILED: the journey export has no bag {bag_tag}")
    return [leg["legId"] for leg in items[0]["legs"]]


def main():
    print("Waiting for every service in Eureka ...")
    wait_for_eureka()
    print("  ok: every expected service is UP in Eureka")

    agent = token("dummy.agent")
    admin = token("dummy.admin")
    wait_for_gateway(agent)

    created = register_bag(agent, BAG_TAG)
    print(f"Bag {BAG_TAG}: {'registered' if created else 'already there'}")
    seen = journey(agent, BAG_TAG)
    check(len(seen["itinerary"]) == 2, f"bag {BAG_TAG} has its two legs (IST-FRA-LHR)")

    # One capacity resource per leg, with the leg id as resource id. Setting the same total again
    # changes nothing, so a second run adds no resource and no slot.
    for leg_id in leg_ids(BAG_TAG):
        status, body = call(
            "PUT",
            f"{GATEWAY}/api/v1/capacity/resources/{leg_id}",
            {"totalSlots": SLOTS_PER_LEG},
            bearer(admin),
        )
        resource = expect(f"set the capacity of leg {leg_id}", status, body, 200)
        check(
            resource["totalSlots"] == SLOTS_PER_LEG,
            f"leg {leg_id} has {SLOTS_PER_LEG} recovery slots",
        )

    print(f"Seed done. Journey: GET {GATEWAY}/api/v1/bags/{BAG_TAG}/journey")


if __name__ == "__main__":
    run(main)
