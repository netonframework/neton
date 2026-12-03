ALTER TABLE nd_outbox
    ADD COLUMN replay_limit integer NOT NULL DEFAULT 0 CHECK (replay_limit BETWEEN 0 AND 64),
    ADD COLUMN evidence_applied boolean NOT NULL DEFAULT false,
    ADD COLUMN evidence_conflict text CHECK (evidence_conflict ~ '^[0-9a-f]{64}$'),
    ADD CHECK (NOT evidence_applied OR delivery_state='HANDED_OFF');

CREATE TABLE nd_outbox_recovery_audit (
    receipt_id uuid PRIMARY KEY REFERENCES nd_management_command(receipt_id),
    namespace text NOT NULL,
    tenant text NOT NULL,
    caller_scope text NOT NULL,
    operation_id uuid NOT NULL,
    expected_attempts integer NOT NULL CHECK (expected_attempts BETWEEN 1 AND 32),
    reason_code text NOT NULL CHECK (reason_code ~ '^[A-Z][A-Z0-9_]{0,63}$')
);
