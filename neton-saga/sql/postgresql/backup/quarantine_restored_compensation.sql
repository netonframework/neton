-- Last step after prepare_compensation_restore.sql and the archive in the same
-- psql --single-transaction. Application roles must not own the restored objects.
\set ON_ERROR_STOP on
DO $$
BEGIN
    IF current_setting('neton.restored_compensation_prepared_tx', true)
            IS DISTINCT FROM pg_current_xact_id()::text THEN
        RAISE EXCEPTION 'Compensation restore must be prepared before applying the archive in this transaction';
    END IF;
    IF current_database() IS DISTINCT FROM current_setting('neton.restored_compensation_database') THEN
        RAISE EXCEPTION 'Restored compensation database does not match reservation';
    END IF;
    IF EXISTS (SELECT FROM pg_catalog.pg_class WHERE relnamespace='public'::regnamespace
               AND relname ~ '^ns_serial_saga(_|$)')
       AND current_setting('neton.restored_serial_sealing_tx', true) IS DISTINCT FROM pg_current_xact_id()::text THEN
        RAISE EXCEPTION 'Mixed archive requires the Serial Saga restore procedure';
    END IF;
END;
$$;

SET CONSTRAINTS ALL IMMEDIATE;
CREATE TABLE IF NOT EXISTS public.ns_compensation_restore_quarantine (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    restore_epoch bigint NOT NULL CHECK (restore_epoch > 0)
);
REVOKE ALL ON TABLE public.ns_compensation_restore_quarantine FROM PUBLIC;

CREATE OR REPLACE FUNCTION public.ns_reject_restored_compensation_write() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Restored compensation is quarantined; reconcile against independent evidence'
        USING ERRCODE = '55000';
END;
$$;

DO $$
DECLARE
    reserved bigint := current_setting('neton.restored_compensation_epoch')::bigint;
    serial_restore bigint;
    serial_writer bigint;
    relation text;
    sealed_tables text[] := ARRAY[
        'ns_compensation','ns_compensation_audit','ns_compensation_recovery','ns_compensation_admission',
        'ns_compensation_handoff','ns_compensation_drain','ns_saga_start','ns_saga_snapshot',
        'ns_saga_compensation_member','ns_recovery_queue_profile','ns_compensation_restore_quarantine'];
BEGIN
    IF to_regclass('public.nd_management_command') IS NOT NULL OR
       to_regclass('public.nd_management_audit') IS NOT NULL THEN
        IF to_regclass('public.nd_management_command') IS NULL OR
           to_regclass('public.nd_management_audit') IS NULL THEN
            RAISE EXCEPTION 'Compensation restore management audit schema incomplete';
        END IF;
        sealed_tables := sealed_tables || ARRAY['nd_management_command','nd_management_audit'];
    END IF;
    FOREACH relation IN ARRAY sealed_tables LOOP
        EXECUTE format('LOCK TABLE public.%I IN ACCESS EXCLUSIVE MODE NOWAIT', relation);
    END LOOP;
    IF to_regclass('public.ns_serial_saga_restore_quarantine') IS NOT NULL THEN
        SELECT max(restore_epoch) INTO serial_restore FROM public.ns_serial_saga_restore_quarantine;
    END IF;
    IF to_regclass('public.ns_serial_saga_cutover') IS NOT NULL THEN
        SELECT max(writer_epoch) INTO serial_writer FROM public.ns_serial_saga_cutover;
    END IF;
    IF reserved <= greatest(0, serial_restore, serial_writer,
            (SELECT max(restore_epoch) FROM public.ns_compensation_restore_quarantine)) THEN
        RAISE EXCEPTION 'Restore epoch must exceed archived compensation epochs';
    END IF;
    DROP TRIGGER IF EXISTS ns_restored_compensation_seal ON public.ns_compensation_restore_quarantine;
    INSERT INTO public.ns_compensation_restore_quarantine(restore_epoch) VALUES (reserved)
        ON CONFLICT (singleton) DO UPDATE SET restore_epoch=EXCLUDED.restore_epoch;
    IF (SELECT restore_epoch FROM public.ns_compensation_restore_quarantine WHERE singleton)
            IS DISTINCT FROM reserved THEN
        RAISE EXCEPTION 'Compensation restore epoch was not recorded';
    END IF;

    -- Only a successful recovery consumes an attention decision. A conflict
    -- can name an arbitrary generation and does not require a matching audit.
    IF EXISTS (
        SELECT FROM public.ns_compensation c
        WHERE (c.state='READY' AND c.generation>=c.max_attempts)
           OR (c.state<>'READY' AND c.generation=0)
           OR (c.state='NEEDS_ATTENTION' AND (c.generation<>c.max_attempts OR NOT EXISTS (
               SELECT FROM public.ns_compensation_audit a WHERE a.id=c.id AND a.generation=c.generation)))
    ) OR EXISTS (
        SELECT FROM public.ns_compensation_recovery r
        LEFT JOIN public.ns_compensation_audit a USING(id,generation)
        LEFT JOIN public.ns_compensation c ON c.id=r.id
        WHERE r.outcome='RESUMED' AND (a.id IS NULL OR r.generation>=c.max_attempts)
    ) OR EXISTS (
        SELECT FROM public.ns_compensation_audit a JOIN public.ns_compensation c USING(id)
        WHERE a.generation NOT BETWEEN 1 AND c.generation OR
            (SELECT count(*) FROM public.ns_compensation_recovery r
             WHERE r.id=a.id AND r.generation=a.generation AND r.outcome='RESUMED')
            <> CASE WHEN c.state='NEEDS_ATTENTION' AND c.generation=a.generation THEN 0 ELSE 1 END
    ) THEN
        RAISE EXCEPTION 'Compensation restore audit missing or inconsistent';
    END IF;

    -- A drain alone is legal while waiting for workers. A standalone source
    -- retains both drain and handoff; the activated target has only the receipt.
    IF EXISTS (
        SELECT FROM public.ns_compensation c
        LEFT JOIN public.ns_compensation_drain d USING(id)
        LEFT JOIN public.ns_compensation_handoff h USING(id)
        LEFT JOIN public.ns_saga_compensation_member m ON m.command_id=c.id
        LEFT JOIN public.ns_saga_snapshot s ON s.saga_id=m.saga_id
        WHERE (m.command_id IS NOT NULL AND (d.id IS NOT NULL OR h.id IS NOT NULL
                  OR c.retired IS DISTINCT FROM (s.phase='RETIRED')))
           OR (m.command_id IS NULL AND c.retired IS DISTINCT FROM (d.id IS NOT NULL AND h.id IS NOT NULL))
           OR (c.retired AND c.state='LEASED')
           OR (h.id IS NOT NULL AND (h.generation<1 OR h.activation_id IS NULL
                  OR (c.retired AND (d.plan,d.source,d.target) IS DISTINCT FROM (h.plan,h.source,h.target))))
    ) THEN
        RAISE EXCEPTION 'Compensation restore retired flag or handoff inconsistent';
    END IF;

    -- Group members use the whole-saga wire instead of per-command handoffs.
    IF EXISTS (
        SELECT FROM public.ns_saga_snapshot s
        WHERE (SELECT count(*) FROM public.ns_saga_compensation_member m
               WHERE m.saga_id=s.saga_id) NOT BETWEEN 1 AND 64
           OR (s.phase IN ('RETIRED','ACTIVE') AND (
               jsonb_typeof(s.payload::jsonb->'members') IS DISTINCT FROM 'array'
               OR ARRAY(SELECT item->>'id' FROM jsonb_array_elements(s.payload::jsonb->'members') item
                        ORDER BY item->>'id') IS DISTINCT FROM
                  ARRAY(SELECT command_id FROM public.ns_saga_compensation_member m
                        WHERE m.saga_id=s.saga_id ORDER BY command_id)))
    ) THEN
        RAISE EXCEPTION 'Compensation restore snapshot members missing or inconsistent';
    END IF;

    -- The source is frozen. A destination can advance after activation, but
    -- cannot lose attempts, budget, or the terminal handoff it imported.
    IF EXISTS (
        WITH frozen AS (
            SELECT id,generation,budget,state,due_at,audit::jsonb AS audit,recovery::jsonb AS recovery
            FROM public.ns_compensation_handoff
            UNION ALL
            SELECT item->>'id',(item->>'generation')::integer,(item->>'budget')::integer,
                   item->>'state',(item->>'dueAt')::timestamptz,
                   (item->>'audit')::jsonb,(item->>'recovery')::jsonb
            FROM public.ns_saga_snapshot s
            CROSS JOIN LATERAL jsonb_array_elements(s.payload::jsonb->'members') item
            WHERE s.phase IN ('RETIRED','ACTIVE')
        ), expected AS (
            -- Normalize timestamps through the table types. Pre-V009 recoveries
            -- did not carry an outcome and always represented a successful resume.
            SELECT f.id,to_jsonb(a) AS entry FROM frozen f
            CROSS JOIN LATERAL jsonb_populate_recordset(NULL::public.ns_compensation_audit,f.audit) a
            UNION ALL
            SELECT f.id,to_jsonb(r) || jsonb_build_object('outcome',coalesce(r.outcome,'RESUMED'))
            FROM frozen f
            CROSS JOIN LATERAL jsonb_populate_recordset(NULL::public.ns_compensation_recovery,f.recovery) r
        ), actual AS (
            SELECT a.id,to_jsonb(a) AS entry FROM public.ns_compensation_audit a JOIN frozen f USING(id)
            UNION ALL
            SELECT r.id,to_jsonb(r) FROM public.ns_compensation_recovery r JOIN frozen f USING(id)
        ), mismatched AS (
            (SELECT * FROM expected EXCEPT ALL SELECT * FROM actual)
            UNION ALL
            (SELECT a.* FROM actual a JOIN public.ns_compensation c USING(id) WHERE c.retired
             EXCEPT ALL SELECT * FROM expected)
        )
        SELECT id FROM mismatched
        UNION ALL
        SELECT f.id FROM frozen f LEFT JOIN public.ns_compensation c USING(id)
        WHERE (f.budget>0 AND f.generation BETWEEN 0 AND f.budget AND f.due_at IS NOT NULL
           AND jsonb_typeof(f.audit)='array' AND jsonb_typeof(f.recovery)='array'
           AND ((f.state='READY' AND f.generation<f.budget)
             OR (f.state='HANDED_OFF' AND f.generation>0)
             OR (f.state='NEEDS_ATTENTION' AND f.generation=f.budget))
           AND c.generation>=f.generation AND c.max_attempts>=f.budget
           AND (f.state<>'HANDED_OFF' OR c.state='HANDED_OFF')
           AND (NOT c.retired OR (c.generation,c.max_attempts,c.state,c.next_attempt_at)
                                    =(f.generation,f.budget,f.state,f.due_at))) IS NOT TRUE
    ) THEN
        RAISE EXCEPTION 'Compensation restore handoff state or audit history inconsistent';
    END IF;

    IF to_regclass('public.nd_management_command') IS NOT NULL THEN
        IF EXISTS (
            SELECT FROM public.nd_management_command c FULL JOIN public.nd_management_audit a USING(receipt_id)
            WHERE (c.outcome IN ('APPLIED','CONFLICT') AND c.outcome=a.outcome
               AND c.digest ~ '^[0-9a-f]{64}$'
               AND length(c.actor) BETWEEN 1 AND 128 AND length(c.command_id) BETWEEN 1 AND 128
               AND a.decided_at >= TIMESTAMPTZ '0001-01-01 00:00:00+00'
               AND a.decided_at < TIMESTAMPTZ '10000-01-01 00:00:00+00') IS NOT TRUE
        ) THEN
            RAISE EXCEPTION 'Compensation restore management audit missing or inconsistent';
        END IF;
    END IF;

    -- Statement seals also reject empty writes, COPY, TRUNCATE and replica-mode DML.
    FOREACH relation IN ARRAY sealed_tables LOOP
        EXECUTE format('DROP TRIGGER IF EXISTS ns_restored_compensation_seal ON public.%I', relation);
        -- The serial procedure already sealed the shared tables. Preserve
        -- its diagnostic instead of adding a second, earlier firing trigger.
        IF current_setting('neton.restored_serial_sealing_tx', true) = pg_current_xact_id()::text
           AND relation IN ('ns_saga_start','nd_management_command','nd_management_audit') THEN
            CONTINUE;
        END IF;
        EXECUTE format('CREATE TRIGGER ns_restored_compensation_seal BEFORE INSERT OR UPDATE OR DELETE OR TRUNCATE
            ON public.%I FOR EACH STATEMENT EXECUTE FUNCTION public.ns_reject_restored_compensation_write()', relation);
        EXECUTE format('ALTER TABLE public.%I ENABLE ALWAYS TRIGGER ns_restored_compensation_seal', relation);
    END LOOP;
END;
$$;
