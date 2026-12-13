-- Restore-only. The application role must not own the restored relations.
\set ON_ERROR_STOP on
DO $$
BEGIN
    IF current_setting('neton.restored_timer_prepared_tx', true) IS DISTINCT FROM pg_current_xact_id()::text
       OR current_database() IS DISTINCT FROM current_setting('neton.restored_timer_database', true) THEN
        RAISE EXCEPTION 'Timer restore must be prepared in this transaction';
    END IF;
END;
$$;
LOCK TABLE public.nd_timer_cutover, public.nd_timer_owner, public.nd_timer,
    public.nd_management_command, public.nd_management_audit IN ACCESS EXCLUSIVE MODE NOWAIT;
DO $$
BEGIN
    IF EXISTS (
        SELECT FROM public.nd_timer_owner
        WHERE length(scope) NOT BETWEEN 1 AND 128 OR length(slot) NOT BETWEEN 1 AND 128
    ) OR EXISTS (
        SELECT FROM public.nd_timer t LEFT JOIN public.nd_timer_owner o USING (scope,slot)
        WHERE o.slot IS NULL OR t.generation<=0 OR t.due_ms<0
           OR (t.incarnation=o.incarnation AND t.generation>o.generation)
           OR (t.state IN ('SCHEDULED','LEASED') AND
               (t.incarnation,t.generation) IS DISTINCT FROM (o.incarnation,o.generation))
    ) THEN
        RAISE EXCEPTION 'Invalid restored timer history';
    END IF;
    IF EXISTS (
        SELECT FROM public.nd_management_command c FULL JOIN public.nd_management_audit a USING (receipt_id)
        WHERE c.outcome IS NULL OR c.outcome IS DISTINCT FROM a.outcome OR c.digest !~ '^[0-9a-f]{64}$'
           OR (a.decided_at >= TIMESTAMPTZ '0001-01-01 00:00:00+00'
               AND a.decided_at < TIMESTAMPTZ '10000-01-01 00:00:00+00'
               AND length(c.actor) BETWEEN 1 AND 128 AND length(c.command_id) BETWEEN 1 AND 128) IS NOT TRUE
    ) THEN
        RAISE EXCEPTION 'Invalid restored timer decision';
    END IF;
    IF EXISTS (
        SELECT FROM public.nd_timer_cutover c
        WHERE c.plan::jsonb->>'scope' IS DISTINCT FROM c.scope
           OR (c.phase='STANDBY' AND EXISTS (SELECT FROM public.nd_timer_owner o WHERE o.scope=c.scope))
           OR (c.phase='STANDBY' AND (c.plan::jsonb->>'includeCommands')::boolean
               AND EXISTS (SELECT FROM public.nd_management_command m WHERE m.scope=c.scope))
    ) THEN
        RAISE EXCEPTION 'Invalid restored timer plan';
    END IF;
    -- Only a retired source is frozen. An active target can legitimately advance past its import.
    IF EXISTS (
        SELECT FROM public.nd_timer_cutover c WHERE c.phase='RETIRED' AND (
            EXISTS (SELECT FROM public.nd_timer t WHERE t.scope=c.scope AND t.state='LEASED')
            OR octet_length(c.snapshot)>2000000
            OR c.digest IS DISTINCT FROM encode(sha256(convert_to(
                'neton-timer-move-v1:' || c.plan || ':' || c.snapshot,'UTF8')),'hex')
            OR c.snapshot IS DISTINCT FROM (jsonb_build_object(
                'owners', coalesce((SELECT jsonb_agg(to_jsonb(o) ORDER BY o.slot COLLATE "C")
                    FROM public.nd_timer_owner o WHERE o.scope=c.scope), '[]'::jsonb),
                'timers', coalesce((SELECT jsonb_agg(to_jsonb(t) ORDER BY t.slot COLLATE "C",t.incarnation,t.generation)
                    FROM public.nd_timer t WHERE t.scope=c.scope), '[]'::jsonb))
                || CASE WHEN (c.plan::jsonb->>'includeCommands')::boolean THEN jsonb_build_object(
                    'commands', coalesce((SELECT jsonb_agg(to_jsonb(m) ORDER BY m.receipt_id)
                        FROM public.nd_management_command m WHERE m.scope=c.scope), '[]'::jsonb),
                    'audits', coalesce((SELECT jsonb_agg(to_jsonb(a) || jsonb_build_object('decided_at',
                        to_char(a.decided_at AT TIME ZONE 'UTC','YYYY-MM-DD"T"HH24:MI:SS.US"Z"')) ORDER BY a.receipt_id)
                        FROM public.nd_management_audit a JOIN public.nd_management_command m USING(receipt_id)
                        WHERE m.scope=c.scope), '[]'::jsonb))
                ELSE '{}'::jsonb END)::text
        )
    ) THEN
        RAISE EXCEPTION 'Invalid restored timer retirement';
    END IF;
END;
$$;
CREATE TABLE IF NOT EXISTS public.nd_timer_restore_quarantine (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton)
);
DROP TRIGGER IF EXISTS nd_restored_timer_seal ON public.nd_timer_restore_quarantine;
INSERT INTO public.nd_timer_restore_quarantine DEFAULT VALUES ON CONFLICT DO NOTHING;
REVOKE ALL ON TABLE public.nd_timer_restore_quarantine FROM PUBLIC;

CREATE OR REPLACE FUNCTION public.nd_reject_restored_timer_write() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Restored timers are quarantined; reconcile against independent evidence' USING ERRCODE = '55000';
END;
$$;
DO $$
DECLARE relation text;
BEGIN
    FOREACH relation IN ARRAY ARRAY['nd_timer_restore_quarantine','nd_timer_cutover','nd_timer_owner','nd_timer',
                                    'nd_management_command','nd_management_audit'] LOOP
        EXECUTE format('DROP TRIGGER IF EXISTS nd_restored_timer_seal ON public.%I', relation);
        EXECUTE format('CREATE TRIGGER nd_restored_timer_seal BEFORE INSERT OR UPDATE OR DELETE OR TRUNCATE
            ON public.%I FOR EACH STATEMENT EXECUTE FUNCTION public.nd_reject_restored_timer_write()', relation);
        EXECUTE format('ALTER TABLE public.%I ENABLE ALWAYS TRIGGER nd_restored_timer_seal', relation);
    END LOOP;
END;
$$;
