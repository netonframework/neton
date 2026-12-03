-- Application-owned migration, applied after saga.sql and committed Inbox V009.
CREATE TABLE checkout_participant_move (
    saga_id text PRIMARY KEY,
    plan jsonb NOT NULL,
    phase text NOT NULL CHECK (phase IN ('STANDBY','RETIRED','ACTIVE')),
    checkpoint jsonb,
    retirement_id uuid,
    activation_id uuid,
    CHECK ((phase = 'STANDBY' AND checkpoint IS NULL AND retirement_id IS NULL AND activation_id IS NULL)
        OR (phase = 'RETIRED' AND checkpoint IS NOT NULL AND retirement_id IS NOT NULL AND activation_id IS NULL)
        OR (phase = 'ACTIVE' AND checkpoint IS NOT NULL AND retirement_id IS NOT NULL AND activation_id IS NOT NULL))
);

CREATE FUNCTION checkout_participant_move_transition() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' OR OLD.saga_id IS DISTINCT FROM NEW.saga_id OR OLD.plan IS DISTINCT FROM NEW.plan
        OR OLD.phase <> 'STANDBY' OR NEW.phase <> 'ACTIVE' THEN
        RAISE EXCEPTION 'checkout participant plan and committed evidence are immutable';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER checkout_participant_move_transition BEFORE UPDATE OR DELETE ON checkout_participant_move
    FOR EACH ROW EXECUTE FUNCTION checkout_participant_move_transition();

CREATE FUNCTION checkout_participant_lock(p_saga text, p_exclusive boolean) RETURNS void
LANGUAGE plpgsql AS $$
DECLARE lock_id bigint := hashtextextended('checkout-participant-v1:' || p_saga, 0);
BEGIN
    IF current_setting('transaction_isolation') <> 'read committed' THEN
        RAISE EXCEPTION 'checkout participant migration requires READ COMMITTED' USING ERRCODE = '25000';
    END IF;
    IF p_exclusive THEN
        PERFORM pg_advisory_xact_lock(lock_id);
    ELSIF NOT pg_try_advisory_xact_lock_shared(lock_id) THEN
        -- UPDATE may already hold a tuple lock; never wait behind the mover.
        RAISE EXCEPTION 'checkout participant is switching writers' USING ERRCODE = '55P03';
    END IF;
END $$;

CREATE FUNCTION checkout_participant_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE old_saga text; new_saga text; scoped_saga text;
BEGIN
    IF TG_TABLE_NAME = 'nd_dc03_inbox' THEN
        IF TG_OP <> 'INSERT' AND OLD.namespace = 'checkout' AND OLD.tenant = 'local'
            AND OLD.source_id = 'coordinator' AND OLD.target_id IN ('stock','payment') THEN
            old_saga := split_part(OLD.invocation_id, ':', 1);
        END IF;
        IF TG_OP <> 'DELETE' AND NEW.namespace = 'checkout' AND NEW.tenant = 'local'
            AND NEW.source_id = 'coordinator' AND NEW.target_id IN ('stock','payment') THEN
            new_saga := split_part(NEW.invocation_id, ':', 1);
        END IF;
    ELSIF TG_TABLE_NAME = 'saga_queue' THEN
        IF TG_OP <> 'INSERT' AND OLD.message_id ~ '^[0-9a-f]{32}:(reserve|release|charge):result$' THEN
            old_saga := split_part(OLD.message_id, ':', 1);
        END IF;
        IF TG_OP <> 'DELETE' AND NEW.message_id ~ '^[0-9a-f]{32}:(reserve|release|charge):result$' THEN
            new_saga := split_part(NEW.message_id, ':', 1);
        END IF;
    ELSE
        IF TG_OP <> 'INSERT' THEN old_saga := OLD.saga_id; END IF;
        IF TG_OP <> 'DELETE' THEN new_saga := NEW.saga_id; END IF;
    END IF;
    IF TG_OP = 'UPDATE' AND old_saga IS DISTINCT FROM new_saga THEN
        RAISE EXCEPTION 'checkout participant scope is immutable' USING ERRCODE = '23514';
    END IF;
    scoped_saga := coalesce(new_saga, old_saga);
    IF scoped_saga IS NOT NULL THEN
        PERFORM checkout_participant_lock(scoped_saga, false);
        IF EXISTS (SELECT 1 FROM checkout_participant_move WHERE saga_id=scoped_saga AND phase <> 'ACTIVE') THEN
            RAISE EXCEPTION 'checkout participant is not a writer' USING ERRCODE = '55000';
        END IF;
    END IF;
    IF TG_OP = 'DELETE' THEN RETURN OLD; END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER participant_inbox_guard BEFORE INSERT OR UPDATE OR DELETE ON nd_dc03_inbox
    FOR EACH ROW EXECUTE FUNCTION checkout_participant_guard();
CREATE TRIGGER participant_queue_guard BEFORE INSERT OR UPDATE OR DELETE ON saga_queue
    FOR EACH ROW EXECUTE FUNCTION checkout_participant_guard();
CREATE TRIGGER participant_stock_guard BEFORE INSERT OR UPDATE OR DELETE ON reservation
    FOR EACH ROW EXECUTE FUNCTION checkout_participant_guard();
CREATE TRIGGER participant_payment_guard BEFORE INSERT OR UPDATE OR DELETE ON payment_decision
    FOR EACH ROW EXECUTE FUNCTION checkout_participant_guard();

CREATE FUNCTION checkout_participant_validate(p_plan jsonb, p_here text, p_role text, p_source boolean)
RETURNS text LANGUAGE plpgsql AS $$
DECLARE sid text := p_plan->>'saga';
BEGIN
    IF (jsonb_typeof(p_plan) = 'object' AND p_plan->'v' = '1'::jsonb
        AND sid ~ '^[0-9a-f]{32}$' AND p_plan->>'id' ~ '^[0-9a-f]{32}$'
        AND p_role IN ('stock','payment') AND p_plan->>'role' = p_role
        AND p_plan->>'source' ~ '^[A-Za-z0-9_-]{1,96}$' AND p_plan->>'target' ~ '^[A-Za-z0-9_-]{1,96}$'
        AND p_plan->>'source' <> p_plan->>'target'
        AND p_here = p_plan->>(CASE WHEN p_source THEN 'source' ELSE 'target' END)) IS NOT TRUE THEN
        RAISE EXCEPTION 'invalid checkout participant plan or incarnation' USING ERRCODE = '22023';
    END IF;
    RETURN sid;
END $$;

CREATE FUNCTION checkout_participant_checkpoint(sid text, p_role text) RETURNS jsonb LANGUAGE sql AS $$
    SELECT jsonb_build_object(
        'inbox', (SELECT coalesce(jsonb_agg(to_jsonb(i) ORDER BY message_id), '[]') FROM nd_dc03_inbox i
            WHERE namespace='checkout' AND tenant='local' AND source_id='coordinator' AND target_id=p_role
            AND invocation_id IN (sid||':reserve',sid||':release',sid||':charge')),
        'outbox', (SELECT coalesce(jsonb_agg(to_jsonb(q) ORDER BY message_id),'[]') FROM saga_queue q
            WHERE message_id IN (sid||':reserve:result',sid||':release:result',sid||':charge:result')),
        'stock', (SELECT coalesce(jsonb_agg(to_jsonb(r)),'[]') FROM reservation r WHERE saga_id=sid),
        'payment', (SELECT coalesce(jsonb_agg(to_jsonb(p)),'[]') FROM payment_decision p WHERE saga_id=sid))
$$;

CREATE FUNCTION checkout_participant_reserve(p_plan jsonb, p_here text, p_role text) RETURNS void LANGUAGE plpgsql AS $$
DECLARE sid text := checkout_participant_validate(p_plan,p_here,p_role,false);
DECLARE bound checkout_participant_move;
BEGIN
    PERFORM checkout_participant_lock(sid, true);
    SELECT * INTO bound FROM checkout_participant_move WHERE saga_id=sid;
    IF FOUND THEN
        IF bound.plan = p_plan AND bound.phase IN ('STANDBY','ACTIVE') THEN RETURN; END IF;
        RAISE EXCEPTION 'different checkout participant plan already bound';
    END IF;
    IF checkout_participant_checkpoint(sid,p_role) <> '{"inbox":[],"outbox":[],"stock":[],"payment":[]}'::jsonb
       THEN RAISE EXCEPTION 'participant target is not empty'; END IF;
    INSERT INTO checkout_participant_move VALUES (sid,p_plan,'STANDBY',NULL,NULL,NULL);
END $$;

CREATE FUNCTION checkout_participant_reserved(p_plan jsonb, p_here text, p_role text) RETURNS text LANGUAGE sql AS $$
    SELECT 'RESERVED' FROM checkout_participant_move
    WHERE saga_id=checkout_participant_validate(p_plan,p_here,p_role,false)
        AND phase IN ('STANDBY','ACTIVE') AND plan=p_plan
$$;

CREATE FUNCTION checkout_participant_retirement(p_plan jsonb, p_here text, p_role text) RETURNS jsonb LANGUAGE sql AS $$
    SELECT jsonb_build_object('plan', plan, 'retirement', retirement_id, 'checkpoint', checkpoint,
        'digest', encode(sha256(convert_to(checkpoint::text,'UTF8')),'hex'))
    FROM checkout_participant_move WHERE saga_id=checkout_participant_validate(p_plan,p_here,p_role,true)
        AND phase='RETIRED' AND plan=p_plan
$$;

CREATE FUNCTION checkout_participant_retire(p_plan jsonb, p_here text, p_role text) RETURNS jsonb LANGUAGE plpgsql AS $$
DECLARE sid text := checkout_participant_validate(p_plan,p_here,p_role,true);
DECLARE bound checkout_participant_move;
BEGIN
    PERFORM checkout_participant_lock(sid, true);
    SELECT * INTO bound FROM checkout_participant_move WHERE saga_id=sid;
    IF FOUND THEN
        IF bound.plan <> p_plan OR bound.phase <> 'RETIRED' THEN
            RAISE EXCEPTION 'different checkout participant plan already bound';
        END IF;
    ELSE
        INSERT INTO checkout_participant_move VALUES
            (sid,p_plan,'RETIRED',checkout_participant_checkpoint(sid,p_role),gen_random_uuid(),NULL);
    END IF;
    RETURN checkout_participant_retirement(p_plan,p_here,p_role);
END $$;

-- Must be checked before attempting any source I/O on an activation retry.
CREATE FUNCTION checkout_participant_activation(p_plan jsonb, p_here text, p_role text) RETURNS uuid LANGUAGE plpgsql AS $$
DECLARE sid text := checkout_participant_validate(p_plan,p_here,p_role,false);
DECLARE bound checkout_participant_move;
BEGIN
    SELECT * INTO STRICT bound FROM checkout_participant_move WHERE saga_id=sid;
    IF bound.plan <> p_plan OR bound.phase NOT IN ('STANDBY','ACTIVE') THEN
        RAISE EXCEPTION 'checkout participant activation plan mismatch';
    END IF;
    RETURN bound.activation_id;
END $$;

-- p_proof must be read from the authenticated committed source for this exact plan;
-- it is not an untrusted endpoint argument. Call only after any required group barrier.
CREATE FUNCTION checkout_participant_activate(p_plan jsonb, p_here text, p_role text, p_proof jsonb)
RETURNS uuid LANGUAGE plpgsql AS $$
DECLARE sid text := checkout_participant_validate(p_plan,p_here,p_role,false);
DECLARE bound checkout_participant_move;
DECLARE snapshot jsonb := p_proof->'checkpoint';
DECLARE rid uuid := (p_proof->>'retirement')::uuid;
DECLARE aid uuid := gen_random_uuid();
BEGIN
    PERFORM checkout_participant_lock(sid, true);
    SELECT * INTO STRICT bound FROM checkout_participant_move WHERE saga_id=sid;
    IF (bound.plan = p_plan AND p_proof->'plan' = p_plan AND rid IS NOT NULL
        AND p_proof->>'digest' = encode(sha256(convert_to(snapshot::text,'UTF8')),'hex')
        AND jsonb_typeof(snapshot->'inbox')='array' AND jsonb_typeof(snapshot->'outbox')='array'
        AND jsonb_typeof(snapshot->'stock')='array' AND jsonb_typeof(snapshot->'payment')='array') IS NOT TRUE THEN
        RAISE EXCEPTION 'checkout participant proof mismatch';
    END IF;
    IF bound.phase = 'ACTIVE' AND bound.retirement_id = rid AND bound.checkpoint = snapshot THEN RETURN bound.activation_id; END IF;
    IF bound.phase <> 'STANDBY' THEN RAISE EXCEPTION 'checkout participant already bound to another retirement'; END IF;
    IF EXISTS (SELECT 1 FROM jsonb_populate_recordset(NULL::nd_dc03_inbox,snapshot->'inbox') i
        WHERE (namespace='checkout' AND tenant='local' AND source_id='coordinator' AND target_id=p_role
        AND ((p_role='stock' AND invocation_id IN (sid||':reserve',sid||':release'))
            OR (p_role='payment' AND invocation_id=sid||':charge'))) IS NOT TRUE)
        OR EXISTS (SELECT 1 FROM jsonb_populate_recordset(NULL::saga_queue,snapshot->'outbox') q
            WHERE ((p_role='stock' AND message_id IN (sid||':reserve:result',sid||':release:result'))
                OR (p_role='payment' AND message_id=sid||':charge:result')) IS NOT TRUE)
        OR EXISTS (SELECT 1 FROM jsonb_populate_recordset(NULL::reservation,snapshot->'stock') r
            WHERE (p_role='stock' AND saga_id=sid) IS NOT TRUE)
        OR EXISTS (SELECT 1 FROM jsonb_populate_recordset(NULL::payment_decision,snapshot->'payment') p
            WHERE (p_role='payment' AND saga_id=sid) IS NOT TRUE) THEN RAISE EXCEPTION 'checkout snapshot scope mismatch'; END IF;
    -- Guarded table writes may proceed in this transaction only. Any failed insert rolls back opening and receipt.
    UPDATE checkout_participant_move SET phase='ACTIVE',checkpoint=snapshot,retirement_id=rid,activation_id=aid WHERE saga_id=sid;
    INSERT INTO nd_dc03_inbox SELECT * FROM jsonb_populate_recordset(NULL::nd_dc03_inbox,snapshot->'inbox');
    INSERT INTO saga_queue SELECT * FROM jsonb_populate_recordset(NULL::saga_queue,snapshot->'outbox');
    INSERT INTO reservation SELECT * FROM jsonb_populate_recordset(NULL::reservation,snapshot->'stock');
    INSERT INTO payment_decision SELECT * FROM jsonb_populate_recordset(NULL::payment_decision,snapshot->'payment');
    RETURN aid;
END $$;
