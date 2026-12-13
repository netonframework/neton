"""Post-V078 probes on a source with at least one applied recovery."""

import hashlib
import json


def verify(sql):
    fields = ['north "west"', 'tenant, two', r'caller \ "ops"',
              '12345678-1234-4567-89ab-123456789abc', '12', 'RETRY']
    payload = json.dumps(fields, separators=(',', ':')).encode('utf-8')
    digest = hashlib.sha256(payload).hexdigest()
    wrong = hashlib.sha256(payload.replace(b' ', b'')).hexdigest()
    values = ','.join(f'$field${value}$field$' for value in fields)

    def command(scope='outbox-recovery-v1', fingerprint=digest):
        return f"""
            INSERT INTO nd_management_command(scope,actor,command_id,digest,receipt_id,outcome)
            VALUES ('{scope}','v078',gen_random_uuid()::text,'{fingerprint}',gen_random_uuid(),'CONFLICT')
            RETURNING receipt_id INTO rid;
            INSERT INTO nd_management_audit(receipt_id,outcome,decided_at)
            VALUES (rid,'CONFLICT',clock_timestamp());
        """

    audit = f"""
        INSERT INTO nd_outbox_recovery_audit(
            receipt_id,namespace,tenant,caller_scope,operation_id,expected_attempts,reason_code
        ) VALUES (rid,{values});
    """

    def rejected(label, statements):
        # Each exception rolls back just this probe, including constraint mode changes.
        return f"""
            BEGIN
                {statements}
                RAISE EXCEPTION 'V078 accepted {label}';
            EXCEPTION WHEN SQLSTATE 'P0078' THEN NULL;
            END;
        """

    probes = [
        rejected("changed audit", """
            UPDATE nd_outbox_recovery_audit SET tenant=tenant || ' changed' WHERE receipt_id=original;
        """),
        rejected("deleted audit", "DELETE FROM nd_outbox_recovery_audit WHERE receipt_id=original;"),
        rejected("truncated audit", "TRUNCATE nd_outbox_recovery_audit;"),
        rejected("missing audit", command() + "SET CONSTRAINTS nd_outbox_recovery_complete IMMEDIATE;"),
        rejected("wrong scope", command(scope='v078-other') + audit),
        rejected("wrong digest", command(fingerprint=wrong) + audit),
    ]
    sql(f"""
        BEGIN;
        DO $verify$
        DECLARE
            original uuid;
            rid uuid;
        BEGIN
            SELECT receipt_id INTO STRICT original FROM nd_outbox_recovery_history
            WHERE outcome='APPLIED' LIMIT 1;
            {''.join(probes)}

            {command(scope='v078-other')}
            {command()}
            {audit}
            SET CONSTRAINTS ALL IMMEDIATE;
            IF NOT EXISTS (
                SELECT 1 FROM nd_outbox_recovery_history
                WHERE receipt_id=rid AND digest='{digest}' AND outcome='CONFLICT'
            ) THEN
                RAISE EXCEPTION 'V078 snapshot missing from recovery history';
            END IF;
        END $verify$;
        ROLLBACK;
    """)
