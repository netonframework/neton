-- Run with psql -X -v legacy_payload_role=... and ON_ERROR_STOP. See the runbook.
BEGIN;
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '15s';
SET LOCAL search_path = pg_catalog, pg_temp;
SELECT set_config('neton.legacy_payload_role', :'legacy_payload_role', true);
\if :{?legacy_payload_tables}
SELECT set_config('neton.legacy_payload_tables', :'legacy_payload_tables', true);
\else
SELECT set_config('neton.legacy_payload_tables', '[]', true);
\endif

-- Drain already-admitted transactions before revoking the old role.
LOCK TABLE public.nd_payload, public.nd_payload_ref, public.nd_payload_reader IN ACCESS EXCLUSIVE MODE;
DO $$
DECLARE
    legacy text := current_setting('neton.legacy_payload_role');
    legacy_oid oid;
    relation regclass;
    inventory jsonb := current_setting('neton.legacy_payload_tables')::jsonb;
    item jsonb;
    business_table text;
    relations regclass[] := ARRAY['public.nd_payload'::regclass, 'public.nd_payload_ref'::regclass,
                                  'public.nd_payload_reader'::regclass];
BEGIN
    SELECT oid INTO legacy_oid FROM pg_roles WHERE rolname::text = legacy AND NOT rolsuper AND NOT rolcreaterole;
    IF legacy_oid IS NULL OR legacy = current_user
       OR EXISTS (SELECT 1 FROM pg_auth_members WHERE member = legacy_oid)
       OR EXISTS (SELECT 1 FROM pg_database WHERE datname=current_database() AND datdba=legacy_oid) THEN
        RAISE EXCEPTION 'legacy payload role must be a dedicated unprivileged role without memberships';
    END IF;
    IF jsonb_typeof(inventory) <> 'array' OR jsonb_array_length(inventory) > 128 THEN
        RAISE EXCEPTION 'expected a bounded list of public business tables';
    END IF;
    FOR item IN SELECT value FROM jsonb_array_elements(inventory) ORDER BY value LOOP
        business_table := item #>> '{}';
        IF jsonb_typeof(item) <> 'string' OR octet_length(business_table) NOT BETWEEN 1 AND 63 THEN
            RAISE EXCEPTION 'invalid legacy business table name';
        END IF;
        EXECUTE format('LOCK TABLE ONLY public.%I IN ACCESS EXCLUSIVE MODE', business_table);
        relation := format('public.%I', business_table)::regclass;
        IF relation = ANY(relations)
           OR NOT EXISTS (SELECT 1 FROM pg_class WHERE oid=relation AND relkind='r')
           OR EXISTS (SELECT 1 FROM pg_inherits WHERE inhrelid=relation OR inhparent=relation) THEN
            RAISE EXCEPTION 'expected distinct standalone business tables';
        END IF;
        relations := array_append(relations, relation);
    END LOOP;
    FOREACH relation IN ARRAY relations LOOP
        IF EXISTS (SELECT 1 FROM pg_class WHERE oid=relation AND relowner=legacy_oid) THEN
            RAISE EXCEPTION 'legacy payload role owns %', relation;
        END IF;
        EXECUTE format('REVOKE ALL PRIVILEGES ON %s FROM %I', relation, legacy);
        IF has_table_privilege(legacy_oid, relation, 'INSERT,UPDATE,DELETE,TRUNCATE')
           OR has_any_column_privilege(legacy_oid, relation, 'INSERT,UPDATE') THEN
            RAISE EXCEPTION 'legacy payload role retains write privileges on %', relation;
        END IF;
    END LOOP;
END $$;
COMMIT;
