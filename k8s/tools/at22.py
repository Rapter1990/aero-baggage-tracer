"""AT-22 Restart a Minikube pod without losing committed recovery state.

    python k8s/tools/at22.py

Runs against the deployed stack (k8s/README.md) and opens its own port-forwards. Two checks:

1. AT-22: Kafka is stopped, so the events of a case stay unpublished, and the recovery-service is
   killed (SIGKILL). The case, its history and its events must be the same rows afterwards, a
   retried move must get the original answer, the case must carry on, and once Kafka is back every
   event must arrive there.
2. Scans are sent through the gateway while the journey-service (2 replicas) goes through a rolling
   update and then has one replica killed. Scans must be accepted during the update, and every
   accepted scan must be in the audit exactly once with its event in Kafka.

It signs in with the dev accounts, stops Kafka, kills containers and restarts a Deployment: for a
local cluster only. The Minikube profile must have the name of the context and the docker runtime.
"""

import base64
import json
import os
import secrets
import socket
import subprocess
import sys
import threading
import time
from pathlib import Path

CONTEXT = os.environ.get("KUBE_CONTEXT", "minikube")
NAMESPACE = "aerotrace"
GATEWAY_PORT = int(os.environ.get("AT22_GATEWAY_PORT", "18080"))
JOURNEY_PORT = int(os.environ.get("AT22_JOURNEY_PORT", "11113"))

# The shared helpers read these when they are imported.
os.environ["GATEWAY_URL"] = f"http://localhost:{GATEWAY_PORT}"
os.environ["JOURNEY_SERVICE_URL"] = f"http://localhost:{JOURNEY_PORT}"
sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "docker" / "tools"))

from aerotrace import (  # noqa: E402
    EXPORT_TOKEN,
    GATEWAY,
    JOURNEY,
    Failure,
    bearer,
    call,
    check,
    expect,
    now,
    register_bag,
    run,
    token,
    wait_for_gateway,
)

BAGS = 4
# Below the gateway's default limit of 10 requests a second for one user.
SCAN_PAUSE_SECONDS = 0.7
# A scan that is still not accepted after this long counts as an outage, not as a retry.
SCAN_DEADLINE_SECONDS = 30


def kubectl(*args, timeout=600, ok_codes=(0,)):
    result = subprocess.run(
        ["kubectl", "--context", CONTEXT, "-n", NAMESPACE, *args],
        capture_output=True,
        text=True,
        encoding="utf-8",
        timeout=timeout,
    )
    if result.returncode not in ok_codes:
        raise Failure(f"kubectl {' '.join(args[:3])}: {result.stderr.strip()}")
    return result.stdout


class PortForward:
    """kubectl port-forward to a Service. It holds on to one pod, so it is restarted if it ends."""

    def __init__(self, service, local_port, remote_port):
        self.local_port = local_port
        self.command = [
            "kubectl", "--context", CONTEXT, "-n", NAMESPACE,
            "port-forward", f"service/{service}", f"{local_port}:{remote_port}",
        ]
        self.stopped = threading.Event()
        self.process = None

    def __enter__(self):
        # Something already listening would answer instead of the cluster.
        with socket.socket() as probe:
            if probe.connect_ex(("127.0.0.1", self.local_port)) == 0:
                raise Failure(f"port {self.local_port} is already in use")
        self._start()
        threading.Thread(target=self._watch, daemon=True).start()
        deadline = time.monotonic() + 30
        while True:
            with socket.socket() as probe:
                if probe.connect_ex(("127.0.0.1", self.local_port)) == 0:
                    return self
            if time.monotonic() > deadline:
                self.__exit__()
                raise Failure(f"no port-forward on {self.local_port}")
            time.sleep(0.5)

    def _start(self):
        self.process = subprocess.Popen(
            self.command, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL
        )

    def _watch(self):
        while not self.stopped.wait(1):
            if self.process.poll() is not None:
                self._start()

    def __exit__(self, *exc):
        self.stopped.set()
        self.process.terminate()


def sql(query):
    out = kubectl(
        "exec", "postgres-0", "--",
        "sh", "-c", 'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -v ON_ERROR_STOP=1 -tAc "$0"',
        query,
    )
    return [line for line in out.splitlines() if line]


def topic_records(topic):
    # The tool must not take the broker's own heap settings: both share the pod's memory limit.
    # It ends with a timeout once it has read everything, so exit code 1 is expected.
    out = kubectl(
        "exec", "kafka-0", "--",
        "sh", "-c",
        "KAFKA_HEAP_OPTS=-Xmx128m /opt/kafka/bin/kafka-console-consumer.sh"
        ' --bootstrap-server kafka:9092 --topic "$0" --from-beginning --timeout-ms 20000',
        topic,
        ok_codes=(0, 1),
    )
    return [line for line in out.splitlines() if line.startswith("{")]


def pods(app):
    """The pods of one app that are not terminating: {name: pod}."""
    items = json.loads(kubectl("get", "pods", "-l", f"app={app}", "-o", "json"))["items"]
    return {p["metadata"]["name"]: p for p in items if "deletionTimestamp" not in p["metadata"]}


def uids(app):
    return {p["metadata"]["uid"] for p in pods(app).values()}


def container(pod):
    """(container id, restart count, ready) of the application container."""
    for status in pod["status"].get("containerStatuses", []):
        if status["name"] == "app":
            return status.get("containerID", ""), status["restartCount"], status["ready"]
    return "", 0, False


def crash(app, name):
    """SIGKILL from the node: no preStop, no SIGTERM, no graceful shutdown. Returns a condition
    that is true once Kubernetes has restarted the container and it is ready again."""
    container_id, restarts, _ = container(pods(app)[name])
    runtime_id = container_id.removeprefix("docker://")
    check(runtime_id and runtime_id != container_id, f"{name} runs on the docker runtime")
    result = subprocess.run(
        ["minikube", "-p", CONTEXT, "ssh", "--", "docker", "kill", "--signal=KILL", runtime_id],
        capture_output=True,
        text=True,
        timeout=120,
    )
    if result.returncode != 0:
        raise Failure(f"docker kill in {name}: {result.stderr.strip()}")

    def restarted():
        pod = pods(app).get(name)
        if pod is None:
            return False
        new_id, count, ready = container(pod)
        return ready and count > restarts and new_id != container_id

    return restarted


def rolled_out(app):
    kubectl("rollout", "status", f"deployment/{app}", "--timeout=600s", timeout=620)


def kafka(replicas):
    kubectl("scale", "statefulset/kafka", f"--replicas={replicas}")
    if replicas:
        kubectl("rollout", "status", "statefulset/kafka", "--timeout=600s", timeout=620)
    else:
        kubectl("wait", "--for=delete", "pod/kafka-0", "--timeout=300s", timeout=320)


def wait_until(what, condition, seconds=120):
    deadline = time.monotonic() + seconds
    while True:
        result = condition()
        if result:
            return result
        if time.monotonic() > deadline:
            raise Failure(f"timed out waiting until {what}")
        time.sleep(3)


def new_bag(agent):
    for _ in range(5):
        bag_tag = f"97{secrets.randbelow(10**8):08d}"
        if register_bag(agent, bag_tag):
            return bag_tag
    raise Failure("no free bag tag found")


def subject(access_token):
    part = access_token.split(".")[1]
    return json.loads(base64.urlsafe_b64decode(part + "=" * (-len(part) % 4)))["sub"]


def first_leg_id(bag_tag):
    after = f"{int(bag_tag) - 1:010d}"
    status, body = call(
        "GET",
        f"{JOURNEY}/internal/v1/export/bags?after={after}&size=1",
        headers={"X-Service-Token": EXPORT_TOKEN},
    )
    items = expect("read the leg ids", status, body, 200)["items"]
    check(items and items[0]["bagTag"] == bag_tag, "the journey export has the new bag")
    return items[0]["legs"][0]["legId"]


def committed_state(case_id):
    """The rows of the case, as PostgreSQL has them. published_at is left out: it may be set later."""
    return {
        "case": sql(
            "SELECT state, version, assigned_to, reservation_id FROM recovery.recovery_case"
            f" WHERE id = '{case_id}'"
        ),
        "history": sql(
            "SELECT version_after, from_state, to_state, actor, occurred_at, reason"
            f" FROM recovery.state_transition WHERE case_id = '{case_id}' ORDER BY version_after"
        ),
        "events": sql(
            "SELECT id, topic, md5(payload) FROM recovery.outbox_event"
            f" WHERE message_key = '{case_id}' ORDER BY seq"
        ),
    }


def recovery_restart(agent, admin):
    print("AT-22 restart the recovery-service pod without losing committed recovery state")
    bag_tag = new_bag(agent)
    leg_id = first_leg_id(bag_tag)
    status, body = call(
        "PUT",
        f"{GATEWAY}/api/v1/capacity/resources/{leg_id}",
        {"totalSlots": 5},
        bearer(admin),
    )
    expect("set the capacity of the leg", status, body, 200)

    print("  stopping Kafka, so that no event of the case can be published")
    kafka(0)
    try:
        case_id, final_version = restart_without_kafka(agent, bag_tag, leg_id)
    finally:
        print("  starting Kafka again")
        kafka(1)

    wait_until("the recovery outbox is published", lambda: unpublished(case_id) == 0, 300)
    versions = {
        json.loads(r)["payload"]["version"]
        for r in topic_records("recovery.case.changed.v1")
        if case_id in r
    }
    check(
        versions == set(range(1, final_version + 1)),
        f"Kafka has an event for every version 1..{final_version}",
    )


def unpublished(case_id):
    return int(
        sql(
            "SELECT count(*) FROM recovery.outbox_event"
            f" WHERE message_key = '{case_id}' AND published_at IS NULL"
        )[0]
    )


def restart_without_kafka(agent, bag_tag, leg_id):
    """Commits a case up to RESERVED, kills the recovery-service and checks what is left. Returns
    the case id and its last version."""
    status, body = call(
        "POST",
        f"{GATEWAY}/api/v1/recovery-cases",
        {"bagTag": bag_tag, "legId": leg_id, "reason": "AT-22"},
        bearer(agent, **{"Idempotency-Key": f"at22-open-{secrets.token_hex(8)}"}),
    )
    case = expect("open the case", status, body, 201)
    case_id = case["caseId"]
    cases = f"{GATEWAY}/api/v1/recovery-cases/{case_id}"

    def move(target, version, key):
        status, body = call(
            "PATCH",
            f"{cases}/transitions",
            {"targetState": target, "expectedVersion": version, "reason": "AT-22"},
            bearer(agent, **{"Idempotency-Key": key}),
        )
        return expect(f"move to {target}", status, body, 200)

    case = move("ASSESSING", case["version"], f"at22-assess-{case_id}")
    status, body = call(
        "PUT",
        f"{cases}/assignment",
        {"assignee": subject(agent), "expectedVersion": case["version"]},
        bearer(agent),
    )
    case = expect("assign the case", status, body, 200)
    reserve_key = f"at22-reserve-{case_id}"
    version_before_reserve = case["version"]
    reserved = move("RESERVED", version_before_reserve, reserve_key)

    before = committed_state(case_id)
    check(before["case"][0].startswith("RESERVED|"), "the case is committed as RESERVED")
    check(unpublished(case_id) == 4, "its 4 events are committed but not published")
    (name,) = pods("recovery-service")
    print(f"  killing {name} (SIGKILL)")
    wait_until("the recovery-service is ready again", crash("recovery-service", name), 600)

    after = committed_state(case_id)
    check(after["case"] == before["case"], "the case is unchanged")
    check(after["history"] == before["history"], f"all {len(before['history'])} history rows are there")
    check(after["events"] == before["events"], f"all {len(before['events'])} events are stored")

    check(unpublished(case_id) == 4, "and they are still waiting for Kafka")

    # The first call after the restart can meet a gateway connection to the old process; call()
    # retries.
    again = move("RESERVED", version_before_reserve, reserve_key)
    check(again["version"] == reserved["version"], "a retried move gets the original answer")
    moving = move("IN_TRANSIT", reserved["version"], f"at22-transit-{case_id}")
    check(moving["state"] == "IN_TRANSIT", "the case carries on to IN_TRANSIT")
    return case_id, moving["version"]


class ScanLoad(threading.Thread):
    """Sends scans one after another. A scan is retried with its key until it is accepted."""

    def __init__(self, agent, bag_tags):
        super().__init__(daemon=True)
        self.agent = agent
        self.bag_tags = bag_tags
        self.stop = threading.Event()
        self.accepted = {}
        self.retried = []
        self.failure = None

    def run(self):
        try:
            number = 0
            while not self.stop.is_set():
                number += 1
                self.send(number)
                time.sleep(SCAN_PAUSE_SECONDS)
        except Exception as error:  # noqa: BLE001 - reported by the main thread
            self.failure = error

    def send(self, number):
        bag_tag = self.bag_tags[number % len(self.bag_tags)]
        key = f"at22-scan-{bag_tag}-{number}"
        body = {
            "protocol": "BARCODE",
            "payload": {
                "bagTag": bag_tag,
                "airport": "IST",
                "checkpoint": "CHECK_IN" if number <= len(self.bag_tags) else "SORTING",
                "sequence": number,
                "scannedAt": now().strftime("%Y-%m-%dT%H:%M:%S+00:00"),
            },
        }
        deadline = time.monotonic() + SCAN_DEADLINE_SECONDS
        while True:
            try:
                status, answer = call(
                    "POST",
                    f"{GATEWAY}/api/v1/scans",
                    body,
                    bearer(self.agent, **{"Idempotency-Key": key}),
                    retry_unsure=False,
                )
            except Failure as failure:
                status, answer = str(failure), None
            if status == 202:
                self.accepted[key] = answer["data"]["scanId"]
                return
            retryable = not isinstance(status, int) or status == 429 or status >= 500
            if not retryable or time.monotonic() > deadline:
                raise Failure(f"scan {number} was not accepted: {status}")
            self.retried.append(status)
            time.sleep(1)


def journey_rolling_update(agent):
    print("journey-service: rolling update and pod restart under scan load")
    check(len(pods("journey-service")) == 2, "the journey-service has 2 pods")
    bag_tags = [new_bag(agent) for _ in range(BAGS)]
    load = ScanLoad(agent, bag_tags)
    load.start()

    def sending():
        if load.failure:
            raise Failure(f"the scan load stopped: {load.failure}")

    def accepted_after(count):
        def condition():
            sending()
            return len(load.accepted) >= count

        wait_until(f"{count} scans are accepted", condition, 240)

    try:
        accepted_after(10)
        old = uids("journey-service")
        print("  rolling update (kubectl rollout restart)")
        accepted_before = len(load.accepted)
        kubectl("rollout", "restart", "deployment/journey-service")
        rolled_out("journey-service")
        sending()
        accepted_during = len(load.accepted) - accepted_before
        during_rollout = len(load.retried)
        new = uids("journey-service")
        check(len(old) == 2 and len(new) == 2 and not old & new, "both pods were replaced")
        check(accepted_during >= 10, f"{accepted_during} scans were accepted during the update")
        accepted_after(len(load.accepted) + 10)

        victim = sorted(pods("journey-service"))[0]
        print(f"  killing {victim} (SIGKILL)")
        restarted = crash("journey-service", victim)
        accepted_after(len(load.accepted) + 10)

        def recovered():
            sending()
            return restarted()

        wait_until(f"{victim} is ready again", recovered, 600)
        accepted_after(len(load.accepted) + 10)
    finally:
        load.stop.set()
        load.join(SCAN_DEADLINE_SECONDS + 60)
    sending()
    check(not load.is_alive(), "the scan load has ended")

    sent = len(load.accepted)
    print(
        f"  {sent} scans accepted; retries: {during_rollout} during the rolling update,"
        f" {len(load.retried) - during_rollout} afterwards {sorted(set(map(str, load.retried)))}"
    )
    tags = ",".join(f"'{t}'" for t in bag_tags)
    rows = dict(
        line.split("|")
        for line in sql(
            f"SELECT event_id, id FROM journey.scan_audit WHERE bag_tag IN ({tags})"
        )
    )
    check(
        rows == load.accepted,
        f"the audit has each of the {sent} accepted scans exactly once and nothing else",
    )
    wait_until(
        "the journey outbox is published",
        lambda: sql(
            "SELECT count(*) FROM journey.outbox_event"
            f" WHERE message_key IN ({tags}) AND published_at IS NULL"
        ) == ["0"],
    )
    records = "\n".join(topic_records("baggage.scan.received.v1"))
    missing = [scan_id for scan_id in load.accepted.values() if scan_id not in records]
    check(not missing, f"zero lost events: Kafka has the event of all {sent} accepted scans")


def main():
    with PortForward("api-gateway", GATEWAY_PORT, 8080), PortForward(
        "journey-service", JOURNEY_PORT, 1113
    ):
        agent = token("dummy.agent")
        admin = token("dummy.admin")
        wait_for_gateway(agent)
        recovery_restart(agent, admin)
        # A fresh token: access tokens are short-lived and this part takes a few minutes.
        journey_rolling_update(token("dummy.agent"))
    print("AT-22 passed.")


if __name__ == "__main__":
    run(main)
