-- Apply after Saga V011 and Durable V006.
CREATE TABLE ns_serial_saga_recovery_evidence (
    receipt_id uuid PRIMARY KEY REFERENCES nd_management_command(receipt_id),
    saga_id uuid NOT NULL,
    invocation_id text NOT NULL,
    expected_revision integer NOT NULL CHECK (expected_revision >= 0),
    evidence_id text NOT NULL CHECK (octet_length(evidence_id) BETWEEN 1 AND 128),
    FOREIGN KEY (saga_id, invocation_id) REFERENCES ns_serial_saga_intent(saga_id, invocation_id)
);
