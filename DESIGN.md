# Webhook gateway design

**Phase 0 proposal · approval pending**

## Flow and failure modes

- One Java 21 Spring Boot service accepts JSON, saves the original bytes, and creates jobs for enabled endpoints in one Postgres transaction.
- A bounded worker pool claims ready rows, releases its locks, then sends HTTPS requests with deadlines. Flyway owns the schema.
- PostgreSQL holds event history, the queue, and attempt history. An expired lease makes abandoned work recoverable.
- A sender crash, lost response, or failed outcome commit can cause duplicates. Attempt deadlines, bounded retries, and receiver deduplication limit the impact.
- Bad destinations, slow receivers, producer retries, and tenant mix-ups have explicit controls and failure tests below.

## Database schema

UUID primary keys, UTC `timestamptz`, and foreign keys throughout. M1 uses one seeded tenant. M3 adds tenant provisioning and API keys. All tenant-owned relationships use composite foreign keys with `tenant_id`; matching `(tenant_id, id)` unique constraints support those keys.

| Table | Fields and constraints |
| --- | --- |
| `tenants` | `id`, `name`, `created_at` |
| `endpoints` | `id`, `tenant_id`, `url`, `enabled`, `signing_key_ref`, `customer_managed`, `created_at`. URL is immutable. Disable and create a new endpoint to change it. |
| `events` | `id`, `tenant_id`, `payload bytea`, `created_at`. M2 adds nullable `idempotency_key`, with a partial unique index on `(tenant_id, idempotency_key)` where the key exists. |
| `deliveries` | `id`, `tenant_id`, `event_id`, `endpoint_id`, `state`, `attempt_count`, `next_attempt_at`, `lease_token`, `lease_until`, `last_error_code`, `created_at`, `updated_at`. M4 adds nullable `replay_of_delivery_id`, linked within the tenant. |
| `delivery_attempts` | `id`, `tenant_id`, `delivery_id`, `attempt_no`, `started_at`, `finished_at`, `outcome`, `http_status`, `error_code`. Unique `(delivery_id, attempt_no)`. |
| `api_keys` (M3) | `id`, `tenant_id`, unique `key_digest`, `created_at`, `revoked_at`. Provision high-entropy keys through the operator and store only their digests. |

- One initial delivery per `(event_id, endpoint_id)`, enforced by a unique index. M4 scopes that index to original deliveries and uses a composite self-reference to ensure each replay belongs to the same event and endpoint.
- Partial indexes on `(next_attempt_at, id)` for `pending` and `failed`, and `(lease_until, id)` for `delivering`. Index tenant-scoped list queries on `(tenant_id, created_at, id)`.
- A delivering row requires a lease token and deadline. Ready rows require a due time. Ready rows clear the lease. Terminal rows clear both the lease and due time. Store normalized errors and HTTP status without receiver response bodies.

## API

All customer routes are under `/v1`. A bearer API key determines the tenant for ingest, endpoint registration, and inspection. Tenant-owned IDs outside that scope return 404. Lists use bounded cursor pagination. The existing Basic-auth operator retains access to the seeded local tenant and can provision other tenants, issue or revoke their keys, and register approved destinations for them through `/v1/operator/tenants`. Bearer keys cannot use those operator routes.

The operator receives a new API key once. PostgreSQL stores its SHA-256 digest, tenant, and revocation time. Authentication checks the database on each request. The separate webhook HMAC key for a provisioned tenant uses the prefix `GATEWAY_SIGNING_KEY_<TENANT_UUID_WITHOUT_HYPHENS_IN_UPPERCASE>_`. The operator supplies an endpoint-specific suffix and provisions that secret in the environment.

| Route | Contract |
| --- | --- |
| `POST /events`, M1 | Accept UTF-8 JSON up to 256 KiB, preserve exact bytes, return 202 with event ID after commit. With zero enabled endpoints, still store the event. Return 400 for invalid JSON and 413 above the size limit. |
| `GET /events` and `GET /events/{id}`, M1 | List and inspect events. List responses omit payloads. |
| `POST /endpoints`, `GET /endpoints`, `PATCH /endpoints/{id}`, M1 | Register an operator-approved HTTPS destination with an environment key reference, list endpoints, or toggle enabled. M3 opens registration to tenant-scoped callers subject to SSRF checks. The operator binds key references to endpoints, and callers cannot select another endpoint’s key. |
| `GET /deliveries`, `GET /deliveries/{id}`, `GET /deliveries/{id}/attempts`, M1 | Filter by event or state and inspect current status and attempt history. M2 uses this list as the dead-letter view. |
| `POST /deliveries/{id}/replay`, M4 | Create a fresh delivery for a terminal original or replay. Use the same event and endpoint, a new delivery ID, and a pointer to the selected delivery. Return 202. Return 409 if the selected row is active or the endpoint is disabled. Repeated requests create separate replays. |
| `GET /stream`, M4 | Authenticated WebSocket upgrade. Push live committed events for the caller's tenant. |

M2 adds optional `Idempotency-Key` to `POST /events`. The header accepts one key of 1–128 visible ASCII characters, excluding commas. Tenant and key identify one accepted event. Identical request bytes return 202 and the original ID without adding jobs. Different bytes under the same key return 409. Enforce uniqueness in the ingest transaction and compare against the stored payload bytes. Keep the key for as long as its event is retained.

## Queue and delivery

1. **Ingest.** Read the enabled endpoint set and insert the event and all initial `pending` jobs in one transaction. Return 202 only after commit.
2. **Claim.** When a worker slot is free, use Postgres time and `FOR UPDATE SKIP LOCKED` to claim due work in due-time and ID order. In the same short transaction, create an attempt row, increment the attempt count, and put a fresh token and expiry on the job. Process expired leases in bounded batches even when ready jobs are plentiful. Delivery order is best effort. [PostgreSQL SELECT locking clauses](https://www.postgresql.org/docs/current/sql-select.html)
3. **Send.** Commit before network I/O. Recheck endpoint status, security policy, and lease before dispatch. Example starting limits are 2s to connect, 10s end to end including DNS, and a 30s lease. Use a bounded pool and close responses promptly. Workers skip endpoints that are already paused and recheck eligibility under an endpoint row lock when claiming. If another transaction wins the lock or slot, defer the competing job without spending a delivery attempt. Each endpoint gets one active claim and at least one second between completing or recovering a claim and starting its next one. Three consecutive transient failures open the circuit for 30 seconds. One trial claim tests recovery after cooldown. A responsive non-transient HTTP result closes the circuit. A failed or abandoned trial restarts cooldown.
4. **Finish.** Update the attempt and delivery atomically only if the token still matches and the lease has time left. A recovery transaction marks an expired attempt outcome unknown, clears its lease, and schedules recovery or dead-letters it according to its remaining budget. A stale worker cannot overwrite a new claim.
5. **Retry.** M1 uses one send for a known HTTP failure and allows one recovery send after an unknown outcome. M2 uses at most six total claims, with base retry delays of 5s, 30s, 2m, 10m, and 30m and ±20% jitter. Retry timeouts, transient network failures, HTTP 408/429 and 5xx, and unknown outcomes with budget left. Other non-2xx responses, security rejection, and exhaustion go to `dead`. Count unknown attempts against the budget. Use the delivery ID for receiver deduplication across automatic attempts.

| From | To | Condition |
| --- | --- | --- |
| New | `pending` | Ingest or manual replay creates a row. |
| `pending`, `failed` | `delivering` | Due time reached and worker claims it. |
| `delivering` | `succeeded` | Current worker commits a 2xx outcome. |
| `delivering` | `failed` | Retryable result or expired lease with budget left. Persist the next due time. |
| `delivering` | `dead` | Permanent failure, disabled destination, or exhausted budget. |
| `succeeded`, `dead` | Terminal | A manual replay creates a separate `pending` row. |

## Security and local forwarding

- **SSRF.** M1 and M2 use an operator-managed exact destination allowlist with public addresses pinned at dial time, HTTPS hostname verification, redirects disabled, and restricted egress. M3 enables customer-selected HTTPS URLs. Validate at registration and send time, reject non-public addresses including private, loopback, link-local, and mapped equivalents, and dial only a validated address while preserving hostname verification. Fail closed on DNS errors or mixed public/private answers. Keep redirect blocking and egress controls. [OWASP SSRF prevention guidance](https://cheatsheetseries.owasp.org/cheatsheets/Server_Side_Request_Forgery_Prevention_Cheat_Sheet.html)
- **Signing.** Sign every real outbound attempt. M1 uses the same HMAC-SHA256 contract with a single operator-configured endpoint key. M2 adds per-endpoint env key references and verification tests. Send `Webhook-Id` (delivery UUID), `Webhook-Timestamp` (Unix seconds), and `Webhook-Signature` (`v1,<base64 MAC>`). Sign the delivery ID, dot, timestamp, dot, and exact transmitted bytes. Receivers verify against raw bytes with a constant-time comparison, enforce a timestamp window, and deduplicate by delivery ID. A replay gets a new delivery ID. Secrets come from environment variables.
- **CLI.** Remote clients use WSS and a tenant bearer key. After a successful ingest commit, the API process streams `eventId` and `payloadBase64` to that tenant. It admits up to 32 streams per process and queues up to 16 frames per subscriber. It closes slow clients and disconnects matching streams when a key is revoked on the running gateway. The Python client warns of possible gaps on reconnect and makes one direct HTTP POST per frame to a locally chosen loopback address. Local requests have a socket timeout and redirects stay unfollowed. The gateway has no connection to the developer's localhost.

Endpoint registration checks DNS using the same public-address policy as the outbound HTTP client. Operator registrations and existing endpoints use the operator allowlist. Bearer-authenticated registrations can choose a public HTTPS hostname on port 443. Each new connection uses addresses checked by the outbound resolver. Keep outbound network restrictions in place for deployment.

For customer registration, the operator preprovisions a tenant-owned `GATEWAY_SIGNING_KEY_<UPPERCASE_TENANT_UUID_WITHOUT_HYPHENS>_SELF_<ENDPOINT_NAME>` environment variable. The tenant sends the reference name. PostgreSQL binds each customer reference to at most one endpoint. The destination URL stays immutable. To change destinations, disable the old endpoint and register a new one with a fresh reference.

### Enable the sender

Set `GATEWAY_DELIVERY_ENABLED=true` and `GATEWAY_ALLOWED_DESTINATIONS` to the exact approved HTTPS URLs on port 443. Use approved DNS hostnames and keep the worker on a network with restricted outbound access. Configure one Base64-encoded secret of at least 32 random bytes per receiver under a name such as `GATEWAY_SIGNING_KEY_BILLING`. Pass that name as `signingKeyRef` when registering the endpoint. Existing M1 endpoints and registrations that omit the field use `GATEWAY_SIGNING_KEY`. A named reference resolves only to its own secret. If the secret is absent or invalid at send time, the delivery goes to `dead` with `signing_key_unavailable` and no request is sent.

List dead letters with `GET /v1/deliveries?state=dead`. Use the attempts route to inspect the HTTP status or error code for each attempt. To send a terminal delivery again, queue a replay from its dashboard details or call the replay API.

Polling starts disabled. In a private environment, enable it after configuring the allowlist, signing key, and outbound network policy. Under M2, a transport error records an unknown outcome immediately while the lease is valid. An abandoned claim is recovered when its lease expires. Both share the same retry budget and backoff schedule.

The delivery dashboard uses the tenant’s bearer key and the delivery, attempt, and replay APIs. A replay queues a new delivery while preserving the source attempts. The static shell is public, the API checks each request, and the page holds its key in memory until disconnect or reload.

## Folder layout

| Path | Responsibility |
| --- | --- |
| `src/main/java/…/event/`, `endpoint/` | Ingest, validation, persistence, and endpoint CRUD |
| `src/main/java/…/delivery/`, `security/`, `stream/` | Queue, attempts, safe HTTP and signing, auth, live streaming |
| `src/main/resources/db/migration/`, `static/` | Flyway schema and small JS dashboard |
| `src/test/java/`, `cli/`, `deploy/`, `load/` | Testcontainers, Python CLI and tests, Compose/Caddy, k6 |

## Done when

- [x] **M1 · End to end.** In a private environment, Java 21 and Flyway-backed Postgres accept a JSON event and deliver a signed request to an approved receiver. Testcontainers verifies atomic rollback, a slow/timeout receiver, simultaneous claims, and lease recovery.
- [x] **M2 · Reliability.** Bounded retry with jitter, dead-letter inspection, tenant-scoped idempotency, and per-endpoint signing work. Tests cover concurrent duplicates, changed payload under the same key, tampered signatures, and the crash window after receiver acceptance through an injected result-commit failure.
- [x] **M3 · Protection.** Customer endpoint registration is gated by safe egress. Per-endpoint limits and circuit transitions hold across workers. API keys can be revoked and tenant boundaries hold. Tests cover unsafe address rejection, DNS changes, redirects, concurrent rate limits, and cross-tenant access.
- [x] **M4 · Dashboard, replay, CLI.** Dashboard shows deliveries and attempts and triggers authorized replay. The Python CLI forwards live tenant events over WSS to loopback. Tests cover replay during an active delivery, wrong-tenant stream auth, and slow or disconnected clients.
- [ ] **M5 · Deployment.** VM runs Compose behind Caddy HTTPS with persistent Postgres volumes and env-injected secrets. Monitor queue depth, oldest due job, attempt outcomes and latency. Verify a restore from backup and run one outage/restart smoke test.
- [ ] **M6 · Proof.** k6 records throughput, p95 ingest latency, and backlog drain against a documented workload and VM size. Run targeted overload and failure scenarios, verify accepted events reconcile to delivery records, and publish reproducible commands and an architecture diagram in the README.

Use focused tests to verify milestone changes. Record confirmed failures and their fixes in `FAILURES.md`.

## Five riskiest decisions

| Decision | Trade-off |
| --- | --- |
| 1. Postgres job rows and synchronous fan-out | One commit makes acceptance and enqueue atomic. More endpoints mean more writes and higher ingest latency, with queue churn sharing the same database. |
| 2. Leases and possible duplicate sends | Crash recovery preserves the chance of delivery. A receiver may already have acted before the state commits, so it must deduplicate and tolerate best-effort ordering. |
| 3. Tenant-scoped idempotency by exact bytes | A database constraint closes concurrent acceptance races. Equivalent JSON with different bytes conflicts, and key reuse is possible after retention expires. |
| 4. Address validation at connection time and restricted egress | Arbitrary customer URLs require control over DNS resolution and the socket address. This limits HTTP client choices and can reject destinations with mixed answers. |
| 5. Live, process-local WebSocket streaming | One service can stream directly from committed ingests with low operational cost. Restarts, disconnects, and multi-instance routing can create gaps in the developer stream. |

## Known design limits


| Limit | Revisit when |
| --- | --- |
| Synchronous Postgres fan-out and queue | Load tests show ingest latency or queue churn exceeds the target. |
| Process-local live stream | Catch-up or multiple API instances become a requirement. |
| One active claim per endpoint and fixed pacing | M6 shows a receiver needs higher throughput. |
| Operator provisions signing keys in env | Manual provisioning limits tenant onboarding. |
