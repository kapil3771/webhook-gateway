# Webhook gateway

The gateway stores incoming JSON in PostgreSQL, queues a delivery per enabled endpoint, and sends signed HTTPS requests from a background worker.

## Run M1 locally

Use Java 21, Maven, and Docker Compose. Set these environment variables in the shell running the app and Compose.

| Variable | Value |
| --- | --- |
| `GATEWAY_DB_URL` | `jdbc:postgresql://127.0.0.1:5432/webhook_gateway` |
| `GATEWAY_DB_USER`, `GATEWAY_DB_PASSWORD` | Credentials you choose for the local database |
| `GATEWAY_OPERATOR_PASSWORD` | Password for the local API user `operator` |
| `GATEWAY_DELIVERY_ENABLED` | `true` to start the worker |
| `GATEWAY_ALLOWED_DESTINATIONS` | Comma-separated exact HTTPS URLs on port 443 that you operate or have permission to use |
| `GATEWAY_SIGNING_KEY` | Base64-encoded secret from at least 32 random bytes, shared only with your receiver |

Run `docker compose up -d postgres`, then `mvn spring-boot:run`. The API binds to loopback. Keep the worker in a private environment with outbound access restricted to approved receivers.

Register an endpoint and submit an event. `curl` prompts for the operator password.

```sh
curl -fsS -u operator -H 'Content-Type: application/json' \
  -d '{"url":"https://your-approved-receiver.example/hook"}' \
  http://127.0.0.1:8080/v1/endpoints

curl -fsS -u operator -H 'Content-Type: application/json' \
  -d '{"type":"example","orderId":"123"}' \
  http://127.0.0.1:8080/v1/events

curl -fsS -u operator http://127.0.0.1:8080/v1/deliveries
```

Inspect an event at `GET /v1/events/{id}` and a delivery's attempts at `GET /v1/deliveries/{id}/attempts`. List responses return `items` and `nextCursor`. Pass the cursor as `cursor` for events, endpoints, and deliveries, or as `after` for attempts. URL-encode the cursor when constructing a query string.

Run the M1 tests with `mvn -Dtest=EventControllerTest,IngestTransactionTest,DeliveryClaimTest,WebhookSenderTest,M1IntegrationTest test`. The end-to-end test uses an in-process TLS receiver and a PostgreSQL Testcontainer.
