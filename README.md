# Webhook gateway

The gateway stores incoming JSON in PostgreSQL, queues a delivery per enabled endpoint, and sends signed HTTPS requests from a background worker.

[![Gateway verification](https://github.com/kapil3771/webhook-gateway/actions/workflows/verify.yml/badge.svg)](https://github.com/kapil3771/webhook-gateway/actions/workflows/verify.yml)

A tenant can register an HTTPS receiver, send an event, inspect each delivery attempt, and replay a completed delivery. The gateway handles duplicate ingest requests, retry backoff, dead letters, and abandoned worker claims. A Python CLI forwards live tenant events to a local development server.

[Start the monitored stack with `./lab`](#one-command-local-lab) · [Watch the demo](docs/demo.mp4)

## See it run locally

[![Dashboard showing the failed attempt and successful retry](docs/demo.png)](docs/demo.mp4)

**[Watch or download the 30-second demo](docs/demo.mp4)** · [Benchmark results and raw data](benchmarks/README.md)

The recording uses the real dashboard, a local Spring Boot test server, PostgreSQL and a controlled HTTPS receiver. Two identical requests create one delivery. A 503 triggers a retry, a 204 completes it, and manual replay creates a new delivery. The final screen summarizes separate benchmark runs.

To exercise signed delivery without provisioning a domain or cloud account, install Java 21 and Maven, start Docker, and run from the repository root:

```sh
mvn -DdeliveryBenchmark=true '-Dtest=M1IntegrationTest#measureSignedDeliveryBurst' test
```

This console run creates an isolated PostgreSQL container and a temporary TLS receiver, checks the results and writes `target/delivery.json`. Initial dependency and container downloads require internet access. The test fixture routes only its own test client to loopback. Normal delivery still requires a permitted public HTTPS destination.

**Measured delivery run** · 40 submissions → 20 unique orders → 21 verified HTTPS attempts → 20 successful deliveries. A single paced endpoint took 20.23 seconds at p95 from enqueue to completion. See [how queueing affects latency](benchmarks/README.md#signed-delivery-burst).

## Concurrent delivery and worker recovery

Four workers drained the same 32-job batch **2.09× as fast** as one worker on the local TLS fixture. All 64 requests across the two runs had valid HMACs. Each batch had 32 unique webhook IDs and zero duplicate sends.

| Workers | Jobs | Drain time | Enqueue-to-success p95 | Attempt p95 | Duplicate sends |
| ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | 32 | 20.13 s | 19.67 s | 155.49 ms | 0 |
| 4 | 32 | 9.62 s | 9.82 s | 384.58 ms | 0 |

![Queue drain, delivery latency, and abandoned lease recovery](benchmarks/concurrency-recovery.png)

The failure fixture accepted the first webhook and rolled back the gateway's result update. The replacement worker marked the abandoned attempt unknown after **30.33 s** and committed the retry after **36.06 s**. The receiver saw two valid requests with one webhook ID and identical payloads, so there was **one duplicate send**. Durations use the real lease and retry timing. The test simulates worker failure at the commit boundary inside one JVM.

[Methodology and reproduction](benchmarks/README.md#concurrent-delivery-and-worker-recovery) · [Raw measurements](benchmarks/concurrency-recovery.json)

### Recovery after killing a real worker JVM

The original worker was forcibly killed after the receiver accepted a signed HTTPS request and before PostgreSQL committed the result. The process exited with code **137**. A new JVM started against the same queue and finished **all 8 jobs with zero lost jobs**.

| Measurement | Result |
| --- | ---: |
| Kill issued to abandoned attempt marked unknown | 30.02 s |
| Kill issued to successful retry and queue drain | 38.59 s |
| HTTPS requests received | 9 |
| Duplicate sends | 1 |

The duplicate carried the original webhook ID and identical payload bytes. Both attempts passed signature verification. Timing includes replacement startup and the actual lease and retry delays.

![Elapsed recovery time and delivery counts after killing the worker JVM](benchmarks/process-kill.png)

[Reproduce the process-kill benchmark](benchmarks/README.md#actual-worker-process-kill) · [Raw measurements](benchmarks/process-kill.json)

## Sustained load and performance profile

**128,420 requests accepted · 128,420 events stored · 128,420 jobs queued.** This local k6 run exercised authenticated ingestion with one endpoint per tenant and the worker paused. k6 issued 128,454 HTTP requests. Accepted responses returned HTTP 202 with an event ID. k6 skipped 1,496 scheduled starts across the five measured stages. Totals exclude warm-up.

| Target req/s | Duration | VUs | Observed req/s | Accepted | HTTP failure rate | Dropped starts | p50 ms | p95 ms | p99 ms |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 100 | 180 s | 256 | 100.01 | 18,001 | 0.00% | 0 | 2.19 | 5.19 | 17.02 |
| 250 | 30 s | 256 | 250.01 | 7,501 | 0.00% | 0 | 1.26 | 3.17 | 5.16 |
| 500 | 30 s | 256 | 436.46 | 13,708 | 0.25% | 703 | 1.51 | 538.65 | 2174.95 |
| 1,000 | 30 s | 256 | 973.10 | 29,208 | 0.00% | 793 | 1.42 | 235.64 | 521.96 |
| 2,000 | 30 s | 500 | 1,999.89 | 60,002 | 0.00% | 0 | 1.17 | 28.78 | 71.98 |

![Observed throughput, dropped starts and percentile latency at five rates](benchmarks/throughput.png)

**Latency investigation.** In matched 30-second probes, a 20-connection JDBC pool cut p95 from 456.26 to 76.61 ms at 250 req/s and from 1,079.11 to 516.60 ms at 2,000 req/s. Peak sampled connection waiters fell from 54 to zero at 250 req/s. At 2,000 req/s, 180 requests still waited for a connection at one sample and k6 missed 8,346 starts. The benchmark now uses 20 connections. [Probe methodology and data](benchmarks/README.md#latency-spike-investigation)

![Focused comparison of p95 latency and peak JDBC connection waiters](benchmarks/latency-investigation.png)

![Gateway and PostgreSQL CPU and memory during the workload](benchmarks/resources.png)

In the highest-rate probe the gateway peaked at 1.39 sampled CPU cores and 353.4 MiB. PostgreSQL peaked at 1.19 cores and 467.3 MiB. Container memory includes file cache. Committed rows accumulated across the stages. See the [signed-delivery benchmark](benchmarks/README.md#signed-delivery-burst) for outbound HTTPS timings.

[Reproduce the run](benchmarks/README.md#sustained-ingest-and-enqueue) · [Raw measurements](benchmarks/sustained.json)

## Architecture

```mermaid
flowchart LR
    Producer["Event producer"] -->|"POST /v1/events"| API["Spring Boot API"]
    API -->|"One transaction"| PG[("PostgreSQL: events and queued jobs")]
    PG -->|"Claim with a lease"| Worker["Delivery worker"]
    Worker -->|"Signed HTTPS POST"| Receiver["Customer endpoint"]
    Worker -->|"Record attempt and next due time"| PG
    Dashboard["Tenant dashboard"] -->|"Inspect or replay"| API
    API -->|"Publish after commit"| Stream["Tenant WebSocket"]
    Stream --> CLI["Python CLI"]
    CLI -->|"HTTP POST"| Local["Local dev server"]
```

The queue delivers at least once, so receivers can deduplicate automatic retries by webhook ID. A manual replay gets a new ID. The live CLI stream can miss events during a disconnect.

For the earlier 20-second baseline without endpoints, see the [test and benchmark evidence](benchmarks/README.md), the [design and milestone checklist](DESIGN.md), and the [failure log](FAILURES.md).

## One-command local lab

From the repo root on macOS or Linux with Docker Compose v2+ and OpenSSL installed, run:

```sh
./lab
```

Docker builds the Java 21 app and starts PostgreSQL, the gateway with its worker enabled, Prometheus and Grafana. The first build downloads images and Maven dependencies. The command waits for health checks. Allow two more 10-second scrapes for traffic rates.

| Open locally | Access |
| --- | --- |
| [Gateway API and delivery dashboard](http://127.0.0.1:18080/dashboard/index.html) | API user `operator` with `LAB_OPERATOR_PASSWORD`. The dashboard requires a [tenant key](#tenant-api-keys). |
| [Grafana](http://127.0.0.1:13000/) | Sign in as `admin` with `LAB_GRAFANA_PASSWORD`. The gateway dashboard opens automatically. |
| [Prometheus targets](http://127.0.0.1:19090/targets) | Loopback only, no login. Look for the gateway target to be UP. |

Find both passwords in the generated, Git-ignored `.env.lab`. Keep this file private and retain it across restarts. The database and Grafana initialize credentials on first use. Changing the file alone does not rotate them. Do not share Compose config output. The database and management listener have no host port. Metrics aggregate all tenants. Use this lab only on a trusted machine.

Try a request on a fresh lab. Enter the operator password when prompted. The first event persists without an outbound send because no endpoints exist yet.

```sh
curl -fsS -u operator -H 'Content-Type: application/json' \
  -d '{"type":"order.created","orderId":742}' http://127.0.0.1:18080/v1/events
```

For examples below, replace port 8080 with 18080. The lab supplies a default signing secret and an empty operator allowlist. To enable an approved test receiver, set `LAB_DESTINATIONS` in `.env.lab`, rerun `./lab`, and omit `signingKeyRef` to use the default. For separate named keys, explicitly map each key to the gateway service or use the host setup below. The local lab has no production network egress firewall.

- `./lab ps` shows service health. `./lab logs --tail 50 gateway` helps diagnose startup.
- `python3 monitoring/test_lab.py -v` checks the API boundary and every Grafana query. It sends deliberately malformed JSON to generate a 400 without creating a delivery.
- `./lab down` removes containers and keeps data. Run `./lab` again to restart. Avoid `down -v` unless you intend to erase all lab volumes.

### Reading the dashboard

![Grafana showing the local restart and API traffic](docs/monitoring.png)

Prometheus collects metrics every 10 seconds. Scrape health reports reachability. A drop to zero means collection failed. The delivery panel counts pending, in-flight, retrying and dead jobs. Oldest overdue time starts at the scheduled due time, so a retry waiting for backoff does not count. A slow endpoint can still delay a due job. Queue counts use separate PostgreSQL queries at scrape time and can miss short-lived states.

The other panels track POST requests per second by status, JVM heap and active database connections. A quiet API may show no traffic data until the first request. The screenshot is a local functional check, separate from the [performance measurements](benchmarks/README.md).

## PostgreSQL backup and restore

With the local lab running, create a custom-format PostgreSQL archive and restore it into a fresh database on the lab's PostgreSQL server.

```sh
mkdir -p target/backups
python3 ops/database.py backup target/backups/gateway.dump
python3 ops/database.py restore target/backups/gateway.dump restore_verify
./lab exec -T postgres psql -U gateway -d restore_verify -c \
  'SELECT state, count(*) FROM deliveries GROUP BY state ORDER BY state;'
```

The backup uses a consistent PostgreSQL snapshot. It publishes a private archive only after `pg_dump` succeeds and refuses to replace an existing file. Restore requires a new `restore_<suffix>` database name. It creates the database from `template0`, restores in one transaction, and drops the newly created database if restore fails. The running gateway stays pointed at its original database.

Use trusted archives. They contain raw event data and other database records. Keep them private and store copies outside the Docker volume and host if you need host-loss protection. The dump covers the gateway database, including Flyway history, but external signing keys, environment configuration, and cluster-wide roles need their own recovery plan. Before activating a restored queue, stop the old worker and verify destinations and secrets. Jobs restored from an older snapshot may be sent again.

### Measured restore drill

On the Apple M1 local lab with PostgreSQL 17.12, creating a 1.12 MiB archive took **447.76 ms**. Creating a fresh database and restoring into it took **651.05 ms**, including Python and Compose command overhead. This is restore-command time on an already running PostgreSQL server. It excludes provisioning, gateway cutover, and application startup.

All **10,000 events**, **10,000 delivery jobs** and the saved delivery attempt matched the source row for row. The drill also checked Flyway history, preserved 9,999 pending jobs and one succeeded job, rejected archive and database overwrites, and removed the destination after a truncated archive failed. Run `python3 ops/test_database.py` to reproduce it in a disposable Compose project. [Raw timing and verification results](benchmarks/backup-restore.json)

### Fresh-stack disaster recovery drill

```sh
python3 ops/test_disaster_recovery.py
```

The drill starts a disposable source project, seeds nine events and jobs, saves a logical backup, and removes the source containers and volume. A second Compose project creates a fresh PostgreSQL volume, restores the archive, verifies the restored rows, and starts the gateway with its worker enabled. Both projects are removed at the end. Use Docker Compose with support for `!override` and `!reset`, Python 3, and OpenSSL with `-addext`.

The restored worker uses a disposable signing key retained outside the archive. It sends HTTPS to a receiver reachable only on the drill's internal Docker network. The isolated network uses otherwise globally routable address space to exercise the gateway's existing destination checks. No service ports are published in the recovered project, and the gateway trusts the fixture certificate only for this drill. The verifier compares every pending delivery ID and payload digest, checks each HMAC, and confirms the already-successful job stays completed without another send.

| Checkpoint from fresh-stack startup | Local elapsed time |
| --- | ---: |
| PostgreSQL and receiver healthy | 3.83 s |
| Archive restored into the fresh database | 4.22 s |
| Gateway and worker healthy | 11.06 s |
| Restored queue drained | 16.18 s |
| Recovery verified | **16.52 s** |

All nine jobs ended in `succeeded`. The receiver got exactly eight expected pending jobs with matching payloads and valid signatures. No pending job was lost or sent twice. The clock starts immediately before creating the fresh Compose resources and ends after verification. Images, backup archive, external signing key and the fixture certificate were ready at the start. Timings exclude image builds and downloads, infrastructure provisioning and public traffic cutover. This drill measures the application and database recovery path. [Raw checkpoint data](benchmarks/disaster-recovery.json)

## Run locally

Use this alternative when running Java directly from your IDE or shell.

Use Java 21, Maven, and Docker Compose. Set these environment variables in the shell running the app and Compose.

| Variable | Value |
| --- | --- |
| `GATEWAY_DB_URL` | `jdbc:postgresql://127.0.0.1:5432/webhook_gateway` |
| `GATEWAY_DB_USER`, `GATEWAY_DB_PASSWORD` | Credentials you choose for the local database |
| `GATEWAY_OPERATOR_PASSWORD` | Password for the local API user `operator` |
| `GATEWAY_DELIVERY_ENABLED` | `true` to start the worker |
| `GATEWAY_ALLOWED_DESTINATIONS` | Comma-separated exact HTTPS URLs on port 443 that you operate or have permission to use |
| `GATEWAY_SIGNING_KEY_<NAME>` | Base64-encoded secret from at least 32 random bytes, one per receiver |
| `GATEWAY_SIGNING_KEY` | Legacy default for endpoints registered without a named key |

Run `docker compose up -d postgres`, then `mvn spring-boot:run`. The API binds to loopback. Keep the worker in a private environment with outbound access restricted to approved receivers.

Set a separate signing key for each receiver, then register the endpoint and submit an event. `curl` prompts for the operator password.

```sh
curl -fsS -u operator -H 'Content-Type: application/json' \
  -d '{"url":"https://your-approved-receiver.example/hook","signingKeyRef":"GATEWAY_SIGNING_KEY_BILLING"}' \
  http://127.0.0.1:8080/v1/endpoints

curl -fsS -u operator -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: demo-order-123' \
  -d '{"type":"example","orderId":"123"}' \
  http://127.0.0.1:8080/v1/events

curl -fsS -u operator 'http://127.0.0.1:8080/v1/deliveries?state=dead'
```

Inspect an event at `GET /v1/events/{id}` and a delivery's attempts at `GET /v1/deliveries/{id}/attempts`. List responses return `items` and `nextCursor`. Pass the cursor as `cursor` for events, endpoints, and deliveries, or as `after` for attempts. URL-encode the cursor when constructing a query string.

Inspect dead letters with the `state=dead` filter and omit the filter to see all deliveries.

Run `mvn verify` with Docker running for the Java suite. The integration tests use PostgreSQL Testcontainers, private TLS receivers, and real WebSocket sessions. The GitHub workflow runs the Java and Python suites on pushes and pull requests.

## Tenant API keys

The Basic-auth operator manages tenants on the loopback API. Use these routes to provision a tenant.

| Method and path | Purpose |
| --- | --- |
| `POST /v1/operator/tenants` | Create a tenant with JSON such as `{"name":"Billing"}` |
| `POST /v1/operator/tenants/{tenantId}/keys` | Send JSON `{}` to get a new key and its ID. Save the raw key when this response arrives. |
| `POST /v1/operator/tenants/{tenantId}/endpoints` | Register an allowlisted HTTPS URL and its signing key reference |
| `DELETE /v1/operator/tenants/{tenantId}/keys/{keyId}` | Revoke a key so subsequent requests get `401` |

For a provisioned tenant, set an endpoint's signing key under `GATEWAY_SIGNING_KEY_<UPPERCASE_TENANT_UUID_WITHOUT_HYPHENS>_<ENDPOINT_NAME>` and pass that environment variable name as `signingKeyRef`. Keep the receiving endpoint's HMAC secret separate from the API key.

Use `Authorization: Bearer <api-key>` on ingest and inspection requests. The gateway derives the tenant from the authenticated key. Keep the same `Idempotency-Key` when retrying the same request. The operator's Basic credentials still work for the local demo.

## Register a customer-managed endpoint

Have the operator provision an endpoint signing secret under `GATEWAY_SIGNING_KEY_<UPPERCASE_TENANT_UUID_WITHOUT_HYPHENS>_SELF_<ENDPOINT_NAME>`. Send the reference name and destination using the tenant's API key. Use a public HTTPS hostname on port 443.

```sh
curl -fsS http://127.0.0.1:8080/v1/endpoints \
  -H "Authorization: Bearer ${TENANT_API_KEY}" \
  -H 'Content-Type: application/json' \
  -d '{"url":"https://your-public-receiver.example/hook","signingKeyRef":"GATEWAY_SIGNING_KEY_<TENANT>_SELF_BILLING"}'
```

Replace the example reference with the exact provisioned name. A reference already bound to an endpoint returns `409`. To change a URL, disable the old endpoint and register a new one with a fresh reference. Operator-registered endpoints still use the operator allowlist.

## Delivery dashboard

Open [the dashboard](http://127.0.0.1:8080/dashboard/index.html) while the gateway is running and enter a tenant API key. Filter by status to see dead letters or scheduled retries. Select a delivery to inspect its IDs, next attempt time, latest error, and attempt history. Refresh fetches the newest page. Disconnect or reload the tab to clear the key from the page.

### Replay a delivery

Select a succeeded delivery or a dead letter, then choose **Replay** and confirm. The destination must still be enabled. Replay creates a new delivery and keeps the original attempt history. The receiver sees a new webhook ID and may process the event again.

API clients can send `POST /v1/deliveries/{id}/replay` with `Content-Type: application/json`, an empty JSON object, and a tenant API key. The response is `202` with the new delivery ID. Each accepted request creates a separate replay. If you lose the response, check the delivery list before submitting again.

## Forward live events to localhost

Start the gateway and a local HTTP receiver. Use Python 3.10 or later and a tenant API key.

```sh
python3 -m venv .venv
. .venv/bin/activate
python -m pip install -r cli/requirements.txt
python cli/webhook_forward.py \
  --gateway ws://127.0.0.1:8080/v1/stream \
  --forward-to http://127.0.0.1:3000/webhooks
```

Set `GATEWAY_API_KEY` in the CLI's environment before running it. Use `wss://` for a remote gateway. The CLI only accepts loopback HTTP destinations and sends the original JSON body with a `Webhook-Event-Id` header. A local receiver response is logged, including redirects and errors. The CLI sends once per frame.

The stream sends newly committed events for the connected tenant. It reports possible gaps after a disconnect, since the stream has no history or resume cursor. Idempotent ingestion reuses its original event without emitting a second frame. A local forwarding failure does not affect the gateway's durable endpoint deliveries.

Run the CLI tests with `python -m unittest discover -s cli -v`. Run the gateway stream tests with `mvn -Dtest=EventStreamHandlerTest,EventStreamIntegrationTest test`.

## Demo walkthrough

1. Connect the dashboard with a tenant API key and register a test receiver you control.
2. Send one event twice with the same idempotency key. Confirm both responses return the same event ID and the dashboard shows one delivery per endpoint.
3. Have the receiver return `503` once, then `204`. Show the retry due time and both status codes in the attempt history.
4. Replay the succeeded delivery. Show the new delivery ID and its link to the original.
5. Start the CLI and a local receiver, send a fresh event, then show that the local receiver gets the original JSON.

The [recording](docs/demo.mp4) covers steps 2–4. Use the [CLI tests](cli/test_webhook_forward.py) to exercise local forwarding independently.
