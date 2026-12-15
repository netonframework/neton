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

-- V079 slots are local to this database. Never reconstruct missing charges
-- from a potentially older set of submission keys during quarantine.
DO $$
DECLARE
    slots regclass := to_regclass('public.nd_submission_slot');
    keys_table regclass := to_regclass('public.nd_submission');
    charge regprocedure := to_regprocedure('public.nd_charge_submission_slot()');
    reusable boolean := to_regclass('public.nd_event_capacity') IS NOT NULL;
    submission_op smallint;
    slot_op smallint;
    slot_number smallint;
BEGIN
    IF NOT reusable AND slots IS NULL AND charge IS NULL
       AND NOT EXISTS (SELECT FROM pg_trigger WHERE tgrelid=keys_table AND tgname='nd_charge_submission_slot')
       AND NOT EXISTS (SELECT FROM pg_constraint WHERE conrelid=keys_table AND conname='nd_submission_has_slot')
    THEN RETURN; END IF;
    IF slots IS NULL OR keys_table IS NULL OR charge IS NULL THEN
        RAISE EXCEPTION 'Inconsistent restored Outbox recovery slot schema';
    END IF;
    LOCK TABLE public.nd_submission, public.nd_submission_slot IN ACCESS EXCLUSIVE MODE NOWAIT;
    -- Resolve each endpoint separately: a validated FK can bind unrelated columns.
    SELECT attnum INTO submission_op FROM pg_attribute
        WHERE attrelid=keys_table AND NOT attisdropped AND atttypid='uuid'::regtype
          AND ((NOT reusable AND attname='operation_id' AND attnotnull)
               OR (reusable AND attname='hot_id' AND attgenerated='s'));
    SELECT attnum INTO slot_op FROM pg_attribute
        WHERE attrelid=slots AND attname='operation_id' AND NOT attisdropped
          AND atttypid='uuid'::regtype AND NOT attnotnull AND NOT atthasdef;
    SELECT attnum INTO slot_number FROM pg_attribute
        WHERE attrelid=slots AND attname='slot' AND NOT attisdropped
          AND atttypid='integer'::regtype AND attnotnull;
    IF NOT EXISTS (
        SELECT FROM pg_trigger WHERE tgrelid=keys_table AND tgfoid=charge
            AND tgname='nd_charge_submission_slot' AND tgenabled IN ('O','A')
            AND tgtype=5 AND tgqual IS NULL AND tgnargs=0
    ) OR NOT EXISTS (
        SELECT FROM pg_constraint WHERE conrelid=keys_table AND confrelid=slots
            AND conname=CASE WHEN reusable THEN 'nd_hot_has_slot' ELSE 'nd_submission_has_slot' END AND contype='f' AND convalidated
            AND conkey=ARRAY[submission_op] AND confkey=ARRAY[slot_op]
            AND condeferrable AND condeferred AND confdeltype='a' AND confupdtype='a'
    ) OR NOT EXISTS (
        SELECT FROM pg_constraint WHERE conrelid=slots AND confrelid=keys_table
            AND contype='f' AND convalidated AND confdeltype='r'
            AND conkey=ARRAY[slot_op] AND confkey=ARRAY[submission_op]
            AND NOT condeferrable AND confupdtype='a'
    ) OR NOT EXISTS (
        SELECT FROM pg_constraint WHERE conrelid=slots AND contype='p'
            AND conkey=ARRAY[slot_number] AND NOT condeferrable
    ) OR NOT EXISTS (
        SELECT FROM pg_constraint WHERE conrelid=slots AND contype='u'
            AND conkey=ARRAY[slot_op] AND NOT condeferrable
    ) OR NOT EXISTS (
        SELECT FROM pg_constraint WHERE conrelid=slots AND contype='c' AND convalidated
            AND conkey=ARRAY[slot_number]
            AND pg_get_expr(conbin,conrelid)='((slot >= 1) AND (slot <= 4096))'
    ) THEN
        RAISE EXCEPTION 'Inconsistent restored Outbox recovery slot schema';
    END IF;
    IF (SELECT count(*) FROM public.nd_submission_slot) <> 4096 OR EXISTS (
        SELECT FROM generate_series(1,4096) n
        WHERE NOT EXISTS (SELECT FROM public.nd_submission_slot s WHERE s.slot=n)
    ) OR EXISTS (
        SELECT FROM (SELECT operation_id FROM public.nd_submission k
            WHERE NOT reusable OR (to_jsonb(k)->>'retired')::boolean IS FALSE) k FULL JOIN
            (SELECT operation_id FROM public.nd_submission_slot WHERE operation_id IS NOT NULL) s
            ON k.operation_id=s.operation_id
        WHERE k.operation_id IS NULL OR s.operation_id IS NULL
    ) THEN
        RAISE EXCEPTION 'Inconsistent restored Outbox recovery slot inventory';
    END IF;
END;
$$;

-- Archive data is normally loaded before its triggers. Validate even when
-- V077/V078 are present, and do not depend on a digest function from the dump.
DO $$
DECLARE
    has_replay boolean;
    has_history boolean := to_regclass('public.nd_outbox_recovery_audit') IS NOT NULL;
BEGIN
    LOCK TABLE public.nd_outbox IN ACCESS EXCLUSIVE MODE NOWAIT;
    SELECT EXISTS (SELECT FROM pg_attribute WHERE attrelid='public.nd_outbox'::regclass
                   AND attname='replay_limit' AND NOT attisdropped) INTO has_replay;
    IF has_replay IS DISTINCT FROM has_history OR
       (has_history AND (to_regclass('public.nd_management_command') IS NULL OR
                         to_regclass('public.nd_management_audit') IS NULL)) THEN
        RAISE EXCEPTION 'Inconsistent restored Outbox recovery schema';
    END IF;
    IF NOT has_history THEN RETURN; END IF;
    LOCK TABLE public.nd_management_command, public.nd_management_audit,
               public.nd_outbox_recovery_audit IN ACCESS EXCLUSIVE MODE NOWAIT;
    IF EXISTS (
        SELECT FROM public.nd_management_command c
        FULL JOIN public.nd_outbox_recovery_audit a USING (receipt_id)
        LEFT JOIN public.nd_management_audit m ON m.receipt_id=c.receipt_id
        WHERE (c.scope='outbox-recovery-v1' OR a.receipt_id IS NOT NULL)
          AND (c.scope IS DISTINCT FROM 'outbox-recovery-v1' OR a.receipt_id IS NULL
               OR c.outcome IS NULL OR m.outcome IS DISTINCT FROM c.outcome
               OR (m.decided_at >= TIMESTAMPTZ '0001-01-01 00:00:00+00'
                   AND m.decided_at < TIMESTAMPTZ '10000-01-01 00:00:00+00'
                   AND length(c.actor) BETWEEN 1 AND 128 AND length(c.command_id) BETWEEN 1 AND 128) IS NOT TRUE
               OR c.digest IS DISTINCT FROM encode(sha256(convert_to(
                   '[' || to_json(a.namespace)::text || ',' || to_json(a.tenant)::text ||
                   ',' || to_json(a.caller_scope)::text || ',' || to_json(a.operation_id::text)::text ||
                   ',' || to_json(a.expected_attempts::text)::text || ',' || to_json(a.reason_code)::text || ']',
                   'UTF8')), 'hex'))
    ) THEN
        RAISE EXCEPTION 'Inconsistent restored Outbox recovery decision';
    END IF;

    -- A conflict may name an absent operation. Only APPLIED grants one extra attempt.
    IF EXISTS (
        WITH granted AS (
            SELECT a.namespace,a.tenant,a.caller_scope,a.operation_id,
                   min(a.expected_attempts) AS expected,count(*) AS decisions
            FROM public.nd_outbox_recovery_audit a JOIN public.nd_management_command c USING (receipt_id)
            WHERE c.outcome='APPLIED' GROUP BY 1,2,3,4
        )
        SELECT FROM (SELECT * FROM public.nd_outbox WHERE replay_limit>0) o
        FULL JOIN granted g USING (namespace,tenant,caller_scope,operation_id)
        WHERE o.operation_id IS NULL OR g.decisions IS DISTINCT FROM 1
           OR o.replay_limit<>g.expected+1 OR o.attempts NOT BETWEEN g.expected AND o.replay_limit
    ) THEN
        RAISE EXCEPTION 'Inconsistent restored Outbox recovery allowance';
    END IF;
END;
$$;

-- Pre-V029 archives have no fanout identity. For newer archives mirror
-- outboxGroups under the nd_outbox lock held above. Sort as Kotlin UTF-16, not the DB locale.
DO $$
BEGIN
    IF NOT EXISTS (SELECT FROM pg_attribute WHERE attrelid='public.nd_outbox'::regclass
                   AND attname='fanout_invocation_id' AND NOT attisdropped) THEN
        RETURN;
    END IF;
    LOCK TABLE public.nd_submission IN ACCESS EXCLUSIVE MODE NOWAIT;
    IF EXISTS (
        WITH members AS (
            SELECT o.*, count(*) OVER (PARTITION BY o.fanout_invocation_id) AS width,
                row_number() OVER (PARTITION BY o.fanout_invocation_id ORDER BY
                    ARRAY(SELECT CASE WHEN ascii(ch) BETWEEN 57344 AND 65535 THEN ascii(ch)+1114112
                                      ELSE ascii(ch) END FROM regexp_split_to_table(o.target_id,'') AS chars(ch))
                )-1 AS ordinal
            FROM public.nd_outbox o WHERE o.fanout_invocation_id IS NOT NULL
        ), groups_checked AS (
        SELECT min(k.request_digest) AS digest,
            bool_and(k.details_compacted AND m.delivery_state='HANDED_OFF' AND m.payload='') AS redacted,
            ',[' || string_agg('[' || m.ordinal::text || ',' || to_json(m.target_id)::text || ',' ||
                to_json(m.destination)::text || ',' || m.subscription_version::text || ']',',' ORDER BY m.ordinal)
              || '],' || to_json(min(m.operation_type))::text || ',' || min(m.schema_version)::text || ','
              || to_json(min(m.payload) FILTER (WHERE NOT k.details_compacted))::text || ','
              || min(m.accept_until)::text || ',' || min(m.execute_until)::text || ',' ||
                 min(k.retention_until)::text || ']' AS suffix,
            (count(*) NOT BETWEEN 2 AND 16
            OR bool_or((m.operation_id=m.fanout_invocation_id)<>(m.ordinal=0))
            OR count(DISTINCT m.target_id)<>count(*) OR count(k.operation_id)<>count(*)
            OR count(DISTINCT (m.namespace,m.tenant,m.caller_scope,k.request_digest,k.retention_until,
                m.operation_type,m.schema_version,m.accept_until,m.execute_until,
                m.delivery_trace_id,m.delivery_parent_span_id))<>1
            OR count(DISTINCT m.payload) FILTER (WHERE NOT k.details_compacted)>1
            OR NOT (bool_and(m.ordinal=0 OR k.submission_key='fanout:v1:' ||
                    encode(sha256(convert_to(m.fanout_invocation_id::text || ':' || m.target_id,'UTF8')),'hex'))
                OR (count(*)>2 AND bool_and(m.ordinal=0 OR k.submission_key='fanout:v2:' ||
                    encode(sha256(convert_to(m.fanout_invocation_id::text || ':' || m.width::text ||
                        ':' || m.target_id,'UTF8')),'hex'))))) AS invalid
        FROM members m
        LEFT JOIN public.nd_submission k USING (namespace,tenant,caller_scope,operation_id)
        GROUP BY m.fanout_invocation_id
        )
        SELECT FROM groups_checked WHERE invalid IS NOT FALSE OR (redacted OR digest IN (
            'v1:sha256:' || encode(sha256(convert_to('["neton-outbox-fanout-v1"' || suffix,'UTF8')),'hex'),
            'v1:sha256:' || encode(sha256(convert_to('["neton-outbox-fanout-local-v1"' || suffix,'UTF8')),'hex')
        )) IS NOT TRUE
    ) THEN
        RAISE EXCEPTION 'Inconsistent restored Outbox fanout group';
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
    physical_limit int;
    recovery_slots int;
    submissions bigint;
    held bigint;
    spent bigint;
    inconsistent boolean;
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
    IF to_regclass('public.nd_migration_cutover') IS NOT NULL THEN
        IF EXISTS (SELECT FROM public.nd_migration_cutover
                   WHERE outbox_managed AND source_resource LIKE 'outbox-next:%' AND resource_id=source_resource)
           AND to_regclass('public.nd_outbox_successor') IS NULL THEN
            RAISE EXCEPTION 'Inconsistent restored Outbox successor';
        END IF;
    END IF;
    IF to_regclass('public.nd_outbox_successor') IS NOT NULL THEN
        IF EXISTS (
            SELECT FROM public.nd_migration_cutover n
            LEFT JOIN public.nd_outbox_successor s USING(resource_id)
            WHERE n.outbox_managed AND n.source_resource LIKE 'outbox-next:%'
              AND n.resource_id=n.source_resource AND s.resource_id IS NULL
        ) OR EXISTS (
            SELECT FROM public.nd_outbox_successor s
            LEFT JOIN public.nd_migration_activation a ON a.receipt_id=s.activation_id
            LEFT JOIN public.nd_migration_cutover p ON p.resource_id=s.predecessor
            LEFT JOIN public.nd_migration_cutover n ON n.resource_id=s.resource_id
            WHERE s.predecessor<>archived_resource OR a.resource_id IS DISTINCT FROM s.predecessor
               OR p.activation_group IS DISTINCT FROM s.group_digest OR n.source_resource IS DISTINCT FROM s.resource_id
               OR p.target_epoch IS DISTINCT FROM n.source_epoch OR n.source_epoch>archived_generation
               OR public.nd_outbox_complete_group(s) IS NOT TRUE
               OR NOT (s.group_receipts @> jsonb_build_array(jsonb_build_object(
                   'receiptId',a.receipt_id,'retirementId',a.retirement_id,'activationGroup',p.activation_group,
                   'manifestVersion',a.manifest_version,'manifestDigest',a.manifest_digest)))
        ) THEN RAISE EXCEPTION 'Inconsistent restored Outbox successor'; END IF;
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
        SELECT p.resource_id,p.generation,p.physical_limit,p.continuation_reserve
          INTO profile_resource,profile_generation,physical_limit,recovery_slots
          FROM public.nd_outbox_continuation_profile p WHERE p.singleton;
        IF FOUND THEN
            IF (profile_resource,profile_generation) IS DISTINCT FROM (archived_resource,archived_generation) THEN
                RAISE EXCEPTION 'Archived Outbox continuation profile does not match archived writer';
            END IF;
            IF to_regclass('public.nd_outbox_successor') IS NOT NULL THEN
                IF EXISTS (SELECT FROM public.nd_outbox_successor) THEN
                    IF NOT move_present OR to_regclass('public.nd_outbox_continuation_link') IS NULL THEN
                        RAISE EXCEPTION 'Missing restored Outbox continuation link';
                    END IF;
                    IF EXISTS (
                        SELECT FROM public.nd_outbox_successor s
                        LEFT JOIN public.nd_outbox_continuation_link l
                          ON (l.successor,l.receipt_id,l.predecessor)=(s.resource_id,s.activation_id,s.predecessor)
                        WHERE l.successor IS NULL
                    ) THEN RAISE EXCEPTION 'Inconsistent restored Outbox continuation link'; END IF;
                END IF;
            END IF;
            LOCK TABLE public.nd_outbox IN ACCESS EXCLUSIVE MODE NOWAIT;
            -- A redemption replaces the reserved slot only for the exact scoped child.
            SELECT count(*) INTO submissions FROM public.nd_submission;
            SELECT count(*), count(s.operation_id), bool_or(
                parent.operation_id IS NULL OR parent.fanout_invocation_id IS NOT NULL
                OR prior.child_operation_id IS NOT NULL
                OR keyed.operation_id IS DISTINCT FROM s.operation_id
                OR (s.operation_id IS NOT NULL AND (s.request_digest IS DISTINCT FROM c.child_digest
                    OR child.operation_id IS NULL OR child.fanout_invocation_id IS NOT NULL
                    OR child.delivery_trace_id IS DISTINCT FROM parent.delivery_trace_id
                    OR child.delivery_parent_span_id IS DISTINCT FROM parent.delivery_parent_span_id)))
              INTO held,spent,inconsistent
              FROM public.nd_outbox_continuation c
              LEFT JOIN public.nd_outbox parent ON parent.operation_id=c.parent_operation_id
              LEFT JOIN public.nd_outbox_continuation prior ON prior.child_operation_id=c.parent_operation_id
              LEFT JOIN public.nd_submission s ON s.operation_id=c.child_operation_id
              LEFT JOIN public.nd_submission keyed ON (keyed.namespace,keyed.tenant,keyed.caller_scope,keyed.submission_key)
                  =(c.namespace,c.tenant,c.caller_scope,c.child_key)
              LEFT JOIN public.nd_outbox child ON child.operation_id=s.operation_id;
            IF inconsistent THEN
                RAISE EXCEPTION 'Archived Outbox continuation identity mismatch';
            END IF;
            IF held>recovery_slots OR submissions-spent>physical_limit-recovery_slots
               OR submissions+held-spent>physical_limit THEN
                RAISE EXCEPTION 'Archived Outbox continuation capacity exceeded';
            END IF;
            -- Imported claims are permanent. New local claims after activation need no import row.
            IF move_present THEN
                IF (EXISTS (SELECT 1 FROM public.nd_outbox_continuation_move WHERE side='TARGET')
                    OR EXISTS (SELECT 1 FROM public.nd_outbox_continuation_import))
                   AND NOT EXISTS (
                       SELECT 1 FROM public.nd_outbox_continuation_move m
                       JOIN public.nd_outbox_continuation_import i ON i.cursor='z:profile'
                       WHERE m.side='TARGET' AND m.target_resource=archived_resource
                         AND i.item->'profile'=jsonb_build_object('physical_limit',physical_limit,
                             'continuation_reserve',recovery_slots,'offer_id',m.offer_id)
                   ) THEN
                    RAISE EXCEPTION 'Archived Outbox continuation imported profile mismatch';
                END IF;
                IF EXISTS (
                    SELECT 1 FROM public.nd_outbox_continuation_import i
                    LEFT JOIN public.nd_outbox_continuation c
                      ON i.cursor='t:'||c.parent_operation_id::text
                    WHERE i.cursor LIKE 't:%' AND (c.parent_operation_id IS NULL
                        OR i.item->'continuation' IS DISTINCT FROM to_jsonb(c))
                ) THEN
                    RAISE EXCEPTION 'Archived Outbox continuation missing imported reservation or mismatched record';
                END IF;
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
    -- No writable transition is possible during quarantine. Keep the offline
    -- generation reservation distinct from a verified, writable V084 handoff.
    IF to_regclass('public.nd_event_capacity') IS NOT NULL THEN
        IF NOT EXISTS (SELECT FROM pg_trigger WHERE tgrelid='public.nd_outbox_writer'::regclass
            AND tgname='nd_event_writer_transition' AND tgenabled='O'
            AND tgfoid=to_regprocedure('public.nd_event_writer_transition()')) THEN
            RAISE EXCEPTION 'Missing reusable writer guard';
        END IF;
        ALTER TABLE public.nd_outbox_writer DISABLE TRIGGER nd_event_writer_transition;
    END IF;
    UPDATE public.nd_outbox_writer
       SET writable = false, generation = reserved_generation
     WHERE singleton;
    IF to_regclass('public.nd_event_capacity') IS NOT NULL THEN
        ALTER TABLE public.nd_outbox_writer ENABLE TRIGGER nd_event_writer_transition;
    END IF;
    IF writer_guard='A' THEN
        ALTER TABLE public.nd_outbox_writer ENABLE ALWAYS TRIGGER nd_guard_outbox_continuation_writer_change;
    ELSIF writer_guard='O' THEN
        ALTER TABLE public.nd_outbox_writer ENABLE TRIGGER nd_guard_outbox_continuation_writer_change;
    END IF;
END;
$$;

-- Include deferred effects of the archive and generation change in the evidence we seal.
SET CONSTRAINTS ALL IMMEDIATE;
DO $$
DECLARE
    plans boolean := to_regclass('public.nd_result_plan') IS NOT NULL;
BEGIN
    LOCK TABLE public.nd_submission IN ACCESS EXCLUSIVE MODE NOWAIT;
    IF plans <> (to_regclass('public.nd_result_target') IS NOT NULL)
       OR plans <> (to_regclass('public.nd_remote_result') IS NOT NULL) THEN
        RAISE EXCEPTION 'Inconsistent restored Outbox sender schema';
    END IF;
    IF NOT plans THEN
        IF EXISTS (SELECT FROM public.nd_submission s LEFT JOIN public.nd_outbox o
                   USING(namespace,tenant,caller_scope,operation_id) WHERE o.operation_id IS NULL) THEN
            RAISE EXCEPTION 'Inconsistent restored Outbox sender: missing envelope';
        END IF;
        RETURN;
    END IF;
    LOCK TABLE public.nd_result_plan, public.nd_result_target, public.nd_remote_result
        IN ACCESS EXCLUSIVE MODE NOWAIT;
    IF EXISTS (
        SELECT FROM public.nd_submission s
        LEFT JOIN public.nd_outbox o USING(namespace,tenant,caller_scope,operation_id)
        LEFT JOIN public.nd_result_plan p USING(namespace,tenant,caller_scope,operation_id)
        WHERE (o.operation_id IS NULL) = (p.operation_id IS NULL)
           OR (p.operation_id IS NOT NULL AND s.details_compacted)
    ) THEN
        RAISE EXCEPTION 'Inconsistent restored Outbox sender ownership';
    END IF;
    IF EXISTS (
        SELECT FROM public.nd_result_plan p JOIN public.nd_result_target t USING(operation_id)
        GROUP BY p.namespace,p.tenant,p.caller_scope,t.target_id,t.message_id
        HAVING count(*)>1
    ) THEN
        RAISE EXCEPTION 'Duplicate restored Outbox sender message';
    END IF;

    -- Mirror validSenderPlan and senderPlanInput. QUERY includes the exact wire in the
    -- digest; CALLBACK attaches after registration and binds its payload independently.
    IF EXISTS (
        WITH targets AS (
            SELECT t.*, to_jsonb(t)->>'query_wire' AS wire,
                (to_jsonb(t)->>'query_wire')::jsonb AS cmd, to_jsonb(t)->'query_dispatch' AS dispatch,
                ARRAY(SELECT CASE WHEN ascii(ch) BETWEEN 57344 AND 65535 THEN ascii(ch)+1114112
                                  ELSE ascii(ch) END FROM regexp_split_to_table(t.target_id,'') AS chars(ch)) AS ordinal
            FROM public.nd_result_target t
        ), members AS (
            SELECT p.operation_id AS plan_id,p.invocation_id,s.request_digest AS digest,s.retention_until,
                to_jsonb(p)->>'callback_local_effect' AS local_effect,
                t.*,r.receipt_id,coalesce(t.cmd->>'replyMode','UNATTACHED') AS mode,
                jsonb_build_object('protocolVersion',1,'namespace',p.namespace,'tenant',p.tenant,
                    'source',p.caller_scope,'target',t.target_id,'messageId',t.message_id,
                    'invocationId',p.invocation_id,'requestDigest',t.request_digest) AS identity
            FROM public.nd_result_plan p
            JOIN public.nd_submission s USING(namespace,tenant,caller_scope,operation_id)
            LEFT JOIN targets t USING(operation_id)
            LEFT JOIN public.nd_remote_result r USING(operation_id,target_id)
        ), checked AS (
            SELECT invocation_id,digest,retention_until,min(mode) AS mode,
                count(target_id) BETWEEN 1 AND 16 AND count(DISTINCT mode)=1 AND bool_and((
                    accept_until<=retention_until AND (local_effect IS NULL OR mode='CALLBACK')
                    AND (to_jsonb(m)->>'terminal_conflict_digest' IS NULL OR receipt_id IS NOT NULL)
                    AND (receipt_id IS NULL OR dispatch->>'receiptId' IS NULL OR dispatch->>'receiptId'=receipt_id::text)
                    AND (wire IS NULL OR (
                        cmd->'identity'=identity AND cmd->>'kind'='COMMAND'
                        AND cmd->'acceptUntil'=to_jsonb(accept_until)
                        AND cmd->>'operationType' ~ '^[a-zA-Z0-9_.-]{1,128}$'
                        AND jsonb_typeof(cmd->'payload')='string' AND octet_length(cmd->>'payload')<=8192
                        AND jsonb_typeof(cmd->'schemaVersion')='number' AND (cmd->>'schemaVersion')::integer>0
                        AND ((mode='QUERY' AND cmd->>'callbackOperationId' IS NULL)
                          OR (mode='CALLBACK' AND cmd->>'callbackOperationId'=m.plan_id::text
                            AND request_digest=encode(sha256(convert_to(jsonb_build_array(
                                'neton-command-callback-v1',cmd->>'operationType',
                                (cmd->>'schemaVersion')::integer,cmd->>'payload')::text,'UTF8')),'hex')))
                    ))
                ) IS TRUE) AS valid,
                string_agg('[' || to_json(target_id)::text || ',' || to_json(message_id)::text || ',' ||
                    to_json(request_digest)::text || ',' || accept_until::text ||
                    CASE WHEN mode='QUERY' THEN ',' || to_json(wire)::text ELSE '' END || ']',
                    ',' ORDER BY ordinal) AS roster
            FROM members m GROUP BY plan_id,invocation_id,digest,retention_until
        )
        SELECT FROM checked c WHERE NOT valid OR NOT EXISTS (
            SELECT FROM unnest(CASE WHEN mode='QUERY'
                THEN ARRAY['neton-query-intent-v1','neton-query-intent-local-v1']
                ELSE ARRAY['neton-sender-query-v1'] END) AS profiles(profile)
            WHERE digest='v1:sha256:' || encode(sha256(convert_to(
                '["' || profile || '",' || to_json(invocation_id)::text || ',' || retention_until::text ||
                ',' || roster || ']','UTF8')),'hex')
        )
    ) THEN
        RAISE EXCEPTION 'Inconsistent restored Outbox sender plan';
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

-- Reconciliation can record evidence and clear a lease, but must not change
-- the original envelope, spend an attempt, or grant another retry.
DO $$
DECLARE
    frozen_columns text;
BEGIN
    IF to_regclass('public.nd_outbox_recovery_audit') IS NOT NULL THEN
        SELECT string_agg(quote_ident(attname), ',' ORDER BY attnum) INTO frozen_columns
        FROM pg_attribute
        WHERE attrelid='public.nd_outbox'::regclass AND attnum>0 AND NOT attisdropped
          AND attname NOT IN ('delivery_state','receipt_id','last_outcome','evidence_applied',
                              'evidence_conflict','lease_token','lease_until');
        DROP TRIGGER IF EXISTS nd_restored_outbox_envelope ON public.nd_outbox;
        EXECUTE format('CREATE TRIGGER nd_restored_outbox_envelope
            BEFORE INSERT OR DELETE OR TRUNCATE OR UPDATE OF %s
            ON public.nd_outbox FOR EACH STATEMENT
            EXECUTE FUNCTION public.nd_reject_restored_outbox_writer_change()', frozen_columns);
        ALTER TABLE public.nd_outbox ENABLE ALWAYS TRIGGER nd_restored_outbox_envelope;
    END IF;
END;
$$;

DO $$
DECLARE
    relation text;
BEGIN
    FOREACH relation IN ARRAY ARRAY['nd_migration_control','nd_migration_cutover',
        'nd_management_command','nd_management_audit','nd_outbox_recovery_audit','nd_outbox_successor',
        'nd_migration_batch','nd_migration_batch_payload','nd_migration_mapping',
        'nd_migration_retirement','nd_migration_activation',
        'nd_result_plan','nd_result_target','nd_remote_result',
        'nd_outbox_continuation_profile','nd_outbox_continuation',
        'nd_outbox_continuation_move','nd_outbox_continuation_import','nd_submission','nd_submission_slot'] LOOP
        IF to_regclass(format('public.%I',relation)) IS NULL THEN CONTINUE; END IF;
        EXECUTE format('LOCK TABLE public.%I IN ACCESS EXCLUSIVE MODE NOWAIT',relation);
        EXECUTE format('DROP TRIGGER IF EXISTS nd_restored_outbox_quarantine ON public.%I',relation);
        EXECUTE format('CREATE TRIGGER nd_restored_outbox_quarantine BEFORE INSERT OR UPDATE OR DELETE OR TRUNCATE
            ON public.%I FOR EACH STATEMENT EXECUTE FUNCTION public.nd_reject_restored_outbox_writer_change()',relation);
        EXECUTE format('ALTER TABLE public.%I ENABLE ALWAYS TRIGGER nd_restored_outbox_quarantine',relation);
    END LOOP;
END;
$$;

\ir check_restored_migration.sql

-- Keep pending envelopes and previous receipts intact for offline reconciliation.
-- No unlock is provided: missing evidence must never lead to automatic replay.
