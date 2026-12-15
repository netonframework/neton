"""DC-29/DC-54: real HTTP, scoped PostgreSQL recovery and a prepared local transaction."""
import argparse
import http.client
import json
import secrets
import socket
import time
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from pathlib import Path

from durable_dc03 import ROOT, _hold_fixture_lock, database, expect, hold_table, request, start


def wrong_writer_rollback(binary):
    for slots in (False, True):
        with ExitStack() as stack:
            uri, sql = stack.enter_context(database("outbox"))
            if slots:
                sql((ROOT / "neton-durable/sql/postgresql/V079__outbox_submission_slots.sql").read_text())
            token = secrets.token_hex(32)
            _, port = start(stack, binary, "outbox", uri, token)
            deadline = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;"))
            # Nontransactional witnesses distinguish a real rollback from an early refusal.
            sql("""
                CREATE SEQUENCE business_seen;
                CREATE SEQUENCE event_seen;
                CREATE FUNCTION witness_writer() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN PERFORM nextval(TG_ARGV[0]::regclass); RETURN NEW; END $$;
                CREATE TRIGGER witness_business AFTER INSERT ON outbox_fixture_business
                    FOR EACH ROW EXECUTE FUNCTION witness_writer('business_seen');
                CREATE TRIGGER witness_event AFTER INSERT ON nd_outbox
                    FOR EACH ROW EXECUTE FUNCTION witness_writer('event_seen');
            """)
            for n, route in enumerate(("wrong-writer", "wrong-writer-join"), 1):
                wire = json.dumps(dict(key=route, payload="7", deadline=deadline))
                reply = request(port, "/outbox/" + route, wire, token)
                expect(sql("""SELECT b.last_value,b.is_called,e.last_value,e.is_called
                              FROM business_seen b,event_seen e;"""), f"{n}|t|{n}|t")
                expect(sql("""SELECT (SELECT count(*) FROM outbox_fixture_business),
                                     (SELECT count(*) FROM nd_submission),
                                     (SELECT count(*) FROM nd_outbox);"""), "0|0|0")
                if slots:
                    expect(sql("SELECT count(operation_id) FROM nd_submission_slot;"), "0")
                expect(reply, (409, b"ROLLED_BACK"))
                expect(request(port, "/outbox/find", wire, token), (200, b"NOT_FOUND"))
            expect(request(port, "/outbox/misuse", wire, token), (200, b"REJECTED"))
            status, receipt = request(port, "/outbox/join", wire, token)
            expect(status, 200)
            expect(request(port, "/outbox/find", wire, token), (200, receipt))
            expect(sql("""SELECT s.operation_id FROM outbox_fixture_business b
                          JOIN nd_submission s USING(submission_key) JOIN nd_outbox o USING(operation_id);"""),
                   receipt.decode())
    print("DC-54 Outbox PASS: caught wrong-generation enqueue and JOIN roll back business, key, event and slot")


def statement_admission(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("outbox"))
        token = secrets.token_hex(32)
        _, port = start(stack, binary, "outbox", uri, token)
        sql("""
            CREATE TABLE statement_effect(relation_name text);
            CREATE FUNCTION record_statement() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                INSERT INTO statement_effect VALUES (TG_TABLE_NAME);
                RETURN NULL;
            END $$;
            CREATE TRIGGER witness_key AFTER INSERT ON nd_submission
                FOR EACH STATEMENT EXECUTE FUNCTION record_statement();
            CREATE TRIGGER witness_event AFTER INSERT ON nd_outbox
                FOR EACH STATEMENT EXECUTE FUNCTION record_statement();
        """)
        for slots in (False, True):
            if slots:
                sql((ROOT / "neton-durable/sql/postgresql/V079__outbox_submission_slots.sql").read_text())
            now = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint;"))
            key = f"statement-{slots}"
            expired = json.dumps(dict(key=key, payload="7", deadline=now-1, retentionDeadline=now+600))
            response = request(port, "/outbox/caught-admission", expired, token)
            # The owner may commit its own marker, never the zero-row INSERT triggers.
            expect(sql("SELECT relation_name FROM statement_effect ORDER BY 1;"), "")
            expect(response, (200, b"CAUGHT"))
            expect(sql("SELECT count(*) FROM outbox_fixture_business WHERE submission_key=:'key';", key=key), "1")
            expect(request(port, "/outbox/find", expired, token), (200, b"NOT_FOUND"))

            fresh = json.dumps(dict(key=key, payload="7", deadline=now+600))
            status, receipt = request(port, "/outbox/submit", fresh, token)
            expect(status, 200)
            expect(sql("SELECT relation_name FROM statement_effect ORDER BY 1;"), "nd_outbox\nnd_submission")
            sql("DELETE FROM statement_effect;")
            expect(request(port, "/outbox/submit", fresh, token), (200, receipt))
            expect(request(port, "/outbox/caught-admission", fresh, token), (200, receipt))
            conflict = json.dumps(dict(key=key, payload="8", deadline=now+600))
            expect(request(port, "/outbox/caught-admission", conflict, token), (200, b"CAUGHT_CONFLICT"))
            expect(sql("SELECT count(*) FROM outbox_fixture_business WHERE submission_key=:'key';",
                       key=f"conflict-{key}"), "1")
            expect(sql("SELECT count(*) FROM statement_effect;"), "0")
        print("DC-54 EVENT PASS: caught refusal and replay leave no statement effects with either writer gate")


def ddl_admission(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("outbox"))
        token = secrets.token_hex(32)
        _, port = start(stack, binary, "outbox", uri, token)
        sql("""
            CREATE SEQUENCE ddl_statement_seen;
            CREATE SEQUENCE ddl_marker_seen;
            CREATE TABLE ddl_effect(name text);
            CREATE FUNCTION witness_ddl_statement() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                INSERT INTO ddl_effect VALUES (TG_TABLE_NAME);
                PERFORM nextval('ddl_statement_seen');
                RETURN NULL;
            END $$;
            CREATE FUNCTION witness_ddl_marker() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                PERFORM nextval('ddl_marker_seen');
                RETURN NEW;
            END $$;
            CREATE TRIGGER witness_marker AFTER INSERT ON outbox_fixture_business
                FOR EACH ROW WHEN (NEW.submission_key='unavailable') EXECUTE FUNCTION witness_ddl_marker();
        """)
        for slots in (False, True):
            if slots:
                sql((ROOT / "neton-durable/sql/postgresql/V079__outbox_submission_slots.sql").read_text())
            now = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint;"))
            key = f"ddl-{slots}"
            expired = json.dumps(dict(key=key, payload="7", deadline=now-1, retentionDeadline=now+600))
            with ThreadPoolExecutor(max_workers=1) as pool:
                with _hold_fixture_lock(sql, "SELECT pg_backend_pid() FROM pg_advisory_xact_lock(54077, 1);",
                                        "EVENT post-admission DDL") as blocked:
                    pending = pool.submit(request, port, "/outbox/ddl-admission", expired, token)
                    blocked(1)
                    # A separate session must commit the DDL before the enqueue can proceed.
                    sql("""
                        SET lock_timeout='2s';
                        CREATE TRIGGER late_statement AFTER INSERT ON nd_outbox
                            FOR EACH STATEMENT EXECUTE FUNCTION witness_ddl_statement();
                    """)
                expect(pending.result(timeout=10), (503, b"UNKNOWN"))
            # Sequences survive rollback. The caller caught writer loss and ran its marker INSERT.
            expect(sql("SELECT s.is_called,m.is_called FROM ddl_statement_seen s CROSS JOIN ddl_marker_seen m;"),
                   "t|t")
            expect(sql("""
                SELECT (SELECT count(*) FROM ddl_effect), (SELECT count(*) FROM outbox_fixture_business),
                       (SELECT count(*) FROM nd_submission), (SELECT count(*) FROM nd_outbox);
            """), "0|0|0|0")
            sql("""
                DROP TRIGGER late_statement ON nd_outbox;
                ALTER SEQUENCE ddl_statement_seen RESTART;
                ALTER SEQUENCE ddl_marker_seen RESTART;
            """)
        print("DC-54 EVENT PASS: late statement trigger and caught writer-loss marker rolled back")


def check_admission_race(binary, *, domain=False):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("outbox"))
        token = secrets.token_hex(32)
        sql((ROOT / "neton-durable/sql/postgresql/V079__outbox_submission_slots.sql").read_text())
        sql("""
            CREATE TABLE check_marker(operation_id uuid NOT NULL);
            CREATE SEQUENCE check_attempt;
            CREATE FUNCTION witness_candidate(candidate uuid) RETURNS boolean LANGUAGE plpgsql VOLATILE AS $$
            BEGIN
                INSERT INTO check_marker VALUES (candidate);
                PERFORM nextval('check_attempt');
                PERFORM pg_advisory_xact_lock_shared(54077, 2);
                RETURN true;
            END $$;
        """)
        if domain:
            sql("""
                CREATE DOMAIN candidate_check AS uuid CHECK (witness_candidate(gen_random_uuid()));
                ALTER TABLE nd_submission ADD COLUMN custom candidate_check;
            """)
        else:
            sql("ALTER TABLE nd_submission ADD CONSTRAINT witness_candidate CHECK (witness_candidate(operation_id));")
        ports = [start(stack, binary, "outbox", uri, token)[1] for _ in range(2)]
        deadline = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;"))
        body = json.dumps(dict(key="check-race", payload="7", deadline=deadline))
        with ThreadPoolExecutor(max_workers=2) as pool:
            # Both CHECKs must run before either candidate can win the unique key.
            with _hold_fixture_lock(sql, "SELECT pg_backend_pid() FROM pg_advisory_xact_lock(54077, 2);",
                                    "V079 submission CHECK") as blocked:
                pending = [pool.submit(request, port, "/outbox/submit", body, token) for port in ports]
                blocked(2)
                expect(sql("SELECT last_value,is_called FROM check_attempt;"), "2|t")
                expect(sql("SELECT count(*) FROM check_marker;"), "0")
            first, second = [job.result(timeout=10) for job in pending]
        expect(first[0], 200)
        expect(second, first)
        receipt = first[1].decode()
        expect(sql("SELECT operation_id FROM nd_submission;"), receipt)
        expect(sql("SELECT operation_id FROM nd_outbox;"), receipt)
        expect(sql("SELECT operation_id FROM nd_submission_slot WHERE operation_id IS NOT NULL;"), receipt)
        expect(sql("SELECT last_value FROM check_attempt;"), "2")
        expect(sql("SELECT count(*) FROM check_marker;"), "1")
        if not domain:
            expect(sql("SELECT operation_id FROM check_marker;"), receipt)
        print(f"DC-54 V079 PASS (domain={domain}): two concurrent CHECK executions, one receipt and one marker")


def verify_persisted_event(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("outbox"))
        auth = secrets.token_hex(32)
        _, port = start(stack, binary, "outbox", uri, auth)
        sql("""
            CREATE SEQUENCE fixture_mutations;
            CREATE SEQUENCE fixture_cutoffs;
            CREATE FUNCTION fixture_change_event() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                UPDATE nd_outbox SET
                    payload=CASE WHEN NEW.payload='body' THEN 'other' ELSE payload END,
                    replay_limit=CASE WHEN NEW.payload='budget' THEN 1 ELSE replay_limit END,
                    delivery_trace_id=CASE WHEN NEW.payload='trace' THEN repeat('c',32) ELSE delivery_trace_id END,
                    delivery_parent_span_id=CASE WHEN NEW.payload='trace' THEN repeat('d',16) ELSE delivery_parent_span_id END
                WHERE operation_id=NEW.operation_id;
                IF FOUND THEN PERFORM nextval('fixture_mutations'); END IF;
                RETURN NEW;
            END $$;
        """)
        progress = 0
        for slots in (False, True):
            if slots:
                sql((ROOT / "neton-durable/sql/postgresql/V079__outbox_submission_slots.sql").read_text())
            sql("""CREATE TRIGGER fixture_change AFTER INSERT ON nd_outbox
                   FOR EACH ROW EXECUTE FUNCTION fixture_change_event();""")
            wires = []
            for op in ("submit", "caught-admission"):
                for fault in ("body", "trace", "budget"):
                    wire = json.dumps(dict(key=f"{slots}-{op}-{fault}", payload=fault, deadline=int(time.time())+600))
                    wires.append(wire)
                    expect(request(port, "/outbox/" + op, wire, auth), (409, b"ADMISSION_REJECTED"))
                    progress += 1
                    expect(sql("SELECT last_value,is_called FROM fixture_mutations;"), f"{progress}|t")
                    expect(request(port, "/outbox/find", wire, auth), (200, b"NOT_FOUND"))
            expect(sql("SELECT count(*) FROM outbox_fixture_business;"), "0")
            if slots:
                expect(sql("SELECT count(operation_id) FROM nd_submission_slot;"), "6")
            sql("DROP TRIGGER fixture_change ON nd_outbox;")
            # Both sequence increments survive rollback: the key trigger wrote before
            # suppressing INSERT, then the caller caught the error and wrote again.
            sql("""
                CREATE SEQUENCE fixture_business_writes;
                CREATE FUNCTION fixture_count_write() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN PERFORM nextval('fixture_business_writes'); RETURN NEW; END $$;
                CREATE TRIGGER fixture_count_write AFTER INSERT ON outbox_fixture_business
                    FOR EACH ROW EXECUTE FUNCTION fixture_count_write();
                CREATE FUNCTION fixture_skip_key() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    INSERT INTO outbox_fixture_business(submission_key) VALUES ('trigger-write');
                    RETURN NULL;
                END $$;
                CREATE TRIGGER fixture_skip_key BEFORE INSERT ON nd_submission
                    FOR EACH ROW EXECUTE FUNCTION fixture_skip_key();
            """)
            expect(request(port, "/outbox/caught-admission", wires[0], auth), (409, b"ADMISSION_REJECTED"))
            expect(sql("SELECT last_value,is_called FROM fixture_business_writes;"), "2|t")
            expect(request(port, "/outbox/find", wires[0], auth), (200, b"NOT_FOUND"))
            expect(sql("SELECT count(*) FROM outbox_fixture_business;"), "0")
            expect(sql("SELECT count(*) FROM nd_submission;"), str(progress - len(wires)))
            expect(sql("SELECT count(*) FROM nd_outbox;"), str(progress - len(wires)))
            if slots:
                expect(sql("SELECT count(operation_id) FROM nd_submission_slot;"), "6")
            sql("""
                DROP TRIGGER fixture_skip_key ON nd_submission;
                DROP FUNCTION fixture_skip_key();
                DROP TRIGGER fixture_count_write ON outbox_fixture_business;
                DROP FUNCTION fixture_count_write();
                DROP SEQUENCE fixture_business_writes;
            """)
            expect(request(port, "/outbox/late-id", wires[0], auth), (409, b"ADMISSION_REJECTED"))
            expect(request(port, "/outbox/find", wires[0], auth), (200, b"NOT_FOUND"))
            expect(sql("SELECT count(*) FROM outbox_fixture_business;"), "0")
            if slots:
                expect(sql("SELECT count(operation_id) FROM nd_submission_slot;"), "6")
            # Make the INSERT start in time but complete after admission closes.
            sql("""
                CREATE FUNCTION fixture_cross_cutoff() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    PERFORM pg_sleep_until(to_timestamp(NEW.accept_until));
                    PERFORM nextval('fixture_cutoffs');
                    RETURN NEW;
                END $$;
                CREATE TRIGGER fixture_late AFTER INSERT ON nd_outbox
                    FOR EACH ROW EXECUTE FUNCTION fixture_cross_cutoff();
            """)
            cutoff = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+2;"))
            late = json.dumps(dict(key=f"late-{slots}", deadline=cutoff, retentionDeadline=cutoff+600))
            expect(request(port, "/outbox/caught-admission", late, auth), (409, b"ADMISSION_REJECTED"))
            expect(sql("SELECT last_value,is_called FROM fixture_cutoffs;"), "2|t" if slots else "1|t")
            expect(request(port, "/outbox/find", late, auth), (200, b"NOT_FOUND"))
            expect(sql("SELECT count(*) FROM outbox_fixture_business;"), "0")
            sql("DROP TRIGGER fixture_late ON nd_outbox; DROP FUNCTION fixture_cross_cutoff();")
            for wire in wires:
                receipt = request(port, "/outbox/submit", wire, auth)
                expect(receipt[0], 200)
                expect(request(port, "/outbox/submit", wire, auth), receipt)
            before = sql("SELECT jsonb_agg(message_id ORDER BY operation_id) FROM nd_outbox;")
            expect(request(port, "/outbox/late-id", wires[0], auth), (409, b"ADMISSION_REJECTED"))
            expect(sql("SELECT jsonb_agg(message_id ORDER BY operation_id) FROM nd_outbox;"), before)
            expect(sql("SELECT count(*) FROM outbox_fixture_business;"), "0")
            expect(sql("SELECT count(*) FROM nd_outbox;"), str(progress))
            if slots:
                expect(sql("SELECT count(operation_id) FROM nd_submission_slot;"), str(progress))
        print("DC-18/DC-54 EVENT PASS: AFTER drift rolls back business, key and slot; original keys replay once")


def unfinished_child(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("outbox"))
        auth = secrets.token_hex(32)
        _, port = start(stack, binary, "outbox", uri, auth)
        sql((ROOT / "neton-durable/sql/postgresql/V079__outbox_submission_slots.sql").read_text())
        # Sequence calls survive rollback, including any premature deferred flush.
        sql("""
            CREATE SEQUENCE business_seen;
            CREATE SEQUENCE envelope_seen;
            CREATE SEQUENCE deferred_seen;
            CREATE FUNCTION witness_child() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN PERFORM nextval(TG_ARGV[0]::regclass); RETURN NULL; END $$;
            CREATE TRIGGER witness_business AFTER INSERT ON outbox_fixture_business
                FOR EACH ROW EXECUTE FUNCTION witness_child('business_seen');
            CREATE TRIGGER witness_envelope AFTER INSERT ON nd_outbox
                FOR EACH ROW EXECUTE FUNCTION witness_child('envelope_seen');
            CREATE CONSTRAINT TRIGGER witness_deferred AFTER INSERT ON outbox_fixture_business
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION witness_child('deferred_seen');
        """)
        wire = json.dumps(dict(key="unfinished-child", deadline=int(time.time()) + 600))

        def call(op):
            return request(port, "/outbox/" + op, wire, auth)

        def counts():
            return sql("""
                SELECT (SELECT count(*) FROM outbox_fixture_business), (SELECT count(*) FROM nd_submission),
                       (SELECT count(*) FROM nd_outbox), (SELECT count(operation_id) FROM nd_submission_slot);
            """)

        witnesses = """
            SELECT b.last_value,b.is_called,e.last_value,e.is_called,d.last_value,d.is_called
            FROM business_seen b,envelope_seen e,deferred_seen d;
        """
        expect(call("unfinished-child"), (409, b"UNFINISHED_CHILD"))
        expect(sql(witnesses), "1|t|1|t|1|f")
        expect(counts(), "0|0|0|0")
        expect(call("find"), (200, b"NOT_FOUND"))

        receipt = call("join")
        expect(receipt[0], 200)
        expect(call("find"), receipt)
        expect(call("submit"), receipt)
        expect(counts(), "1|1|1|1")
        expect(sql(witnesses), "2|t|2|t|1|t")
        expect(sql("""
            SELECT s.operation_id FROM nd_submission s JOIN nd_outbox USING (operation_id)
            JOIN nd_submission_slot USING (operation_id) JOIN outbox_fixture_business b
            ON b.submission_key=s.submission_key WHERE s.submission_key='unfinished-child';
        """).encode(), receipt[1])
        print("DC-54 Outbox PASS: unfinished child aborts before deferred flush; original key commits once")


def bridge_rollback(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("outbox"))
        sql("""ALTER DATABASE :"DBNAME" SET lock_timeout = '750ms';""")
        token = secrets.token_hex(32)
        _, port = start(stack, binary, "outbox", uri, token)
        end = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;"))
        wire = json.dumps(dict(key="bridge", payload="7", deadline=end))

        def join():
            return request(port, "/outbox/join", wire, token)

        def counts():
            return sql("""SELECT (SELECT count(*) FROM outbox_fixture_business),
                          (SELECT count(*) FROM nd_submission), count(*) FROM nd_outbox;""")

        sql("""
            CREATE SEQUENCE business_seen;
            CREATE SEQUENCE deferred_seen;
            CREATE FUNCTION record_business() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                PERFORM nextval('business_seen');
                RETURN NEW;
            END $$;
            CREATE TRIGGER business_probe AFTER INSERT ON outbox_fixture_business
                FOR EACH ROW EXECUTE FUNCTION record_business();
        """)
        with ThreadPoolExecutor(max_workers=1) as pool, hold_table(sql, "nd_outbox") as blocked:
            pending = pool.submit(join)
            blocked(1)
            expect(sql("SELECT is_called FROM business_seen;"), "t")
            # JOIN propagates the SQL timeout to the fixture HTTP error handler.
            expect(pending.result(timeout=4)[0], 500)
        expect(counts(), "0|0|0")

        sql("""
            CREATE FUNCTION rewrite_join() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                UPDATE nd_outbox SET message_id=gen_random_uuid() WHERE operation_id=NEW.operation_id;
                PERFORM nextval('deferred_seen');
                RETURN NULL;
            END $$;
            CREATE CONSTRAINT TRIGGER rewrite_join AFTER INSERT ON nd_outbox
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION rewrite_join();
        """)
        expect(join(), (409, b"ADMISSION_REJECTED"))
        expect(sql("SELECT is_called FROM deferred_seen;"), "t")
        expect(counts(), "0|0|0")
        sql("DROP TRIGGER rewrite_join ON nd_outbox;")
        status, operation = join()
        expect(status, 200)
        expect(request(port, "/outbox/find", json.dumps(dict(key="bridge")), token), (200, operation))
        expect(counts(), "1|1|1")
        print("DC-42/DC-54 PASS: blocked and deferred JOIN rolled back; original key recovered")


def mixed_deadlines(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("outbox"))
        token = secrets.token_hex(32)
        sql("""
            ALTER DATABASE :"DBNAME" SET lock_timeout = '750ms';
            ALTER DATABASE :"DBNAME" SET statement_timeout = '6s';
            ALTER DATABASE :"DBNAME" SET idle_in_transaction_session_timeout = '60s';
        """)
        # Validate the real schema at boot, then install the read-delay probe.
        _, port = start(stack, binary, "outbox", uri, token)
        # Only stall the last envelope read after deferred writes have run.
        # The sequence survives rollback and proves the first check was in time.
        sql("""
            ALTER TABLE nd_outbox RENAME TO fixture_envelopes;
            CREATE SEQUENCE exit_checks;
            CREATE FUNCTION arm_exit() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                IF NEW.submission_key LIKE '%-0' THEN
                    PERFORM set_config('fixture.first_id',NEW.operation_id::text,true);
                ELSIF NEW.submission_key LIKE '%-7' THEN
                    PERFORM set_config('fixture.last_id',NEW.operation_id::text,true);
                END IF;
                RETURN NULL;
            END $$;
            CREATE CONSTRAINT TRIGGER arm_exit AFTER INSERT ON nd_submission
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION arm_exit();
            CREATE FUNCTION hold_exit(op uuid, cutoff bigint) RETURNS boolean LANGUAGE plpgsql AS $$
            BEGIN
                IF op::text=current_setting('fixture.first_id',true) AND clock_timestamp()<to_timestamp(cutoff) THEN
                    PERFORM set_config('fixture.cutoff',cutoff::text,true);
                    PERFORM nextval('exit_checks');
                ELSIF op::text=current_setting('fixture.last_id',true) AND
                      nullif(current_setting('fixture.cutoff',true),'') IS NOT NULL THEN
                    PERFORM pg_sleep_until(to_timestamp(current_setting('fixture.cutoff')::bigint)+interval '10 milliseconds');
                    PERFORM nextval('exit_checks');
                END IF;
                RETURN true;
            END $$;
            CREATE VIEW nd_outbox AS SELECT * FROM fixture_envelopes WHERE hold_exit(operation_id,accept_until);
        """)
        for index, route in enumerate(("batch", "batch-join"), 1):
            cutoff = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+2;"))
            wire = json.dumps(dict(key=route, deadline=cutoff+600, firstDeadline=cutoff))
            expect(request(port, "/outbox/"+route, wire, token), (409, b"ADMISSION_REJECTED"))
            expect(sql("SELECT last_value,is_called FROM exit_checks;"), f"{2*index}|t")
            expect(sql("SELECT (SELECT count(*) FROM outbox_fixture_business),"
                       "(SELECT count(*) FROM nd_submission),count(*) FROM fixture_envelopes;"), "0|0|0")
        sql("DROP TRIGGER arm_exit ON nd_submission; DROP VIEW nd_outbox; ALTER TABLE fixture_envelopes RENAME TO nd_outbox;")
        for route in ("batch", "batch-join"):
            wire = json.dumps(dict(key=route, deadline=cutoff+600))
            status, saved = request(port, "/outbox/"+route, wire, token)
            expect(status, 200)
            expect(len(set(json.loads(saved))), 8)
            for i, receipt in enumerate(json.loads(saved)):
                lookup = json.dumps(dict(key=f"{route}-{i}"))
                expect(request(port, "/outbox/find", lookup, token), (200, receipt.encode()))
        # Observe the HTTP reader's own transaction, not the fixture connection.
        sql("""
            ALTER TABLE nd_submission RENAME TO fixture_keys;
            CREATE TABLE fixture_read_limits (limits text);
            CREATE FUNCTION record_read_limits() RETURNS boolean LANGUAGE plpgsql AS $$
            BEGIN
                INSERT INTO fixture_read_limits SELECT string_agg(setting, ',' ORDER BY name)
                FROM pg_catalog.pg_settings WHERE name IN
                    ('idle_in_transaction_session_timeout', 'lock_timeout', 'statement_timeout');
                RETURN true;
            END $$;
            CREATE VIEW nd_submission AS SELECT * FROM fixture_keys WHERE record_read_limits();
        """)
        expect(request(port, "/outbox/find", lookup, token), (200, receipt.encode()))
        expect(sql("SELECT DISTINCT limits FROM fixture_read_limits;"), "15000,750,1000")
        print("DC-17/DC-54 PASS: mixed deadlines fence the whole batch; original keys recover after rollback")


def run(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("outbox"))
        token = secrets.token_hex(32)
        worker, port = start(stack, binary, "outbox", uri, token)

        def deadline(seconds):
            return int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint;")) + seconds

        def body(key, **fields):
            return json.dumps({"key": key, **fields}).encode()

        def call(op, data, on=None):
            return request(on or port, f"/outbox/{op}", data, token)

        def counts():
            return sql("""
                SELECT (SELECT count(*) FROM outbox_fixture_business),
                       (SELECT count(*) FROM nd_submission), (SELECT count(*) FROM nd_outbox);
            """)

        def stored_id(key):
            return sql("""
                SELECT s.operation_id::text FROM nd_submission s
                JOIN nd_outbox o USING (operation_id,namespace,tenant,caller_scope)
                WHERE s.caller_scope='orders' AND s.submission_key=:'key';
            """, key=key)

        end = deadline(600)
        blocked = body("killed-before", deadline=end, payload="before")
        expect(request(port, "/outbox/submit", blocked), (401, b"unauthorized"))
        with ThreadPoolExecutor(max_workers=1) as pool:
            with hold_table(sql, "nd_outbox") as wait_for:
                pending = pool.submit(call, "join", blocked, port)
                wait_for(1)
                expect(counts(), "0|0|0")
                worker.kill()
                worker.wait(timeout=5)
                try:
                    pending.result(timeout=10)
                except (OSError, http.client.HTTPException):
                    pass
                else:
                    raise AssertionError("an uncommitted response escaped")
        expect(counts(), "0|0|0")
        _, port = start(stack, binary, "outbox", uri, token)
        expect(call("find", body("killed-before")), (200, b"NOT_FOUND"))
        expect(call("rollback", body("rollback", deadline=end)), (409, b"ROLLED_BACK"))
        expect(call("find", body("rollback")), (200, b"NOT_FOUND"))
        expect(call("misuse", body("misuse", deadline=end)), (200, b"REJECTED"))
        expect(counts(), "0|0|0")

        # Let the real HTTP request commit but do not read the response.
        worker, second = start(stack, binary, "outbox", uri, token)
        original = body("killed-after", deadline=end, payload="after")
        sql("""
            CREATE FUNCTION fixture_skip_event() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN RETURN NULL; END $$;
            CREATE TRIGGER fixture_skip_event BEFORE INSERT ON nd_outbox
                FOR EACH ROW EXECUTE FUNCTION fixture_skip_event();
        """)
        response = call("caught-admission", original, second)
        expect(counts(), "0|0|0")
        expect(response, (409, b"ADMISSION_REJECTED"))
        expect(call("find", body("killed-after")), (200, b"NOT_FOUND"))
        sql("DROP TRIGGER fixture_skip_event ON nd_outbox; DROP FUNCTION fixture_skip_event();")
        print("DC-54 Outbox PASS: a suppressed event cannot leave a submitted key or business write")
        # Sequences survive rollback: the caller ran its subsequent SQL, but the
        # doomed transaction must not explicitly fire deferred business effects.
        sql("""
            CREATE SEQUENCE joined_business_seen;
            CREATE SEQUENCE joined_deferred_seen;
            CREATE FUNCTION witness_failed_join() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                PERFORM nextval(TG_ARGV[0]::regclass);
                RETURN NEW;
            END $$;
            CREATE TRIGGER witness_join AFTER INSERT ON outbox_fixture_business
                FOR EACH ROW EXECUTE FUNCTION witness_failed_join('joined_business_seen');
            CREATE CONSTRAINT TRIGGER witness_deferred AFTER INSERT ON outbox_fixture_business
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION witness_failed_join('joined_deferred_seen');
        """)
        expect(call("caught-join", original, second), (409, b"ROLLED_BACK"))
        expect(sql("SELECT a.is_called,b.is_called FROM joined_business_seen a,joined_deferred_seen b;"), "t|f")
        sql("""DROP TRIGGER witness_join ON outbox_fixture_business;
               DROP TRIGGER witness_deferred ON outbox_fixture_business;
               DROP FUNCTION witness_failed_join();
               DROP SEQUENCE joined_business_seen,joined_deferred_seen;""")
        expect(call("find", body("killed-after")), (200, b"NOT_FOUND"))
        expect(counts(), "0|0|0")
        print("DC-54 Outbox PASS: caught JOIN failure cannot commit an envelope or subsequent business write")
        with socket.create_connection(("127.0.0.1", second), timeout=10) as conn:
            head = (f"POST /outbox/join HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer {token}\r\n"
                    f"Content-Type: application/json\r\nContent-Length: {len(original)}\r\nConnection: close\r\n\r\n").encode()
            conn.sendall(head + original)
            cutoff = time.monotonic() + 7
            while counts() != "1|1|1":
                if time.monotonic() >= cutoff:
                    raise AssertionError("business row, submission and Outbox did not commit together")
                time.sleep(.03)
            operation = stored_id("killed-after").encode()
            worker.kill()
            worker.wait(timeout=5)
        _, second = start(stack, binary, "outbox", uri, token)
        expect(call("find", body("killed-after"), second), (200, operation))
        expect(call("submit", original, second), (200, operation))
        sql("""
            CREATE TABLE saved_event AS SELECT * FROM nd_outbox;
            DELETE FROM nd_outbox;
        """)
        expect(call("find", body("killed-after")), (200, b"UNKNOWN"))
        expect(call("submit", original, second), (503, b"UNKNOWN"))
        expect(counts(), "1|1|0")
        sql("INSERT INTO nd_outbox SELECT * FROM saved_event; DROP TABLE saved_event;")
        expect(call("find", body("killed-after")), (200, operation))
        expect(call("submit", original, second), (200, operation))
        expect(counts(), "1|1|1")
        expect(call("find-other", body("killed-after")), (200, b"NOT_FOUND"))
        expect(call("find-tenant", body("killed-after")), (200, b"NOT_FOUND"))
        for field, value in {"payload": "changed", "target": "changed", "destination": "changed",
                             "schemaVersion": 2, "subscriptionVersion": 2, "deadline": end + 1}.items():
            fields = {"deadline": end, "payload": "after", field: value}
            expect(call("submit", body("killed-after", **fields)), (409, b"CONFLICT"))
        status, other = call("submit-other", original)
        expect(status, 200)
        if other == operation:
            raise AssertionError("scoped clients were incorrectly deduplicated")
        expect(call("find-other", body("killed-after")), (200, other))

        race = body("race", deadline=end, payload="raced")
        with ThreadPoolExecutor(max_workers=6) as pool:
            futures = [pool.submit(call, "submit", race, to) for to in (port, second) * 3]
            status, result = futures[0].result()
            expect(status, 200)
            for future in futures[1:]:
                expect(future.result(), (200, result))
        expect(counts(), "1|3|3")
        # The original key and request digest still match; the stored envelope no longer does.
        sql("UPDATE nd_outbox SET payload='substituted' WHERE operation_id=:'id';", id=result.decode())
        expect(call("find", body("race")), (200, b"UNKNOWN"))
        for op in ("submit", "join"):
            expect(call(op, race, second), (503, b"UNKNOWN"))
            expect(counts(), "1|3|3")
        sql("UPDATE nd_outbox SET payload='raced' WHERE operation_id=:'id';", id=result.decode())
        expect(call("find", body("race")), (200, result))
        expect(call("submit", race, second), (200, result))
        expect(sql("""
            SELECT destination,target_id,subscription_version,schema_version,kind,reply_mode,payload,delivery_state
            FROM nd_outbox JOIN nd_submission USING (operation_id,namespace,tenant,caller_scope)
            WHERE submission_key='race';
        """), "notifications|ledger|1|1|EVENT|NONE|raced|READY")

        expiry = deadline(5)
        expiring = body("expire", deadline=expiry)
        expect(call("submit", expiring)[0], 200)
        cutoff = time.monotonic() + 8
        while deadline(0) < expiry:
            if time.monotonic() >= cutoff:
                raise AssertionError("expiry deadline did not arrive")
            time.sleep(.05)
        expect(call("find", body("expire")), (200, b"EXPIRED"))
        expect(call("submit", expiring), (409, b"EXPIRED"))
        expect(call("submit", body("expire", deadline=end)), (409, b"CONFLICT"))
        expect(call("submit", body("past", deadline=expiry)), (409, b"ADMISSION_REJECTED"))
        expect(call("submit", body("too-far", deadline=deadline(2_592_010))), (409, b"ADMISSION_REJECTED"))
        expect(call("submit", body("too-large", deadline=end, payload="é" * 8193)), (400, b"INVALID"))
        expect(counts(), "1|4|4")

        # Unavailable storage and a stale or fenced primary cannot claim absence.
        sql("ALTER TABLE nd_submission RENAME TO fixture_submission_unavailable;")
        expect(call("find", body("never")), (200, b"UNKNOWN"))
        sql("ALTER TABLE fixture_submission_unavailable RENAME TO nd_submission;")
        sql("UPDATE nd_outbox_writer SET writable=false;")
        expect(call("find", body("never")), (200, b"UNKNOWN"))
        expect(call("join", body("wrong-writer", deadline=end)), (503, b"UNKNOWN"))
        expect(counts(), "1|4|4")
        sql("UPDATE nd_outbox_writer SET writable=true,generation=2;")
        expect(call("find", body("killed-after")), (200, b"UNKNOWN"))
        expect(call("find-next", body("killed-after")), (200, operation))
        expect(call("find-next", body("never")), (200, b"NOT_FOUND"))
        sql("UPDATE nd_outbox_writer SET generation=1;")

        sql("""
            CREATE SEQUENCE changed_writer;
            CREATE FUNCTION change_writer() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                UPDATE nd_outbox_writer SET generation=generation+1;
                IF FOUND THEN PERFORM nextval('changed_writer'); END IF;
                RETURN NULL;
            END $$;
            CREATE CONSTRAINT TRIGGER change_writer AFTER INSERT ON nd_outbox
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION change_writer();
        """)
        expect(call("join", body("writer-change", deadline=end)), (503, b"UNKNOWN"))
        expect(sql("SELECT is_called FROM changed_writer;"), "t")
        expect(sql("SELECT generation FROM nd_outbox_writer;"), "1")
        expect(counts(), "1|4|4")
        sql("DROP TRIGGER change_writer ON nd_outbox;")
        expect(call("find", body("writer-change")), (200, b"NOT_FOUND"))

        # Fill the remaining key budget with fixture tombstones, then verify a replay still works.
        sql("""
            INSERT INTO nd_submission(namespace,tenant,caller_scope,submission_key,request_digest,retention_until)
            SELECT 'fixture','capacity','fixture',n::text,'v1:sha256:' || repeat('a',64),1
            FROM generate_series(1,4092) n;
        """)
        expect(call("submit", body("over-capacity", deadline=end)), (409, b"ADMISSION_REJECTED"))
        expect(call("submit", original), (200, operation))
        expect(counts(), "1|4096|4")
        print("DC-29 bounded Outbox PASS: lost response, isolated recovery, replay, conflicts, expiry and unknown")
        print("DC-54 bounded Outbox PASS: prepared JOIN, atomic rollback and crash, escaped and child scope rejection")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    focused = parser.add_mutually_exclusive_group()
    focused.add_argument("--statement-admission-only", action="store_true")
    focused.add_argument("--ddl-admission-only", action="store_true")
    focused.add_argument("--check-race-only", action="store_true")
    focused.add_argument("--wrong-writer-only", action="store_true")
    args = parser.parse_args()
    binary = str(args.binary.resolve())
    if args.wrong_writer_only:
        wrong_writer_rollback(binary)
        raise SystemExit(0)
    if not args.statement_admission_only and not args.ddl_admission_only:
        check_admission_race(binary)
        check_admission_race(binary, domain=True)
    if args.check_race_only:
        raise SystemExit(0)
    if not args.statement_admission_only:
        ddl_admission(binary)
    if args.ddl_admission_only:
        raise SystemExit(0)
    statement_admission(binary)
    if args.statement_admission_only:
        raise SystemExit(0)
    verify_persisted_event(binary)
    wrong_writer_rollback(binary)
    unfinished_child(binary)
    bridge_rollback(binary)
    mixed_deadlines(binary)
    run(binary)
