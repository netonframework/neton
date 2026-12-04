-- Run with psql -X -v legacy_payload_role=... and ON_ERROR_STOP. See the runbook.
BEGIN;
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '15s';
SET LOCAL search_path = pg_catalog, pg_temp;
SELECT set_config('neton.legacy_payload_role', :'legacy_payload_role', true);

-- Drain already-admitted transactions before revoking the old role.
LOCK TABLE public.nd_payload, public.nd_payload_ref, public.nd_payload_reader IN ACCESS EXCLUSIVE MODE;
DO $$
DECLARE
    legacy text := current_setting('neton.legacy_payload_role');
    legacy_oid oid;
    relation regclass;
BEGIN
    SELECT oid INTO legacy_oid FROM pg_roles WHERE rolname::text = legacy AND NOT rolsuper AND NOT rolcreaterole;
    IF legacy_oid IS NULL OR legacy = current_user
       OR EXISTS (SELECT 1 FROM pg_auth_members WHERE member = legacy_oid)
       OR EXISTS (SELECT 1 FROM pg_database WHERE datname=current_database() AND datdba=legacy_oid) THEN
        RAISE EXCEPTION 'legacy payload role must be a dedicated unprivileged role without memberships';
    END IF;
    EXECUTE format('REVOKE ALL PRIVILEGES ON public.nd_payload, public.nd_payload_ref, public.nd_payload_reader FROM %I', legacy);
    FOREACH relation IN ARRAY ARRAY['public.nd_payload'::regclass, 'public.nd_payload_ref'::regclass, 'public.nd_payload_reader'::regclass] LOOP
        IF has_table_privilege(legacy_oid, relation, 'INSERT,UPDATE,DELETE,TRUNCATE')
           OR has_any_column_privilege(legacy_oid, relation, 'INSERT,UPDATE') THEN
            RAISE EXCEPTION 'legacy payload role retains write privileges on %', relation;
        END IF;
    END LOOP;
END $$;
COMMIT;
