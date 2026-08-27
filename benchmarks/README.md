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
