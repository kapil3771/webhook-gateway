ALTER TABLE endpoints
    ADD COLUMN next_send_at timestamptz,
    ADD COLUMN active_lease_token uuid,
    ADD COLUMN failure_streak integer NOT NULL DEFAULT 0 CHECK (failure_streak BETWEEN 0 AND 3),
    ADD COLUMN circuit_open_until timestamptz;
