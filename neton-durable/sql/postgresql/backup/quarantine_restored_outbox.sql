-- DC-21 explicit quarantine. This is a restore step, not a normal schema migration.
-- Keep the target isolated from application workers during restore. Run after the
-- database dump SQL in the same psql --single-transaction -v ON_ERROR_STOP=1 invocation.
-- Use a maintenance role distinct from the application role; the latter must not be
-- able to remove/disable triggers or replace the restored writer table.
-- Do not use this step on the live primary. It does not fence a different database.
LOCK TABLE public.nd_outbox_writer IN ACCESS EXCLUSIVE MODE;

-- A backup may contain an earlier seal. Replace it under the lock in this
-- same transaction, so an error restores the previous seal and generation.
DROP TRIGGER IF EXISTS nd_restored_outbox_quarantine ON public.nd_outbox_writer;

DO $$
BEGIN
    UPDATE public.nd_outbox_writer
       SET writable = false, generation = generation + 1
     WHERE singleton;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Missing restored Outbox writer binding';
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

-- Keep pending envelopes and previous receipts intact for offline reconciliation.
-- No unlock is provided: missing evidence must never lead to automatic replay.
