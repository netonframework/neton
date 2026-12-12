-- DC-21 explicit quarantine. This is a restore step, not a normal schema migration.
-- Keep the target isolated from application workers. Run after the preparation
-- and archive in the same psql --single-transaction -v ON_ERROR_STOP=1 invocation.
-- Pass restored_database, restored_resource and restored_generation from the same independent reservation.
-- Use a maintenance role distinct from the application role; the latter must not be
-- able to remove/disable triggers or replace the restored writer table.
-- Do not use this step on the live primary. It does not fence a different database.
\set ON_ERROR_STOP on
SET LOCAL search_path = pg_catalog, public;
LOCK TABLE public.nd_outbox_writer IN ACCESS EXCLUSIVE MODE NOWAIT;

DO $$
BEGIN
    IF current_setting('neton.restored_outbox_prepared_tx', true) IS DISTINCT FROM pg_current_xact_id()::text
       OR current_database() IS DISTINCT FROM current_setting('neton.restored_outbox_database', true) THEN
        RAISE EXCEPTION 'Outbox restore must be prepared before applying the archive in this transaction';
    END IF;
END;
$$;

DO $$
DECLARE
    archived_generation bigint;
    archived_resource text;
    reserved_generation bigint := current_setting('neton.restored_writer_generation')::bigint;
    profile_present boolean := to_regclass('public.nd_outbox_continuation_profile') IS NOT NULL;
    reservations_present boolean := to_regclass('public.nd_outbox_continuation') IS NOT NULL;
    move_present boolean := to_regclass('public.nd_outbox_continuation_move') IS NOT NULL;
    import_present boolean := to_regclass('public.nd_outbox_continuation_import') IS NOT NULL;
    profile_resource text;
    profile_generation bigint;
    writer_guard "char";
    profile_guard "char";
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
    IF profile_present<>reservations_present OR move_present<>import_present
       OR (move_present AND NOT profile_present) THEN
        RAISE EXCEPTION 'Incomplete restored Outbox continuation schema';
    END IF;

    IF profile_present THEN
        -- A spent reservation is recognized through its original submission identity.
        LOCK TABLE public.nd_outbox_continuation_profile, public.nd_outbox_continuation, public.nd_submission
            IN ACCESS EXCLUSIVE MODE NOWAIT;
        IF move_present THEN
            LOCK TABLE public.nd_outbox_continuation_move, public.nd_outbox_continuation_import
                IN ACCESS EXCLUSIVE MODE NOWAIT;
        END IF;
        SELECT resource_id,generation INTO profile_resource,profile_generation
          FROM public.nd_outbox_continuation_profile WHERE singleton;
        IF FOUND THEN
            IF (profile_resource,profile_generation) IS DISTINCT FROM (archived_resource,archived_generation) THEN
                RAISE EXCEPTION 'Archived Outbox continuation profile does not match archived writer';
            END IF;
            SELECT tgenabled INTO writer_guard FROM pg_trigger
              WHERE tgrelid='public.nd_outbox_writer'::regclass AND NOT tgisinternal
                AND tgname='nd_guard_outbox_continuation_writer_change' AND tgtype=19 AND tgqual IS NULL
                AND tgfoid=to_regprocedure('public.nd_guard_outbox_continuation_writer_change()');
            SELECT tgenabled INTO profile_guard FROM pg_trigger
              WHERE tgrelid='public.nd_outbox_continuation_profile'::regclass AND NOT tgisinternal
                AND tgname='nd_keep_outbox_continuation_profile' AND tgtype=27 AND tgqual IS NULL
                AND tgfoid=to_regprocedure('public.nd_keep_outbox_continuation_admission()');
            IF coalesce(writer_guard NOT IN ('O','A'),true) OR coalesce(profile_guard NOT IN ('O','A'),true) THEN
                RAISE EXCEPTION 'Missing active Outbox continuation generation guards';
            END IF;
        ELSIF EXISTS (SELECT 1 FROM public.nd_outbox_continuation) THEN
            RAISE EXCEPTION 'Archived Outbox continuation reservations lack a profile';
        END IF;
    END IF;

    -- Replace an archived seal only after validating the binding, under the same lock.
    DROP TRIGGER IF EXISTS nd_restored_outbox_quarantine ON public.nd_outbox_writer;
    IF profile_generation IS NOT NULL THEN
        -- No ambient bypass: only the offline archive transaction holds both exclusive locks,
        -- and failure rolls back the remap and the trigger DDL together.
        DROP TRIGGER IF EXISTS nd_restored_outbox_quarantine ON public.nd_outbox_continuation_profile;
        ALTER TABLE public.nd_outbox_writer DISABLE TRIGGER nd_guard_outbox_continuation_writer_change;
        ALTER TABLE public.nd_outbox_continuation_profile DISABLE TRIGGER nd_keep_outbox_continuation_profile;
        UPDATE public.nd_outbox_continuation_profile
           SET generation=reserved_generation
         WHERE singleton;
        IF profile_guard='A' THEN
            ALTER TABLE public.nd_outbox_continuation_profile ENABLE ALWAYS TRIGGER nd_keep_outbox_continuation_profile;
        ELSE
            ALTER TABLE public.nd_outbox_continuation_profile ENABLE TRIGGER nd_keep_outbox_continuation_profile;
        END IF;
    END IF;
    UPDATE public.nd_outbox_writer
       SET writable = false, generation = reserved_generation
     WHERE singleton;
    IF writer_guard='A' THEN
        ALTER TABLE public.nd_outbox_writer ENABLE ALWAYS TRIGGER nd_guard_outbox_continuation_writer_change;
    ELSIF writer_guard='O' THEN
        ALTER TABLE public.nd_outbox_writer ENABLE TRIGGER nd_guard_outbox_continuation_writer_change;
    END IF;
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
        'nd_migration_batch','nd_migration_retirement','nd_migration_activation',
        'nd_outbox_continuation_profile','nd_outbox_continuation',
        'nd_outbox_continuation_move','nd_outbox_continuation_import','nd_submission'] LOOP
        IF to_regclass(format('public.%I',relation)) IS NULL THEN CONTINUE; END IF;
        IF relation='nd_submission' AND to_regclass('public.nd_outbox_continuation_profile') IS NULL
        THEN CONTINUE; END IF;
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
