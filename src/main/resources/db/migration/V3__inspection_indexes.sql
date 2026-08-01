CREATE INDEX events_tenant_created_idx ON events (tenant_id, created_at, id);
CREATE INDEX endpoints_tenant_created_idx ON endpoints (tenant_id, created_at, id);
CREATE INDEX deliveries_tenant_created_idx ON deliveries (tenant_id, created_at, id);
