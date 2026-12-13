-- Restore-only. The application role must not own the restored relations.
\set ON_ERROR_STOP on
DO $$
BEGIN
    IF current_setting('neton.restored_payload_prepared_tx', true) IS DISTINCT FROM pg_current_xact_id()::text
       OR current_database() IS DISTINCT FROM current_setting('neton.restored_payload_database', true) THEN
        RAISE EXCEPTION 'Payload restore must be prepared in this transaction';
    END IF;
END;
$$;
LOCK TABLE public.nd_payload, public.nd_payload_ref, public.nd_payload_reader IN ACCESS EXCLUSIVE MODE NOWAIT;
CREATE TABLE IF NOT EXISTS public.nd_payload_restore_quarantine (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton)
);
DROP TRIGGER IF EXISTS nd_restored_payload_seal ON public.nd_payload_restore_quarantine;
INSERT INTO public.nd_payload_restore_quarantine DEFAULT VALUES ON CONFLICT DO NOTHING;
REVOKE ALL ON TABLE public.nd_payload_restore_quarantine FROM PUBLIC;

CREATE OR REPLACE FUNCTION public.nd_reject_restored_payload_write() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Restored payload catalog is quarantined; reconcile against independent evidence' USING ERRCODE = '55000';
END;
$$;
DO $$
DECLARE relation text;
BEGIN
    FOREACH relation IN ARRAY ARRAY['nd_payload_restore_quarantine',
        'nd_payload','nd_payload_ref','nd_payload_reader','nd_payload_external_probe',
        'nd_payload_io_drain','nd_payload_migration_quiescence','nd_payload_version_delete','nd_payload_multipart_lifecycle_proof',
        'nd_payload_multipart_part_proof','nd_multipart_probe_drain','nd_direct_probe_drain',
        'nd_direct_probe_attestation',
        'nd_migration_control',
        'nd_migration_batch','nd_migration_batch_payload','nd_migration_mapping',
        'nd_migration_cutover','nd_migration_retirement','nd_migration_activation',
        'nd_frozen_version_source','nd_frozen_version_inventory','nd_frozen_version_retirement','nd_frozen_payload_successor',
        'nd_frozen_version_target_pin','nd_frozen_version_target_seal','nd_frozen_version_group_pin_work'] LOOP
        IF to_regclass(format('public.%I', relation)) IS NULL THEN
            CONTINUE;
        END IF;
        EXECUTE format('LOCK TABLE public.%I IN ACCESS EXCLUSIVE MODE NOWAIT', relation);
        EXECUTE format('DROP TRIGGER IF EXISTS nd_restored_payload_seal ON public.%I', relation);
        EXECUTE format('CREATE TRIGGER nd_restored_payload_seal BEFORE INSERT OR UPDATE OR DELETE
            ON public.%I FOR EACH ROW EXECUTE FUNCTION public.nd_reject_restored_payload_write()', relation);
        EXECUTE format('ALTER TABLE public.%I ENABLE ALWAYS TRIGGER nd_restored_payload_seal', relation);
        EXECUTE format('DROP TRIGGER IF EXISTS nd_restored_payload_truncate_seal ON public.%I', relation);
        EXECUTE format('CREATE TRIGGER nd_restored_payload_truncate_seal BEFORE TRUNCATE
            ON public.%I FOR EACH STATEMENT EXECUTE FUNCTION public.nd_reject_restored_payload_write()', relation);
        EXECUTE format('ALTER TABLE public.%I ENABLE ALWAYS TRIGGER nd_restored_payload_truncate_seal', relation);
    END LOOP;
END;
$$;

\ir check_restored_migration.sql
