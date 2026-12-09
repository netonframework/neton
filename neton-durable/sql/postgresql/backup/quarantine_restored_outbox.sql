-- DC-21 explicit quarantine. This is a restore step, not a normal schema migration.
-- Keep the target isolated from application workers during restore. Run after the
-- database dump SQL in the same psql --single-transaction -v ON_ERROR_STOP=1 invocation.
-- Pass -v restored_resource=RESOURCE and -v restored_generation=VALUE from the same independent reservation.
-- Use a maintenance role distinct from the application role; the latter must not be
-- able to remove/disable triggers or replace the restored writer table.
-- Do not use this step on the live primary. It does not fence a different database.
\set ON_ERROR_STOP on
LOCK TABLE public.nd_outbox_writer IN ACCESS EXCLUSIVE MODE NOWAIT;
\if :{?restored_generation}
SELECT set_config('neton.restored_writer_generation', :'restored_generation', true);
\else
DO $$ BEGIN RAISE EXCEPTION 'Missing restored_generation psql variable'; END; $$;
\endif
\if :{?restored_resource}
SELECT set_config('neton.restored_writer_resource', :'restored_resource', true);
\else
DO $$ BEGIN RAISE EXCEPTION 'Missing restored_resource psql variable'; END; $$;
\endif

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

-- Keep pending envelopes and previous receipts intact for offline reconciliation.
-- No unlock is provided: missing evidence must never lead to automatic replay.
