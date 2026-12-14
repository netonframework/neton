"""DC-31/DC-32/DC-36/DC-37/DC-42/DC-54: real Neton HTTP and PostgreSQL."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
import http.client
import json
from pathlib import Path
import secrets
import socket
import time

from durable_dc03 import ROOT, _hold_fixture_lock, database, expect, hold_table, install_target_timeout_checks, request, start
from management_decision_integrity import verify as verify_decisions


def command_commit_fence(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("control"))
        auth = secrets.token_hex(32)
        sql("""
            CREATE TABLE fixture_decision(effects int,abort_join boolean,restore boolean,child_at text NOT NULL);
            INSERT INTO fixture_decision VALUES (0,true,false,'none');
            CREATE SEQUENCE fixture_failed_join;
            CREATE SEQUENCE fixture_audit_flush;
            CREATE FUNCTION witness_command_exit() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                PERFORM nextval('fixture_audit_flush');
                IF (SELECT restore FROM fixture_decision) THEN
                    CREATE TABLE public.nd_timer_restore_quarantine(reason text);
                END IF;
                RETURN NEW;
            END $$;
            CREATE CONSTRAINT TRIGGER witness_exit AFTER INSERT ON nd_management_audit
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION witness_command_exit();
        """)
        _, port = start(stack, binary, "control", uri, auth)

        def submit():
            return request(port, "/control/plain-command", "original", auth)

        state = """SELECT effects,(SELECT count(*) FROM nd_management_command),
                   (SELECT count(*) FROM nd_management_audit),
                   to_regclass('public.nd_timer_restore_quarantine') IS NULL FROM fixture_decision;"""
        expect(submit(), (409, b"ROLLBACK_ONLY"))
        expect(sql("SELECT is_called FROM fixture_failed_join;"), "t")
        expect(sql("SELECT is_called FROM fixture_audit_flush;"), "f")
        expect(sql(state), "0|0|0|t")
        # A child in authorize can abort before the audit even exists. Witness
        # the reservation itself and its deferred effect independently of audit.
        sql("""
            CREATE SEQUENCE fixture_key_insert;
            CREATE SEQUENCE fixture_key_flush;
            CREATE SEQUENCE fixture_child_decision;
            CREATE FUNCTION witness_command_key() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN PERFORM nextval(TG_ARGV[0]::regclass); RETURN NULL; END $$;
            CREATE TRIGGER key_insert AFTER INSERT ON nd_management_command
                FOR EACH ROW EXECUTE FUNCTION witness_command_key('fixture_key_insert');
            CREATE CONSTRAINT TRIGGER key_flush AFTER INSERT ON nd_management_command
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION witness_command_key('fixture_key_flush');
        """)
        for n, callback in enumerate(("decide", "authorize"), 1):
            sql("UPDATE fixture_decision SET abort_join=false,child_at=:'callback';", callback=callback)
            expect(submit(), (409, b"UNFINISHED_CHILD"))
            expect(sql("SELECT last_value,is_called FROM fixture_key_insert;"), f"{n}|t")
            expect(sql("SELECT last_value,is_called FROM fixture_child_decision;"), "1|t")
            expect(sql("SELECT is_called FROM fixture_key_flush;"), "f")
            expect(sql("SELECT is_called FROM fixture_audit_flush;"), "f")
            expect(sql(state), "0|0|0|t")
        sql("UPDATE fixture_decision SET child_at='none',restore=true;")
        expect(submit(), (503, b"UNKNOWN"))
        expect(sql("SELECT is_called FROM fixture_audit_flush;"), "t")
        expect(sql(state), "0|0|0|t")
        sql("UPDATE fixture_decision SET restore=false;")
        status, receipt = submit()
        expect(status, 200)
        expect(json.loads(receipt)["decision"], "APPLIED")
        expect(submit(), (200, receipt))
        expect(request(port, "/control/receipt", "original", auth), (200, receipt))
        expect(sql(state), "1|1|1|t")
        expect(sql("SELECT last_value FROM fixture_audit_flush;"), "2")
        expect(sql("SELECT last_value,is_called FROM fixture_key_flush;"), "2|t")
        expect(sql("SELECT last_value FROM fixture_key_insert;"), "4")
        print("DC-31/54 PASS: no rollback-only flush, restore fence rolls back audit, original receipt once")


def timer_integrity(binary, exhaust=None, *, deferred=False):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("control"))
        auth = secrets.token_hex(32)
        worker, port = start(stack, binary, "control", uri, auth)
        sql("""
            CREATE TABLE fixture_timer_bridge_owner(slot text PRIMARY KEY, writes integer NOT NULL);
            INSERT INTO fixture_timer_bridge_owner VALUES ('cycle',0);
            CREATE TABLE fixture_timer_log(slot text NOT NULL);
            CREATE SEQUENCE fixture_timer_intercept;
            CREATE FUNCTION fixture_timer_fault() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                PERFORM nextval('fixture_timer_intercept');
                IF TG_ARGV[0]='disk' THEN
                    INSERT INTO fixture_timer_log VALUES (NEW.slot);
                ELSIF TG_ARGV[0]='phantom' THEN
                    INSERT INTO nd_timer(scope,slot,incarnation,generation,due_ms,state)
                    VALUES (NEW.scope,NEW.slot,NEW.incarnation,NEW.generation,0,'SCHEDULED');
                ELSIF TG_TABLE_NAME='nd_timer_owner' AND TG_WHEN='AFTER' THEN
                    UPDATE nd_timer_owner SET generation=generation+1 WHERE scope=NEW.scope AND slot=NEW.slot;
                ELSIF TG_TABLE_NAME='nd_timer_owner' THEN
                    NEW.generation := NEW.generation+1;
                ELSIF TG_WHEN='AFTER' THEN
                    UPDATE nd_timer SET version=version+1 WHERE scope=NEW.scope AND slot=NEW.slot
                        AND incarnation=NEW.incarnation AND generation=NEW.generation;
                ELSIF NEW.state='LEASED' THEN
                    NEW.lease_until := NEW.lease_until+interval '1 hour';
                ELSE
                    NEW.due_ms := NEW.due_ms+1;
                END IF;
                RETURN NEW;
            END $$;
        """)

        def call(op, body=""):
            return request(port, "/control/" + op, json.dumps(body) if isinstance(body, dict) else body, auth)

        def snapshot():
            return sql("""
                SELECT jsonb_build_array(
                    (SELECT jsonb_agg(t ORDER BY slot) FROM nd_timer_owner t),
                    (SELECT jsonb_agg(t ORDER BY slot,generation) FROM nd_timer t),
                    (SELECT jsonb_agg(t ORDER BY slot) FROM fixture_timer_effect t),
                    (SELECT writes FROM fixture_timer_bridge_owner),
                    (SELECT jsonb_agg(t ORDER BY command_id) FROM nd_management_command t),
                    (SELECT jsonb_agg(t ORDER BY receipt_id) FROM nd_management_audit t));
            """)

        def checked(op, body="", *, owner=False, insert=False, after=False, phantom=False):
            table = "nd_timer_owner" if owner else "nd_timer"
            event = "INSERT" if insert else "UPDATE"
            timing = "AFTER" if after or deferred else "BEFORE"
            kind = "CONSTRAINT TRIGGER" if deferred else "TRIGGER"
            delay = "DEFERRABLE INITIALLY DEFERRED" if deferred else ""
            sql(f"""
                ALTER SEQUENCE fixture_timer_intercept RESTART;
                CREATE {kind} fixture_corrupt_timer {timing} {event} ON {table} {delay}
                    FOR EACH ROW WHEN (pg_trigger_depth()=0)
                    EXECUTE FUNCTION fixture_timer_fault(:'fault');
            """, fault="disk" if exhaust else "phantom" if phantom else "drift")
            before = snapshot()
            if exhaust:
                exhaust(sql, worker, op, lambda: call(op, body))
            else:
                expect(call(op, body), (503, b"TIMER_PAUSED"))
            expect(sql("SELECT is_called FROM fixture_timer_intercept;"), "t")
            expect(snapshot(), before)
            sql(f"DROP TRIGGER fixture_corrupt_timer ON {table};")
            status, raw = call(op, body)
            expect(status, 200)
            return json.loads(raw) if raw.startswith(b"{") else raw

        owner = checked("recreate", "single", owner=True)
        scheduled = checked("schedule", owner, insert=True)
        claim = checked("claim")
        expect(claim["owner"], scheduled)
        renewed = checked("renew", claim, after=True)
        expect(renewed, dict(claim, version=claim["version"] + 1))
        expect(checked("abandon", renewed, after=True), b"RELEASED")
        current = json.loads(call("claim")[1])
        expect(checked("fire", current, after=True), b"FIRED")
        expect(call("fire", current), (409, b"FENCED"))
        expect(sql("SELECT slot,outcome FROM fixture_timer_effect;"), "single|QUERY_UNKNOWN")
        owner = json.loads(call("recreate", "cycle")[1])
        scheduled = checked("schedule", owner, owner=True)
        claim = json.loads(call("claim")[1])
        expect(checked("cycle", claim, after=True), dict(scheduled, generation=2))
        expect(sql("SELECT writes FROM fixture_timer_bridge_owner;"), "1")
        command = dict(id="cancel-checked", owner=dict(scheduled, generation=2), reason="retire")
        decision = checked("command", command, after=True)
        expect(decision["decision"], "APPLIED")
        expect(json.loads(call("lookup", command)[1]), decision)
        expect(json.loads(call("command", command)[1]), decision)
        expect(sql("SELECT count(*) FROM nd_management_audit;"), "1")
        expect(sql("SELECT generation,state FROM nd_timer WHERE slot='cycle' ORDER BY generation;"),
               "1|FIRED\n2|CANCELLED")
        if not exhaust:
            fresh = checked("recreate", "empty", owner=True, after=True, phantom=True)
            active = json.loads(call("schedule", fresh)[1])
            cancel = dict(id="cancel-empty", owner=active, reason="retire")
            receipt = checked("command", cancel, owner=True, after=True, phantom=True)
            expect(receipt["decision"], "APPLIED")
            expect(json.loads(call("lookup", cancel)[1]), receipt)
            expect(json.loads(call("command", cancel)[1]), receipt)
            expect(sql("SELECT count(*) FROM nd_management_audit;"), "2")
            expect(sql("SELECT generation,state FROM nd_timer WHERE slot='empty';"), "1|CANCELLED")
        kind = "disk full" if exhaust else "deferred drift" if deferred else "write drift"
        print(f"DC-18/DC-32/DC-37 timer {kind} PASS: original owner, lease, effect and audit recover once")


def timer_claim_fairness(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("control"))
        auth = secrets.token_hex(32)
        _, port = start(stack, binary, "control", uri, auth)

        def call(op, body=""):
            return request(port, "/control/" + op, json.dumps(body) if isinstance(body, dict) else body, auth)

        def value(op, body=""):
            status, wire = call(op, body)
            expect(status, 200)
            return json.loads(wire)

        slots = ("a-error", "b-skip", "c-drift", "d-healthy")
        owners = {slot: value("schedule", value("recreate", slot)) for slot in reversed(slots)}
        snapshot = "SELECT to_jsonb(t) FROM nd_timer t WHERE slot<>'d-healthy' ORDER BY slot;"
        original = sql(snapshot)
        expect(sql("SELECT count(*) FROM nd_timer WHERE due_ms=0 AND state='SCHEDULED' AND version=0;"), "4")
        sql("""
            CREATE SEQUENCE claim_error;
            CREATE SEQUENCE claim_skip;
            CREATE SEQUENCE claim_drift;
            CREATE TABLE leaked_claim(slot text);
            CREATE FUNCTION damage_timer_claim() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                INSERT INTO leaked_claim VALUES (NEW.slot);
                IF NEW.slot='a-error' THEN
                    PERFORM nextval('claim_error');
                    RAISE EXCEPTION 'blocked timer' USING ERRCODE='55P03';
                ELSIF NEW.slot='b-skip' THEN
                    PERFORM nextval('claim_skip');
                    RETURN NULL;
                END IF;
                UPDATE nd_timer SET version=version+1 WHERE token=NEW.token;
                PERFORM nextval('claim_drift');
                RETURN NULL;
            END $$;
            CREATE TRIGGER fail_claim BEFORE UPDATE ON nd_timer FOR EACH ROW
                WHEN (NEW.slot IN ('a-error','b-skip') AND NEW.state='LEASED')
                EXECUTE FUNCTION damage_timer_claim();
            CREATE CONSTRAINT TRIGGER drift_claim AFTER UPDATE ON nd_timer
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
                WHEN (NEW.slot='c-drift' AND OLD.state='SCHEDULED' AND NEW.state='LEASED')
                EXECUTE FUNCTION damage_timer_claim();
        """)
        # The first statement raises before returning a key. Recovery must then
        # visit each locked candidate once, including the one that raises.
        for _ in range(4):
            expect(call("claim"), (503, b"TIMER_PAUSED"))
            expect(sql(snapshot), original)
            expect(sql("SELECT count(*) FROM leaked_claim;"), "0")
        expect(sql("SELECT a.last_value,b.is_called,c.is_called FROM claim_error a,claim_skip b,claim_drift c;"),
               "2|t|t")

        def fire(slot):
            claim = value("claim")
            expect(claim["owner"], owners[slot])
            expect(claim["version"], 1)
            expect(call("fire", claim), (200, b"FIRED"))
            expect(call("fire", claim), (409, b"FENCED"))
            expect(sql("SELECT token FROM fixture_timer_effect WHERE slot=:'slot';", slot=slot), claim["token"])

        fire("d-healthy")
        expect(sql(snapshot), original)
        expect(sql("SELECT count(*) FROM fixture_timer_effect;"), "1")
        sql("DROP TRIGGER fail_claim ON nd_timer; DROP TRIGGER drift_claim ON nd_timer;")
        for slot in slots[:3]:
            fire(slot)
        expect(call("claim"), (409, b"FENCED"))
        expect(sql("SELECT count(*) FROM nd_timer WHERE state='FIRED';"), "4")
        expect(sql("SELECT count(*) FROM fixture_timer_effect;"), "4")
        expect(sql("SELECT count(*) FROM leaked_claim;"), "0")
        print("DC-18 timer PASS: failed claims roll back, healthy and repaired timers each fire once")


def timer_waits(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("control"))
        install_target_timeout_checks(sql, "nd_timer", "fixture_timer_effect")
        auth = secrets.token_hex(32)
        _, port = start(stack, binary, "control", uri, auth)

        def call(op, body=""):
            return request(port, "/control/" + op, json.dumps(body) if isinstance(body, dict) else body, auth)

        def value(op, body=""):
            status, wire = call(op, body)
            expect(status, 200)
            return json.loads(wire)

        def state():
            return sql("SELECT state,version,token FROM nd_timer;")

        owner = value("schedule", value("recreate", "waiting"))
        sql("""
            CREATE TABLE fixture_timer_lifecycle(slot text PRIMARY KEY, state text, fires integer);
            INSERT INTO fixture_timer_lifecycle VALUES ('waiting','TERMINAL',0);
            CREATE SEQUENCE checkpoint_calls;
            CREATE FUNCTION delay_checkpoint() RETURNS trigger LANGUAGE plpgsql AS $$
            DECLARE cutoff timestamptz;
            BEGIN
                PERFORM nextval('checkpoint_calls');
                SELECT lease_until INTO STRICT cutoff FROM nd_timer WHERE slot=NEW.slot;
                PERFORM pg_sleep_until(cutoff+interval '1 millisecond');
                UPDATE nd_timer SET lease_until=clock_timestamp()+interval '1 minute' WHERE slot=NEW.slot;
                RETURN NEW;
            END $$;
            CREATE TRIGGER delay_checkpoint BEFORE UPDATE ON fixture_timer_lifecycle
                FOR EACH ROW EXECUTE FUNCTION delay_checkpoint();
        """)
        # Hold through the HTTP reply: a timeout is not an empty queue or a lost claim.
        with _hold_fixture_lock(sql, "LOCK TABLE nd_timer IN SHARE MODE; SELECT pg_backend_pid();", "claim write"):
            expect(call("claim"), (503, b"TIMER_PAUSED"))
            expect(state(), "SCHEDULED|0|")
        sql("""
            CREATE SEQUENCE skipped_updates;
            CREATE TABLE skipped_writes(slot text);
            CREATE FUNCTION skip_timer_update() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                PERFORM nextval('skipped_updates');
                INSERT INTO skipped_writes VALUES (NEW.slot);
                RETURN NULL;
            END $$;
        """)

        def skipped(op, n, body="", expected=(409, b"FENCED")):
            before = state()
            sql("""CREATE TRIGGER skip_timer BEFORE UPDATE ON nd_timer
                   FOR EACH ROW EXECUTE FUNCTION skip_timer_update();""")
            expect(call(op, body), expected)
            expect(sql("SELECT last_value,is_called FROM skipped_updates;"), f"{n}|t")
            expect(sql("SELECT count(*) FROM skipped_writes;"), "0")
            expect(state(), before)
            sql("DROP TRIGGER skip_timer ON nd_timer;")

        skipped("claim", 1, expected=(503, b"TIMER_PAUSED"))
        claim = value("claim")
        skipped("renew", 2, claim)
        skipped("abandon", 3, claim)
        leased = f"LEASED|{claim['version']}|{claim['token']}"
        with hold_table(sql, "timer_fire_gate"):
            expect(call("fire", claim), (503, b"TIMER_PAUSED"))
            expect(state(), leased)
            expect(sql("SELECT count(*) FROM fixture_timer_effect;"), "0")

        # A checkpoint that outlives the original lease cannot revive it in its transaction.
        sql("UPDATE nd_timer SET lease_until=clock_timestamp()+interval '1 second';")
        expect(call("guarded-fire", claim), (409, b"FENCED"))
        expect(sql("SELECT last_value,is_called FROM checkpoint_calls;"), "1|t")
        expect(state(), leased)
        expect(sql("SELECT lease_until<=clock_timestamp() FROM nd_timer;"), "t")
        replacement = value("claim")
        expect(replacement["version"], claim["version"] + 1)
        assert replacement["token"] != claim["token"]
        expect(call("guarded-fire", claim), (409, b"FENCED"))
        command = dict(id="cancel-waiting", owner=owner, reason="stop reclaimed timer")
        expect(value("command", command)["decision"], "APPLIED")
        expect(call("guarded-fire", replacement), (409, b"FENCED"))
        expect(sql("SELECT last_value FROM checkpoint_calls;"), "1")
        expect(sql("SELECT fires FROM fixture_timer_lifecycle;"), "0")
        expect(sql("SELECT count(*) FROM fixture_timer_effect;"), "0")
        expect(state(), f"CANCELLED|{replacement['version'] + 1}|")
        print("DC-05/DC-42/DC-49 timer PASS: bounded claim/fire waits, original cutoff, reclaim and cancellation")


def run(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("control"))
        auth = secrets.token_hex(32)
        worker, port = start(stack, binary, "control", uri, auth)

        def call(op, body="", at=None):
            return request(at or port, f"/control/{op}", json.dumps(body) if isinstance(body, dict) else body, auth)

        def value(op, body="", at=None):
            status, response = call(op, body, at)
            expect(status, 200)
            return json.loads(response)

        def expire(claim):
            sql("UPDATE nd_timer SET lease_until=clock_timestamp()-interval '1 second' WHERE token=:'token';", token=claim["token"])

        def timer_state(owner):
            return sql("SELECT state,version FROM nd_timer WHERE slot=:'slot' AND incarnation=:'inc' AND generation=:'gen';",
                       slot=owner["slot"], inc=owner["incarnation"], gen=owner["generation"])

        def disconnected(pending):
            try:
                pending.result(timeout=10)
            except (OSError, http.client.HTTPException):
                return
            raise AssertionError("uncommitted request returned a response")

        owner = value("schedule", value("recreate", "timer"))
        old = value("claim")
        renewed = value("renew", old)
        expect(renewed, dict(old, version=old["version"] + 1))
        expect(call("fire", old), (409, b"FENCED"))
        expect(call("abandon", old), (409, b"FENCED"))
        expire(renewed)
        reclaimed = value("claim")
        if reclaimed["token"] == renewed["token"]:
            raise AssertionError("reclaim reused the superseded token")
        expect(call("abandon", renewed), (409, b"FENCED"))
        expect(timer_state(owner), f"LEASED|{reclaimed['version']}")

        replacement = value("schedule", value("recreate", "timer"))
        expect(replacement["generation"], owner["generation"])
        if replacement["incarnation"] == owner["incarnation"]:
            raise AssertionError("recreated owner reused old incarnation")
        expect(call("fire", reclaimed), (409, b"FENCED"))
        expect(call("abandon", reclaimed), (409, b"FENCED"))
        expect(timer_state(owner).split("|")[0], "CANCELLED")
        claimed = value("claim")
        expect(claimed["owner"], replacement)
        with ThreadPoolExecutor(max_workers=1) as pool:
            with hold_table(sql, "timer_fire_gate") as blocked:
                pending = pool.submit(call, "fire", claimed, port)
                blocked(1)
                expect(timer_state(replacement), f"LEASED|{claimed['version']}")
                expect(sql("SELECT count(*) FROM fixture_timer_effect;"), "0")
                worker.kill()
                worker.wait(timeout=5)
                disconnected(pending)
        expect(sql("SELECT count(*) FROM fixture_timer_effect;"), "0")
        expect(timer_state(replacement), f"LEASED|{claimed['version']}")
        worker, port = start(stack, binary, "control", uri, auth)
        expire(claimed)
        current = value("claim")
        expect(call("fire", claimed), (409, b"FENCED"))
        expect(call("fire", current), (200, b"FIRED"))
        expect(call("fire", current), (409, b"FENCED"))
        expect(timer_state(replacement), f"FIRED|{current['version'] + 1}")
        expect(sql("SELECT slot,token,outcome FROM fixture_timer_effect;"), f"timer|{current['token']}|QUERY_UNKNOWN")

        expiring = value("schedule", value("recreate", "expiring-effect"))
        expiring_claim = value("claim")
        expect(expiring_claim["owner"], expiring)
        with ThreadPoolExecutor(max_workers=1) as pool:
            with hold_table(sql, "timer_fire_gate") as blocked:
                sql("UPDATE nd_timer SET lease_until=clock_timestamp()+interval '2 seconds' WHERE token=:'token';",
                    token=expiring_claim["token"])
                firing = pool.submit(call, "fire", expiring_claim)
                blocked(1)
                sql("SELECT pg_sleep_until(lease_until+interval '1 millisecond') FROM nd_timer WHERE token=:'token';",
                    token=expiring_claim["token"])
            expect(firing.result(timeout=8), (409, b"FENCED"))
        expect(timer_state(expiring), f"LEASED|{expiring_claim['version']}")
        expect(sql("SELECT count(*) FROM fixture_timer_effect WHERE slot='expiring-effect';"), "0")
        retry = value("claim")
        expect(retry["owner"], expiring)
        assert retry["token"] != expiring_claim["token"]
        expect(call("fire", retry), (200, b"FIRED"))
        expect(sql("SELECT token FROM fixture_timer_effect WHERE slot='expiring-effect';"), retry["token"])
        print("Timer effect expiry PASS: late fire rolls back and the original generation fires once under the new claim")

        # A management command and another first attempt wait on the same durable key.
        scheduled = value("schedule", replacement)
        queued = value("claim")
        cancel = dict(id="cancel-1", owner=scheduled, reason="operator requested cancellation")
        _, other = start(stack, binary, "control", uri, auth)
        # Both statements can report one affected row even if a trigger substituted the decision.
        sql("""
            CREATE FUNCTION substitute_decision() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN NEW.outcome='CONFLICT'; RETURN NEW; END $$;
            CREATE TRIGGER substitute_audit BEFORE INSERT ON nd_management_audit
                FOR EACH ROW EXECUTE FUNCTION substitute_decision();
        """)
        for paired in (False, True):
            if paired:
                sql("""
                    CREATE TRIGGER substitute_command BEFORE UPDATE ON nd_management_command
                        FOR EACH ROW EXECUTE FUNCTION substitute_decision();
                """)
            expect(call("command", cancel), (503, b"UNKNOWN"))
            expect(call("lookup", cancel, other), (404, b"UNKNOWN"))
            expect(timer_state(scheduled), f"LEASED|{queued['version']}")
            expect(sql("SELECT count(*) FROM nd_management_command;"), "0")
            expect(sql("SELECT count(*) FROM nd_management_audit;"), "0")
        sql("""
            DROP TRIGGER substitute_command ON nd_management_command;
            DROP TRIGGER substitute_audit ON nd_management_audit;
            DROP FUNCTION substitute_decision();
            CREATE SEQUENCE delayed_audit_attempt;
            CREATE FUNCTION replace_delayed_audit() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                PERFORM nextval('delayed_audit_attempt');
                UPDATE nd_management_audit SET outcome='CONFLICT' WHERE receipt_id=NEW.receipt_id;
                RETURN NULL;
            END $$;
            CREATE CONSTRAINT TRIGGER replace_delayed_audit AFTER INSERT ON nd_management_audit
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION replace_delayed_audit();
        """)
        expect(call("command", cancel), (503, b"UNKNOWN"))
        expect(sql("SELECT is_called FROM delayed_audit_attempt;"), "t")
        expect(sql("SELECT count(*) FROM nd_management_command;"), "0")
        expect(sql("SELECT count(*) FROM nd_management_audit;"), "0")
        expect(timer_state(scheduled), f"LEASED|{queued['version']}")
        sql("""
            DROP TRIGGER replace_delayed_audit ON nd_management_audit;
            DROP FUNCTION replace_delayed_audit();
            CREATE FUNCTION shift_audit_time() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                PERFORM nextval('delayed_audit_attempt');
                IF TG_WHEN='BEFORE' THEN
                    NEW.decided_at := NEW.decided_at + interval '1 second';
                    RETURN NEW;
                END IF;
                UPDATE nd_management_audit SET decided_at=decided_at + interval '1 second'
                    WHERE receipt_id=NEW.receipt_id;
                RETURN NULL;
            END $$;
        """)
        # A finite but substituted decision time must not survive a successful owner mutation.
        for attempt, timing, deferred in ((2, "TRIGGER shift_time BEFORE", ""),
                                          (3, "CONSTRAINT TRIGGER shift_time AFTER", "DEFERRABLE INITIALLY DEFERRED")):
            sql(f"CREATE {timing} INSERT ON nd_management_audit {deferred} FOR EACH ROW EXECUTE FUNCTION shift_audit_time();")
            expect(call("command", cancel), (503, b"UNKNOWN"))
            expect(sql("SELECT last_value FROM delayed_audit_attempt;"), str(attempt))
            expect(call("lookup", cancel, other), (404, b"UNKNOWN"))
            expect(call("receipt", cancel["id"], other), (404, b"UNKNOWN"))
            expect(sql("SELECT (SELECT count(*) FROM nd_management_command),count(*) FROM nd_management_audit;"), "0|0")
            expect(timer_state(scheduled), f"LEASED|{queued['version']}")
            sql("DROP TRIGGER shift_time ON nd_management_audit;")
        sql("""
            DROP FUNCTION shift_audit_time();
            DROP SEQUENCE delayed_audit_attempt;
            CREATE TABLE fixture_reservation_write(id text NOT NULL);
            CREATE SEQUENCE fixture_reservation_attempt;
            CREATE FUNCTION witness_reservation() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                PERFORM nextval('fixture_reservation_attempt');
                INSERT INTO fixture_reservation_write VALUES (NEW.command_id);
                RETURN NEW;
            END $$;
            CREATE TRIGGER witness_reservation BEFORE INSERT ON nd_management_command
                FOR EACH ROW EXECUTE FUNCTION witness_reservation();
        """)
        with ThreadPoolExecutor(max_workers=5) as pool:
            with hold_table(sql, "command_commit_gate") as blocked:
                first = pool.submit(call, "command", cancel, port)
                blocked(1)
                replay = pool.submit(call, "command", cancel, other)
                peer = pool.submit(call, "command", cancel, port)
                changed = pool.submit(call, "command", dict(cancel, reason="changed"), other)
                racing_fire = pool.submit(call, "fire", queued, other)
                blocked(5)
                expect(sql("SELECT last_value FROM fixture_reservation_attempt;"), "4")
                expect(call("lookup", cancel), (404, b"UNKNOWN"))
                expect(sql("SELECT count(*) FROM nd_management_command;"), "0")
                expect(timer_state(scheduled), f"LEASED|{queued['version']}")
            code, body = first.result()
            expect(code, 200)
            expect(replay.result(), (200, body))
            expect(peer.result(), (200, body))
            expect(changed.result(), (409, b"ID_CONFLICT"))
            expect(racing_fire.result(), (409, b"FENCED"))
        expect(json.loads(body)["decision"], "APPLIED")
        expect(call("receipt", cancel["id"], other), (200, body))
        expect(call("command", cancel, other), (200, body))
        with _hold_fixture_lock(sql, "LOCK TABLE nd_management_command IN SHARE MODE; SELECT pg_backend_pid();",
                                "committed replay cannot acquire an insert lock"):
            expect(call("command", cancel, other), (200, body))
            expect(call("command", dict(cancel, reason="different"), port), (409, b"ID_CONFLICT"))
        expect(sql("SELECT last_value FROM fixture_reservation_attempt;"), "4")
        expect(sql("SELECT id FROM fixture_reservation_write;"), cancel["id"])
        sql("""
            DROP TRIGGER witness_reservation ON nd_management_command;
            DROP FUNCTION witness_reservation();
            DROP SEQUENCE fixture_reservation_attempt;
            DROP TABLE fixture_reservation_write;
        """)
        expect(call("fire", queued), (409, b"FENCED"))
        expect(timer_state(scheduled).split("|")[0], "CANCELLED")
        expect(sql("SELECT count(*) FROM nd_management_audit;"), "1")

        missing = dict(cancel, id="missing-revoked-query")
        expect(call("receipt", missing["id"]), (404, b"UNKNOWN"))
        with ThreadPoolExecutor(max_workers=2) as pool:
            with _hold_fixture_lock(sql, "LOCK TABLE nd_management_command IN ACCESS EXCLUSIVE MODE; SELECT pg_backend_pid();",
                                    "command key receipt lookup") as blocked:
                pending = [pool.submit(call, "receipt", cmd["id"], other) for cmd in (cancel, missing)]
                blocked(2)
                sql("UPDATE fixture_operator SET allowed=false WHERE id='operator';")
            for future in pending:
                expect(future.result(timeout=8), (403, b"FORBIDDEN"))
        sql("UPDATE fixture_operator SET allowed=true WHERE id='operator';")
        with ThreadPoolExecutor(max_workers=4) as pool:
            with _hold_fixture_lock(sql, "LOCK TABLE nd_management_command IN ACCESS EXCLUSIVE MODE; SELECT pg_backend_pid();",
                                    "management receipt table") as blocked:
                checks = [pool.submit(call, op, command, other) for op, command in (
                    ("lookup", cancel), ("lookup", missing), ("command", cancel),
                    ("command", dict(cancel, reason="changed after revocation")),
                )]
                blocked(4)
                sql("UPDATE fixture_operator SET allowed=false WHERE id='operator';")
            for check in checks:
                expect(check.result(timeout=8), (403, b"FORBIDDEN"))
        sql("UPDATE fixture_operator SET allowed=true WHERE id='operator';")
        expect(call("lookup", cancel), (200, body))
        expect(call("lookup", missing), (404, b"UNKNOWN"))
        expect(call("command", dict(cancel, reason="changed after revocation")), (409, b"ID_CONFLICT"))
        expect(sql("SELECT count(*) FROM nd_management_audit;"), "1")

        # Persist a semantic conflict, lose its response, then recover the exact original outcome.
        conflict = dict(cancel, id="conflict-1")
        wire = json.dumps(conflict).encode()
        with socket.create_connection(("127.0.0.1", port), timeout=10) as conn:
            headers = (f"POST /control/command HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer {auth}\r\n"
                       f"Content-Length: {len(wire)}\r\nConnection: close\r\n\r\n").encode()
            conn.sendall(headers + wire)
            deadline = time.monotonic() + 7
            while sql("SELECT count(*) FROM nd_management_audit WHERE outcome='CONFLICT';") != "1":
                if time.monotonic() >= deadline:
                    raise AssertionError("conflict was not committed")
                time.sleep(.03)
            worker.kill()
            worker.wait(timeout=5)
        _, port = start(stack, binary, "control", uri, auth)
        expected = sql("SELECT receipt_id::text FROM nd_management_command WHERE command_id='conflict-1';")
        status, conflict_body = call("lookup", conflict)
        expect(status, 409)
        expect(json.loads(conflict_body), {"receiptId": expected, "decision": "CONFLICT"})
        expect(call("receipt", conflict["id"]), (409, conflict_body))
        expect(call("command", conflict), (409, conflict_body))
        expect(sql("SELECT count(*) FROM nd_management_audit;"), "2")
        expect(sql("SELECT count(*) FROM nd_management_command WHERE outcome IS NULL;"), "0")

        # Recovery advances only the expected owner, and an unread success must remain recoverable.
        owner_after_cancel = dict(scheduled, generation=scheduled["generation"] + 1)
        restore = dict(id="recover-1", owner=owner_after_cancel, reason="approved reschedule", action="recover")
        wire = json.dumps(restore).encode()
        with socket.create_connection(("127.0.0.1", port), timeout=10) as conn:
            headers = (f"POST /control/command HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer {auth}\r\n"
                       f"Content-Length: {len(wire)}\r\nConnection: close\r\n\r\n").encode()
            conn.sendall(headers + wire)
            deadline = time.monotonic() + 7
            while sql("SELECT outcome FROM nd_management_command WHERE command_id='recover-1';") != "APPLIED":
                if time.monotonic() >= deadline:
                    raise AssertionError("recovery was not committed")
                time.sleep(.03)
        _, port = start(stack, binary, "control", uri, auth)
        status, restored = call("lookup", restore)
        expect(status, 200)
        expect(json.loads(restored)["decision"], "APPLIED")
        expect(call("command", restore), (200, restored))
        expect(call("command", dict(restore, action="cancel")), (409, b"ID_CONFLICT"))
        expect(sql("SELECT count(*) FROM nd_timer WHERE state='SCHEDULED';"), "1")
        recovered_owner = dict(owner_after_cancel, generation=owner_after_cancel["generation"] + 1)
        for command_id, lock in (
            ("revoked-before-decision", "LOCK TABLE nd_management_command IN ACCESS EXCLUSIVE MODE; SELECT pg_backend_pid();"),
            ("revoked-after-decision", "SELECT pg_backend_pid() FROM command_commit_gate WHERE id=1 FOR UPDATE;"),
        ):
            revoked = dict(cancel, id=command_id, owner=recovered_owner)
            with ThreadPoolExecutor(max_workers=1) as pool:
                with _hold_fixture_lock(sql, lock, command_id) as blocked:
                    pending = pool.submit(call, "command", revoked, other)
                    blocked(1)
                    sql("UPDATE fixture_operator SET allowed=false;")
                expect(pending.result(timeout=8), (403, b"FORBIDDEN"))
            expect(timer_state(recovered_owner).split("|")[0], "SCHEDULED")
            expect(sql("SELECT count(*) FROM nd_management_audit;"), "3")
            sql("UPDATE fixture_operator SET allowed=true;")
            expect(call("lookup", revoked), (404, b"UNKNOWN"))
        sql("UPDATE fixture_operator SET allowed=false;")
        expect(call("lookup", cancel), (403, b"FORBIDDEN"))
        expect(call("command", conflict), (403, b"FORBIDDEN"))
        expect(sql("SELECT count(*) FROM nd_management_audit;"), "3")
        sql("UPDATE fixture_operator SET allowed=true;")
        resumed = call("command", revoked)
        expect(resumed[0], 200)
        expect(call("command", revoked), resumed)
        expect(timer_state(recovered_owner).split("|")[0], "CANCELLED")
        expect(sql("SELECT count(*) FROM nd_management_audit;"), "4")

        gate_owner = value("schedule", value("recreate", "command-gate"))
        gate_command = dict(id="gate-busy", owner=gate_owner, reason="release after timer gate")
        old_state = timer_state(gate_owner)
        # The command may reserve its key before admission. Only owner writes must never be attempted.
        sql("""
            CREATE SEQUENCE fixture_timer_command_owner_update;
            CREATE FUNCTION fixture_witness_timer_command() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                PERFORM nextval('fixture_timer_command_owner_update');
                RETURN NEW;
            END $$;
            CREATE TRIGGER fixture_timer_command_owner_update BEFORE UPDATE ON nd_timer_owner
            FOR EACH ROW WHEN (OLD.scope='fixture' AND OLD.slot='command-gate') EXECUTE FUNCTION fixture_witness_timer_command();
        """)

        def witness():
            return sql("SELECT last_value,is_called FROM fixture_timer_command_owner_update;")

        def command_counts():
            return sql("SELECT count(*),count(*) FILTER (WHERE outcome IS NULL) FROM nd_management_command;")

        # Also hold the owner row, so the new command must return without trying to lock it.
        exclusive = """
            DO $$ BEGIN PERFORM pg_advisory_xact_lock(hashtextextended('fixture',72669234)); END $$;
            SELECT pg_backend_pid() FROM nd_timer_owner
            WHERE scope='fixture' AND slot='command-gate' FOR UPDATE;
        """
        with _hold_fixture_lock(sql, exclusive, "timer command admission"):
            expect(call("command", gate_command, other), (503, b"TIMER_PAUSED"))
            expect(witness(), "1|f")
            expect(call("lookup", gate_command, other), (404, b"UNKNOWN"))
            expect(sql("SELECT count(*) FROM nd_management_command WHERE command_id='gate-busy';"), "0")
            expect(command_counts(), "4|0")
            expect(call("command", revoked, other), resumed)
            expect(call("command", conflict, other), (409, conflict_body))
            expect(call("command", dict(revoked, reason="changed under gate"), other), (409, b"ID_CONFLICT"))
            expect(timer_state(gate_owner), old_state)
            expect(command_counts(), "4|0")
            expect(sql("SELECT count(*) FROM nd_management_audit;"), "4")

        # V006 legacy data: a receipt without its matching audit is neither absent nor replayable.
        sql("CREATE TABLE fixture_saved_audit AS SELECT * FROM nd_management_audit;")
        for stamp in ("2025-01-02 03:04:05+00 BC", "10000-01-01 00:00:00+00", "-infinity", "infinity"):
            sql("UPDATE nd_management_audit SET decided_at=:'stamp';", stamp=stamp)
            for cmd in (revoked, conflict):
                for op in ("command", "lookup"):
                    expect(call(op, cmd, other), (503, b"UNKNOWN"))
                expect(call("receipt", cmd["id"], other), (503, b"UNKNOWN"))
        sql("""UPDATE nd_management_audit a SET decided_at=s.decided_at
               FROM fixture_saved_audit s WHERE s.receipt_id=a.receipt_id;""")
        migration = (ROOT / "neton-durable/sql/postgresql/V077__management_decision_integrity.sql").read_text()
        for mutation in ("DELETE FROM nd_management_audit",
                         "UPDATE nd_management_audit SET outcome=CASE outcome WHEN 'APPLIED' THEN 'CONFLICT' ELSE 'APPLIED' END"):
            sql(mutation)
            sql(f"""
                DO $probe$
                BEGIN
                    BEGIN
                        EXECUTE $ddl$ {migration} $ddl$;
                        RAISE EXCEPTION 'V077 accepted inconsistent history';
                    EXCEPTION WHEN SQLSTATE 'P0077' THEN NULL;
                    END;
                END $probe$;
            """)
            expect(sql("SELECT to_regprocedure('nd_keep_management_decision()') IS NULL;"), "t")
            for op in ("command", "lookup"):
                for cmd in (revoked, conflict, dict(revoked, reason="changed under gate")):
                    expect(call(op, cmd, other), (503, b"UNKNOWN"))
            for cmd in (revoked, conflict):
                expect(call("receipt", cmd["id"], other), (503, b"UNKNOWN"))
            expect(command_counts(), "4|0")
            expect(witness(), "1|f")
            sql("DELETE FROM nd_management_audit; INSERT INTO nd_management_audit SELECT * FROM fixture_saved_audit;")
        sql(migration)
        # The in-transaction readback succeeds; only COMMIT runs this forbidden V077 mutation.
        sql("""
            CREATE FUNCTION late_audit_mutation() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                DELETE FROM nd_management_audit WHERE receipt_id=NEW.receipt_id;
                RETURN NULL;
            END $$;
            CREATE CONSTRAINT TRIGGER late_audit_mutation AFTER INSERT ON nd_management_audit
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION late_audit_mutation();
        """)
        expect(call("command", gate_command, other), (503, b"UNKNOWN"))
        # nextval survives the rollback: one owner mutation attempted but none committed.
        expect(witness(), "1|t")
        expect(call("lookup", gate_command, other), (404, b"UNKNOWN"))
        expect(timer_state(gate_owner), old_state)
        expect(command_counts(), "4|0")
        expect(sql("SELECT count(*) FROM nd_management_audit;"), "4")
        sql("DROP TRIGGER late_audit_mutation ON nd_management_audit; DROP FUNCTION late_audit_mutation();")
        committed = call("command", gate_command, other)
        expect(committed[0], 200)
        gate_receipt = json.loads(committed[1])
        expect(gate_receipt["decision"], "APPLIED")
        expect(witness(), "2|t")
        cancelled_state = timer_state(gate_owner)
        expect(cancelled_state.split("|")[0], "CANCELLED")
        expect(sql("SELECT count(*) FROM nd_management_audit WHERE receipt_id=:'receipt';",
                   receipt=gate_receipt["receiptId"]), "1")
        with _hold_fixture_lock(sql, exclusive, "timer command replay"):
            expect(call("command", gate_command, other), committed)
            expect(call("lookup", gate_command, other), committed)
            expect(call("receipt", gate_command["id"], other), committed)
            expect(call("receipt", conflict["id"], other), (409, conflict_body))
            expect(call("receipt", missing["id"], other), (404, b"UNKNOWN"))
            sql("UPDATE fixture_operator SET allowed=false;")
            expect(call("command", gate_command, other), (403, b"FORBIDDEN"))
            expect(call("receipt", gate_command["id"], other), (403, b"FORBIDDEN"))
            sql("UPDATE fixture_operator SET allowed=true;")
            expect(witness(), "2|t")
            expect(timer_state(gate_owner), cancelled_state)
            expect(command_counts(), "5|0")
            expect(sql("SELECT count(*) FROM nd_management_audit;"), "5")
        verify_decisions(sql)
        with _hold_fixture_lock(sql, "LOCK TABLE nd_management_audit IN ACCESS EXCLUSIVE MODE; SELECT pg_backend_pid();",
                                "management audit read") as waiting, ThreadPoolExecutor(4) as readers:
            results = [readers.submit(call, "lookup", command, other) for command in (gate_command, missing)]
            results.extend(readers.submit(call, "command", command, port) for command in
                           (gate_command, dict(gate_command, reason="different")))
            waiting(4)
            for pending in results:
                expect(pending.result(timeout=3), (503, b"UNKNOWN"))
        expect(call("lookup", gate_command, other), committed)
        expect(call("command", gate_command, port), committed)
        expect(call("command", dict(gate_command, reason="different"), port), (409, b"ID_CONFLICT"))
        expect(call("lookup", missing, other), (404, b"UNKNOWN"))
        expect(command_counts(), "5|0")
        expect(witness(), "2|t")
        changed = dict(gate_command, reason="different")
        expect(call("lookup", changed, other), (409, b"ID_CONFLICT"))
        # Wait until all readers have passed the first history check. Publish
        # retirement before releasing the audit lock, without relying on sleeps.
        move = json.dumps(dict(scope="fixture", id="command-retire", source="a", target="b",
                               includeCommands=True))
        with ThreadPoolExecutor(3) as readers:
            with _hold_fixture_lock(sql, "LOCK TABLE nd_management_audit IN ACCESS EXCLUSIVE MODE; SELECT pg_backend_pid();",
                                    "command lookup retirement") as waiting:
                results = [readers.submit(call, "lookup", command, other) for command in
                           (gate_command, missing, changed)]
                waiting(3)
                sql("""INSERT INTO nd_timer_cutover(scope,plan,phase,receipt_id,snapshot,digest)
                       VALUES ('fixture',:'move','RETIRED',gen_random_uuid(),'{}',repeat('a',64));""", move=move)
            for pending in results:
                expect(pending.result(timeout=3), (503, b"UNKNOWN"))
        expect(command_counts(), "5|0")
        expect(witness(), "2|t")
        print("DC-31 retired command history PASS: existing, absent and conflicting lookups all lose authority")
        print("DC-31/DC-36/DC-42 management integrity PASS: immutable decisions and bounded audit lookup")
        print("DC-31/DC-42 PASS: audit time substitution rolls back; committed replay needs no insert lock or trigger")
        print("DC-42/DC-54 timer command PASS: pause rolls back key reservation without an owner write; existing receipt replays under gate")
        print("DC-36 authorization PASS: revocation rolls back the action and audit; a newly authorized retry commits once")
        print("DC-31/DC-36 PASS: first-command concurrency, one audit, durable conflict replay and reauthorization")
        print("DC-32/DC-37 PASS: owner fence, renewal, reclaim and generation reuse; rollback before fire commit and restart")


def archive_owner(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("control"))
        auth = secrets.token_hex(32)
        sql("""CREATE TABLE fixture_timer_lifecycle (slot text PRIMARY KEY,state text NOT NULL,
                   archives integer NOT NULL DEFAULT 0, fires integer NOT NULL DEFAULT 0);
               INSERT INTO fixture_timer_lifecycle VALUES ('archive','ACTIVE');""")
        proc, first = start(stack, binary, "control", uri, auth)
        _, second = start(stack, binary, "control", uri, auth)

        def call(port, operation, body=""):
            return request(port, f"/control/{operation}", json.dumps(body) if isinstance(body, dict) else body, auth)

        def value(port, operation, body=""):
            status, wire = call(port, operation, body)
            expect(status, 200)
            return json.loads(wire)

        def state():
            return sql("SELECT l.state,t.state FROM fixture_timer_lifecycle l JOIN nd_timer t USING(slot) WHERE t.incarnation=:'id';",
                       id=owner["incarnation"])

        owner = value(first, "schedule", value(first, "recreate", "archive"))
        claim = value(first, "claim")
        expect(call(first, "archive", owner), (409, b"FENCED"))
        expect(call(second, "guarded-fire", claim), (409, b"FENCED"))
        expect(sql("SELECT archives,fires FROM fixture_timer_lifecycle;"), "0|0")
        expect(state(), "ACTIVE|LEASED")
        sql("UPDATE fixture_timer_lifecycle SET state='TERMINAL';")

        with ThreadPoolExecutor(1) as workers:
            with hold_table(sql, "command_commit_gate") as blocked:
                archive = workers.submit(call, first, "archive", owner)
                blocked(1)
                expect(state(), "TERMINAL|LEASED")
                proc.kill()
                proc.wait(timeout=5)
                try:
                    archive.result(timeout=5)
                except (ConnectionResetError, http.client.RemoteDisconnected):
                    pass
                else:
                    raise AssertionError("terminated archive request returned a response")

        expect(state(), "TERMINAL|LEASED")
        stale = claim
        claim = value(second, "renew", claim)
        expect(call(second, "guarded-fire", stale), (409, b"FENCED"))
        expect(sql("SELECT archives,fires FROM fixture_timer_lifecycle;"), "0|0")
        _, first = start(stack, binary, "control", uri, auth)
        with ThreadPoolExecutor(3) as workers:
            with hold_table(sql, "command_commit_gate") as blocked:
                archive = workers.submit(call, first, "archive", owner)
                blocked(1)
                firing = workers.submit(call, second, "fire", claim)
                scheduling = workers.submit(call, second, "schedule", owner)
                blocked(3)
                expect(state(), "TERMINAL|LEASED")
            expect(archive.result(), (200, b"ARCHIVED"))
            expect(firing.result(), (409, b"FENCED"))
            expect(scheduling.result(), (409, b"FENCED"))

        expect(state(), "ARCHIVED|CANCELLED")
        expect(call(second, "archive", owner), (409, b"FENCED"))
        expect(call(second, "claim"), (409, b"FENCED"))
        expect(sql("SELECT count(*) FROM fixture_timer_effect;"), "0")

        renewed = value(second, "schedule", value(second, "restore-owner", "archive"))
        expect(renewed["generation"], owner["generation"])
        assert renewed["incarnation"] != owner["incarnation"]
        expect(call(second, "fire", claim), (409, b"FENCED"))
        current = value(second, "claim")
        sql("UPDATE fixture_timer_lifecycle SET state='TERMINAL' WHERE slot='archive';")
        expect(call(first, "archive", owner), (409, b"FENCED"))
        expect(call(first, "guarded-fire", claim), (409, b"FENCED"))
        expect(sql("SELECT archives,fires FROM fixture_timer_lifecycle;"), "1|0")
        with ThreadPoolExecutor(2) as workers:
            with hold_table(sql, "timer_fire_gate") as blocked:
                fire = workers.submit(call, second, "guarded-fire", current)
                blocked(1)
                archive = workers.submit(call, first, "archive", renewed)
                blocked(2)
                expect(sql("SELECT count(*) FROM fixture_timer_effect;"), "0")
                expect(sql("SELECT archives,fires FROM fixture_timer_lifecycle;"), "1|0")
            expect(fire.result(), (200, b"FIRED"))
            expect(archive.result(), (200, b"ARCHIVED"))
        expect(call(second, "fire", current), (409, b"FENCED"))
        expect(call(second, "guarded-fire", current), (409, b"FENCED"))
        expect(sql("SELECT archives,fires FROM fixture_timer_lifecycle;"), "2|1")
        print("DC-54 timer guard PASS: rejected checkpoints roll back; only accepted fires and archives commit")
        expect(sql("SELECT count(*) FROM fixture_timer_effect;"), "1")
        expect(state(), "ARCHIVED|CANCELLED")
        expect(sql("SELECT state FROM nd_timer WHERE incarnation=:'id';", id=renewed["incarnation"]), "FIRED")
        print("DC-12/DC-28 timer owner PASS: active archive denied, crash rolls back, committed archive fences queued and recreated-owner stale work")


def timer_owner_recreate(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("control"))
        auth = secrets.token_hex(32)
        sql("""
            CREATE TABLE fixture_timer_lifecycle(slot text PRIMARY KEY,state text NOT NULL);
            INSERT INTO fixture_timer_lifecycle VALUES ('race','ARCHIVED');
            CREATE SEQUENCE owner_insert_attempt;
            CREATE TABLE owner_insert_effect(attempt bigint NOT NULL);
            CREATE FUNCTION witness_owner_insert() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                IF TG_WHEN='BEFORE' THEN
                    INSERT INTO owner_insert_effect VALUES (nextval('owner_insert_attempt'));
                ELSE
                    PERFORM id FROM timer_fire_gate WHERE id=1 FOR UPDATE;
                END IF;
                RETURN NULL;
            END $$;
            CREATE TRIGGER owner_attempt BEFORE INSERT ON nd_timer_owner
                FOR EACH STATEMENT EXECUTE FUNCTION witness_owner_insert();
            CREATE TRIGGER hold_winner AFTER INSERT ON nd_timer_owner
                FOR EACH ROW EXECUTE FUNCTION witness_owner_insert();
        """)
        _, first = start(stack, binary, "control", uri, auth)
        _, second = start(stack, binary, "control", uri, auth)

        def value(port, op, body="race"):
            status, raw = request(port, "/control/" + op, body, auth)
            expect(status, 200)
            return json.loads(raw)

        attempts = "SELECT last_value,is_called FROM owner_insert_attempt;"
        effects = "SELECT attempt FROM owner_insert_effect;"
        current = "SELECT incarnation,generation FROM nd_timer_owner WHERE scope='fixture' AND slot='race';"
        with ThreadPoolExecutor(2) as pool:
            with hold_table(sql, "timer_fire_gate") as blocked:
                creating = pool.submit(value, first, "recreate")
                blocked(1)
                # The first INSERT owns the unique key but is invisible to the second SELECT FOR UPDATE.
                restoring = pool.submit(value, second, "restore-owner")
                blocked(2)
                expect(sql(attempts), "2|t")
                expect(sql(effects), "")
            initial = creating.result()
            restored = restoring.result()
        expect(initial["generation"], 0)
        expect(restored["generation"], 0)
        expect(initial["incarnation"] != restored["incarnation"], True)
        expect(sql(current), f"{restored['incarnation']}|0")
        expect(sql("SELECT state FROM fixture_timer_lifecycle;"), "ACTIVE")
        expect(sql(effects), "1")

        scheduled = value(first, "schedule", json.dumps(restored))
        expect(scheduled, dict(restored, generation=1))
        fresh = value(second, "recreate")
        expect(fresh["generation"], 0)
        expect(fresh["incarnation"] not in (initial["incarnation"], restored["incarnation"]), True)
        expect(sql(current), f"{fresh['incarnation']}|0")
        expect(sql("SELECT incarnation,generation,state FROM nd_timer;"), f"{restored['incarnation']}|1|CANCELLED")
        expect(sql(attempts), "2|t")
        expect(sql(effects), "1")
        print("Timer owner PASS: losing INSERT leaves no effect; existing owner rotates without another INSERT")


def prepared_timer(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("control"))
        auth = secrets.token_hex(32)
        sql("""
            CREATE TABLE fixture_timer_bridge_owner (slot text PRIMARY KEY, writes integer NOT NULL);
            INSERT INTO fixture_timer_bridge_owner VALUES ('prepared-timer',0);
            CREATE SEQUENCE fixture_timer_bridge_entered;
            CREATE SEQUENCE fixture_timer_bridge_stale_caught;
        """)
        worker, port = start(stack, binary, "control", uri, auth)

        def call(op, body):
            return request(port, f"/control/{op}", json.dumps(body) if isinstance(body, dict) else body, auth)

        def mutation(mode, owner):
            return call("prepared-timer", dict(owner=owner, mode=mode))

        def state():
            return sql("""
                SELECT b.writes,o.incarnation,o.generation,
                    (SELECT count(*) FROM nd_timer t WHERE t.scope=o.scope AND t.slot=o.slot)
                FROM fixture_timer_bridge_owner b JOIN nd_timer_owner o USING(slot)
                WHERE o.scope='fixture' AND b.slot='prepared-timer';
            """)

        status, raw = call("recreate", "prepared-timer")
        expect(status, 200)
        owner = json.loads(raw)
        unchanged = f"0|{owner['incarnation']}|{owner['generation']}|0"
        expect(state(), unchanged)

        # Hold the exact exclusive scope gate that conflicts with the prepared admission.
        # nextval is not rolled back, so the sequence proves the block never reached its owner UPDATE.
        with _hold_fixture_lock(
            sql, "SELECT pg_backend_pid() FROM pg_advisory_xact_lock(hashtextextended('fixture',72669234));",
            "prepared timer scope",
        ):
            expect(mutation("commit", owner), (503, b"TIMER_PAUSED"))
            expect(sql("SELECT is_called FROM fixture_timer_bridge_entered;"), "f")
            expect(state(), unchanged)

        expect(mutation("unprepared", owner), (409, b"BAD_SCOPE"))
        for action in ("recreate", "schedule", "cancel", "retire"):
            expect(mutation("plain-" + action, owner), (409, b"BAD_SCOPE"))
            expect(sql("SELECT is_called FROM fixture_timer_bridge_entered;"), "f")
            expect(state(), unchanged)
        expect(mutation("escaped", owner), (409, b"BAD_SCOPE"))
        expect(mutation("foreign", owner), (409, b"BAD_SCOPE"))
        expect(mutation("child", owner), (409, b"BAD_SCOPE"))
        expect(sql("SELECT is_called FROM fixture_timer_bridge_entered;"), "f")
        expect(state(), unchanged)

        expect(mutation("rollback", owner), (409, b"ROLLBACK"))
        expect(sql("SELECT last_value,is_called FROM fixture_timer_bridge_entered;"), "1|t")
        expect(state(), unchanged)
        expect(mutation("catch-stale", owner), (409, b"ROLLBACK_ONLY"))
        expect(sql("SELECT last_value FROM fixture_timer_bridge_entered;"), "2")
        expect(sql("SELECT last_value,is_called FROM fixture_timer_bridge_stale_caught;"), "1|t")
        expect(state(), unchanged)

        # Sequences distinguish a real schedule rolled back before deferred flush
        # from early rejection or a rollback after running deferred triggers.
        sql("""
            CREATE SEQUENCE fixture_timer_inserted;
            CREATE SEQUENCE fixture_timer_deferred;
            CREATE SEQUENCE fixture_timer_foreign_caught;
            CREATE SEQUENCE fixture_timer_escaped_caught;
            CREATE FUNCTION fixture_timer_witness() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                PERFORM nextval(TG_ARGV[0]::regclass);
                RETURN NULL;
            END $$;
            CREATE TRIGGER fixture_timer_inserted AFTER INSERT ON nd_timer
                FOR EACH ROW WHEN (NEW.scope='fixture' AND NEW.slot='prepared-timer')
                EXECUTE FUNCTION fixture_timer_witness('fixture_timer_inserted');
            CREATE CONSTRAINT TRIGGER fixture_timer_deferred AFTER INSERT ON nd_timer
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.scope='fixture' AND NEW.slot='prepared-timer')
                EXECUTE FUNCTION fixture_timer_witness('fixture_timer_deferred');
        """)
        expect(mutation("unfinished-child", owner), (409, b"UNFINISHED_CHILD"))
        expect(sql("SELECT last_value FROM fixture_timer_bridge_entered;"), "3")
        expect(sql("SELECT last_value,is_called FROM fixture_timer_inserted;"), "1|t")
        expect(sql("SELECT is_called FROM fixture_timer_deferred;"), "f")
        expect(state(), unchanged)

        for n, mode in enumerate(("catch-foreign-cancel", "catch-foreign-join"), 1):
            expect(mutation(mode, owner), (409, b"ROLLBACK_ONLY"))
            expect(sql("SELECT last_value FROM fixture_timer_bridge_entered;"), str(3 + n))
            expect(sql("SELECT last_value FROM fixture_timer_inserted;"), str(1 + n))
            expect(sql("SELECT last_value,is_called FROM fixture_timer_foreign_caught;"), f"{n}|t")
            expect(sql("SELECT is_called FROM fixture_timer_deferred;"), "f")
            expect(state(), unchanged)

        expect(mutation("catch-escaped", owner), (409, b"ROLLBACK_ONLY"))
        expect(sql("SELECT last_value FROM fixture_timer_bridge_entered;"), "6")
        expect(sql("SELECT last_value,is_called FROM fixture_timer_inserted;"), "4|t")
        expect(sql("SELECT last_value,is_called FROM fixture_timer_escaped_caught;"), "1|t")
        expect(sql("SELECT is_called FROM fixture_timer_deferred;"), "f")
        expect(state(), unchanged)

        def committed(mode, previous):
            status, raw = mutation(mode, previous)
            expect(status, 200)
            reply = json.loads(raw)
            expect(reply["joined"], reply["outer"])
            assert reply["outer"]["pid"] > 0 and int(reply["outer"]["xid"]) > 0, reply
            advanced = dict(previous, generation=previous["generation"] + 1)
            expect(reply["owner"], advanced)
            return advanced

        scheduled = committed("commit", owner)
        expect(state(), f"1|{owner['incarnation']}|{scheduled['generation']}|1")
        expect(sql("SELECT last_value FROM fixture_timer_inserted;"), "5")
        expect(sql("SELECT last_value,is_called FROM fixture_timer_deferred;"), "1|t")
        sql("""
            DROP TRIGGER fixture_timer_inserted ON nd_timer;
            DROP TRIGGER fixture_timer_deferred ON nd_timer;
            DROP FUNCTION fixture_timer_witness();
            DROP SEQUENCE fixture_timer_inserted,fixture_timer_deferred,fixture_timer_foreign_caught;
            DROP SEQUENCE fixture_timer_escaped_caught;
        """)
        timer = """
            SELECT state,due_ms FROM nd_timer WHERE scope='fixture' AND slot='prepared-timer' AND generation=:'generation';
        """
        expect(sql(timer, generation=scheduled["generation"]), "SCHEDULED|9223372036854775807")
        cancelled = committed("cancel", scheduled)
        expect(state(), f"2|{owner['incarnation']}|{cancelled['generation']}|1")
        expect(sql(timer, generation=scheduled["generation"]), "CANCELLED|9223372036854775807")
        status, raw = mutation("recreate", cancelled)
        expect(status, 200)
        recreated = json.loads(raw)["owner"]
        expect(recreated["generation"], 0)
        assert recreated["incarnation"] != cancelled["incarnation"]
        expect(state(), f"3|{recreated['incarnation']}|0|1")
        status, raw = mutation("retire", recreated)
        expect(status, 200)
        retired = json.loads(raw)["owner"]
        expect(retired["generation"], 0)
        assert retired["incarnation"] != recreated["incarnation"]
        expect(state(), f"14|{retired['incarnation']}|0|1")
        print("DC-42/DC-54 timer bridge PASS: admission before owner SQL, nested JOIN, atomic rollback and stale rollback-only")

        status, raw = call("schedule", retired)
        expect(status, 200)
        current = json.loads(raw)
        status, raw = call("claim", "")
        expect(status, 200)
        claim = json.loads(raw)
        expect(claim["owner"], current)
        sql("""
            CREATE FUNCTION hold_next_timer() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN PERFORM 1 FROM timer_fire_gate WHERE id=1 FOR UPDATE; RETURN NEW; END $$;
            CREATE TRIGGER hold_next_timer AFTER INSERT ON nd_timer FOR EACH ROW EXECUTE FUNCTION hold_next_timer();
        """)
        with ThreadPoolExecutor(max_workers=1) as pool:
            with hold_table(sql, "timer_fire_gate") as blocked:
                pending = pool.submit(call, "cycle", claim)
                blocked(1)
                expect(state(), f"14|{retired['incarnation']}|1|2")
                worker.kill()
                worker.wait(timeout=5)
                try:
                    pending.result(timeout=10)
                except (OSError, http.client.HTTPException):
                    pass
                else:
                    raise AssertionError("interrupted cycle returned a response")
        _, port = start(stack, binary, "control", uri, auth)
        expect(state(), f"14|{retired['incarnation']}|1|2")
        sql("""
            CREATE OR REPLACE FUNCTION hold_next_timer() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                UPDATE nd_timer SET lease_until=clock_timestamp()-interval '1 second'
                WHERE scope=NEW.scope AND slot=NEW.slot AND incarnation=NEW.incarnation
                  AND generation=NEW.generation-1 AND state='LEASED';
                RETURN NEW;
            END $$;
        """)
        expect(call("cycle", claim), (409, b"FENCED"))
        sql("DROP TRIGGER hold_next_timer ON nd_timer;")
        expect(state(), f"14|{retired['incarnation']}|1|2")
        expect(sql("SELECT state,token,version FROM nd_timer WHERE incarnation=:'id';",
                   id=retired["incarnation"]), f"LEASED|{claim['token']}|{claim['version']}")
        sql("""
            CREATE SEQUENCE crossed_timer_cutoff;
            CREATE FUNCTION delay_timer_settlement() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                PERFORM pg_sleep_until(OLD.lease_until + interval '10 milliseconds');
                PERFORM nextval('crossed_timer_cutoff');
                RETURN NEW;
            END $$;
            CREATE TRIGGER delay_timer_settlement AFTER UPDATE ON nd_timer FOR EACH ROW
                WHEN (OLD.state='LEASED' AND OLD.lease_until>clock_timestamp() AND NEW.version<>OLD.version)
                EXECUTE FUNCTION delay_timer_settlement();
        """)
        for index, action in enumerate(("renew", "abandon", "fire", "cycle"), 1):
            sql("UPDATE nd_timer SET lease_until=clock_timestamp()+interval '1 second' WHERE token=:'token';",
                token=claim["token"])
            expect(call(action, claim), (409, b"FENCED"))
            expect(sql("SELECT last_value,is_called FROM crossed_timer_cutoff;"), f"{index}|t")
            expect(sql("SELECT state,token,version,lease_until<=clock_timestamp() FROM nd_timer WHERE incarnation=:'id';",
                       id=retired["incarnation"]), f"LEASED|{claim['token']}|{claim['version']}|t")
            expect(state(), f"14|{retired['incarnation']}|1|2")
            expect(sql("SELECT count(*) FROM fixture_timer_effect;"), "0")
            status, raw = call("claim", "")
            expect(status, 200)
            successor = json.loads(raw)
            expect(successor["owner"], current)
            assert successor["token"] != claim["token"]
            expect(call(action, claim), (409, b"FENCED"))
            claim = successor
        sql("DROP TRIGGER delay_timer_settlement ON nd_timer;")
        print("DC-32 timer lease PASS: late renewal, release, fire and cycle all rolled back")
        status, raw = call("cycle", claim)
        expect(status, 200)
        expect(json.loads(raw), dict(current, generation=2))
        expect(call("cycle", claim), (409, b"FENCED"))
        expect(state(), f"15|{retired['incarnation']}|2|3")
        expect(sql("SELECT generation,state,due_ms FROM nd_timer WHERE incarnation=:'id' ORDER BY generation;",
                   id=retired["incarnation"]), "1|FIRED|0\n2|SCHEDULED|9223372036854775807")
        print("DC-32 timer cycle PASS: interrupted successor rolls back; original claim commits exactly one effect")


def timer_plain_join(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("control"))
        auth = secrets.token_hex(32)
        _, port = start(stack, binary, "control", uri, auth)
        status, raw = request(port, "/control/recreate", "plain-join", auth)
        expect(status, 200)
        owner = json.loads(raw)
        sql("""
            CREATE TABLE fixture_plain_join(slot text PRIMARY KEY);
            CREATE SEQUENCE fixture_plain_caught;
            CREATE SEQUENCE fixture_plain_insert;
            CREATE SEQUENCE fixture_plain_flush;
            CREATE FUNCTION witness_plain_join() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN PERFORM nextval(TG_ARGV[0]::regclass); RETURN NULL; END $$;
            CREATE TRIGGER plain_insert AFTER INSERT ON nd_timer
                FOR EACH ROW EXECUTE FUNCTION witness_plain_join('fixture_plain_insert');
            CREATE CONSTRAINT TRIGGER plain_flush AFTER INSERT ON nd_timer
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION witness_plain_join('fixture_plain_flush');
        """)
        state = """
            SELECT incarnation,generation,(SELECT count(*) FROM nd_timer),(SELECT count(*) FROM fixture_plain_join)
            FROM nd_timer_owner WHERE scope='fixture' AND slot='plain-join';
        """
        witnesses = """
            SELECT i.last_value,i.is_called,c.last_value,c.is_called,d.last_value,d.is_called
            FROM fixture_plain_insert i,fixture_plain_caught c,fixture_plain_flush d;
        """
        reply = request(port, "/control/caught-plain-join", raw, auth)
        expect((reply, sql(witnesses), sql(state)),
               ((409, b"ROLLBACK_ONLY"), "1|t|1|t|1|f", f"{owner['incarnation']}|{owner['generation']}|0|0"))

        status, scheduled = request(port, "/control/schedule", raw, auth)
        expect(status, 200)
        expect(json.loads(scheduled), dict(owner, generation=owner["generation"] + 1))
        expect(sql(state), f"{owner['incarnation']}|{owner['generation'] + 1}|1|0")
        expect(sql(witnesses), "2|t|1|t|1|t")
        print("DC-54 timer PASS: caught plain JOIN aborts before deferred flush; original owner schedules once")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    group = parser.add_mutually_exclusive_group()
    group.add_argument("--prepared-timer-only", action="store_true")
    group.add_argument("--timer-command-only", action="store_true")
    args = parser.parse_args()
    binary = args.binary.resolve(strict=True)
    if not args.prepared_timer_only:
        command_commit_fence(binary)
        timer_claim_fairness(binary)
        timer_waits(binary)
        timer_integrity(binary)
        timer_integrity(binary, deferred=True)
        run(binary)
    if not (args.prepared_timer_only or args.timer_command_only):
        archive_owner(binary)
    if not args.timer_command_only:
        timer_owner_recreate(binary)
        prepared_timer(binary)
        timer_plain_join(binary)
