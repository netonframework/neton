-- DC-21 explicit quarantine. This is a restore step, not a normal schema migration.
-- Keep the target isolated from application workers. Run after the preparation
-- and archive in the same psql --single-transaction -v ON_ERROR_STOP=1 invocation.
-- Pass restored_database, restored_resource and restored_generation from the same independent reservation.
-- Use a maintenance role distinct from the application role; the latter must not be
-- able to remove/disable triggers or replace the restored writer table.
-- Do not use this step on the live primary. It does not fence a different database.
\set ON_ERROR_STOP on
LOCK TABLE public.nd_outbox_writer IN ACCESS EXCLUSIVE MODE NOWAIT;

DO $$
BEGIN
    IF current_setting('neton.restored_outbox_prepared_tx', true) IS DISTINCT FROM pg_current_xact_id()::text THEN
        RAISE EXCEPTION 'Outbox restore must be prepared before applying the archive in this transaction';
    END IF;
END;
$$;

DO $$
DECLARE
    archived_generation bigint;
    archived_resource text;
    reserved_generation bigint := current_setting('neton.restored_writer_generation')::bigint;
BEGIN
    SELECT resource_id, generation INTO archived_resource, archived_generation
      FROM public.nd_outbox_writer WHERE singleton;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Missing restored Outbox writer binding';
    END IF;
    IF archived_resource IS DISTINCT FROM current_setting('neton.restored_writer_resource') THEN
        RAISE EXCEPTION 'Restored Outbox writer resource does not match reservation';
    END IF;
    IF reserved_generation <= archived_generation THEN
        RAISE EXCEPTION 'Restored generation must exceed the archive generation';
    END IF;
    -- Replace an archived seal only after validating the binding, under the same lock.
    DROP TRIGGER IF EXISTS nd_restored_outbox_quarantine ON public.nd_outbox_writer;
    UPDATE public.nd_outbox_writer
       SET writable = false, generation = reserved_generation
     WHERE singleton;
END;
$$;

CREATE OR REPLACE FUNCTION public.nd_reject_restored_outbox_writer_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Restored Outbox writer is quarantined; reconcile against independent evidence'
        USING ERRCODE = '55000';
END;
$$;

CREATE TRIGGER nd_restored_outbox_quarantine
    BEFORE INSERT OR UPDATE OR DELETE OR TRUNCATE ON public.nd_outbox_writer
    FOR EACH STATEMENT EXECUTE FUNCTION public.nd_reject_restored_outbox_writer_change();

ALTER TABLE public.nd_outbox_writer ENABLE ALWAYS TRIGGER nd_restored_outbox_quarantine;

DO $$
DECLARE
    relation text;
BEGIN
    FOREACH relation IN ARRAY ARRAY['nd_migration_control','nd_migration_cutover',
        'nd_migration_batch','nd_migration_retirement','nd_migration_activation'] LOOP
        IF to_regclass(format('public.%I',relation)) IS NULL THEN CONTINUE; END IF;
        EXECUTE format('LOCK TABLE public.%I IN ACCESS EXCLUSIVE MODE NOWAIT',relation);
        EXECUTE format('DROP TRIGGER IF EXISTS nd_restored_outbox_quarantine ON public.%I',relation);
        EXECUTE format('CREATE TRIGGER nd_restored_outbox_quarantine BEFORE INSERT OR UPDATE OR DELETE OR TRUNCATE
            ON public.%I FOR EACH STATEMENT EXECUTE FUNCTION public.nd_reject_restored_outbox_writer_change()',relation);
        EXECUTE format('ALTER TABLE public.%I ENABLE ALWAYS TRIGGER nd_restored_outbox_quarantine',relation);
    END LOOP;
END;
$$;

-- Keep pending envelopes and previous receipts intact for offline reconciliation.
-- No unlock is provided: missing evidence must never lead to automatic replay.
