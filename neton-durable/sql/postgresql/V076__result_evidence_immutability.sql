-- Requires V047. Snapshot COPY inserts complete decisions; only changes to
-- existing rows need a guard. Run before the V057/V059 pool guards.
CREATE FUNCTION nd_keep_result_evidence() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP='TRUNCATE' THEN
        RAISE EXCEPTION 'RESULT history cannot be truncated' USING ERRCODE='P0076';
    END IF;

    -- An ordinary confirmation also decides the absence of evidence. Do not
    -- allow reopening or delete/reinsert to turn it into an audited decision.
    IF OLD.state='CONFIRMED' THEN
        IF TG_OP='DELETE' OR NEW IS DISTINCT FROM OLD THEN
            RAISE EXCEPTION 'Confirmed RESULT history is immutable' USING ERRCODE='P0076';
        END IF;
    ELSIF TG_OP='UPDATE' AND NEW.recovery_audit IS NOT NULL THEN
        -- V047 requires CONFIRMED. Recovery may clear lease and failure fields,
        -- but must decide the original delivery at its original attempt count.
        IF (NEW.receipt_id,NEW.namespace,NEW.tenant,NEW.source_id,NEW.target_id,
            NEW.wire,NEW.send_until,NEW.attempts) IS DISTINCT FROM
           (OLD.receipt_id,OLD.namespace,OLD.tenant,OLD.source_id,OLD.target_id,
            OLD.wire,OLD.send_until,OLD.attempts) THEN
            RAISE EXCEPTION 'RESULT evidence cannot replace its delivery' USING ERRCODE='P0076';
        END IF;
    END IF;
    IF TG_OP='DELETE' THEN RETURN OLD; END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER nd_guard_async_result_evidence BEFORE UPDATE OR DELETE ON nd_async_result_outbox
    FOR EACH ROW EXECUTE FUNCTION nd_keep_result_evidence();
CREATE TRIGGER nd_guard_async_result_evidence_bulk BEFORE TRUNCATE ON nd_async_result_outbox
    FOR EACH STATEMENT EXECUTE FUNCTION nd_keep_result_evidence();
