ALTER TABLE events ADD COLUMN idempotency_key text;

CREATE UNIQUE INDEX events_tenant_idempotency_idx ON events (tenant_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL;
