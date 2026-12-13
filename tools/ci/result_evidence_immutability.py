"""Exercise V076 independently of pool membership and move fences."""


def verify(sql, receipt):
    sql("""
        BEGIN;
        SET LOCAL lock_timeout = '5s';
        CREATE TEMP TABLE evidence_probe (LIKE nd_async_result_outbox INCLUDING CONSTRAINTS);
        CREATE TRIGGER evidence_probe_guard BEFORE UPDATE OR DELETE ON evidence_probe
            FOR EACH ROW EXECUTE FUNCTION nd_keep_result_evidence();
        INSERT INTO evidence_probe SELECT * FROM nd_async_result_outbox
            WHERE receipt_id=:'id' AND state='CONFIRMED' AND recovery_audit IS NOT NULL;

        DO $$
        DECLARE
            original nd_async_result_outbox%ROWTYPE;
            change text;
        BEGIN
            SELECT * INTO STRICT original FROM evidence_probe;
            FOREACH change IN ARRAY ARRAY[
                'recovery_audit=NULL',
                'recovery_audit=jsonb_build_object(''changed'',recovery_audit)',
                'receipt_id=NULL',
                'namespace=namespace || ''-changed''',
                'tenant=tenant || ''-changed''',
                'source_id=source_id || ''-changed''',
                'target_id=target_id || ''-changed''',
                'wire=wire || '' ''',
                'send_until=send_until+1',
                'attempts=attempts+1',
                'state=''PENDING'', recovery_audit=NULL'
            ] LOOP
                BEGIN
                    EXECUTE 'UPDATE nd_async_result_outbox SET ' || change || ' WHERE receipt_id=$1'
                        USING original.receipt_id;
                    RAISE EXCEPTION 'V076 allowed %', change;
                EXCEPTION WHEN SQLSTATE 'P0076' THEN NULL;
                END;
            END LOOP;
            BEGIN
                DELETE FROM nd_async_result_outbox WHERE receipt_id=original.receipt_id;
                RAISE EXCEPTION 'V076 allowed deletion';
            EXCEPTION WHEN SQLSTATE 'P0076' THEN NULL;
            END;
            BEGIN
                TRUNCATE nd_async_result_outbox;
                RAISE EXCEPTION 'V076 allowed truncation';
            EXCEPTION WHEN SQLSTATE 'P0076' THEN NULL;
            END;
            IF NOT EXISTS (SELECT FROM nd_async_result_outbox q
                           WHERE q.receipt_id=original.receipt_id AND q IS NOT DISTINCT FROM original) THEN
                RAISE EXCEPTION 'Confirmed RESULT changed';
            END IF;

            -- Model ordinary confirmation without requiring a second fixture receipt.
            TRUNCATE evidence_probe;
            original.recovery_audit := NULL;
            original.state := 'PENDING';
            INSERT INTO evidence_probe SELECT original.*;
            UPDATE evidence_probe SET state='CONFIRMED';
            BEGIN
                UPDATE evidence_probe SET recovery_audit='{}'::jsonb;
                RAISE EXCEPTION 'V076 allowed audit backfill';
            EXCEPTION WHEN SQLSTATE 'P0076' THEN NULL;
            END;
            BEGIN
                UPDATE evidence_probe SET state='PENDING';
                RAISE EXCEPTION 'V076 allowed reopening';
            EXCEPTION WHEN SQLSTATE 'P0076' THEN NULL;
            END;
        END $$;
        ROLLBACK;
    """, id=receipt)
