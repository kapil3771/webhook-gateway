ALTER TABLE endpoints ADD COLUMN customer_managed boolean NOT NULL DEFAULT false;

CREATE UNIQUE INDEX endpoints_customer_key_ref_idx ON endpoints (signing_key_ref)
    WHERE customer_managed;
