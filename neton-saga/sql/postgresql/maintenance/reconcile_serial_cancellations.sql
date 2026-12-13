-- Offline V024 upgrade only. Supply trusted requests in this same transaction (README).
\set ON_ERROR_STOP on
DO $reconcile$
DECLARE
    requested bigint;
BEGIN
    LOCK TABLE public.ns_serial_saga_cutover, public.ns_saga_start, public.ns_serial_saga,
        public.ns_serial_saga_command_scope, public.nd_management_command,
        public.nd_management_audit, public.ns_serial_saga_recovery_evidence
        IN SHARE ROW EXCLUSIVE MODE NOWAIT;
    SELECT count(*) INTO requested FROM pg_temp.cancel_requests;
    IF requested NOT BETWEEN 1 AND 4096 OR
       to_regclass('public.ns_serial_saga_restore_quarantine') IS NOT NULL THEN
        RAISE EXCEPTION 'Invalid cancellation batch or quarantined database';
    END IF;

    CREATE TEMP VIEW verified_cancellations AS
    SELECT s.saga_id, c.scope, s.cancel_binding,
        jsonb_build_object('receiptId',c.receipt_id,'proof',encode(sha256(convert_to(
            jsonb_build_array('serial-cancel-v1',s.saga_id,c.scope,c.actor,c.command_id,
                              c.digest,c.receipt_id)::text,'UTF8')),'hex')) AS binding,
        sha256(convert_to(jsonb_build_array(to_jsonb(s)-'cancel_binding',b,c,a,p)::text,'UTF8')) AS original
    FROM pg_temp.cancel_requests i
    JOIN public.ns_serial_saga s ON s.saga_id=i.saga_id
    JOIN public.ns_saga_start b ON b.saga_id=s.saga_id
    LEFT JOIN public.ns_serial_saga_cutover p USING(namespace,tenant,caller_scope)
    JOIN public.nd_management_command c ON c.receipt_id=i.receipt_id
        AND c.actor=i.actor AND c.command_id=i.command_id AND c.outcome='APPLIED'
    JOIN public.nd_management_audit a ON a.receipt_id=c.receipt_id AND a.outcome=c.outcome
    JOIN public.ns_serial_saga_command_scope m ON m.command_scope=c.scope
        AND (m.namespace,m.tenant,m.caller_scope)=(b.namespace,b.tenant,b.caller_scope)
    WHERE s.stop_reason='CANCELLED' AND s.revision>i.expected_version AND i.expected_version>=0
      AND a.decided_at >= TIMESTAMPTZ '0001-01-01 00:00:00+00'
      AND a.decided_at < TIMESTAMPTZ '10000-01-01 00:00:00+00'
      AND length(c.actor) BETWEEN 1 AND 128 AND length(c.command_id) BETWEEN 1 AND 128
      AND (p.phase IS NULL OR p.phase IN ('SOURCE','ACTIVE'))
      AND (m.command_kind IS NULL OR m.command_kind='CANCEL')
      AND NOT EXISTS (SELECT FROM public.ns_serial_saga_recovery_evidence WHERE receipt_id=c.receipt_id)
      AND c.scope=encode(sha256(convert_to('["neton-serial-saga-cancel-v1",'||
          to_json(i.command_scope)::text||','||to_json(b.namespace)::text||','||
          to_json(b.tenant)::text||','||to_json(b.caller_scope)::text||']','UTF8')),'hex')
      AND c.digest=encode(sha256(convert_to('cancel:v1:'||replace(s.saga_id::text,'-','')||
          ':'||i.expected_version::text||':'||i.reason,'UTF8')),'hex');

    CREATE TEMP TABLE matched_cancellations ON COMMIT DROP AS
        SELECT saga_id,scope,binding,original FROM pg_temp.verified_cancellations
        WHERE cancel_binding IS NULL OR cancel_binding=binding;
    IF (SELECT count(DISTINCT saga_id) FROM pg_temp.matched_cancellations) <> requested THEN
        RAISE EXCEPTION 'Unverified cancellation request or conflicting binding';
    END IF;
    UPDATE public.ns_serial_saga_command_scope SET command_kind='CANCEL'
        WHERE command_kind IS NULL AND command_scope IN (SELECT scope FROM pg_temp.matched_cancellations);
    UPDATE public.ns_serial_saga s SET cancel_binding=v.binding
        FROM pg_temp.matched_cancellations v WHERE s.saga_id=v.saga_id AND s.cancel_binding IS NULL;
    SET CONSTRAINTS ALL IMMEDIATE;
    IF EXISTS (
        SELECT * FROM pg_temp.matched_cancellations EXCEPT
        SELECT v.saga_id,v.scope,v.cancel_binding,v.original FROM pg_temp.verified_cancellations v
        JOIN public.ns_serial_saga_command_scope m ON m.command_scope=v.scope AND m.command_kind='CANCEL'
    ) THEN
        RAISE EXCEPTION 'Unexpected cancellation evidence change';
    END IF;
    DROP VIEW pg_temp.verified_cancellations;
END;
$reconcile$;
