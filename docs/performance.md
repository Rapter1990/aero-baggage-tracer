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
2. **Scans.** 100 `POST /api/v1/scans` a second through the gateway (barcode protocol, a new `Idempotency-Key` each). The bags take turns and each moves forward along its trip, so the risk rules have no reason to reject a transition (the script does not check this) and one bag's scans are 24 s apart.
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

Measured on 2026-12-08 on one developer laptop that ran both the stack and the load generator.

| Machine | |
|---------|-|
| Processor | Intel Core i7-10750H, 6 cores / 12 threads, 2.60 GHz |
| Memory | 16 GB (Docker VM: 7.7 GiB); other programs left 0.5 GB free during the passing run |
| Disk | SSD (SK hynix, 512 GB) |
| Operating system | Windows 10 Enterprise 10.0.19045, Docker Desktop (WSL 2), engine 28.0.1 |
| Load generator | Python 3.13.5 on the host |

### Passing run (commit `ad93671`, empty stack, default settings)

100 scans/s and 30 reads/s, 120 s measured after 120 s of warm-up.

| Request | Count | Failed | P50 ms | P95 ms | P99 ms | Max ms |
|---------|------:|-------:|-------:|-------:|-------:|-------:|
| scan | 12000 | 0 | 62 | 101 | 284 | 634 |
| read journey | 1200 | 0 | 9 | 29 | 160 | 490 |
| search by tag | 1200 | 0 | 12 | 30 | 67 | 470 |
| search by airport | 1200 | 0 | 16 | 40 | 78 | 457 |

| Limit | Measured | |
|-------|----------|-|
| Accepted scans/s ≥ 99 | 100.0 | PASS |
| P99 scan < 1000 ms | 284 ms | PASS |
| P95 read journey < 400 ms | 29 ms | PASS |
| P95 search by tag < 400 ms | 30 ms | PASS |
| P95 search by airport < 400 ms | 40 ms | PASS |
| Failed requests ≤ 0.1 % | 0 of 15600 | PASS |
| Accepted scans missing from the journeys = 0 | 0 | PASS |
| Bags search has not caught up on after 60 s = 0 | 0 | PASS |

Consumer lag after the run was 0 for the risk-streams, search and notification consumers (`kafka-consumer-groups.sh --describe --all-groups`).

### All runs

One pass is not the whole story, so every full run is listed.

| Run | What was different | Accepted scans/s | Read P95 | Result |
|-----|--------------------|-----------------:|---------:|--------|
| 1 | Gateway as it was, 30 s warm-up | 96.1 | about 23 s | fail |
| 2 | Gateway fixed, 30 s warm-up | 100.0 | 1.2 to 1.4 s | fail |
| 3 | 120 s warm-up | 99.9 | about 17 s | fail |
| 4 | 120 s warm-up, stack not recreated | - | - | no result: it hung and the Docker engine stopped answering |
| 5 | 120 s warm-up, after a Docker restart | 100.0 | 29 to 40 ms | **pass** |

- **Run 1** found a real limit. The gateway's HTTP client kept at most 5 connections to a service, so calls queued in the gateway: its mean latency reached 1.6 s while journey-service stayed near 50 ms with only 5 or 6 database connections busy. The gateway now allows 50 per service (`DownstreamHttpClientConfig`, `DownstreamConcurrencyTest`).
- **Run 2** was slow only in its first 60 to 75 s of load, with CPU at 90 to 100 % on a freshly started stack. The warm-up was therefore raised from 30 s to 120 s. The 30 s figures do not meet the target.
- **Run 3** had a stall of about 20 s inside the measured window: containers could not reach each other by name and the gateway received almost no requests. The cause was not established; low free memory on the laptop is a suspect, but run 5 passed with even less.
- **Run 4** was cut off by hand. What failed first was not recorded. The script now gives up after 200 failures in a row, or when requests are still waiting 120 s after the last one was due.

So the targets were met once in the three attempts made with the final settings (runs 3 to 5), and the two failures were not explained. Treat the pass as what this laptop can do on a good run, not as a figure it reproduces every time.

After the passing run the gateway gained a 2 s limit on waiting for a free connection (a `503` instead of up to 3 minutes). It acts only when all 50 connections to a service are busy.

### Finding: the outbox falls behind during the load

The journey-service relay publishes one event at a time and waits for Kafka to acknowledge it, which keeps the events of a bag in order. On this machine it did not keep up with 100 events/s at times: in the passing run up to 2950 events were waiting and the P95 delay from storing an event to publishing it was 28 s (both over the whole run, warm-up included; from Prometheus: `journey_outbox_pending_events`, `journey_outbox_publish_delay_milliseconds`). No accepted scan was missing from its journey, and search showed every bag's last scan within 60 s of the end, but risk and search see a scan late while the load lasts. Spec §17 sets no limit for this; a higher scan rate would need a faster relay first.

## What the numbers do not show

- The load generator runs on the same machine as the stack and competes for its CPU.
- One instance of each service and a single-broker Kafka: this says nothing about scaling out or failover.
- The latency of a scan is the time to the `202`: the event is then stored in the outbox, not yet consumed by risk or search. Of those only search is checked by the script; the consumer lag under Results was read by hand.
- The databases and indexes start nearly empty; two minutes of load do not show how they behave after months of data.
