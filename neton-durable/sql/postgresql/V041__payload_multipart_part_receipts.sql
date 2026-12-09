ALTER TABLE nd_payload
    ADD COLUMN multipart_receipts jsonb NOT NULL DEFAULT '{}'::jsonb;
