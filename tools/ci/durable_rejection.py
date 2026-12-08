"""DC-24: a definitive domain rejection cannot commit partial business writes."""
import argparse
from contextlib import ExitStack
import hashlib
import json
from pathlib import Path
import secrets
import time

from durable_dc03 import database, expect, hold_table, request, start


def run(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("receiver"))
        auth = secrets.token_hex(32)
        sql("""
            CREATE TABLE receipt_gate(id int PRIMARY KEY);
            INSERT INTO receipt_gate VALUES (1);
            CREATE TABLE result_gate(id int PRIMARY KEY);
            INSERT INTO result_gate VALUES (1);
            CREATE TABLE fixture_result_intent(receipt_id uuid PRIMARY KEY,receipt jsonb NOT NULL);
            CREATE SEQUENCE observed_business_write;
            CREATE FUNCTION witness_business_write() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                PERFORM nextval('observed_business_write');
                RETURN NEW;
            END;
            $$;
            CREATE TRIGGER witness_business_write AFTER UPDATE ON ledger
                FOR EACH ROW EXECUTE FUNCTION witness_business_write();
            CREATE SEQUENCE observed_claim_scans;
            CREATE FUNCTION witness_claim_scan() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                PERFORM nextval('observed_claim_scans');
                RETURN NULL;
            END;
            $$;
            CREATE TRIGGER witness_claim_scan BEFORE UPDATE OF owner_token ON nd_async_inbox
                FOR EACH STATEMENT EXECUTE FUNCTION witness_claim_scan();
            CREATE FUNCTION hold_failure_commit() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                IF NEW.receipt->>'state' = 'FAILED' THEN
                    PERFORM id FROM result_gate WHERE id=1 FOR UPDATE;
                END IF;
                RETURN NEW;
            END;
            $$;
            CREATE TRIGGER hold_failure_commit BEFORE INSERT ON fixture_result_intent
                FOR EACH ROW EXECUTE FUNCTION hold_failure_commit();
        """)
        expiry = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+3600;"))

        def body(amount, message_id="rejected"):
            digest = hashlib.sha256(f"credit:v1:{amount}".encode()).hexdigest()
            return json.dumps({"identity": {
                "namespace": "dc03", "tenant": "local", "source": "orders", "target": "ledger",
                "protocolVersion": 1, "messageId": message_id, "invocationId": "credit", "requestDigest": digest,
            }, "amount": amount, "expiresAt": expiry}).encode()

        wire = body(13)

        def boot():
            return start(stack, binary, "receiver", uri, auth, async_inbox=True, async_reject=True,
                         async_terminal_intent=True)

        worker, port = boot()

        def call(path, message=wire, *, instance=None):
            return request(port if instance is None else instance, f"/async/{path}", message, auth)

        with hold_table(sql, "result_gate") as blocked:
            status, ack = call("accept")
            expect(status, 202)
            blocked(1)
            expect(sql("SELECT is_called,last_value FROM observed_business_write;"), "t|1")
            expect(sql("SELECT balance,applies FROM ledger;"), "0|0")
            expect(sql("SELECT count(*) FROM fixture_result_intent;"), "0")
            expect(call("result"), (202, ack))
            token = sql("SELECT owner_token::text FROM nd_async_inbox;")
            if not token:
                raise AssertionError("rejection does not have a persisted claim")

            competitor, other_port = boot()
            scans = int(sql("SELECT last_value FROM observed_claim_scans;"))
            # The first processor is blocked in its rejection update, so any new
            # claim scans are from the second process, not a readiness assumption.
            until = time.monotonic() + 5
            while int(sql("SELECT last_value FROM observed_claim_scans;")) < scans + 2:
                assert time.monotonic() < until, "second process never attempted to claim"
                time.sleep(.025)
            expect(call("result", instance=other_port), (202, ack))
            expect(call("accept", instance=other_port), (202, ack))
            expect(sql("SELECT owner_token::text FROM nd_async_inbox;"), token)
            expect(sql("SELECT last_value FROM observed_business_write;"), "1")
            worker.kill()
            worker.wait(timeout=5)
        expect(sql("SELECT rejection IS NULL,owner_token::text FROM nd_async_inbox;"), f"t|{token}")
        expect(sql("SELECT count(*) FROM fixture_result_intent;"), "0")
        expect(sql("SELECT balance,applies FROM ledger;"), "0|0")
        _, port = boot()
        expect(call("accept"), (202, ack))
        expect(sql("SELECT last_value FROM observed_business_write;"), "1")
        sql("UPDATE nd_async_inbox SET owner_until=clock_timestamp() WHERE owner_token=:'token';", token=token)
        deadline = time.monotonic() + 7
        while True:
            status, response = call("result")
            if status == 200:
                break
            expect((status, response), (202, ack))
            if time.monotonic() >= deadline:
                raise AssertionError("expired rejected claim did not recover")
            time.sleep(.03)
        expect(json.loads(response), dict(json.loads(ack), state="FAILED", rejection="CREDIT_POLICY"))
        expect(call("accept"), (200, response))
        expect(call("result", instance=other_port), (200, response))
        expect(competitor.poll(), None)
        expect(call("accept", body(14)), (409, b"ID_CONFLICT"))
        expect(sql("SELECT rejection,owner_token IS NULL FROM nd_async_inbox;"), "CREDIT_POLICY|t")
        alias = body(13, "rejected-alias")
        alias_reply = call("accept", alias)
        expect(alias_reply[0], 200)
        alias_ack = json.loads(alias_reply[1])
        expect(alias_ack["identity"], json.loads(alias)["identity"])
        expect(alias_ack["receiptId"] != json.loads(response)["receiptId"], True)
        expect((alias_ack["state"], alias_ack["rejection"]), ("FAILED", "CREDIT_POLICY"))
        expect(call("result", alias), alias_reply)
        expect(sql("SELECT last_value FROM observed_business_write;"), "2")
        expect(sql("SELECT balance,applies FROM ledger;"), "0|0")
        expect(json.loads(sql("SELECT receipt FROM fixture_result_intent;")), json.loads(response))
        print("DC-23/DC-30 terminal intent PASS: FAILED and its single canonical intent commit after effect rollback")
        print("DC-24 PASS: competing process sees RECEIVED, killed failure commit recovers one stable FAILED receipt")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    run(parser.parse_args().binary.resolve(strict=True))
