-- Recovery receipts are independent of operation lifetime: a definitive conflict
-- can name an operation that never existed. Only complete receipt tuples transfer.
CREATE VIEW nd_outbox_recovery_history AS
SELECT c.receipt_id, c.scope, c.actor, c.command_id, c.digest, c.outcome,
       m.decided_at, a.namespace, a.tenant, a.caller_scope, a.operation_id,
       a.expected_attempts, a.reason_code
FROM nd_management_command c
JOIN nd_management_audit m ON m.receipt_id = c.receipt_id AND m.outcome = c.outcome
JOIN nd_outbox_recovery_audit a ON a.receipt_id = c.receipt_id
WHERE c.scope = 'outbox-recovery-v1';
