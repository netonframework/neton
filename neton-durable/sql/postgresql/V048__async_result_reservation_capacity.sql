-- Apply before admitting bound RESULT reservations. Keep the same scope key
-- as PostgresResultOutbox so old producers cannot consume reserved slots.
CREATE INDEX nd_async_inbox_bound_result_pending
    ON nd_async_inbox(namespace,tenant,source_id,target_id,receipt_id)
    WHERE canonical_message_id IS NULL AND result_operation_id IS NOT NULL AND result IS NULL AND rejection IS NULL;

CREATE FUNCTION nd_preserve_async_result_reservations() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    reserved bigint;
    recorded bigint;
    outstanding bigint;
BEGIN
    IF current_setting('transaction_isolation') <> 'read committed' THEN
        RAISE EXCEPTION 'Durable RESULT capacity requires READ COMMITTED';
    END IF;
    IF NOT pg_try_advisory_xact_lock(hashtextextended(jsonb_build_array('neton-result-outbox-v1',
        NEW.namespace,NEW.tenant,NEW.source_id,NEW.target_id)::text,0)) THEN
        RAISE EXCEPTION 'Durable RESULT capacity gate is busy' USING ERRCODE = '55P03';
    END IF;

    -- The new RESULT replaces its own reservation; every other unresolved
    -- bound acceptance still needs one outstanding and one retained slot.
    SELECT count(*) INTO reserved FROM nd_async_inbox i
    WHERE (i.namespace,i.tenant,i.source_id,i.target_id) =
          (NEW.namespace,NEW.tenant,NEW.source_id,NEW.target_id)
      AND i.receipt_id <> NEW.receipt_id AND i.canonical_message_id IS NULL
      AND i.result_operation_id IS NOT NULL AND i.result IS NULL AND i.rejection IS NULL;

    IF reserved = 0 THEN
        RETURN NEW;
    END IF;

    SELECT count(*),count(*) FILTER (WHERE q.state <> 'CONFIRMED') INTO recorded,outstanding
    FROM nd_async_result_outbox q
    WHERE (q.namespace,q.tenant,q.source_id,q.target_id) =
          (NEW.namespace,NEW.tenant,NEW.source_id,NEW.target_id);

    IF recorded + reserved >= 4096 OR (NEW.state <> 'CONFIRMED' AND outstanding + reserved >= 256) THEN
        RAISE EXCEPTION 'Durable RESULT capacity is reserved' USING ERRCODE = '55P03';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER nd_async_result_reservation_capacity
    BEFORE INSERT ON nd_async_result_outbox
    FOR EACH ROW EXECUTE FUNCTION nd_preserve_async_result_reservations();
