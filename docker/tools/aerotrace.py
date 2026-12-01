"""Shared helpers of seed.py and demo.py (standard library only).

Everything goes through the gateway with the dev accounts, as a reviewer would, except the two
things no public call offers: the leg ids (journey-service internal export) and the Eureka list.

The scripts run on the host against the ports docker-compose.yml publishes. The defaults are its
dev-only ones; if you override one (in .env or the shell), set the same variable for the script.
The scripts do not read .env themselves.

DEV_ACCOUNT_PASSWORD is different: it changes nothing in the stack, where the dev accounts'
password comes from the identity-service sample data. Set it only if you changed that password.
"""

import base64
import http.client
import json
import os
import sys
import time
import urllib.error
import urllib.request
from datetime import datetime, timedelta, timezone

GATEWAY = os.environ.get("GATEWAY_URL", "http://localhost:8080").rstrip("/")
JOURNEY = os.environ.get("JOURNEY_SERVICE_URL", "http://localhost:1113").rstrip("/")
# Not EUREKA_URL: that one is the services' address, with the password inside it.
EUREKA = os.environ.get("EUREKA_SERVER_URL", "http://localhost:8761").rstrip("/")
EUREKA_USER = os.environ.get("EUREKA_USER", "eureka")
EUREKA_PASSWORD = os.environ.get("EUREKA_PASSWORD", "eureka")
DEV_ACCOUNT_PASSWORD = os.environ.get("DEV_ACCOUNT_PASSWORD", "dummy-password-1")
EXPORT_TOKEN = os.environ.get("SEARCH_EXPORT_SERVICE_TOKEN", "aerotrace-local-export-token")

# A dummy passenger of the identity-service dev data, so dummy.passenger can read the bags.
PASSENGER_REF = "P-00000000000000000001"

# What must be UP in Eureka (the discovery-server does not register with itself).
EXPECTED_IN_EUREKA = {
    "API-GATEWAY",
    "CONFIG-SERVER",
    "IDENTITY-SERVICE",
    "JOURNEY-SERVICE",
    "RISK-STREAMS-SERVICE",
    "RECOVERY-SERVICE",
    "CAPACITY-SERVICE",
    "SEARCH-SERVICE",
    "NOTIFICATION-SERVICE",
}

RETRY_STATUSES = {429, 502, 503, 504}
RETRY_SECONDS = 90
# How long the gateway may take to learn about a service that has just started.
ROUTE_SECONDS = 150


class Failure(Exception):
    pass


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    """A redirect would send the tokens and passwords in the headers on to another address."""

    def redirect_request(self, *args, **kwargs):
        return None


_OPENER = urllib.request.build_opener(_NoRedirect)


def call(method, url, body=None, headers=None, retry_unsure=True):
    """Returns (status, parsed JSON or None); retries while the stack is still warming up.

    retry_unsure=False retries only a 429, which was certainly not processed: after any other
    failure the call may have taken effect, so a caller that must know it sent once gets it back.
    """
    retry_statuses = RETRY_STATUSES if retry_unsure else {429}
    data = None if body is None else json.dumps(body).encode()
    deadline = time.monotonic() + RETRY_SECONDS
    while True:
        request = urllib.request.Request(url, data=data, method=method)
        request.add_header("Accept", "application/json")
        if data is not None:
            request.add_header("Content-Type", "application/json")
        for name, value in (headers or {}).items():
            request.add_header(name, value)
        try:
            with _OPENER.open(request, timeout=35) as response:
                return response.status, _json(response.read())
        except urllib.error.HTTPError as error:
            if error.code not in retry_statuses or time.monotonic() > deadline:
                return error.code, _error_body(error)
        # HTTPException includes IncompleteRead: an answer that was cut off, which is how the
        # gateway shows that a service failed partway through. The call may have taken effect.
        except (
            urllib.error.URLError,
            TimeoutError,
            ConnectionError,
            http.client.HTTPException,
        ) as error:
            if not retry_unsure or time.monotonic() > deadline:
                raise Failure(f"{method} {url}: {error}") from error
        time.sleep(3)


def _error_body(error):
    """The parsed body of an error answer, or None if it cannot be read in full."""
    try:
        return _json(error.read())
    except (OSError, http.client.HTTPException):
        return None


def _json(raw):
    try:
        return json.loads(raw) if raw else None
    except ValueError:
        return None


def expect(what, status, body, *allowed):
    if status not in allowed:
        error = body or {}
        raise Failure(
            f"{what}: HTTP {status} {error.get('code', '')}, expected"
            f" {' or '.join(map(str, allowed))}."
            # The id to search the service logs for (docker compose logs, or Grafana).
            f" correlationId: {error.get('correlationId') or 'none'}"
        )
    return (body or {}).get("data")


def check(condition, message):
    if not condition:
        raise Failure(message)
    print(f"  ok: {message}")


def until_routed(what, method, path, expected, body=None, headers=None):
    """Repeats a request that changes nothing until the gateway routes it; returns its data.

    Until the gateway's own copy of the registry has a service, it answers 503 for it, and it can
    answer 502, 503 or 504 while a listed instance is starting or stopping. This can last half a
    minute after the service is healthy and listed in Eureka. Any other answer is final.
    """
    deadline = time.monotonic() + ROUTE_SECONDS
    while True:
        try:
            # One attempt per round, so that this deadline applies and not the one of call().
            status, answer = call(method, GATEWAY + path, body, headers, retry_unsure=False)
        except Failure:
            if time.monotonic() > deadline:
                raise
        else:
            if status not in RETRY_STATUSES or time.monotonic() > deadline:
                return expect(what, status, answer, expected)
        time.sleep(3)


def token(username):
    return until_routed(
        f"login as {username}",
        "POST",
        "/api/v1/auth/login",
        200,
        {"usernameOrEmail": username, "password": DEV_ACCOUNT_PASSWORD},
    )["accessToken"]


def wait_for_gateway(staff_token):
    """Waits until the gateway routes to the journey- and the capacity-service, with two reads."""
    print("Waiting until the gateway routes to the services ...")
    headers = bearer(staff_token)
    # No bag has this tag: 404 is the journey-service's own answer.
    until_routed(
        "reach the journey-service", "GET", "/api/v1/bags/0000000000/journey", 404,
        headers=headers,
    )
    until_routed(
        "reach the capacity-service", "GET", "/api/v1/capacity/resources", 200, headers=headers
    )
    print("  ok: the gateway routes to the journey- and capacity-service")


def bearer(access_token, **extra):
    return {"Authorization": f"Bearer {access_token}", **extra}


def iso(moment):
    return moment.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def now():
    return datetime.now(timezone.utc)


def itinerary():
    """IST -> FRA -> LHR, leaving in two hours: always in the future when the bag is new."""
    start = now() + timedelta(hours=2)
    return [
        {
            "flightNumber": "TK1587",
            "origin": "IST",
            "destination": "FRA",
            "departureAt": iso(start),
            "arrivalAt": iso(start + timedelta(hours=3)),
        },
        {
            "flightNumber": "LH902",
            "origin": "FRA",
            "destination": "LHR",
            "departureAt": iso(start + timedelta(hours=5)),
            "arrivalAt": iso(start + timedelta(hours=6, minutes=30)),
        },
    ]


def register_bag(agent, bag_tag):
    """Returns True when the bag was registered now, False when it already existed."""
    status, body = call(
        "POST",
        f"{GATEWAY}/api/v1/bags",
        {"bagTag": bag_tag, "passengerRef": PASSENGER_REF, "legs": itinerary()},
        bearer(agent),
    )
    if status == 409 and (body or {}).get("code") == "BAG_TAG_DUPLICATE":
        return False
    expect(f"register bag {bag_tag}", status, body, 201)
    return True


def journey(access_token, bag_tag):
    status, body = call(
        "GET", f"{GATEWAY}/api/v1/bags/{bag_tag}/journey", headers=bearer(access_token)
    )
    return expect(f"read journey {bag_tag}", status, body, 200)


def wait_for_eureka(seconds=300):
    """Waits until every expected application has an UP instance in the registry.

    EUREKA_SERVER_URL=none skips it: Minikube has no Eureka (k8s/README.md).
    """
    if EUREKA == "none":
        print("  skipped: no Eureka (EUREKA_SERVER_URL=none)")
        return
    credentials = f"{EUREKA_USER}:{EUREKA_PASSWORD}"
    headers = {"Authorization": "Basic " + base64.b64encode(credentials.encode()).decode()}
    deadline = time.monotonic() + seconds
    while True:
        up = set()
        try:
            # One attempt per round: with its own retries, call() would give up after
            # RETRY_SECONDS, long before this deadline.
            status, body = call(
                "GET", f"{EUREKA}/eureka/apps", headers=headers, retry_unsure=False
            )
            answer = f"HTTP {status}"
        except Failure as failure:
            status, body, answer = None, None, str(failure)
        if status == 200:
            for app in body["applications"]["application"]:
                if any(instance["status"] == "UP" for instance in app["instance"]):
                    up.add(app["name"])
        missing = EXPECTED_IN_EUREKA - up
        if not missing:
            print("  ok: every expected service is UP in Eureka")
            return
        if time.monotonic() > deadline:
            raise Failure(f"not UP in Eureka ({answer}): {', '.join(sorted(missing))}")
        time.sleep(5)


def run(main):
    try:
        main()
    except Failure as failure:
        print(f"FAILED: {failure}", file=sys.stderr)
        sys.exit(1)
