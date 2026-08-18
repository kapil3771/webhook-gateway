ALTER TABLE deliveries
    ADD COLUMN replay_of_delivery_id uuid,
    ADD UNIQUE (tenant_id, event_id, endpoint_id, id),
    ADD CONSTRAINT deliveries_replay_source_fk
        FOREIGN KEY (tenant_id, event_id, endpoint_id, replay_of_delivery_id)
        REFERENCES deliveries (tenant_id, event_id, endpoint_id, id),
    ADD CHECK (replay_of_delivery_id <> id);

ALTER TABLE deliveries DROP CONSTRAINT deliveries_event_id_endpoint_id_key;

CREATE UNIQUE INDEX deliveries_original_event_endpoint_idx
    ON deliveries (event_id, endpoint_id) WHERE replay_of_delivery_id IS NULL;
