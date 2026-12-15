-- Optional, offline, event-only writer profile. Install after V079 under a fenced writer.
BEGIN;
SET LOCAL lock_timeout='5s';
SET LOCAL search_path=public,pg_catalog;
LOCK TABLE nd_outbox_writer, nd_submission, nd_outbox, nd_submission_slot IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF NOT EXISTS (SELECT FROM nd_outbox_writer WHERE singleton AND NOT writable AND drain_deadline IS NULL)
       OR to_regclass('nd_outbox_continuation_profile') IS NOT NULL
       OR to_regclass('nd_migration_cutover') IS NOT NULL
       OR to_regclass('ns_compensation') IS NOT NULL
       OR (SELECT count(*) FROM nd_submission_slot)<>4096
       OR NOT EXISTS (SELECT FROM pg_trigger WHERE tgrelid='nd_submission'::regclass
           AND tgname='nd_charge_submission_slot' AND tgenabled IN ('O','A')
           AND tgfoid='nd_charge_submission_slot()'::regprocedure AND tgtype=5 AND tgqual IS NULL)
       OR EXISTS (SELECT FROM nd_submission s FULL JOIN nd_outbox o USING(namespace,tenant,caller_scope,operation_id)
           WHERE s.operation_id IS NULL OR o.operation_id IS NULL OR o.kind<>'EVENT' OR o.reply_mode<>'NONE'
              OR o.delivery_state='LEASED' OR (s.details_compacted AND
                  (o.delivery_state<>'HANDED_OFF' OR o.payload<>'' OR o.receipt_id IS NULL)))
       OR EXISTS (SELECT FROM nd_outbox WHERE fanout_invocation_id IS NOT NULL
           GROUP BY fanout_invocation_id HAVING count(*) NOT BETWEEN 2 AND 16
              OR NOT bool_or(operation_id=fanout_invocation_id)) THEN
        RAISE EXCEPTION 'V084 requires a fenced, complete, standalone event store';
    END IF;
    IF to_regclass('nd_result_plan') IS NOT NULL THEN
        ALTER TABLE nd_result_plan ADD CONSTRAINT nd_event_only CHECK (false);
    END IF;
END $$;

-- Keep the original key and operation indexes forever. Both slot FKs now cover hot rows only.
ALTER TABLE nd_submission DROP CONSTRAINT nd_submission_has_slot,
    ADD COLUMN retired boolean NOT NULL DEFAULT false,
    ADD COLUMN hot_id uuid GENERATED ALWAYS AS (CASE WHEN NOT retired THEN operation_id END) STORED,
    ADD CONSTRAINT nd_retired_compacted CHECK (NOT retired OR details_compacted),
    ADD UNIQUE(hot_id);
ALTER TABLE nd_submission_slot DROP CONSTRAINT nd_submission_slot_operation_id_fkey,
    ADD FOREIGN KEY(operation_id) REFERENCES nd_submission(hot_id) ON DELETE RESTRICT;
ALTER TABLE nd_submission ADD CONSTRAINT nd_hot_has_slot FOREIGN KEY(hot_id)
    REFERENCES nd_submission_slot(operation_id) DEFERRABLE INITIALLY DEFERRED;
CREATE INDEX nd_hot_retention ON nd_submission(retention_until,operation_id) WHERE NOT retired;
CREATE INDEX nd_live_payload ON nd_submission(operation_id) WHERE NOT details_compacted;
CREATE INDEX nd_event_roster ON nd_outbox((coalesce(fanout_invocation_id,operation_id)));
CREATE INDEX nd_event_audit ON nd_outbox_recovery_audit(operation_id);
CREATE INDEX nd_free_slot ON nd_submission_slot(slot) WHERE operation_id IS NULL;

CREATE FUNCTION nd_require_event_writer() RETURNS trigger LANGUAGE plpgsql SET search_path=pg_catalog,public AS $$
BEGIN
    IF current_setting('neton.event_writer',true) IS DISTINCT FROM '84' OR NEW.retired THEN
        RAISE EXCEPTION 'V084 requires a compatible event writer';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER nd_require_event_writer AFTER INSERT ON nd_submission
    FOR EACH ROW EXECUTE FUNCTION nd_require_event_writer();

CREATE FUNCTION nd_protect_event() RETURNS trigger LANGUAGE plpgsql SET search_path=pg_catalog,public AS $$
BEGIN
    IF TG_OP='DELETE' THEN RAISE EXCEPTION 'permanent event identity'; END IF;
    IF TG_TABLE_NAME='nd_submission' THEN
        IF OLD.retired OR (OLD.details_compacted AND NOT NEW.details_compacted)
           OR (to_jsonb(NEW)-ARRAY['hot_id','retired','details_compacted']) IS DISTINCT FROM
              (to_jsonb(OLD)-ARRAY['hot_id','retired','details_compacted']) THEN
            RAISE EXCEPTION 'immutable submission';
        END IF;
    ELSE
        IF (NEW.operation_id,NEW.message_id,NEW.namespace,NEW.tenant,NEW.caller_scope,NEW.target_id,
            NEW.destination,NEW.subscription_version,NEW.operation_type,NEW.schema_version,
            NEW.accept_until,NEW.execute_until,NEW.fanout_invocation_id,NEW.kind,NEW.reply_mode)
            IS DISTINCT FROM
           (OLD.operation_id,OLD.message_id,OLD.namespace,OLD.tenant,OLD.caller_scope,OLD.target_id,
            OLD.destination,OLD.subscription_version,OLD.operation_type,OLD.schema_version,
            OLD.accept_until,OLD.execute_until,OLD.fanout_invocation_id,OLD.kind,OLD.reply_mode)
           OR EXISTS (SELECT FROM nd_submission WHERE operation_id=OLD.operation_id AND retired) THEN
            RAISE EXCEPTION 'immutable event plan';
        END IF;
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER nd_keep_identity BEFORE UPDATE OR DELETE ON nd_submission
    FOR EACH ROW EXECUTE FUNCTION nd_protect_event();
CREATE TRIGGER nd_keep_plan BEFORE UPDATE OR DELETE ON nd_outbox
    FOR EACH ROW EXECUTE FUNCTION nd_protect_event();

CREATE VIEW nd_event_capacity AS
    SELECT count(*) AS identities, count(*) FILTER(WHERE NOT details_compacted) AS active,
           count(hot_id) AS occupied, count(*) FILTER(WHERE retired) AS retired,
           (SELECT count(*) FROM nd_submission_slot WHERE operation_id IS NULL) AS available
    FROM nd_submission;

-- Even an interrupted or partial maintenance UPDATE must not retire a subset of a roster.
CREATE FUNCTION nd_check_retired_group() RETURNS trigger LANGUAGE plpgsql SET search_path=pg_catalog,public AS $$
DECLARE root uuid;
BEGIN
    SELECT coalesce(fanout_invocation_id,operation_id) INTO STRICT root
        FROM nd_outbox WHERE operation_id=NEW.operation_id;
    IF NOT EXISTS (SELECT FROM nd_outbox WHERE operation_id=root)
       OR EXISTS (
        SELECT FROM nd_outbox o JOIN nd_submission s USING(operation_id)
        WHERE coalesce(o.fanout_invocation_id,o.operation_id)=root AND (
            NOT s.retired OR NOT s.details_compacted OR s.retention_until>extract(epoch FROM clock_timestamp())
            OR o.payload<>'' OR o.delivery_state<>'HANDED_OFF' OR o.receipt_id IS NULL
            OR o.evidence_conflict IS NOT NULL OR o.lease_token IS NOT NULL
            OR EXISTS (SELECT FROM nd_outbox_recovery_audit a WHERE a.operation_id=o.operation_id))
    ) THEN RAISE EXCEPTION 'incomplete event retirement'; END IF;
    RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER nd_check_retired_group AFTER UPDATE ON nd_submission
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.retired)
    EXECUTE FUNCTION nd_check_retired_group();

-- Offline handoff. Chain ordered pages of fixed-width row hashes, never aggregate all historical bodies.
CREATE FUNCTION nd_event_seal() RETURNS text LANGUAGE plpgsql
    SET search_path=pg_catalog,public SET timezone='UTC' SET datestyle='ISO, YMD' AS $$
DECLARE binding nd_outbox_writer; acc bytea; page record;
BEGIN
    SELECT * INTO STRICT binding FROM nd_outbox_writer WHERE singleton AND NOT writable
        AND drain_deadline IS NULL FOR UPDATE;
    LOCK TABLE nd_submission,nd_outbox,nd_submission_slot,nd_outbox_recovery_audit,
        nd_management_command,nd_management_audit IN SHARE MODE;
    IF to_regclass('nd_outbox_continuation_profile') IS NOT NULL
       OR to_regclass('nd_migration_cutover') IS NOT NULL OR to_regclass('ns_compensation') IS NOT NULL
       OR (SELECT count(*) FROM pg_trigger WHERE tgenabled IN ('O','A') AND (
            (tgrelid='nd_submission'::regclass AND tgname IN ('nd_check_retired_group','nd_keep_identity','nd_require_event_writer'))
            OR (tgrelid='nd_outbox'::regclass AND tgname='nd_keep_plan')))<>4
       OR NOT EXISTS (SELECT FROM pg_constraint WHERE conrelid='nd_submission'::regclass
           AND conname='nd_hot_has_slot' AND convalidated AND condeferrable AND condeferred)
       OR EXISTS (SELECT FROM nd_submission s FULL JOIN nd_outbox o USING(namespace,tenant,caller_scope,operation_id)
        WHERE s.operation_id IS NULL OR o.operation_id IS NULL OR o.delivery_state='LEASED'
           OR o.kind<>'EVENT' OR o.reply_mode<>'NONE'
           OR (s.retired AND (NOT s.details_compacted OR o.delivery_state<>'HANDED_OFF'
                OR o.payload<>'' OR o.evidence_conflict IS NOT NULL)))
       OR (SELECT count(*) FROM nd_submission_slot)<>4096
       OR NOT EXISTS (SELECT FROM pg_trigger WHERE tgrelid='nd_submission'::regclass
           AND tgname='nd_charge_submission_slot' AND tgenabled IN ('O','A')
           AND tgfoid='nd_charge_submission_slot()'::regprocedure AND tgtype=5 AND tgqual IS NULL)
       OR (SELECT count(*) FROM nd_submission_slot WHERE operation_id IS NOT NULL)
          <> (SELECT count(*) FROM nd_submission WHERE NOT retired)
       OR EXISTS (SELECT FROM nd_outbox_recovery_audit a LEFT JOIN nd_outbox_recovery_history h
           USING(receipt_id) WHERE h.receipt_id IS NULL)
       OR EXISTS (SELECT FROM nd_outbox o JOIN nd_submission s USING(operation_id)
          WHERE o.fanout_invocation_id IS NOT NULL GROUP BY o.fanout_invocation_id
          HAVING count(*) NOT BETWEEN 2 AND 16 OR count(DISTINCT s.retired)<>1
          OR NOT bool_or(o.operation_id=o.fanout_invocation_id)) THEN
        RAISE EXCEPTION 'event store is not ready for cutover';
    END IF;
    acc := sha256(convert_to('neton-event-seal-v1:'||to_jsonb(binding)::text,'UTF8'));
    FOR page IN
        WITH records AS (
            SELECT 'e' AS kind,s.operation_id AS id,sha256(convert_to(jsonb_build_array(s,o)::text,'UTF8')) AS h
                FROM nd_submission s JOIN nd_outbox o USING(operation_id)
            UNION ALL
            SELECT 'r',receipt_id,sha256(convert_to(to_jsonb(a)::text,'UTF8')) FROM nd_outbox_recovery_history a
        ), numbered AS (
            SELECT (row_number() OVER (ORDER BY kind,id)-1)/256 AS n,* FROM records
        )
        SELECT n,sha256(string_agg(h,''::bytea ORDER BY kind,id)) AS digest FROM numbered GROUP BY n ORDER BY n
    LOOP
        acc := sha256(acc || page.digest);
    END LOOP;
    RETURN encode(acc,'hex');
END $$;

-- A separately held authoritative seal is required on the destination. Never synthesize it there.
CREATE FUNCTION nd_event_writer_transition() RETURNS trigger LANGUAGE plpgsql SET search_path=pg_catalog,public AS $$
BEGIN
    IF TG_OP<>'UPDATE' OR NEW.resource_id<>OLD.resource_id THEN
        RAISE EXCEPTION 'event writer identity cannot be replaced';
    END IF;
    IF NOT OLD.writable AND NEW.writable THEN
        IF NEW.generation<>OLD.generation+1 OR NEW.drain_deadline IS NOT NULL
           OR current_setting('neton.expected_event_seal',true) IS DISTINCT FROM nd_event_seal() THEN
            RAISE EXCEPTION 'event writer requires a verified handoff';
        END IF;
    ELSIF NEW.generation<>OLD.generation THEN RAISE EXCEPTION 'invalid event writer generation';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER nd_event_writer_transition BEFORE INSERT OR UPDATE OR DELETE ON nd_outbox_writer
    FOR EACH ROW EXECUTE FUNCTION nd_event_writer_transition();
COMMIT;
