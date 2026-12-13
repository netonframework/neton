-- Keep the database offline. Run only after preparation and archive import, with ON_ERROR_STOP.
\set ON_ERROR_STOP on
LOCK TABLE public.nd_inbox_cutover IN ACCESS EXCLUSIVE MODE NOWAIT;

DO $$
BEGIN
    IF current_setting('neton.restored_inbox_prepared_tx',true) IS DISTINCT FROM pg_current_xact_id()::text
        OR current_database() IS DISTINCT FROM current_setting('neton.restored_inbox_database',true) THEN
        RAISE EXCEPTION 'Inbox restore must be prepared before applying the archive in this transaction';
    END IF;
    IF to_regclass('public.nd_dc03_inbox') IS NULL AND to_regclass('public.nd_async_inbox') IS NULL THEN
        RAISE EXCEPTION 'Missing restored Inbox relations';
    END IF;
END;
$$;

CREATE TABLE IF NOT EXISTS public.nd_inbox_restore_quarantine (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    generation bigint NOT NULL CHECK (generation > 0)
);

CREATE OR REPLACE FUNCTION public.nd_reject_restored_inbox_write() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Restored Inbox is quarantined' USING ERRCODE = '55000';
END;
$$;

DO $$
DECLARE
    reserved bigint := current_setting('neton.restored_inbox_generation')::bigint;
    existing bigint;
    relation text;
BEGIN
    LOCK TABLE public.nd_inbox_restore_quarantine IN ACCESS EXCLUSIVE MODE NOWAIT;
    SELECT generation INTO existing FROM public.nd_inbox_restore_quarantine WHERE singleton;
    IF reserved <= coalesce(existing,0) THEN
        RAISE EXCEPTION 'Restore generation must exceed the archived Inbox seal';
    END IF;
    DROP TRIGGER IF EXISTS nd_restored_inbox_seal ON public.nd_inbox_restore_quarantine;
    INSERT INTO public.nd_inbox_restore_quarantine(generation) VALUES (reserved)
        ON CONFLICT (singleton) DO UPDATE SET generation=EXCLUDED.generation;
    -- Block all receipt and RESULT writes even for an older writer that does not check the marker.
    FOREACH relation IN ARRAY ARRAY['nd_inbox_restore_quarantine','nd_inbox_cutover',
        'nd_dc03_inbox','nd_async_inbox','nd_async_result_outbox',
        'nd_async_result_pool','nd_async_result_pool_member','nd_async_result_pool_charge',
        'nd_result_pool_move','nd_result_pool_move_scope','nd_result_pool_move_work','nd_result_pool_successor','nd_migration_control',
        'nd_migration_cutover','nd_migration_batch','nd_migration_batch_payload','nd_migration_mapping',
        'nd_migration_retirement','nd_migration_activation'] LOOP
        IF to_regclass(format('public.%I',relation)) IS NULL THEN CONTINUE; END IF;
        EXECUTE format('LOCK TABLE public.%I IN ACCESS EXCLUSIVE MODE NOWAIT',relation);
        EXECUTE format('DROP TRIGGER IF EXISTS nd_restored_inbox_seal ON public.%I',relation);
        EXECUTE format('CREATE TRIGGER nd_restored_inbox_seal BEFORE INSERT OR UPDATE OR DELETE OR TRUNCATE
            ON public.%I FOR EACH STATEMENT EXECUTE FUNCTION public.nd_reject_restored_inbox_write()',relation);
        EXECUTE format('ALTER TABLE public.%I ENABLE ALWAYS TRIGGER nd_restored_inbox_seal',relation);
    END LOOP;
END;
$$;

\ir check_restored_migration.sql

-- All archived rows are now locked and sealed. Reject inconsistent evidence in
-- this same transaction; never repair a charge or synthesize a decision here.
DO $$
DECLARE
    pools integer;
    moves integer;
BEGIN
    IF EXISTS (SELECT FROM pg_attribute WHERE attrelid=to_regclass('public.nd_async_result_outbox')
               AND attname='recovery_audit' AND NOT attisdropped) THEN
        IF EXISTS (
            SELECT FROM public.nd_async_result_outbox q
            LEFT JOIN public.nd_async_inbox i USING (receipt_id,namespace,tenant,source_id,target_id)
            WHERE CASE WHEN q.recovery_audit IS NULL THEN false ELSE
                i.receipt_id IS NULL OR i.canonical_message_id IS NOT NULL OR q.state<>'CONFIRMED'
                OR to_jsonb(q)->>'last_failure' IS NOT NULL
                OR coalesce(q.recovery_audit->>'auditId','') !~ '^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$'
                OR coalesce(length(q.recovery_audit->>'actor'),0) NOT BETWEEN 1 AND 128
                OR coalesce(length(q.recovery_audit#>>'{command,commandId}'),0) NOT BETWEEN 1 AND 128
                OR coalesce(q.recovery_audit#>>'{command,reasonCode}','') !~ '^[A-Z][A-Z0-9_]{0,63}$'
                OR q.attempts NOT BETWEEN 0 AND 8
                OR q.recovery_audit#>>'{command,receiptId}' IS DISTINCT FROM q.receipt_id::text
                OR q.recovery_audit#>'{command,expectedAttempts}' IS DISTINCT FROM to_jsonb(q.attempts)
                OR q.recovery_audit->>'operationId' IS NULL
                OR q.recovery_audit->>'operationId' IS DISTINCT FROM q.wire::jsonb->>'operationId'
                OR q.wire::jsonb#>>'{receipt,receiptId}' IS DISTINCT FROM q.receipt_id::text
                OR (to_jsonb(i)->>'result_operation_id' IS NOT NULL AND
                    (q.recovery_audit->>'operationId' IS DISTINCT FROM to_jsonb(i)->>'result_operation_id'
                     OR q.send_until::text IS DISTINCT FROM to_jsonb(i)->>'result_send_until'))
            END
        ) THEN RAISE EXCEPTION 'Inconsistent restored RESULT audit'; END IF;
    END IF;

    -- Validate even unpooled and unaudited deliveries. V032 archives predate
    -- the V044 operation/deadline binding, but still have canonical receipts.
    IF to_regclass('public.nd_async_result_outbox') IS NOT NULL THEN
        IF EXISTS (
            SELECT FROM public.nd_async_result_outbox q
            LEFT JOIN public.nd_async_inbox i USING (receipt_id,namespace,tenant,source_id,target_id)
            CROSS JOIN LATERAL (SELECT q.wire::jsonb AS body) w
            WHERE i.receipt_id IS NULL OR i.canonical_message_id IS NOT NULL
               OR (i.result IS NULL) = (i.rejection IS NULL)
               OR octet_length(i.result)>8192
               OR coalesce(w.body->>'operationId','') !~ '^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$'
               OR (to_jsonb(i)->>'result_operation_id' IS NOT NULL AND
                   (w.body->>'operationId' IS DISTINCT FROM to_jsonb(i)->>'result_operation_id'
                    OR q.send_until::text IS DISTINCT FROM to_jsonb(i)->>'result_send_until'))
               OR w.body - 'receipt' IS DISTINCT FROM jsonb_build_object('operationId',w.body->>'operationId')
               OR jsonb_build_object('rejection',NULL) || (w.body->'receipt') IS DISTINCT FROM
                  jsonb_build_object('identity',jsonb_build_object(
                      'protocolVersion',1,'namespace',i.namespace,'tenant',i.tenant,
                      'source',i.source_id,'target',i.target_id,'messageId',i.message_id,
                      'invocationId',i.invocation_id,'requestDigest',i.digest),
                      'receiptId',i.receipt_id,'state',CASE WHEN i.result IS NULL THEN 'FAILED' ELSE 'SUCCEEDED' END,
                      'result',i.result,'rejection',i.rejection)
        ) THEN RAISE EXCEPTION 'Inconsistent restored RESULT envelope'; END IF;
    END IF;
    IF EXISTS (SELECT FROM pg_attribute WHERE attrelid=to_regclass('public.nd_async_inbox')
               AND attname='result_operation_id' AND NOT attisdropped) THEN
        IF EXISTS (
            SELECT FROM public.nd_async_inbox i LEFT JOIN public.nd_async_result_outbox q USING (receipt_id)
            WHERE i.result_operation_id IS NOT NULL AND (i.result IS NOT NULL OR i.rejection IS NOT NULL)
              AND q.receipt_id IS NULL
        ) THEN RAISE EXCEPTION 'Inconsistent restored RESULT binding'; END IF;
        -- A pending reservation consumes both limits, even without a shared pool.
        IF EXISTS (
            SELECT FROM (
                SELECT namespace,tenant,source_id,target_id,state<>'CONFIRMED' AS outstanding
                FROM public.nd_async_result_outbox
                UNION ALL
                SELECT namespace,tenant,source_id,target_id,true FROM public.nd_async_inbox
                WHERE result_operation_id IS NOT NULL AND result IS NULL AND rejection IS NULL
            ) slots GROUP BY namespace,tenant,source_id,target_id
            HAVING count(*)>4096 OR count(*) FILTER (WHERE outstanding)>256
        ) THEN RAISE EXCEPTION 'Inconsistent restored RESULT capacity'; END IF;
    END IF;

    SELECT count(*) INTO pools FROM unnest(ARRAY['nd_async_result_pool','nd_async_result_pool_member',
        'nd_async_result_pool_charge']) t(name) WHERE to_regclass('public.' || name) IS NOT NULL;
    SELECT count(*) INTO moves FROM unnest(ARRAY['nd_result_pool_move','nd_result_pool_move_scope',
        'nd_result_pool_move_work']) t(name) WHERE to_regclass('public.' || name) IS NOT NULL;
    IF pools NOT IN (0,3) OR moves NOT IN (0,3) OR (moves>0 AND pools=0)
       OR (moves=0 AND to_regclass('public.nd_result_pool_successor') IS NOT NULL) THEN
        RAISE EXCEPTION 'Incomplete restored RESULT pool schema';
    END IF;
    IF pools=0 THEN RETURN; END IF;

    -- A terminal binding without its queue row is not a free slot. Legacy
    -- unbound terminal history from before enrollment is permitted.
    IF EXISTS (
        SELECT FROM public.nd_async_result_pool_member m
        JOIN public.nd_async_inbox i USING (namespace,tenant,source_id,target_id)
        LEFT JOIN public.nd_async_result_outbox q USING (receipt_id,namespace,tenant,source_id,target_id)
        WHERE i.canonical_message_id IS NULL AND CASE
            WHEN i.result IS NULL AND i.rejection IS NULL THEN i.result_operation_id IS NULL OR q.receipt_id IS NOT NULL
            WHEN i.result_operation_id IS NOT NULL THEN q.receipt_id IS NULL OR q.send_until<>i.result_send_until
            ELSE q.state<>'CONFIRMED' END
    ) THEN RAISE EXCEPTION 'Inconsistent restored RESULT binding'; END IF;

    -- Only enrolled scopes consume live permits. Standby copies have no
    -- membership until activation, and active writers can settle after opening.
    IF EXISTS (
        WITH required AS (
            SELECT i.receipt_id,m.pool_id
            FROM public.nd_async_result_pool_member m
            JOIN public.nd_async_inbox i USING (namespace,tenant,source_id,target_id)
            LEFT JOIN public.nd_async_result_outbox q USING (receipt_id,namespace,tenant,source_id,target_id)
            WHERE i.canonical_message_id IS NULL AND i.result_operation_id IS NOT NULL
              AND q.state IS DISTINCT FROM 'CONFIRMED'
        )
        SELECT FROM required r FULL JOIN public.nd_async_result_pool_charge c USING (receipt_id,pool_id)
        WHERE r.receipt_id IS NULL OR c.receipt_id IS NULL
    ) OR EXISTS (
        SELECT FROM public.nd_async_result_pool_charge c JOIN public.nd_async_result_pool p USING (pool_id)
        GROUP BY p.pool_id,p.outstanding_limit HAVING count(*)>p.outstanding_limit
    ) THEN RAISE EXCEPTION 'Inconsistent restored RESULT charges'; END IF;
    IF moves=0 THEN RETURN; END IF;

    IF EXISTS (SELECT FROM public.nd_result_pool_move_work) OR EXISTS (
        SELECT FROM public.nd_result_pool_move m
        LEFT JOIN public.nd_async_result_pool p USING (pool_id)
        LEFT JOIN public.nd_migration_activation a USING (resource_id)
        WHERE m.pool_id IS DISTINCT FROM m.offer#>>'{move,poolId}'
           OR m.offer_id::text IS DISTINCT FROM m.offer#>>'{move,offerId}'
           OR to_jsonb(m.outstanding_limit) IS DISTINCT FROM m.offer#>'{move,outstandingLimit}'
           OR (m.snapshot IS NOT NULL AND m.snapshot->'offer' IS DISTINCT FROM m.offer)
           OR (p.pool_id IS NOT NULL) IS DISTINCT FROM (NOT m.standby OR a.receipt_id IS NOT NULL)
           OR (p.pool_id IS NOT NULL AND p.outstanding_limit<>m.outstanding_limit)
           OR (SELECT count(*) FROM public.nd_result_pool_move_scope s WHERE s.resource_id=m.resource_id)
                IS DISTINCT FROM jsonb_array_length(m.offer#>'{move,scopes}')
           OR (p.pool_id IS NOT NULL AND
               (SELECT count(*) FROM public.nd_async_result_pool_member b WHERE b.pool_id=m.pool_id)
                <>jsonb_array_length(m.offer#>'{move,scopes}'))
           OR EXISTS (
               SELECT FROM public.nd_result_pool_move_scope s
               LEFT JOIN public.nd_async_result_pool_member b USING (namespace,tenant,source_id,target_id)
               WHERE s.resource_id=m.resource_id AND (b.pool_id IS DISTINCT FROM p.pool_id OR NOT
                   (m.offer#>'{move,scopes}' @> jsonb_build_array(jsonb_build_object(
                       'namespace',s.namespace,'tenant',s.tenant,'source',s.source_id,'target',s.target_id))))
           )
    ) THEN RAISE EXCEPTION 'Inconsistent restored RESULT configuration'; END IF;

    -- A partially copied standby may not have all receipt rows yet. Only
    -- compare a verified copy or a frozen source with the original snapshot.
    IF EXISTS (
        SELECT FROM public.nd_result_pool_move m JOIN public.nd_migration_control c USING (resource_id)
        WHERE (NOT m.standby OR (c.phase='FROZEN' AND c.verified_version=c.manifest_version))
          AND m.snapshot->'chargeIds' IS DISTINCT FROM (
              SELECT coalesce(jsonb_agg(r.receipt_id::text ORDER BY r.receipt_id),'[]'::jsonb)
              FROM public.nd_result_pool_move_required_charge r WHERE r.resource_id=m.resource_id)
    ) THEN RAISE EXCEPTION 'Inconsistent restored RESULT snapshot'; END IF;

    -- Refreezing an activated target pins a new set, not the inbound set.
    IF to_regclass('public.nd_result_pool_successor') IS NOT NULL THEN
        IF EXISTS (
            SELECT FROM public.nd_result_pool_successor s JOIN public.nd_result_pool_move m ON m.resource_id=s.predecessor
            JOIN public.nd_migration_activation a ON a.receipt_id=s.activation_id
            WHERE a.resource_id<>m.resource_id OR s.snapshot#>'{offer,move,scopes}' IS DISTINCT FROM m.offer#>'{move,scopes}'
               OR s.snapshot#>>'{offer,move,poolId}' IS DISTINCT FROM m.pool_id
               OR s.snapshot#>'{offer,move,outstandingLimit}' IS DISTINCT FROM to_jsonb(m.outstanding_limit)
               OR s.snapshot->'chargeIds' IS DISTINCT FROM (
                   SELECT coalesce(jsonb_agg(c.receipt_id::text ORDER BY c.receipt_id),'[]'::jsonb)
                   FROM public.nd_async_result_pool_charge c WHERE c.pool_id=m.pool_id)
        ) THEN RAISE EXCEPTION 'Inconsistent restored RESULT successor'; END IF;
        IF EXISTS (SELECT FROM pg_attribute WHERE attrelid='public.nd_result_pool_successor'::regclass
                   AND attname='group_roster' AND NOT attisdropped) THEN
            IF EXISTS (
                SELECT FROM public.nd_result_pool_successor s
                JOIN public.nd_migration_cutover p ON p.resource_id=s.predecessor
                JOIN public.nd_migration_activation a ON a.receipt_id=s.activation_id
                WHERE public.nd_pool_completed_group(p.activation_group,s.group_roster,s.group_receipts,a) IS NOT TRUE
            ) THEN RAISE EXCEPTION 'Inconsistent restored RESULT group'; END IF;
        ELSIF EXISTS (
            SELECT FROM public.nd_result_pool_successor s
            JOIN public.nd_migration_cutover p ON p.resource_id=s.predecessor WHERE p.activation_group IS NOT NULL
        ) THEN RAISE EXCEPTION 'Inconsistent restored RESULT group'; END IF;
    END IF;
END;
$$;
