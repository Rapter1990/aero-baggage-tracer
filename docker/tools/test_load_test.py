"""Tests of load_test.py: the scan plan, the pacing, the client and the verdict, without a stack."""

import json
import threading
import time
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import load_test
from load_test import Sample


def sample(kind, offset, latency=0.01, ok=True, status=202):
    return Sample(kind, offset, latency, offset + latency, status, ok)


class ScanPlanTest(unittest.TestCase):
    def test_a_bag_only_moves_forward_on_each_leg(self):
        order = ["CHECK_IN", "SORTING", "TRANSFER", "LOADED", "ARRIVED", "CLAIM"]
        previous = {}
        for index in range(30):
            step = load_test.scan_step(index, bags=3)
            leg = 1 if step.sequence <= len(load_test.FIRST_LEG) else 2
            if (step.bag, leg) in previous:
                self.assertGreaterEqual(
                    order.index(step.checkpoint), order.index(previous[step.bag, leg])
                )
            previous[step.bag, leg] = step.checkpoint

    def test_scans_go_round_the_bags_with_rising_sequences(self):
        steps = [load_test.scan_step(index, bags=3) for index in range(9)]
        self.assertEqual([0, 1, 2, 0, 1, 2, 0, 1, 2], [step.bag for step in steps])
        self.assertEqual([1, 1, 1, 2, 2, 2, 3, 3, 3], [step.sequence for step in steps])

    def test_more_scans_than_steps_stay_at_the_last_checkpoint(self):
        step = load_test.scan_step(25, bags=1)
        self.assertEqual(("CLAIM", 26), (step.checkpoint, step.sequence))


class PacingTest(unittest.TestCase):
    def test_arrivals_are_spaced_by_the_rate(self):
        offsets = load_test.arrivals(rate=100, seconds=2)
        self.assertEqual(200, len(offsets))
        self.assertAlmostEqual(0.01, offsets[1] - offsets[0])
        self.assertLess(offsets[-1], 2)

    def test_latency_counts_from_the_planned_time_not_the_send_time(self):
        # One worker, and the first call blocks it: the second is sent late and must show it.
        gate = threading.Event()

        def first():
            gate.wait(0.2)
            return 200, True

        samples = load_test.run_open_model(
            [(0.0, "scan", first), (0.01, "scan", lambda: (200, True))], workers=1
        )
        self.assertGreater(max(s.latency for s in samples if s.offset == 0.01), 0.15)

    def test_a_call_that_raises_is_a_failed_sample(self):
        def broken():
            raise OSError("connection refused")

        (only,) = load_test.run_open_model([(0.0, "scan", broken)], workers=1)
        self.assertEqual((None, False), (only.status, only.ok))


class GiveUpTest(unittest.TestCase):
    def test_a_stack_that_stopped_answering_ends_the_run(self):
        sent = []

        def refused():
            sent.append(1)
            raise OSError("connection refused")

        with self.assertRaises(load_test.Failure):
            load_test.run_open_model(
                [(n / 1000, "scan", refused) for n in range(500)], workers=1, give_up_after=10
            )
        self.assertLess(len(sent), 500)


    def test_a_run_far_past_its_end_is_cut_off(self):
        # Some requests still succeed, so failures in a row never add up.
        def slow():
            time.sleep(0.05)
            return 200, True

        with self.assertRaises(load_test.Failure):
            load_test.run_open_model([(0.0, "scan", slow)] * 100, workers=1, grace=0.1)


class _Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def do_POST(self):
        length = int(self.headers["Content-Length"])
        body = json.dumps({"data": json.loads(self.rfile.read(length))}).encode()
        self.send_response(202)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)
        # The server drops the kept-alive connection without announcing it.
        self.close_connection = True

    def log_message(self, *args):
        pass


class ClientTest(unittest.TestCase):
    def setUp(self):
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), _Handler)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.addCleanup(self.server.server_close)
        self.addCleanup(self.server.shutdown)

    def test_a_dropped_keep_alive_connection_is_replaced(self):
        client = load_test.Client(f"http://127.0.0.1:{self.server.server_port}")
        for number in range(3):
            status, body = client.request("POST", "/x", {"n": number}, {})
            self.assertEqual((202, {"n": number}), (status, body["data"]))


class _Stub:
    """Answers every read from a fixed table of path to (status, data)."""

    def __init__(self, answers):
        self.answers = answers

    def request(self, method, path, body, headers):
        status, data = self.answers[path]
        return status, {"data": data}


class AfterTheLoadTest(unittest.TestCase):
    accepted = [("1", 1, ("IST", "CHECK_IN")), ("1", 2, ("IST", "SORTING"))]

    def journey(self, *sequences, status=200):
        history = [{"deviceSequence": number} for number in sequences]
        return _Stub({"/api/v1/bags/1/journey": (status, {"history": history})})

    def search(self, airport, checkpoint):
        item = {"latestScan": {"airport": airport, "checkpoint": checkpoint}}
        return _Stub({"/api/v1/search/bags?bagTag=1": (200, {"items": [item]})})

    def test_an_unanswered_scan_in_the_history_cannot_hide_a_lost_one(self):
        self.assertEqual(1, load_test.lost_scans(self.journey(1, 3), {}, self.accepted))
        self.assertEqual(0, load_test.lost_scans(self.journey(1, 2), {}, self.accepted))

    def test_an_unreadable_journey_is_reported_as_unverified(self):
        self.assertIsNone(load_test.lost_scans(self.journey(status=503), {}, self.accepted))

    def test_search_must_show_the_last_accepted_scan_of_a_bag(self):
        behind = self.search("IST", "CHECK_IN")
        current = self.search("IST", "SORTING")
        self.assertEqual(1, load_test.stale_bags(behind, {}, self.accepted, seconds=0))
        self.assertEqual(0, load_test.stale_bags(current, {}, self.accepted, seconds=0))

    def test_search_ahead_of_the_last_answered_scan_is_not_behind(self):
        ahead = self.search("IST", "LOADED")
        self.assertEqual(0, load_test.stale_bags(ahead, {}, self.accepted, seconds=0))

    def test_an_empty_or_wrong_read_is_not_a_good_one(self):
        self.assertFalse(load_test.read_is_good("search by tag", "1", 200, {"data": {"items": []}}))
        self.assertFalse(load_test.read_is_good("read journey", "1", 200, {"data": {"bagTag": "2"}}))
        self.assertTrue(load_test.read_is_good("read journey", "1", 200, {"data": {"bagTag": "1"}}))


class VerdictTest(unittest.TestCase):
    def results(self, samples, lost=0, stale=0):
        return load_test.evaluate(
            samples, rate=10, warmup=1, duration=2, lost_scans=lost, stale_bags=stale
        )

    def good(self):
        scans = [sample("scan", i / 10) for i in range(30)]
        reads = [sample(kind, 1.5, status=200) for kind in load_test.READ_KINDS]
        return scans + reads

    def test_percentile_is_nearest_rank(self):
        self.assertEqual(95, load_test.percentile(list(range(1, 101)), 95))
        self.assertEqual(7, load_test.percentile([7], 95))

    def test_a_run_within_the_limits_passes(self):
        results = self.results(self.good())
        self.assertTrue(results["passed"], results["checks"])
        self.assertEqual(20, results["kinds"]["scan"]["count"])  # the warm-up is left out

    def test_slow_warm_up_requests_do_not_fail_the_run(self):
        slow = [sample("read journey", 0.5, latency=3.0, status=200)]
        self.assertTrue(self.results(self.good() + slow)["passed"])

    def test_a_slow_read_fails_the_run(self):
        slow = [sample("read journey", 2.0, latency=0.5, status=200)]
        self.assertFalse(self.results(self.good() + slow)["passed"])

    def test_refused_scans_fail_the_run(self):
        refused = [sample("scan", 2.0, ok=False, status=429)]
        self.assertFalse(self.results(self.good() + refused)["passed"])

    def test_a_backlog_that_stretches_the_run_fails_it(self):
        stretched = [
            sample("scan", s.offset, latency=2.0) if s.kind == "scan" else s for s in self.good()
        ]
        self.assertFalse(self.results(stretched)["passed"])

    def test_a_lost_scan_fails_the_run(self):
        self.assertFalse(self.results(self.good(), lost=1)["passed"])

    def test_a_stall_that_catches_up_fails_the_run(self):
        stalled = [sample("scan", 1.5, latency=1.2)]
        self.assertFalse(self.results(self.good() + stalled)["passed"])

    def test_a_search_index_left_behind_fails_the_run(self):
        self.assertFalse(self.results(self.good(), stale=3)["passed"])

    def test_checks_that_could_not_be_made_fail_but_keep_the_numbers(self):
        results = self.results(self.good(), lost=None, stale=None)
        self.assertFalse(results["passed"])
        self.assertIn("could not verify", load_test.report(results, {}))

    def test_no_read_samples_is_a_failure_not_a_pass(self):
        scans = [sample("scan", i / 10) for i in range(30)]
        self.assertFalse(self.results(scans)["passed"])

    def test_the_report_names_every_check_and_the_outcome(self):
        text = load_test.report(self.results(self.good()), {"CPU": "test"})
        self.assertIn("PASS", text)
        self.assertIn("read journey", text)
        self.assertIn("| CPU | test |", text)


if __name__ == "__main__":
    unittest.main()
