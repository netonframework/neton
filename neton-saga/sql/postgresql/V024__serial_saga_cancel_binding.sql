-- Install on the destination first. Never infer an old receipt from its timestamp.
ALTER TABLE ns_serial_saga ADD COLUMN cancel_binding jsonb
    CHECK (cancel_binding IS NULL OR (
        jsonb_typeof(cancel_binding)='object' AND cancel_binding ?& ARRAY['receiptId','proof']
        AND jsonb_typeof(cancel_binding->'receiptId')='string'
        AND jsonb_typeof(cancel_binding->'proof')='string'
        AND cancel_binding->>'proof' ~ '^[0-9a-f]{64}$'
    ));

CREATE UNIQUE INDEX ns_serial_saga_cancel_receipt ON ns_serial_saga ((cancel_binding->>'receiptId'))
    WHERE cancel_binding IS NOT NULL;
