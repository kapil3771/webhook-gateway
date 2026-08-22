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
