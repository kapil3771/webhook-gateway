# Svix study notes

Local reference at `acc2da9`. Paths below are relative to `reference/svix-webhooks/server/svix-server/`.

Svix accepts a message under an application within an organization. The create handler writes message metadata and payload bytes in one PostgreSQL transaction. If endpoint filters match, it then publishes a fan-out task. The data model distinguishes the original message, its content, endpoints, per-endpoint destination state, and individual attempts. The commit and queue publish in this path are separate operations, so a crash between them is a boundary to account for. See `src/v1/endpoints/message.rs` and `src/db/models/`.

Workers dispatch signed HTTP requests and record outcomes. Automatic failures use a configurable schedule (the checked-in default is 5s, 5m, 30m, 2h, 5h, 10h, 10h), with jitter and bounded handling of Retry-After. The worker signs the message ID, timestamp, and transmitted body. In the Redis backend, an in-flight task can become eligible again when its acknowledgement deadline expires. A crash after the receiver accepts a request but before acknowledgement can therefore lead to another send. See `src/worker.rs`, `src/queue/redis.rs`, and `config.default.toml`.

## Five ideas to adopt

1. Store events, per-endpoint delivery state, and attempt history independently.
2. Schedule retries by eligibility time so workers stay free while an endpoint is down.
3. Bound retries and add jitter to spread a burst of failures.
4. Sign the exact body bytes alongside an ID and a fresh timestamp.
5. Recover abandoned work using a deadline and give receivers a stable deduplication ID.

## Three things to defer

1. Multiple queue backends and broker-specific maintenance.
2. Event-type and channel routing with a cached endpoint directory.
3. Multiple signing algorithms and parallel signatures for key rotation.
