ALTER TABLE nd_outbox_writer ADD COLUMN dispatch_limit integer NOT NULL DEFAULT 16 CHECK (dispatch_limit BETWEEN 1 AND 64);

ALTER TABLE nd_outbox DROP CONSTRAINT nd_outbox_delivery_state_check,
    ADD COLUMN attempts integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    ADD COLUMN next_attempt_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    ADD COLUMN lease_token uuid,
    ADD COLUMN lease_until timestamptz,
    ADD COLUMN receipt_id text,
    ADD COLUMN last_outcome text,
    ADD CHECK (delivery_state IN ('READY','LEASED','RETRY_WAIT','HANDED_OFF','QUARANTINED')),
    ADD CHECK ((delivery_state = 'LEASED') = (lease_token IS NOT NULL AND lease_until IS NOT NULL)
        AND (lease_token IS NULL) = (lease_until IS NULL)),
    ADD CHECK ((delivery_state = 'HANDED_OFF') = (receipt_id IS NOT NULL));

CREATE INDEX nd_outbox_dispatch_due ON nd_outbox(next_attempt_at,message_id)
    WHERE delivery_state IN ('READY','RETRY_WAIT');
CREATE INDEX nd_outbox_dispatch_lease ON nd_outbox(lease_until,message_id) WHERE delivery_state = 'LEASED';
