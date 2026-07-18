CREATE TABLE tenants (
    id uuid PRIMARY KEY,
    name text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);

INSERT INTO tenants (id, name) VALUES ('00000000-0000-0000-0000-000000000001', 'Local');

CREATE TABLE endpoints (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES tenants (id),
    url text NOT NULL,
    enabled boolean NOT NULL DEFAULT true,
    signing_key_ref text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, id)
);

CREATE TABLE events (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES tenants (id),
    payload bytea NOT NULL CHECK (octet_length(payload) BETWEEN 1 AND 262144),
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, id)
);

CREATE TABLE deliveries (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL,
    event_id uuid NOT NULL,
    endpoint_id uuid NOT NULL,
    state text NOT NULL DEFAULT 'pending',
    attempt_count integer NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    next_attempt_at timestamptz DEFAULT now(),
    lease_token uuid,
    lease_until timestamptz,
    last_error_code text,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    FOREIGN KEY (tenant_id, event_id) REFERENCES events (tenant_id, id),
    FOREIGN KEY (tenant_id, endpoint_id) REFERENCES endpoints (tenant_id, id),
    UNIQUE (event_id, endpoint_id),
    CHECK (
        (state IN ('pending', 'failed') AND next_attempt_at IS NOT NULL
            AND lease_token IS NULL AND lease_until IS NULL)
        OR (state = 'delivering' AND next_attempt_at IS NULL
            AND lease_token IS NOT NULL AND lease_until IS NOT NULL)
        OR (state IN ('succeeded', 'dead') AND next_attempt_at IS NULL
            AND lease_token IS NULL AND lease_until IS NULL)
    )
);

CREATE INDEX deliveries_ready_idx ON deliveries (next_attempt_at, id)
    WHERE state IN ('pending', 'failed');
CREATE INDEX deliveries_expired_idx ON deliveries (lease_until, id)
    WHERE state = 'delivering';
