# Verification and performance

## Reliability evidence

| Check | Evidence |
| --- | --- |
| Concurrent idempotent requests and ingest rollback | [Ingest transaction tests](../src/test/java/gateway/event/IngestTransactionTest.java) |
| Concurrent claims, bounded retries, and circuit recovery | [Delivery claim tests](../src/test/java/gateway/delivery/DeliveryClaimTest.java) |
| Signed HTTPS, result-commit crash simulation, DNS checks, cross-tenant access, and replay | [Gateway integration tests](../src/test/java/gateway/delivery/M1IntegrationTest.java) |
| Committed-only live frames, tenant isolation, and revocation | [WebSocket integration tests](../src/test/java/gateway/stream/EventStreamIntegrationTest.java) |
| Backpressure disconnect | [Stream handler test](../src/test/java/gateway/stream/EventStreamHandlerTest.java) |
| Forwarding to a local receiver and reconnect behavior | [Python CLI tests](../cli/test_webhook_forward.py) |

The local verification run passed 51 Java tests and 3 Python tests. Run `mvn verify` with Docker running and `python -m unittest discover -s cli -v` after installing the [CLI requirements](../cli/requirements.txt).

## Sustained ingest and enqueue

Run from the repository root with Python 3.11+, Docker Compose 2.24.4+ (for `!override`) and Linux containers using cgroup v2. Reserve several hundred MB for database growth in addition to image space. The script creates an isolated Compose project, starts PostgreSQL and the gateway, and runs k6 on the same Docker network. It requires image and dependency downloads on first use. It leaves your normal lab and database untouched.

```sh
python3 benchmarks/test_sustain.py -v
python3 benchmarks/sustain.py
python3 benchmarks/sustain.py --confirm
python3 -m venv target/plots
target/plots/bin/python -m pip install matplotlib==3.11.2
target/plots/bin/python benchmarks/plot.py target/sustained.json
```

The [runner](sustain.py) writes `target/sustained.json` after each stage. The [plotter](plot.py) verifies the complete stage sequence and writes `throughput.png` and `resources.png` beside its input. To regenerate the checked-in figures alone, use `benchmarks/sustained.json` as input. Allow about six minutes plus setup for the primary run. The optional `--confirm` command repeats the 10-second warm-up and 180-second stage in a fresh project, writing `target/confirmation.json`. The figures use only the primary run. Only its randomly named project and temporary volumes are removed at exit.

### How to interpret the numbers

- Each stage gets a fresh tenant, a new bearer key and one inert endpoint fixture inserted directly into the database. No outbound network delivery occurs. k6 sends a small JSON body, `{"benchmark":"load"}`, to `POST /v1/events` with a different idempotency key each time. The API authenticates, stores the bytes and inserts one pending delivery in a transaction. The response check requires HTTP 202 and a string event ID.
- The worker is disabled to isolate writes. The same database and JVM stay up across stages. Previous tenants' rows accumulate, and a separate SQL count per tenant checks accepted responses against committed events and pending jobs. A mismatch stops the run. Equal counts are a reconciliation check, not a per-ID audit.
- k6 uses constant arrivals, a fixed pool of at least 256 preallocated virtual users. The pool also budgets one VU per four requests/s, equivalent to 250 ms of in-flight work at the target rate. A dropped iteration is a request the generator did not start. The observed rate counts HTTP requests actually made. Latency measures k6 HTTP request duration for issued requests, including response transfer. It excludes dropped iterations and time waiting for webhook delivery.
- The pass rule requires all requests accepted, no HTTP failures or dropped iterations, p95 below 250 ms and successful k6 thresholds. A threshold failure (k6 exit 99) sets `passed` to false so the remaining overload probes can still run. The runner exiting successfully means data collection completed. Inspect each stage’s `passed` flag for performance acceptance. Treat the three-minute stage separately from the short probes. A single staircase cannot establish maximum sustainable throughput or exclude a memory leak.
- CPU cores are the change in each container's `cpu.stat` usage divided by elapsed time. A value of 1 means one fully used logical CPU. `memory.current` includes cache and non-heap memory. Samples occur roughly every five seconds during k6 execution, including small startup overhead. Peaks are sampled maxima. The resource chart concatenates nominal stage durations and omits inter-stage setup. It excludes the load generator's own usage.

### Recorded environment and limitations

The original run and its repeat were measured December 19, 2026. The VU allocation and JDBC pool experiments ran December 20, 2026, on the same Apple M1 with 8 GB RAM. Docker Desktop exposed 8 logical CPUs and 3,918 MiB to the Linux VM. Gateway revision `b7462d8` ran on Temurin 21.0.13.1 with PostgreSQL 17.12 and k6 2.4.0 (linux/arm64). The regular Compose lab and unrelated local services stayed up. The database, gateway and generator shared this machine. No public network or receiver participated.

[Results and charts](../README.md#sustained-load-and-performance-profile) · [Primary run](sustained.json) · [Intermediate allocation experiment](preallocated-80.json) · [Original allocation run](original-vu-run.json) · [Original 100 req/s repeat](confirmation.json)

## Latency spike investigation

Two fresh Compose projects ran the same warm-up and 30-second probes. The benchmark changed the HikariCP pool from 10 to 20 connections. k6 recorded time waiting for the first response byte and time blocked before sending. The runner sampled HikariCP and JVM metrics roughly every five seconds. Pool and pause maxima are the highest observed values within each stage. Short peaks can escape sampling.

| Target req/s | JDBC pool | HTTP p95 | First-byte wait p95 | Peak pool waiters | Max sampled GC pause | Dropped starts |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 250 | 10 | 456.26 ms | 456.00 ms | 54 | 54 ms | 198 |
| 250 | 20 | 76.61 ms | 75.21 ms | 0 | 26 ms | 0 |
| 2,000 | 10 | 1,079.11 ms | 1,076.31 ms | 188 | 193 ms | 18,139 |
| 2,000 | 20 | 516.60 ms | 515.48 ms | 180 | 38 ms | 8,346 |

![HTTP latency and peak sampled JDBC connection waiters with both pool sizes](latency-investigation.png)

At both rates, p95 time before sending stayed under 0.05 ms. The gateway accumulated connection waiters while clients waited for responses. At 2,000 req/s, the 10-connection run also recorded 31 pool timeouts. The 20-connection probe recorded zero timeouts, but connection acquisition still reached 1.71 s and k6 exhausted all 500 virtual users. This places a bottleneck at connection acquisition. The samples cannot attribute all the delay to one database operation.

The isolated benchmark now uses 20 connections. The regular local lab retains its existing connection settings. Each comparison uses one trial per setting on a shared Docker VM, so compare the independent full rerun before generalizing the size of the improvement.

```sh
python3 benchmarks/sustain.py --profile 10
python3 benchmarks/sustain.py --profile 20
target/plots/bin/python benchmarks/plot_spikes.py target/profile-10.json target/profile-20.json
```

[10-connection probe](profile-10.json) · [20-connection probe](profile-20.json) · [Previous full run](pre-pool-sustained.json)

### PostgreSQL wait samples

During the full rerun at 2,000 req/s, a separate local observer queried `pg_stat_activity` about once a second. It counted active database sessions by wait type and event, excluding its own connection. The snapshots contain 61 session observations for `LWLock/WALWrite` and 15 for `IO/WalSync`. These waits relate to writing and syncing the write-ahead log. They show that durable commits contributed to database-side waiting. Snapshot counts cannot identify how much time any individual HTTP request spent there. [Raw snapshots](postgres-waits.psv) · [PostgreSQL wait event definitions](https://www.postgresql.org/docs/17/monitoring-stats.html)

The full rerun passed the 100, 250, and 2,000 req/s stages. The 500 and 1,000 req/s stages still missed starts. Commit durability stayed enabled.

## Concurrent delivery and worker recovery

Run the opt-in benchmark with Java 21, Maven and Docker, then render the chart from the resulting JSON.

```sh
mvn -DdeliveryBenchmark=true '-Dtest=M1IntegrationTest#measureConcurrentDrainAndLeaseRecovery' test
target/plots/bin/python benchmarks/plot_delivery.py target/concurrency-recovery.json
```

Each drain starts with 32 queued jobs across four endpoint rows and one local HTTPS receiver. The receiver delays response headers by 100 ms. One run uses one worker and the other uses four independently polling worker instances. They share one JVM, JDBC pool and PostgreSQL database. The harness waits 500 ms between polls per worker. Existing per-endpoint pacing applies. It samples unfinished jobs every 200 ms, so drain time includes up to roughly one sample interval after the last commit. Completion latency is enqueue to successful attempt finish as recorded by PostgreSQL. Attempt latency is claim to recorded finish. Percentiles use nearest rank. Each run checks all 32 HMACs and requires 32 unique webhook IDs across exactly 32 requests.

For recovery, PostgreSQL rejects the first success update after the receiver accepts the webhook. The failed worker stops polling and a replacement worker starts. This simulates an abandoned claim at the result-commit boundary in one process. It preserves the actual 30-second lease and jittered retry delay. The recovery clock starts immediately after the failed result transaction rolls back. The replacement marks the original attempt unknown, then sends the same body and webhook ID again with a valid signature. The receiver sees one duplicate request. A receiver can use the webhook ID for deduplication, but this fixture does not apply a business side effect.

The endpoint is a controlled loopback TLS test fixture. The results describe this local batch and injected failure. They do not measure production network latency or process restart time.

[Recorded data](concurrency-recovery.json) · [Chart](concurrency-recovery.png)

### Actual worker process kill

Run the separate process benchmark with Java 21, Maven and Docker on macOS or Linux.

```sh
mvn -DdeliveryBenchmark=true '-Dtest=M1IntegrationTest#measureWorkerProcessKill' test
target/plots/bin/python benchmarks/plot_process_kill.py target/process-kill.json
```

The fixture queues eight jobs in disposable PostgreSQL and uses a controlled local TLS receiver. A test-only database trigger pauses the first worker while it is saving a successful result. The harness waits for PostgreSQL to confirm the advisory-lock wait, then forcibly kills the JVM and checks that the result transaction rolled back. A fresh JVM resumes polling the same database. The harness leaves the 30-second lease and retry schedule intact.

Timing starts immediately before issuing the kill and uses the database clock. It includes replacement JVM startup and the wait for lease expiry. Recovery is the timestamp when the original attempt is marked unknown. Retry completion is the commit of the replacement attempt. Lost jobs are queued jobs without a successful final state when the run completes. Duplicate sends are observed HTTPS requests beyond the number of distinct webhook IDs. The fixture verifies all signatures and checks that the repeated ID carries identical bytes. It does not simulate a receiver-side business transaction.

[Raw process-kill results](process-kill.json) · [Chart](process-kill.png)

## Signed delivery burst

On December 19, 2026, one local run on the same M1 used Java 21, PostgreSQL 17 in Testcontainers and a loopback TLS receiver. The [opt-in integration benchmark](../src/test/java/gateway/delivery/M1IntegrationTest.java) uses MockMvc for authenticated ingestion. It submits 20 distinct orders twice each before starting one worker. The receiver returns 503 once and 204 thereafter. The harness calls the real worker poll method with a 500 ms delay between calls. It never advances the database clock or skips the endpoint cooldown.

```sh
mvn -DdeliveryBenchmark=true '-Dtest=M1IntegrationTest#measureSignedDeliveryBurst' test
```

After a successful run, compare `target/delivery.json` with the [recorded attempt rows](local-delivery.json). The test checks 20 events, 20 jobs, 21 valid HMACs, 20 distinct webhook IDs and 20 successful final states. The default suite skips this longer experiment.

| PostgreSQL interval | Samples | p50 | p95 | Max |
| --- | ---: | ---: | ---: | ---: |
| Enqueue to first attempt | 20 | 9.78 s | 19.17 s | 20.21 s |
| Attempt start to recorded finish | 21 | 18.40 ms | 83.02 ms | 88.15 ms |
| Enqueue to successful finish | 20 | 10.82 s | 20.23 s | 21.42 s |

Use nearest-rank percentiles, sorting the relevant field and taking position `ceil(p × sample count)` starting at 1. Use `start_ms` where `attempt_no = 1`, all `attempt_ms`, and `finish_ms` where `http_status = 204`, respectively. Times are relative to each job's creation unless measuring the attempt itself.

**Why the long wait?** The endpoint has a one-second cooldown after each result. A burst queues behind earlier work. The 503 job finished its second attempt after 21.42 seconds, including queue wait and backoff. A fast local receiver alone cannot eliminate that delay. This small, single-endpoint run exercises the queue and retry policy. Public network latency, multi-endpoint capacity and sustained saturation remain unmeasured.

## Measured local baseline

Measured on December 19, 2026, on an Apple M1 with 8 GB of RAM. The gateway and load generator ran on the host and PostgreSQL 17.12 ran in Docker Desktop. Java 21.0.1 and k6 2.4.0 were used. After a five-second warm-up, each measured workload ran once for 20 seconds in the order shown.

| Target | Observed | p95 latency | Accepted | Stored in PostgreSQL | HTTP failures | Dropped iterations |
| --- | --- | --- | --- | --- | --- | --- |
| 25 req/s | 25.00 req/s | 18.07 ms | 500 | 500 | 0% | 0 |
| 100 req/s | 100.01 req/s | 10.49 ms | 2,001 | 2,001 | 0% | 0 |

The recorded durations include HTTP handling, API-key lookup, and PostgreSQL commit. The worker was off and the tenant had zero endpoints. Treat these numbers as a local baseline. Repeat runs and deployed delivery tests are needed before drawing conclusions about capacity. [Raw measurements](local-ingest-baseline.json)

## Reproduce the ingest baseline

Start a fresh local gateway and PostgreSQL using the [setup instructions](../README.md#run-locally). Provision a throwaway tenant, issue a tenant API key, and leave that tenant without endpoints. Set `GATEWAY_API_KEY` in your shell. The benchmark only sends to your test gateway.

Install [k6](https://grafana.com/docs/k6/latest/set-up/install-k6/), then run these commands from the repository root. Use fresh run IDs if the database still contains earlier runs.

```sh
mkdir -p target/benchmark
RUN_ID=ingest-warmup RATE=25 DURATION=5s k6 run benchmarks/ingest.js
RUN_ID=ingest-25rps RATE=25 DURATION=20s SUMMARY_PATH=target/benchmark/25rps.json k6 run benchmarks/ingest.js
RUN_ID=ingest-100rps RATE=100 DURATION=20s SUMMARY_PATH=target/benchmark/100rps.json k6 run benchmarks/ingest.js
```

`BASE_URL` defaults to `http://127.0.0.1:8080`. The script measures the time until authenticated ingest returns `202` and an event ID. It gates on fewer than 1% HTTP failures, all response checks passing, p95 under 250 ms, and zero dropped iterations. Reconcile durable events in PostgreSQL with the reported accepted count. For the Compose service in the README, for example:

```sh
docker compose exec -T postgres psql -U "$GATEWAY_DB_USER" -d webhook_gateway \
  -c "SELECT count(*) FROM events WHERE idempotency_key LIKE 'ingest-25rps-%';"
```

This workload measures authenticated ingest and transactional persistence with zero endpoint fan-out. Receiver throughput, queue drain under load, and deployed latency need a controlled HTTPS receiver and a deployed test environment.
