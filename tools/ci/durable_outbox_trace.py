"""N12-05: persistent keyed Outbox trace across retry and worker process death."""
import argparse
import http.client
import json
import queue
import re
import secrets
import threading
import time
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from durable_dc03 import database, expect, start, stop
from durable_outbox_copy import wait_for
from saga_recovery_capacity import process_log


TRACE = "4bf92f3577b34da6a3ce929d0e0e4736"
OTHER = "6ef92f3577b34da6a3ce929d0e0e4737"
PARENT = "00f067aa0ba902b7"
RAW = "not-for-delivery"
WIRE = re.compile(r"00-([0-9a-f]{32})-([0-9a-f]{16})-00")


def post(port, path, wire, token, headers=None):
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=10)
    try:
        conn.request("POST", path, wire, {"Content-Type": "application/json",
                     "Authorization": "Bearer " + token, **(headers or {})})
        response = conn.getresponse()
        return response.status, response.read()
    finally:
        conn.close()


def run(binary):
    with ExitStack() as stack:
        token = secrets.token_hex(32)
        sender_uri, sender_sql = stack.enter_context(database("outbox"))
        receiver_uri, receiver_sql = stack.enter_context(database("receiver"))
        sender_sql("""
            CREATE TABLE trace_fixture_sender_attempt (
                seq bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                trace_id text NOT NULL, span_id text NOT NULL, parent_span_id text NOT NULL
            );
        """)
        receiver_sql("""
            CREATE TABLE trace_fixture_attempt (
                seq bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                message_id text NOT NULL, trace_id text NOT NULL, parent_span_id text,
                receipt_id text NOT NULL
            );
        """)
        _, receiver_port = start(stack, binary, "receiver", receiver_uri, token, trace={"FIXTURE": "1"})
        observations = queue.Queue()
        release_dropped_ack = threading.Event()
        held_attempts = {2: release_dropped_ack, 7: threading.Event(), 9: threading.Event(), 11: threading.Event()}
        count_lock = threading.Lock()
        count = 0
        reject_attempts = {1}
        release_valid_ack = threading.Event()
        stack.callback(release_valid_ack.set)
        held_valid_attempt = None

        class Relay(BaseHTTPRequestHandler):
            def log_message(self, *_args):
                pass

            def do_POST(self):
                nonlocal count
                try:
                    expect(self.path, "/trace-receive")
                    expect(self.headers["Authorization"], "Bearer " + token)
                    expect(self.headers["tracestate"], None)
                    expect(self.headers["baggage"], None)
                    raw = self.rfile.read(int(self.headers["Content-Length"]))
                    assert RAW.encode() not in raw and b"trace" not in raw
                    trace = self.headers["traceparent"]
                    with count_lock:
                        count += 1
                        attempt = count
                    if attempt in reject_attempts:
                        # Definite failure, before the receiver executes.
                        self.send_response(503)
                        self.send_header("Content-Length", "0")
                        self.end_headers()
                        observations.put((attempt, raw, trace, None))
                        return
                    status, ack = post(receiver_port, self.path, raw, token,
                                       {"traceparent": trace} if trace else None)
                    expect(status, 200)
                    observations.put((attempt, raw, trace, json.loads(ack)["receiptId"]))
                    if attempt == held_valid_attempt and not release_valid_ack.wait(18):
                        raise AssertionError("valid ACK was not released")
                    if attempt in held_attempts:
                        # The peer already committed; keep the connection open without a response.
                        if not held_attempts[attempt].wait(18):
                            raise AssertionError(f"held receipt {attempt} was not released")
                        self.close_connection = True
                        return
                    if attempt == 5:
                        incorrect = json.loads(ack)
                        incorrect["identity"]["target"] = "wrong-target"
                        ack = json.dumps(incorrect, separators=(",", ":")).encode()
                    self.send_response(200)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(ack)))
                    self.end_headers()
                    self.wfile.write(ack)
                except Exception as error:
                    observations.put(error)
                    self.close_connection = True

        relay = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Relay))
        thread = threading.Thread(target=relay.serve_forever, daemon=True)
        thread.start()
        stack.callback(thread.join)
        stack.callback(relay.shutdown)
        for gate in held_attempts.values():
            stack.callback(gate.set)

        def sender(propagate, fail_observer=False, allow_stop=False, client_timeout=False, legacy=False):
            return start(stack, binary, "outbox", sender_uri, token, trace={
                "FIXTURE": "1", "PROPAGATE": str(int(propagate)),
                "FAIL_OBSERVER": str(int(fail_observer)),
                "ALLOW_STOP": str(int(allow_stop)),
                "LEGACY": str(int(legacy)),
                "PEER": f"http://127.0.0.1:{relay.server_port}/trace-receive",
            } | ({"HTTP_TIMEOUT_MS": "2000"} if client_timeout else {}))

        def submit(port, payload, trace):
            status, body = post(port, "/trace-submit", payload, token, {
                "traceparent": f"00-{trace}-{PARENT}-01", "baggage": "sensitive=" + RAW, "tracestate": "vendor=" + RAW,
            })
            expect(status, 200)
            return body.decode().strip('"').split("/")

        def observed(index):
            value = observations.get(timeout=15)
            if isinstance(value, Exception):
                raise value
            expect(value[0], index)
            return value[1:]

        def trace_span(header):
            match = WIRE.fullmatch(header or "")
            assert match, f"invalid traceparent: {header!r}"
            expect(match[1], TRACE)
            assert match[2] not in (PARENT, "0" * 16)
            return match[2]

        def attempt_logs(process):
            return [(outcome, trace, span) for outcome, _, trace, span in re.findall(
                r"^OUTBOX_ATTEMPT_END (\w+) (\d+) (\S+) (\S+)$", process_log(process.pid), re.MULTILINE)]

        def delivery_spans(process, operation, expected, *, in_flight=False):
            stored = sender_sql("""
                SELECT delivery_trace_id,delivery_parent_span_id FROM nd_outbox WHERE operation_id=:'op';
            """, op=operation)
            log = process_log(process.pid)
            entries = re.findall(r"^OUTBOX_DELIVERY_BEGIN (\S+) (\S+) (\S+)$", log, re.MULTILINE)
            expect(len(entries), expected)
            spans = []
            for trace, span, parent in entries:
                expect(f"{trace}|{parent}", stored)
                assert re.fullmatch(r"[0-9a-f]{16}", span) and span not in ("0" * 16, parent, PARENT)
                spans.append(span)
            restored = re.findall(r"^OUTBOX_DELIVERY_RESTORED (\S+)$", log, re.MULTILINE)
            expect(restored, spans[:-1] if in_flight else spans)
            return spans

        def delivered(operation, attempts, receipt):
            deadline = time.monotonic() + 12
            while time.monotonic() < deadline:
                found = sender_sql("""
                    SELECT delivery_state,attempts,coalesce(receipt_id,'') FROM nd_outbox WHERE operation_id=:'op';
                """, op=operation)
                if found == f"HANDED_OFF|{attempts}|{receipt}":
                    return
                time.sleep(.025)
            raise AssertionError(f"handoff did not settle: {found!r}")

        proc, port = sender(True)
        deadline = int(time.time()) + 180
        payload = json.dumps({"key": "restarted", "deadline": deadline})
        operation, origin_span = submit(port, payload, TRACE)
        first, trace_one, _ = observed(1)
        second, trace_two, committed = observed(2)
        expect(second, first)
        expect(receiver_sql("SELECT balance,applies FROM ledger"), "7|1")
        expect(attempt_logs(proc), [("NO_VALID_RESPONSE", TRACE, trace_span(trace_one))])
        retry_operation, retry_span = submit(port, payload, OTHER)
        expect(retry_operation, operation)
        assert origin_span not in (retry_span, PARENT)
        expect(sender_sql("""
            SELECT delivery_state,attempts,delivery_trace_id,delivery_parent_span_id,receipt_id IS NULL
            FROM nd_outbox WHERE operation_id=:'op';
        """, op=operation), f"LEASED|2|{TRACE}|{origin_span}|t")
        expect(sender_sql("SELECT count(*) FROM nd_outbox WHERE to_jsonb(nd_outbox)::text LIKE '%not-for-delivery%'"), "0")
        logical = delivery_spans(proc, operation, 2, in_flight=True)
        proc.kill()
        proc.wait(timeout=5)
        release_dropped_ack.set()

        proc, _ = sender(True)
        third, trace_three, recovered = observed(3)
        expect(third, first)
        expect(recovered, committed)
        spans = [trace_span(value) for value in (trace_one, trace_two, trace_three)]
        expect(len(set(spans)), 3)
        assert origin_span not in spans
        expect(sender_sql("""
            SELECT string_agg(trace_id || '/' || span_id || '/' || parent_span_id,',' ORDER BY seq)
            FROM trace_fixture_sender_attempt;
        """), ",".join(f"{TRACE}/{span}/{origin_span}" for span in spans))
        expect(receiver_sql("""
            SELECT string_agg(trace_id || '/' || parent_span_id || '/' || receipt_id,',' ORDER BY seq)
            FROM trace_fixture_attempt;
        """), ",".join(f"{TRACE}/{span}/{committed}" for span in spans[1:]))
        delivered(operation, 3, committed)
        logical += delivery_spans(proc, operation, 1)
        expect(len(set(logical + spans)), 6)
        expect(attempt_logs(proc), [("MATCHED", TRACE, spans[2])])
        expect(receiver_sql("SELECT balance,applies FROM ledger"), "7|1")

        stop(proc)
        sender_sql("""
            CREATE SEQUENCE trace_fixture_finish_attempt;
            CREATE FUNCTION trace_fixture_reject_first_finish() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                IF nextval('trace_fixture_finish_attempt') = 1 THEN
                    RAISE EXCEPTION 'fixture failed Outbox settlement';
                END IF;
                RETURN NEW;
            END;
            $$;
            CREATE TRIGGER trace_fixture_reject_first_finish BEFORE UPDATE ON nd_outbox
            FOR EACH ROW WHEN (OLD.delivery_state = 'LEASED' AND NEW.delivery_state = 'HANDED_OFF')
            EXECUTE FUNCTION trace_fixture_reject_first_finish();
        """)
        proc, port = sender(False, fail_observer=True)
        unrelated, other_origin_span = submit(port, json.dumps({"key": "opt-out", "deadline": deadline}), OTHER)
        fourth, missing, untraced_receipt = observed(4)
        expect(missing, None)
        assert fourth != first
        fifth, missing, recovered_untraced = observed(5)
        expect(fifth, fourth)
        expect(missing, None)
        expect(recovered_untraced, untraced_receipt)
        sixth, missing, recovered_untraced = observed(6)
        expect(sixth, fourth)
        expect(missing, None)
        expect(recovered_untraced, untraced_receipt)
        delivered(unrelated, 3, untraced_receipt)
        other_spans = sender_sql("""
            SELECT string_agg(span_id,',' ORDER BY seq) FROM trace_fixture_sender_attempt WHERE trace_id=:'id';
        """, id=OTHER).split(",")
        expect(len(set(other_spans)), 3)
        expect(len(set(delivery_spans(proc, unrelated, 3) + other_spans)), 6)
        expect(attempt_logs(proc), list(zip(("MATCHED", "MISMATCHED", "MATCHED"), (OTHER,) * 3, other_spans)))
        expect(sender_sql("SELECT last_value FROM trace_fixture_finish_attempt;"), "2")
        expect(sender_sql("""
            SELECT trace_id,parent_span_id FROM trace_fixture_sender_attempt ORDER BY seq DESC LIMIT 1;
        """), f"{OTHER}|{other_origin_span}")
        expect(receiver_sql("""
            SELECT (trace_id <> :'foreign'),parent_span_id IS NULL FROM trace_fixture_attempt ORDER BY seq DESC LIMIT 1
        """, foreign=OTHER), "t|t")
        expect(receiver_sql("SELECT balance,applies FROM ledger"), "14|2")

        stop(proc)
        proc, port = sender(True)
        timed_out, _ = submit(port, json.dumps({"key": "timed-out", "deadline": deadline}), TRACE)
        seventh, timeout_trace, timeout_receipt = observed(7)
        eighth, timeout_retry_trace, recovered_timeout = observed(8)
        expect(eighth, seventh)
        expect(recovered_timeout, timeout_receipt)
        delivered(timed_out, 2, timeout_receipt)
        expect(attempt_logs(proc), [("TIMEOUT", TRACE, trace_span(timeout_trace)),
                                    ("MATCHED", TRACE, trace_span(timeout_retry_trace))])
        expect(receiver_sql("SELECT balance,applies FROM ledger"), "21|3")
        held_attempts[7].set()

        stop(proc)
        proc, port = sender(True, allow_stop=True)
        cancelled, _ = submit(port, json.dumps({"key": "cancelled", "deadline": deadline}), TRACE)
        ninth, cancelled_trace, cancelled_receipt = observed(9)
        claim_query = """
            SELECT delivery_state,attempts,lease_token::text,lease_until::text,receipt_id IS NULL,last_outcome IS NULL
            FROM nd_outbox WHERE operation_id=:'op';
        """
        claim = sender_sql(claim_query, op=cancelled)
        assert claim.startswith("LEASED|1|") and claim.endswith("|t|t"), claim
        expect(post(port, "/trace-stop-worker", "", "wrong-token")[0], 401)
        expect(post(port, "/trace-stop-worker", "", token), (200, b"STOPPED"))
        expect(delivery_spans(proc, cancelled, 1)[0] != trace_span(cancelled_trace), True)
        expect(process_log(proc.pid).splitlines().count("OUTBOX_WORKER_RESTORED"), 1)
        expect(attempt_logs(proc), [("CANCELLED", TRACE, trace_span(cancelled_trace))])
        expect(sender_sql(claim_query, op=cancelled), claim)
        expect(receiver_sql("SELECT balance,applies FROM ledger"), "28|4")
        stop(proc)
        held_attempts[9].set()
        sender_sql("UPDATE nd_outbox SET lease_until=clock_timestamp() WHERE operation_id=:'op';", op=cancelled)

        proc, _ = sender(True)
        tenth, cancel_retry_trace, recovered_cancel = observed(10)
        expect(tenth, ninth)
        expect(recovered_cancel, cancelled_receipt)
        delivered(cancelled, 2, cancelled_receipt)
        expect(attempt_logs(proc), [("MATCHED", TRACE, trace_span(cancel_retry_trace))])
        expect(receiver_sql("SELECT balance,applies FROM ledger"), "28|4")
        stop(proc)
        proc, port = sender(True, client_timeout=True)
        client_expired, _ = submit(port, json.dumps({"key": "client-timed-out", "deadline": deadline}), TRACE)
        eleventh, client_timeout_trace, client_receipt = observed(11)
        twelfth, client_retry_trace, recovered_client = observed(12)
        expect(twelfth, eleventh)
        expect(recovered_client, client_receipt)
        delivered(client_expired, 2, client_receipt)
        expect(attempt_logs(proc), [("TIMEOUT", TRACE, trace_span(client_timeout_trace)),
                                    ("MATCHED", TRACE, trace_span(client_retry_trace))])
        expect(receiver_sql("SELECT balance,applies FROM ledger"), "35|5")
        held_attempts[11].set()
        expect(count, 12)
        stop(proc)
        sender_sql("""
            DROP TRIGGER trace_fixture_reject_first_finish ON nd_outbox;
            CREATE SEQUENCE event_settlement_witness;
            CREATE FUNCTION change_event_decision() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                CASE TG_ARGV[0]
                    WHEN 'trace' THEN NEW.delivery_trace_id := NULL; NEW.delivery_parent_span_id := NULL;
                    WHEN 'payload' THEN NEW.payload := '8';
                    WHEN 'budget' THEN NEW.replay_limit := 64;
                    WHEN 'writer' THEN UPDATE nd_outbox_writer SET generation=generation+1;
                    WHEN 'retry', 'retry-time' THEN
                        IF NEW.delivery_state <> 'RETRY_WAIT' THEN RAISE EXCEPTION 'expected retry'; END IF;
                        IF TG_ARGV[0]='retry' THEN
                            NEW.delivery_state := 'QUARANTINED';
                        ELSE
                            NEW.next_attempt_at := NEW.next_attempt_at + interval '1 hour';
                        END IF;
                    ELSE RAISE EXCEPTION 'unknown fault';
                END CASE;
                PERFORM nextval('event_settlement_witness');
                RETURN NEW;
            END $$;
        """)
        def expect_sender_spans(parent, *headers):
            spans = [trace_span(header) for header in headers]
            expect(len(set(spans)), len(headers))
            assert parent not in spans
            expect(sender_sql("""
                SELECT string_agg(trace_id || '/' || span_id,',' ORDER BY seq)
                FROM trace_fixture_sender_attempt WHERE parent_span_id=:'parent';
            """, parent=parent), ",".join(f"{TRACE}/{span}" for span in spans))

        writer_sql = "SELECT to_jsonb(w) FROM nd_outbox_writer w FOR SHARE;"
        original_writer = sender_sql(writer_sql)
        settlement_faults = ("trace", "payload", "budget", "retry", "retry-time", "writer", "held-lease")
        for index, fault in enumerate(settlement_faults, start=1):
            attempt = count + 1
            rejected = fault in ("retry", "retry-time")
            if rejected:
                reject_attempts.add(attempt)
            if fault == "held-lease":
                held_valid_attempt = attempt
            elif fault == "writer":
                sender_sql("""
                    CREATE CONSTRAINT TRIGGER zz_change_event_decision AFTER UPDATE ON nd_outbox
                        DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (OLD.delivery_state='LEASED'
                            AND OLD.attempts=1 AND NEW.delivery_state='HANDED_OFF')
                        EXECUTE FUNCTION change_event_decision('writer');
                """)
            else:
                sender_sql("""
                    CREATE TRIGGER zz_change_event_decision BEFORE UPDATE ON nd_outbox
                        FOR EACH ROW WHEN (OLD.delivery_state='LEASED' AND OLD.attempts=1
                            AND NEW.delivery_state IN ('HANDED_OFF','RETRY_WAIT'))
                        EXECUTE FUNCTION change_event_decision(:'fault');
                """, fault=fault)
            proc, port = sender(True, allow_stop=True)
            op, parent = submit(port, json.dumps({"key": fault, "deadline": deadline}), TRACE)
            original, header, receipt = observed(attempt)
            if fault == "held-lease":
                # The single worker cannot start its next sweep until settlement returns.
                # A rolled-back settlement also rolls back its statement trigger's insert.
                sender_sql("""
                    UPDATE nd_outbox SET lease_until=lease_until + interval '1 hour'
                        WHERE operation_id=:'op' AND delivery_state='LEASED';
                    CREATE TABLE event_poll_witness (seen boolean);
                    CREATE FUNCTION witness_event_poll() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        INSERT INTO event_poll_witness VALUES (true);
                        RETURN NULL;
                    END $$;
                    CREATE TRIGGER zz_change_event_decision AFTER UPDATE OF delivery_state ON nd_outbox
                        FOR EACH STATEMENT EXECUTE FUNCTION witness_event_poll();
                """, op=op)
                extended = sender_sql(claim_query, op=op)
                expect(sender_sql("""
                    SELECT lease_until > clock_timestamp() + interval '1 hour'
                    FROM nd_outbox WHERE operation_id=:'op';
                """, op=op), "t")
                release_valid_ack.set()
                wait_for(lambda: sender_sql("SELECT EXISTS (SELECT FROM event_poll_witness);"),
                         lambda seen: seen == "t", "worker resumed after held ACK")
                expect(attempt_logs(proc), [("MATCHED", TRACE, trace_span(header))])
                expect(sender_sql(claim_query, op=op), extended)
            else:
                wait_for(lambda: sender_sql("SELECT last_value FROM event_settlement_witness WHERE is_called;"),
                         lambda n: n == str(index), f"{fault} trigger reached settlement")
            expect(sender_sql("""
                SELECT delivery_state,attempts,lease_token IS NOT NULL,lease_until>clock_timestamp(),
                       receipt_id IS NULL,payload,replay_limit,delivery_trace_id,delivery_parent_span_id
                FROM nd_outbox WHERE operation_id=:'op' FOR UPDATE;
            """, op=op), f"LEASED|1|t|t|t|7|0|{TRACE}|{parent}")
            expect(sender_sql(writer_sql), original_writer)
            if fault == "retry-time":
                expect(sender_sql("""
                    SELECT next_attempt_at <= clock_timestamp(),last_outcome IS NULL
                    FROM nd_outbox WHERE operation_id=:'op';
                """, op=op), "t|t")
            stop(proc)
            applies = 5 + index - int(rejected)
            expect(receiver_sql("SELECT balance,applies FROM ledger"), f"{7 * applies}|{applies}")
            sender_sql("""
                DROP TRIGGER zz_change_event_decision ON nd_outbox;
                UPDATE nd_outbox SET lease_until=clock_timestamp() WHERE operation_id=:'op';
            """, op=op)
            proc, _ = sender(True)
            replay, replay_header, recovered = observed(attempt + 1)
            expect(replay, original)
            expect(receipt, None if rejected else recovered)
            expect_sender_spans(parent, header, replay_header)
            delivered(op, 2, recovered)
            stop(proc)
            expect(count, attempt + 1)
            expect(receiver_sql("SELECT balance,applies FROM ledger"), f"{7 * (5 + index)}|{5 + index}")
            print(f"DC-05 EVENT {fault} PASS: altered settlement rolls back; restart delivers original once")
        claim_faults = (("BEFORE", "payload"), ("AFTER", "trace"), ("BEFORE", "token"), ("AFTER", "lease"),
                        ("AFTER", "writer"), ("BEFORE", "suppressed"))
        for index, (timing, fault) in enumerate(claim_faults, start=1):
            sender_sql(f"""
                CREATE SEQUENCE event_claim_witness;
                CREATE FUNCTION change_event_claim() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF TG_ARGV[0]='token' THEN
                        NEW.lease_token := (CASE WHEN NEW.lease_token::text LIKE '0%' THEN '1' ELSE '0' END
                                            || substr(NEW.lease_token::text, 2))::uuid;
                    ELSIF TG_ARGV[0]='suppressed' THEN
                        UPDATE nd_outbox_writer SET generation=generation+1;
                        PERFORM nextval('event_claim_witness');
                        RETURN NULL;
                    ELSIF TG_ARGV[0]='writer' THEN
                        UPDATE nd_outbox_writer SET generation=generation+1;
                    ELSIF TG_ARGV[0]='lease' THEN
                        UPDATE nd_outbox SET lease_until=NEW.lease_until + interval '1 hour'
                            WHERE message_id=NEW.message_id;
                    ELSIF TG_WHEN='BEFORE' THEN
                        NEW.payload := '8';
                    ELSE
                        UPDATE nd_outbox SET delivery_trace_id=NULL,delivery_parent_span_id=NULL
                            WHERE message_id=NEW.message_id;
                    END IF;
                    PERFORM nextval('event_claim_witness');
                    RETURN NEW;
                END $$;
                CREATE TRIGGER zz_change_event_claim {timing} UPDATE OF delivery_state ON nd_outbox
                    FOR EACH ROW WHEN (OLD.delivery_state='READY' AND NEW.delivery_state='LEASED')
                    EXECUTE FUNCTION change_event_claim(:'fault');
            """, fault=fault)
            before = count
            proc, port = sender(True)
            key = timing if index <= 2 else f"{timing}-{fault}"
            op, parent = submit(port, json.dumps({"key": key, "deadline": int(time.time()) + 180}), TRACE)
            wait_for(lambda: sender_sql("SELECT is_called FROM event_claim_witness;"),
                     lambda called: called == "t", f"{timing} claim fault executed")
            expect(sender_sql("""
                SELECT delivery_state,attempts,lease_token IS NULL,lease_until IS NULL,payload,
                       delivery_trace_id,delivery_parent_span_id
                FROM nd_outbox WHERE operation_id=:'op' FOR UPDATE;
            """, op=op), f"READY|0|t|t|7|{TRACE}|{parent}")
            stop(proc)
            expect(sender_sql(writer_sql), original_writer)
            expect(count, before)
            applies = 5 + len(settlement_faults) + index - 1
            expect(receiver_sql("SELECT balance,applies FROM ledger"), f"{7 * applies}|{applies}")
            sender_sql("""
                DROP TRIGGER zz_change_event_claim ON nd_outbox;
                DROP FUNCTION change_event_claim();
                DROP SEQUENCE event_claim_witness;
            """)
            proc, _ = sender(True)
            raw, header, receipt = observed(before + 1)
            expect(json.loads(raw)["payload"], "7")
            expect_sender_spans(parent, header)
            delivered(op, 1, receipt)
            stop(proc)
            expect(count, before + 1)
            applies += 1
            expect(receiver_sql("SELECT balance,applies FROM ledger"), f"{7 * applies}|{applies}")
            print(f"DC-05 EVENT {key} claim PASS: no wire or attempt until the original claim is intact")

        # Model a pre-tracing row before a worker can claim it. Even a propagation-enabled
        # transport must not borrow the unrelated trace or user from its host coroutine.
        idle, port = start(stack, binary, "outbox", sender_uri, token, trace={"FIXTURE": "1"})
        legacy, _ = submit(port, json.dumps({"key": "legacy", "deadline": int(time.time()) + 180}), OTHER)
        stop(idle)
        message = sender_sql("""
            UPDATE nd_outbox SET delivery_trace_id=NULL,delivery_parent_span_id=NULL
            WHERE operation_id=:'op' AND delivery_state='READY' AND attempts=0 RETURNING message_id;
        """, op=legacy)
        assert message
        before = count
        proc, port = sender(True, allow_stop=True, legacy=True)
        raw, header, receipt = observed(before + 1)
        expect(json.loads(raw)["identity"]["messageId"], message)
        expect(header, None)
        delivered(legacy, 1, receipt)
        expect(post(port, "/trace-stop-worker", "", token), (200, b"STOPPED"))
        log = process_log(proc.pid).splitlines()
        for marker in ("OUTBOX_DELIVERY_BEGIN null none null", "OUTBOX_LEGACY_END MATCHED",
                       "OUTBOX_DELIVERY_RESTORED none", "OUTBOX_WORKER_RESTORED"):
            expect(log.count(marker), 1)
        expect(attempt_logs(proc), [])
        expect(count, before + 1)
        expect(sender_sql("SELECT delivery_trace_id IS NULL,delivery_parent_span_id IS NULL "
                          "FROM nd_outbox WHERE operation_id=:'op';", op=legacy), "t|t")
    print("N12-05 Outbox trace PASS: stable trace, restart, opt-out, classified logs, timeout and cancellation recovery")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("binary", type=lambda value: str(Path(value).resolve()))
    run(parser.parse_args().binary)
