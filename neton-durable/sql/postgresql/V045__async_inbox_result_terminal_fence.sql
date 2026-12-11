CREATE FUNCTION nd_require_bound_inbox_result() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.result_operation_id IS NOT NULL AND
       (NEW.result_operation_id IS DISTINCT FROM OLD.result_operation_id OR
        NEW.result_send_until IS DISTINCT FROM OLD.result_send_until) THEN
        RAISE EXCEPTION 'Inbox RESULT binding is immutable' USING ERRCODE = '23514';
    END IF;
    IF NEW.result_operation_id IS NOT NULL AND OLD.result IS NULL AND OLD.rejection IS NULL
       AND (NEW.result IS NOT NULL OR NEW.rejection IS NOT NULL) AND NOT EXISTS (
        SELECT 1 FROM nd_async_result_outbox q WHERE q.receipt_id=NEW.receipt_id
          AND q.namespace=NEW.namespace AND q.tenant=NEW.tenant
          AND q.source_id=NEW.source_id AND q.target_id=NEW.target_id
          AND q.send_until=NEW.result_send_until
          AND q.wire::jsonb->>'operationId'=NEW.result_operation_id::text
    ) THEN
        RAISE EXCEPTION 'Inbox terminal requires its reserved RESULT binding' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

-- Snapshot import inserts Inbox rows before their copied RESULTs; the live worker updates a pending canonical row.
CREATE TRIGGER nd_async_inbox_result_terminal_fence
    BEFORE UPDATE OF result,rejection,result_operation_id,result_send_until ON nd_async_inbox
    FOR EACH ROW EXECUTE FUNCTION nd_require_bound_inbox_result();
