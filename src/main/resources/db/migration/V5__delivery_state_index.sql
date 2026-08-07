CREATE INDEX deliveries_tenant_state_created_idx
    ON deliveries (tenant_id, state, created_at, id);
