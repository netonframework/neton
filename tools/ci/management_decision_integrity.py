"""Post-V077 probes for durable_control.run's five real decisions."""

from durable_dc03 import expect


def verify(sql):
    history = """
        SELECT count(*), count(a.receipt_id), count(*) FILTER (WHERE c.outcome=a.outcome)
        FROM nd_management_command c FULL JOIN nd_management_audit a USING (receipt_id);
    """
    expect(sql(history), "5|5|5")

    def rejected(label, statements):
        # An exception block rolls back each probe, including its constraint mode.
        return f"""
            BEGIN
                {statements}
                SET CONSTRAINTS nd_management_decision_complete IMMEDIATE;
                RAISE EXCEPTION 'V077 accepted {label}';
            EXCEPTION WHEN SQLSTATE 'P0077' THEN NULL;
            END;
        """

    reserve = """
        INSERT INTO nd_management_command(scope,actor,command_id,digest)
        VALUES ('v077','probe','reserve','original') RETURNING receipt_id INTO rid;
    """
    finalize = "UPDATE nd_management_command SET outcome='APPLIED' WHERE receipt_id=rid;"
    audit = "INSERT INTO nd_management_audit(receipt_id,outcome) VALUES (rid,'APPLIED');"
    probes = [
        rejected("unfinished reservation", reserve),
        rejected("audit without final outcome", reserve + audit),
        rejected("missing audit", reserve + finalize),
        rejected("mismatched audit", reserve + finalize + """
            INSERT INTO nd_management_audit(receipt_id,outcome) VALUES (rid,'CONFLICT');
        """),
        rejected("changed reservation", reserve + """
            UPDATE nd_management_command SET digest='changed', outcome='APPLIED' WHERE receipt_id=rid;
        """ + audit),
        rejected("changed digest", "UPDATE nd_management_command SET digest=digest || 'x';"),
        rejected("reopened command", "UPDATE nd_management_command SET outcome=NULL;"),
        rejected("changed decision", "UPDATE nd_management_command SET outcome='CONFLICT' WHERE outcome='APPLIED';"),
        rejected("changed audit", "UPDATE nd_management_audit SET outcome='APPLIED' WHERE outcome='CONFLICT';"),
        rejected("changed timestamp", "UPDATE nd_management_audit SET decided_at=decided_at + interval '1 second';"),
        rejected("deleted command", "DELETE FROM nd_management_command;"),
        rejected("deleted audit", "DELETE FROM nd_management_audit;"),
        rejected("truncated audit", "TRUNCATE nd_management_audit;"),
        rejected("truncated history", "TRUNCATE nd_management_command CASCADE;"),
    ]
    sql(f"""
        BEGIN;
        DO $verify$
        DECLARE rid uuid;
        BEGIN
            {''.join(probes)}

            {reserve}
            {finalize}
            {audit}
            INSERT INTO nd_management_command(scope,actor,command_id,digest,receipt_id,outcome)
            VALUES ('v077','probe','snapshot','original',gen_random_uuid(),'CONFLICT')
            RETURNING receipt_id INTO rid;
            INSERT INTO nd_management_audit(receipt_id,outcome,decided_at)
            VALUES (rid,'CONFLICT',clock_timestamp());
            SET CONSTRAINTS nd_management_decision_complete IMMEDIATE;
        END $verify$;
        ROLLBACK;
    """)
    expect(sql(history), "5|5|5")
