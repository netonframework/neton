-- Explicit, opt-in install. See legacy_outbox_cutover.md. Run as a trusted
-- migration operator on an otherwise unprovisioned target writer.
BEGIN;
LOCK TABLE public.nd_outbox_writer IN ACCESS EXCLUSIVE MODE NOWAIT;
DO $$
BEGIN
    IF EXISTS (SELECT FROM public.nd_outbox_writer) OR EXISTS (SELECT FROM public.nd_submission)
        OR EXISTS (SELECT FROM public.nd_outbox)
    THEN RAISE EXCEPTION 'legacy cutover requires a fresh, dedicated Durable target'; END IF;
END $$;
CREATE SCHEMA nd_legacy_outbox;
REVOKE ALL ON SCHEMA nd_legacy_outbox FROM PUBLIC;

CREATE TABLE nd_legacy_outbox.source_event (
    old_id text NOT NULL CHECK (octet_length(old_id) BETWEEN 1 AND 256),
    listener text NOT NULL CHECK (octet_length(listener) BETWEEN 1 AND 128),
    tenant text CHECK (octet_length(tenant) <= 256),
    state text NOT NULL CHECK (octet_length(state) BETWEEN 1 AND 64),
    attempts integer NOT NULL CHECK (attempts >= 0),
    event_type text CHECK (octet_length(event_type) <= 256),
    schema_version integer,
    message_id uuid,
    invocation_id uuid,
    submission_key text CHECK (octet_length(submission_key) <= 256),
    payload text CHECK (octet_length(payload) <= 65536),
    ready_at bigint,
    accept_until bigint,
    execute_until bigint,
    retention_until bigint,
    dedupe_until bigint,
    legacy_receipt text CHECK (octet_length(legacy_receipt) <= 256),
    PRIMARY KEY (old_id, listener)
);

CREATE TABLE nd_legacy_outbox.plan (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    id uuid NOT NULL UNIQUE,
    resource text NOT NULL CHECK (octet_length(resource) BETWEEN 1 AND 128),
    epoch bigint NOT NULL CHECK (epoch BETWEEN 1 AND 9223372036854775806),
    legacy_role name NOT NULL,
    namespace text NOT NULL CHECK (octet_length(namespace) BETWEEN 1 AND 128),
    tenant text NOT NULL CHECK (octet_length(tenant) BETWEEN 1 AND 128),
    listener text NOT NULL CHECK (octet_length(listener) BETWEEN 1 AND 128),
    destination text NOT NULL CHECK (octet_length(destination) BETWEEN 1 AND 128),
    target text NOT NULL CHECK (octet_length(target) BETWEEN 1 AND 128),
    event_type text NOT NULL CHECK (octet_length(event_type) BETWEEN 1 AND 128),
    schema_version integer NOT NULL CHECK (schema_version > 0),
    subscription_version integer NOT NULL CHECK (subscription_version > 0),
    phase text NOT NULL DEFAULT 'COEXIST' CHECK (phase IN ('COEXIST','FROZEN','COPYING','VERIFIED','ACTIVATED')),
    drain_evidence text CHECK (octet_length(drain_evidence) BETWEEN 1 AND 256),
    manifest text CHECK (manifest ~ '^[0-9a-f]{64}$'),
    activation_receipt uuid,
    CHECK ((phase = 'ACTIVATED') = (activation_receipt IS NOT NULL))
);

CREATE TABLE nd_legacy_outbox.entry (
    plan_id uuid NOT NULL REFERENCES nd_legacy_outbox.plan(id),
    old_id text NOT NULL,
    listener text NOT NULL,
    snapshot jsonb NOT NULL,
    quarantine text,
    PRIMARY KEY (plan_id, old_id, listener)
);

CREATE FUNCTION nd_legacy_outbox.protect_entry() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    RAISE EXCEPTION 'legacy Outbox migration history is immutable';
END $$;
CREATE TRIGGER legacy_entry_immutable BEFORE UPDATE OR DELETE OR TRUNCATE
    ON nd_legacy_outbox.entry FOR EACH STATEMENT EXECUTE FUNCTION nd_legacy_outbox.protect_entry();
CREATE TRIGGER legacy_plan_sealed BEFORE UPDATE OR DELETE ON nd_legacy_outbox.plan
    FOR EACH ROW WHEN (OLD.phase = 'ACTIVATED') EXECUTE FUNCTION nd_legacy_outbox.protect_entry();
CREATE TRIGGER legacy_plan_retained BEFORE TRUNCATE ON nd_legacy_outbox.plan
    FOR EACH STATEMENT EXECUTE FUNCTION nd_legacy_outbox.protect_entry();

CREATE FUNCTION nd_legacy_outbox.check_copy_phase() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    IF NOT EXISTS (SELECT FROM nd_legacy_outbox.plan WHERE id=NEW.plan_id AND phase='FROZEN' FOR SHARE)
    THEN RAISE EXCEPTION 'legacy Outbox migration history is immutable'; END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER legacy_entry_append BEFORE INSERT ON nd_legacy_outbox.entry
    FOR EACH ROW EXECUTE FUNCTION nd_legacy_outbox.check_copy_phase();

CREATE FUNCTION nd_legacy_outbox.protect_source() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    IF NOT EXISTS (SELECT FROM nd_legacy_outbox.plan WHERE singleton AND phase = 'COEXIST' FOR SHARE) THEN
        RAISE EXCEPTION 'legacy Outbox is not writable';
    END IF;
    RETURN NULL;
END $$;
CREATE TRIGGER legacy_source_gate BEFORE INSERT OR UPDATE OR DELETE OR TRUNCATE
    ON nd_legacy_outbox.source_event FOR EACH STATEMENT EXECUTE FUNCTION nd_legacy_outbox.protect_source();

CREATE FUNCTION nd_legacy_outbox.protect_target() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    IF NEW.writable AND NOT EXISTS (SELECT FROM nd_legacy_outbox.plan WHERE singleton AND phase = 'ACTIVATED') THEN
        RAISE EXCEPTION 'legacy Outbox target is not activated';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER legacy_target_gate BEFORE INSERT OR UPDATE OF writable ON public.nd_outbox_writer
    FOR EACH ROW EXECUTE FUNCTION nd_legacy_outbox.protect_target();

-- Source lock first, matching legacy DML which already has the relation lock.
CREATE FUNCTION nd_legacy_outbox.freeze(plan_key uuid, evidence text) RETURNS void
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    p nd_legacy_outbox.plan;
    legacy_oid oid;
BEGIN
    IF current_setting('transaction_isolation') <> 'read committed' THEN
        RAISE EXCEPTION 'legacy cutover requires READ COMMITTED';
    END IF;
    LOCK TABLE nd_legacy_outbox.source_event IN ACCESS EXCLUSIVE MODE NOWAIT;
    SELECT * INTO STRICT p FROM nd_legacy_outbox.plan WHERE id=plan_key FOR UPDATE NOWAIT;
    IF p.phase <> 'COEXIST' THEN
        IF p.drain_evidence IS DISTINCT FROM evidence THEN RAISE EXCEPTION 'drain evidence changed'; END IF;
        RETURN;
    END IF;
    IF evidence IS NULL OR btrim(evidence) = '' THEN RAISE EXCEPTION 'drain evidence required'; END IF;
    SELECT oid INTO STRICT legacy_oid FROM pg_roles
        WHERE rolname=p.legacy_role AND NOT (rolsuper OR rolcreaterole OR rolcreatedb OR rolreplication OR rolbypassrls);
    IF p.legacy_role = current_user
        OR EXISTS (SELECT FROM pg_auth_members WHERE member=legacy_oid)
        OR EXISTS (SELECT FROM pg_database WHERE datname=current_database() AND datdba=legacy_oid)
        OR EXISTS (SELECT FROM pg_class WHERE oid='nd_legacy_outbox.source_event'::regclass AND relowner=legacy_oid)
    THEN RAISE EXCEPTION 'legacy role must be dedicated and unprivileged'; END IF;
    EXECUTE format('REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON nd_legacy_outbox.source_event FROM %I', p.legacy_role);
    IF has_table_privilege(legacy_oid,'nd_legacy_outbox.source_event','INSERT,UPDATE,DELETE,TRUNCATE')
        OR has_any_column_privilege(legacy_oid,'nd_legacy_outbox.source_event','INSERT,UPDATE')
        OR EXISTS (SELECT FROM unnest(ARRAY['public.nd_outbox','public.nd_submission','public.nd_outbox_writer']) rel
            WHERE has_table_privilege(legacy_oid,rel::regclass,'INSERT,UPDATE,DELETE,TRUNCATE')
               OR has_any_column_privilege(legacy_oid,rel::regclass,'INSERT,UPDATE'))
    THEN RAISE EXCEPTION 'legacy role retains a write path'; END IF;
    UPDATE nd_legacy_outbox.plan SET phase='FROZEN', drain_evidence=evidence WHERE id=plan_key;
END $$;

CREATE FUNCTION nd_legacy_outbox.manifest(plan_key uuid) RETURNS text
LANGUAGE sql SET search_path = pg_catalog, pg_temp AS $$
    SELECT encode(sha256(convert_to(jsonb_build_array(
        (to_jsonb(p) - ARRAY['phase','manifest','activation_receipt']),
        (SELECT coalesce(jsonb_agg(jsonb_build_array(e.snapshot,e.quarantine)
                    ORDER BY e.old_id COLLATE "C",e.listener COLLATE "C"),'[]'::jsonb)
         FROM nd_legacy_outbox.entry e WHERE e.plan_id=p.id)
    )::text,'UTF8')),'hex') FROM nd_legacy_outbox.plan p WHERE p.id=plan_key
$$;

CREATE FUNCTION nd_legacy_outbox.copy_batch(plan_key uuid) RETURNS text
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    p nd_legacy_outbox.plan;
    result text;
BEGIN
    SELECT * INTO STRICT p FROM nd_legacy_outbox.plan WHERE id=plan_key FOR UPDATE NOWAIT;
    IF p.phase IN ('COPYING','VERIFIED','ACTIVATED') THEN RETURN p.manifest; END IF;
    IF p.phase <> 'FROZEN' THEN RAISE EXCEPTION 'freeze the legacy Outbox first'; END IF;
    IF (SELECT count(*) FROM (SELECT FROM nd_legacy_outbox.source_event LIMIT 129) s) > 128
        THEN RAISE EXCEPTION 'legacy batch exceeds 128 rows'; END IF;

    INSERT INTO nd_legacy_outbox.entry(plan_id,old_id,listener,snapshot,quarantine)
    SELECT p.id,s.old_id,s.listener,to_jsonb(s), CASE
        WHEN s.state <> 'READY' OR s.attempts <> 0 OR s.legacy_receipt IS NOT NULL THEN 'REQUIRES_RECONCILIATION'
        WHEN (s.listener=p.listener AND s.tenant=p.tenant AND s.event_type=p.event_type
              AND s.schema_version=p.schema_version AND s.message_id IS NOT NULL AND s.invocation_id IS NOT NULL
              AND octet_length(s.submission_key) BETWEEN 1 AND 128 AND btrim(s.submission_key) <> ''
              AND s.submission_key NOT LIKE 'event-v1:%'
              AND octet_length(s.payload) <= 16384 AND s.ready_at BETWEEN 1 AND s.accept_until
              AND s.accept_until <= s.execute_until AND s.execute_until <= s.retention_until
              AND s.retention_until <= 253402300799 AND s.execute_until <= s.dedupe_until) IS NOT TRUE
            THEN 'UNMAPPED_IDENTITY_OR_SCHEMA'
        WHEN s.accept_until <= extract(epoch FROM clock_timestamp()) THEN 'EXPIRED'
        WHEN (SELECT count(*) FROM nd_legacy_outbox.source_event other WHERE other.message_id=s.message_id) <> 1
          OR (SELECT count(*) FROM nd_legacy_outbox.source_event other WHERE other.invocation_id=s.invocation_id) <> 1
          OR (SELECT count(*) FROM nd_legacy_outbox.source_event other WHERE other.submission_key=s.submission_key) <> 1
            THEN 'AMBIGUOUS_IDENTITY'
        ELSE NULL END
    FROM nd_legacy_outbox.source_event s;
    result := nd_legacy_outbox.manifest(plan_key);
    UPDATE nd_legacy_outbox.plan SET phase='COPYING', manifest=result WHERE id=plan_key;
    RETURN result;
END $$;

CREATE FUNCTION nd_legacy_outbox.verify(plan_key uuid, expected text) RETURNS void
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    p nd_legacy_outbox.plan;
BEGIN
    SELECT * INTO STRICT p FROM nd_legacy_outbox.plan WHERE id=plan_key FOR UPDATE NOWAIT;
    IF p.phase NOT IN ('COPYING','VERIFIED') OR expected IS DISTINCT FROM p.manifest
        OR p.manifest IS DISTINCT FROM nd_legacy_outbox.manifest(plan_key)
        OR EXISTS (
            SELECT FROM nd_legacy_outbox.source_event s
            FULL JOIN (SELECT * FROM nd_legacy_outbox.entry WHERE plan_id=plan_key) e USING (old_id,listener)
            WHERE e.plan_id IS NULL OR s.old_id IS NULL OR to_jsonb(s) IS DISTINCT FROM e.snapshot
        )
    THEN RAISE EXCEPTION 'legacy Outbox manifest mismatch'; END IF;
    UPDATE nd_legacy_outbox.plan SET phase='VERIFIED' WHERE id=plan_key;
END $$;

CREATE FUNCTION nd_legacy_outbox.event_digest(p nd_legacy_outbox.plan, s nd_legacy_outbox.source_event)
RETURNS text LANGUAGE sql SET search_path = pg_catalog, pg_temp AS $$
    SELECT 'v1:sha256:' || encode(sha256(convert_to('[' || array_to_string(ARRAY[
        '"neton-outbox-v1"','"EVENT"','"NONE"',to_json(p.destination)::text,to_json(p.target)::text,
        p.subscription_version::text,to_json(p.event_type)::text,p.schema_version::text,
        to_json(s.payload)::text,s.accept_until::text,s.execute_until::text,s.retention_until::text
    ], ',') || ']','UTF8')),'hex')
$$;

CREATE FUNCTION nd_legacy_outbox.activate(plan_key uuid, expected text) RETURNS uuid
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    p nd_legacy_outbox.plan;
    receipt uuid;
BEGIN
    IF current_setting('transaction_isolation') <> 'read committed' THEN
        RAISE EXCEPTION 'legacy cutover requires READ COMMITTED';
    END IF;
    SELECT * INTO STRICT p FROM nd_legacy_outbox.plan WHERE id=plan_key FOR UPDATE NOWAIT;
    IF p.phase = 'ACTIVATED' AND p.manifest = expected AND nd_legacy_outbox.manifest(plan_key)=expected
        THEN RETURN p.activation_receipt; END IF;
    IF p.phase <> 'VERIFIED' THEN RAISE EXCEPTION 'verify the legacy Outbox first'; END IF;
    PERFORM nd_legacy_outbox.verify(plan_key, expected);
    PERFORM FROM public.nd_outbox_writer WHERE singleton AND resource_id=p.resource AND generation=p.epoch
        AND NOT writable AND drain_deadline IS NULL FOR UPDATE NOWAIT;
    IF NOT FOUND OR EXISTS (SELECT FROM public.nd_submission) OR EXISTS (SELECT FROM public.nd_outbox)
        THEN RAISE EXCEPTION 'legacy target binding changed or is not empty'; END IF;
    IF EXISTS (SELECT FROM nd_legacy_outbox.entry e WHERE e.plan_id=p.id AND e.quarantine IS NULL
        AND (e.snapshot->>'accept_until')::bigint <= extract(epoch FROM clock_timestamp()))
        THEN RAISE EXCEPTION 'verified pending window expired; keep target closed for reconciliation'; END IF;

    WITH imported AS (
        INSERT INTO public.nd_submission(namespace,tenant,caller_scope,submission_key,operation_id,request_digest,retention_until)
        SELECT p.namespace,p.tenant,p.listener,s.submission_key,s.invocation_id,
            nd_legacy_outbox.event_digest(p,s),s.retention_until
        FROM nd_legacy_outbox.entry e CROSS JOIN LATERAL jsonb_populate_record(NULL::nd_legacy_outbox.source_event,e.snapshot) s
        WHERE e.plan_id=p.id AND e.quarantine IS NULL
        RETURNING operation_id
    )
    INSERT INTO public.nd_outbox(message_id,namespace,tenant,caller_scope,operation_id,destination,target_id,
        subscription_version,operation_type,schema_version,kind,reply_mode,payload,accept_until,execute_until,attempts,next_attempt_at)
    SELECT s.message_id,p.namespace,p.tenant,p.listener,s.invocation_id,p.destination,p.target,
        p.subscription_version,p.event_type,p.schema_version,'EVENT','NONE',s.payload,s.accept_until,s.execute_until,
        s.attempts,to_timestamp(s.ready_at)
    FROM nd_legacy_outbox.entry e CROSS JOIN LATERAL jsonb_populate_record(NULL::nd_legacy_outbox.source_event,e.snapshot) s
    JOIN imported i ON i.operation_id=s.invocation_id WHERE e.plan_id=p.id AND e.quarantine IS NULL;

    receipt := gen_random_uuid();
    UPDATE nd_legacy_outbox.plan SET phase='ACTIVATED',activation_receipt=receipt WHERE id=plan_key;
    UPDATE public.nd_outbox_writer SET writable=true,generation=p.epoch+1 WHERE singleton;
    -- A suppressed INSERT or a deferred rewrite must roll back the opening of the writer too.
    SET CONSTRAINTS ALL IMMEDIATE;
    -- V030 is optional on legacy installations. Inspect ownership after deferred writes.
    IF to_regclass('public.nd_result_plan') IS NOT NULL THEN
        IF EXISTS (SELECT FROM public.nd_outbox JOIN public.nd_result_plan USING(operation_id)) THEN
            RAISE EXCEPTION 'legacy event also owns a sender plan';
        END IF;
    END IF;
    IF NOT EXISTS (SELECT FROM nd_legacy_outbox.plan WHERE id=plan_key AND phase='ACTIVATED'
                   AND activation_receipt=receipt AND manifest=expected)
        OR nd_legacy_outbox.manifest(plan_key) IS DISTINCT FROM expected
        OR NOT EXISTS (SELECT FROM public.nd_outbox_writer WHERE singleton AND writable AND drain_deadline IS NULL
                       AND generation=p.epoch+1 AND resource_id=p.resource)
        OR (SELECT count(*) FROM public.nd_submission) <> (SELECT count(*) FROM public.nd_outbox)
        OR (SELECT count(*) FROM public.nd_submission) <>
           (SELECT count(*) FROM nd_legacy_outbox.entry WHERE plan_id=p.id AND quarantine IS NULL)
        OR EXISTS (
            SELECT FROM nd_legacy_outbox.entry e
            CROSS JOIN LATERAL jsonb_populate_record(NULL::nd_legacy_outbox.source_event,e.snapshot) s
            LEFT JOIN public.nd_submission k ON k.operation_id=s.invocation_id
            LEFT JOIN public.nd_outbox o ON o.operation_id=k.operation_id
            WHERE e.plan_id=p.id AND e.quarantine IS NULL AND (
                k.namespace=p.namespace AND k.tenant=p.tenant AND k.caller_scope=p.listener
                AND k.submission_key=s.submission_key AND k.request_digest=nd_legacy_outbox.event_digest(p,s)
                AND k.retention_until=s.retention_until AND NOT k.details_compacted
                AND o.namespace=p.namespace AND o.tenant=p.tenant AND o.caller_scope=p.listener
                AND o.message_id=s.message_id AND o.destination=p.destination AND o.target_id=p.target
                AND o.subscription_version=p.subscription_version AND o.operation_type=p.event_type
                AND o.schema_version=p.schema_version AND o.kind='EVENT' AND o.reply_mode='NONE'
                AND to_jsonb(o)->>'fanout_invocation_id' IS NULL
                AND o.payload=s.payload AND o.attempts=0 AND o.delivery_state='READY'
                AND o.next_attempt_at=to_timestamp(s.ready_at) AND o.accept_until=s.accept_until
                AND o.execute_until=s.execute_until AND o.accept_until>extract(epoch FROM clock_timestamp())
            ) IS NOT TRUE
        )
    THEN RAISE EXCEPTION 'legacy activation evidence mismatch'; END IF;
    RETURN receipt;
END $$;

REVOKE EXECUTE ON ALL FUNCTIONS IN SCHEMA nd_legacy_outbox FROM PUBLIC;
COMMIT;
