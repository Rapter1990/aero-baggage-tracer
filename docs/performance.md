# Performance benchmark: 100 scans/s (issue #22, spec §17)

Targets: **100 scans/s sustained for 2 minutes**, and **P95 of the read APIs below 400 ms** after warm-up.

## Run it

Needs Docker with about 8 GB of memory and Python 3 (standard library only). From the repository root:

```powershell
docker compose -f docker-compose.yml -f docker/performance.compose.yml up -d --build --wait
```

```powershell
python docker/tools/load_test.py --output performance-results.md
```

The run takes about six minutes once the stack is healthy. The script exits with 0 only if every limit below is met. The targets are those of the default load: a run with other numbers is not this benchmark. `--rate`, `--read-rate`, `--duration`, `--warmup` and `--workers` change the load; `GATEWAY_URL` and the other variables of `docker/tools/aerotrace.py` point it elsewhere.

`docker/performance.compose.yml` raises the gateway's per-caller rate limit (default 10 a second, burst 20), because the whole load comes from one account. Nothing else differs from the default stack: one instance of each service, trace sampling at 100 %, structured logs and metrics all on. Never use the override on a shared deployment.

## Method

1. **Data.** One bag for every ten scans (2400 at the default load) is registered, each with the itinerary IST → FRA → LHR leaving in two hours. The script waits until search has them.
2. **Scans.** 100 `POST /api/v1/scans` a second through the gateway (barcode protocol, a new `Idempotency-Key` each). The bags take turns and each moves forward along its trip, so the risk rules have no reason to reject a transition (the script does not check this) and one bag's scans are about 15 s apart.
3. **Reads, at the same time.** 30 a second, split evenly: the journey of a random bag, a search by bag tag, and a search by airport (page of 20). An empty answer counts as a failure.
4. **Pacing.** Open model: each request is sent when it is due, whether or not earlier ones have answered, and its latency is counted from the due time. At most 64 are in flight (`--workers`); beyond that requests wait their turn, and the wait is part of their latency. A stall therefore shows in the percentiles and cannot slow the load down unnoticed.
5. **Warm-up.** The first 120 s of load are left out of every number; the next 120 s are measured. A freshly started stack needs about 75 s of load before its JVMs have compiled the hot paths (see Results).
6. **Afterwards.** Search must show every bag at its last accepted scan within 60 s, which follows the events through the outbox, Kafka and the search consumer. Every journey is then read: each accepted scan must be in its history.

## Limits

| Limit | Origin |
|-------|--------|
| Accepted scans/s ≥ 99 over the measured window (answers that fall behind lengthen the window) | 100 scans/s sustained; 1 % allows for the last answers |
| P99 of the scans < 1000 ms (a stall that catches up would not move the average rate) | this benchmark |
| P95 of each of the three reads < 400 ms | spec §17 |
| Failed requests (scans and reads) ≤ 0.1 % | this benchmark |
| No accepted scan missing from its journey | this benchmark |
| No bag behind in search 60 s after the load | this benchmark |

Percentiles are nearest-rank.

## Results

RESULTS_PLACEHOLDER

## What the numbers do not show

- The load generator runs on the same machine as the stack and competes for its CPU.
- One instance of each service and a single-broker Kafka: this says nothing about scaling out or failover.
- The latency of a scan is the time to the `202`: the event is then stored in the outbox, not yet consumed by risk, search or recovery. Of those only search is checked by the script; the consumer lag under Results was read by hand.
- The databases and indexes start nearly empty; two minutes of load do not show how they behave after months of data.
