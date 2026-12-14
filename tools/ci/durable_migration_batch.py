"""Durable migration: Neton HTTP and PostgreSQL batch/cutover crash and replay."""
import argparse
import hashlib
import http.client
import json
import secrets
import socket
import time
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from pathlib import Path

from durable_dc03 import database, expect, hold_table, request, start


def reject_deferred_change(sql, call, operation, body, change):
    before = sql("SELECT to_jsonb(c) FROM nd_migration_control c;")
    sql(f"""
        CREATE SEQUENCE control_fault;
        CREATE FUNCTION change_control() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
            IF nextval('control_fault')=1 THEN
                {change};
            END IF;
            RETURN NULL;
        END $$;
        CREATE CONSTRAINT TRIGGER control_fault AFTER UPDATE ON nd_migration_control
            DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION change_control();
    """)
    expect(call(operation, body), (409, b"CONFLICT"))
    expect(sql("SELECT is_called FROM control_fault;"), "t")
    expect(sql("SELECT to_jsonb(c) FROM nd_migration_control c;"), before)
    sql("DROP TRIGGER control_fault ON nd_migration_control; DROP FUNCTION change_control(); DROP SEQUENCE control_fault;")


def reject_before_flush(sql, table, attempt, expected=b"UNFINISHED_CHILD"):
    before = sql("SELECT to_jsonb(c) FROM nd_migration_control c ORDER BY resource_id;")
    # Sequence advances survive rollback, unlike the callback's own writes.
    sql(f"""
        CREATE SEQUENCE fixture_migration_flush;
        CREATE FUNCTION witness_migration_flush() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
            PERFORM nextval('fixture_migration_flush');
            RETURN NEW;
        END $$;
        CREATE CONSTRAINT TRIGGER witness_flush AFTER INSERT OR UPDATE ON {table}
            DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION witness_migration_flush();
    """)
    expect(attempt(), (409, expected))
    expect(sql("SELECT is_called FROM fixture_migration_flush;"), "f")
    expect(sql("SELECT to_jsonb(c) FROM nd_migration_control c ORDER BY resource_id;"), before)


def finish_flush_probe(sql, table, *, retried=True):
    expect(sql("SELECT is_called FROM fixture_migration_flush;"), "t" if retried else "f")
    sql(f"DROP TRIGGER witness_flush ON {table}; DROP FUNCTION witness_migration_flush(); "
        "DROP SEQUENCE fixture_migration_flush;")


def run(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("migration"))
        auth = secrets.token_hex(32)
        worker, port = start(stack, binary, "migration", uri, auth)

        def call(op, body, at=None):
            return request(at or port, f"/migration/{op}", body, auth)

        def snapshot():
            return sql("""
                SELECT cursor_pos,manifest_version,coalesce(verified_version::text,'-'),phase,
                    (SELECT count(*) FROM nd_migration_batch), (SELECT count(*) FROM fixture_import)
                FROM nd_migration_control;
            """)

        def copy(value):
            status, body = call("copy", f"controller|{value}")
            expect(status, 200)
            return body.decode()

        first = "controller|first|0|0|1|one||legacy-a|message-a:42"
        initial = "0|0|-|FROZEN|0|0"
        expect(request(port, "/migration/batch", first), (401, b"unauthorized"))

        def reject_failed_join(operation, body, table):
            reject_before_flush(sql, table, lambda: call("abort-" + operation, body), b"CONFLICT")
            finish_flush_probe(sql, table, retried=False)

        reject_failed_join("batch", first, "fixture_import")
        late_binding = """
            INSERT INTO nd_migration_cutover(resource_id,migration_id,source_resource,source_epoch,
                target_resource,target_incarnation,target_epoch,source_snapshot_digest,activation_group)
            VALUES(NEW.resource_id,NEW.migration_id,'late-source',1,NEW.resource_id,gen_random_uuid(),2,
                repeat('a',64),repeat('b',64))"""
        reject_deferred_change(sql, call, "batch", first, late_binding)
        expect(sql("SELECT count(*) FROM nd_migration_cutover;"), "0")
        reject_deferred_change(sql, call, "batch", first, "CREATE TABLE public.nd_inbox_restore_quarantine(reason text)")
        expect(snapshot(), initial)
        expect(sql("SELECT count(*) FROM nd_migration_mapping;"), "0")
        with ThreadPoolExecutor(max_workers=1) as pool:
            with hold_table(sql, "migration_commit_gate") as blocked:
                pending = pool.submit(call, "batch", first, port)
                blocked(1)
                expect(snapshot(), initial)
                worker.kill()
                worker.wait(timeout=5)
                try:
                    pending.result(timeout=10)
                except (OSError, http.client.HTTPException):
                    pass
                else:
                    raise AssertionError("uncommitted receipt escaped the target")
        expect(snapshot(), initial)
        expect(sql("SELECT count(*) FROM nd_migration_mapping;"), "0")

        _, port = start(stack, binary, "migration", uri, auth)
        second_worker, other_port = start(stack, binary, "migration", uri, auth)
        reject_before_flush(sql, "fixture_import", lambda: call("batch-child", first))
        expect(snapshot(), initial)
        expect(sql("SELECT count(*) FROM nd_migration_mapping;"), "0")
        with ThreadPoolExecutor(max_workers=3) as pool:
            with hold_table(sql, "migration_commit_gate") as blocked:
                winning = pool.submit(call, "batch", first, port)
                blocked(1)
                replay = pool.submit(call, "batch", first, other_port)
                competing = pool.submit(call, "batch", "controller|competing|0|0|2|other", other_port)
                blocked(3)
                expect(snapshot(), initial)
            status, original = winning.result()
            expect(status, 200)
            expect(replay.result(), (200, original))
            expect(competing.result(), (409, b"CONFLICT"))
        receipt = json.loads(original)
        expect(receipt["receiptId"], sql("SELECT receipt_id::text FROM nd_migration_batch WHERE batch_id='first';"))
        expect(snapshot(), "1|1|-|FROZEN|1|1")
        finish_flush_probe(sql, "fixture_import")
        first_target = sql("SELECT target_id::text FROM nd_migration_mapping WHERE source_resource='legacy-a';")
        if not first_target:
            raise AssertionError("first mapping did not commit")
        expect(call("batch", "controller|first|0|0|1|changed||legacy-a|message-a:42"), (409, b"CONFLICT"))
        digest_one = hashlib.sha256(b"1:one").hexdigest()
        expect(call("verify", f"controller|1|{digest_one}"), (200, b"VERIFIED"))
        expect(snapshot(), "1|1|1|FROZEN|1|1")

        # Deliberately never consume the HTTP response. Prove the commit via PostgreSQL, then kill and restart the endpoint.
        wrong_key = copy("wrong")
        expect(call("batch", f"controller|second|1|1|2|two|{wrong_key}|legacy-b|message-b:42"), (409, b"CONFLICT"))
        expect(snapshot(), "1|1|1|FROZEN|1|1")
        winning_key = copy("two")
        second = f"controller|second|1|1|2|two|{winning_key}|legacy-b|message-b:42".encode()
        sql("""
            CREATE SEQUENCE checkpoint_fault;
            CREATE FUNCTION damage_checkpoint() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                CASE TG_ARGV[0]
                    WHEN 'cursor' THEN NEW.cursor_pos := NEW.cursor_pos+1;
                    WHEN 'token' THEN NEW.controller_token := 'other';
                    WHEN 'receipt' THEN UPDATE nd_migration_batch SET receipt_id=gen_random_uuid() WHERE batch_id='second';
                    WHEN 'mapping' THEN UPDATE nd_migration_mapping SET external_idempotency_key='changed' WHERE batch_id='second';
                    WHEN 'binding' THEN UPDATE nd_migration_batch_payload SET size_bytes=size_bytes+1 WHERE batch_id='second';
                END CASE;
                PERFORM nextval('checkpoint_fault');
                RETURN NEW;
            END $$;
        """)
        for index, fault in enumerate(("cursor", "token", "receipt", "mapping", "binding"), 1):
            sql("""
                CREATE TRIGGER damage_checkpoint BEFORE UPDATE OF cursor_pos ON nd_migration_control
                    FOR EACH ROW EXECUTE FUNCTION damage_checkpoint(:'fault');
            """, fault=fault)
            expect(call("batch", second, other_port), (409, b"CONFLICT"))
            expect(sql("SELECT last_value,is_called FROM checkpoint_fault;"), f"{index}|t")
            expect(snapshot(), "1|1|1|FROZEN|1|1")
            expect(sql("SELECT controller_token,verified_digest FROM nd_migration_control;"), f"controller|{digest_one}")
            expect(sql("SELECT count(*) FROM nd_migration_mapping;"), "1")
            expect(sql("SELECT count(*) FROM nd_migration_batch_payload;"), "0")
            expect(sql("SELECT state FROM nd_payload WHERE object_key=:'key';", key=winning_key), "STAGED")
            sql("DROP TRIGGER damage_checkpoint ON nd_migration_control;")
        sql("DROP FUNCTION damage_checkpoint(); DROP SEQUENCE checkpoint_fault;")
        for change in (
            "UPDATE nd_migration_batch SET receipt_id=gen_random_uuid() WHERE batch_id='second'",
            "UPDATE nd_migration_mapping SET external_idempotency_key='changed' WHERE batch_id='second'",
            "UPDATE nd_migration_batch_payload SET size_bytes=size_bytes+1 WHERE batch_id='second'",
            "DELETE FROM nd_payload_ref WHERE object_key IN (SELECT object_key FROM nd_migration_batch_payload WHERE batch_id='second')",
            "UPDATE nd_payload SET digest=repeat('0',64) WHERE object_key IN (SELECT object_key FROM nd_migration_batch_payload WHERE batch_id='second')",
            "UPDATE nd_payload SET retain_until=retain_until-interval '1 second' WHERE object_key IN (SELECT object_key FROM nd_migration_batch_payload WHERE batch_id='second')",
            "UPDATE nd_migration_control SET controller_until=controller_until+interval '1 hour'",
        ):
            reject_deferred_change(sql, call, "batch", second, change)
            expect(snapshot(), "1|1|1|FROZEN|1|1")
            expect(sql("SELECT count(*) FROM nd_migration_mapping;"), "1")
            expect(sql("SELECT count(*) FROM nd_migration_batch_payload;"), "0")
            expect(sql("SELECT state FROM nd_payload WHERE object_key=:'key';", key=winning_key), "STAGED")
        print("DC-50 checkpoint PASS: cursor, token, receipt, mapping and payload drift each roll back the batch")
        with socket.create_connection(("127.0.0.1", other_port), timeout=10) as conn:
            head = (f"POST /migration/batch HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer {auth}\r\n"
                    f"Content-Length: {len(second)}\r\nConnection: close\r\n\r\n").encode()
            conn.sendall(head + second)
            deadline = time.monotonic() + 7
            while snapshot() != "2|2|-|FROZEN|2|2":
                if time.monotonic() >= deadline:
                    raise AssertionError("second commit not visible as a single checkpoint")
                time.sleep(.03)
            second_target = sql("SELECT target_id::text FROM nd_migration_mapping WHERE source_resource='legacy-b';")
            if not second_target or first_target == second_target:
                raise AssertionError("the two legacy resources did not receive distinct committed IDs")
            second_worker.kill()
            second_worker.wait(timeout=5)
        _, other_port = start(stack, binary, "migration", uri, auth)
        retry_key = copy("two")
        if retry_key == winning_key:
            raise AssertionError("retry did not use a fresh physical object key")
        retry = f"controller|second|1|1|2|two|{retry_key}|legacy-b|message-b:42"
        status, body = call("batch", retry, other_port)
        expect(status, 200)
        expect(json.loads(body), {"id": "second", "cursor": 2, "manifestVersion": 2,
                                  "receiptId": sql("SELECT receipt_id::text FROM nd_migration_batch WHERE batch_id='second';"),
                                  "bindings": [{"slot": "body", "tenant": "migration-target", "objectKey": winning_key,
                                                "digest": hashlib.sha256(b"two").hexdigest(), "sizeBytes": 3}]})
        expect(call("batch", second, other_port), (200, body))
        expect(call("batch", retry.replace("|two|", "|changed|")), (409, b"CONFLICT"))
        expect(sql("""
            SELECT b.object_key, r.owner='neton-migration:' || m.receipt_id::text
            FROM nd_migration_batch_payload b JOIN nd_payload_ref r USING (tenant,object_key)
            JOIN nd_migration_batch m USING (resource_id,migration_id,batch_id);
        """), f"{winning_key}|t")
        expect(sql("SELECT count(*) FROM nd_payload_ref;"), "1")
        sql("UPDATE nd_payload SET retain_until=clock_timestamp(), upload_until=clock_timestamp();")
        expect(call("collect", "controller"), (200, b"2"))
        expect(sql("SELECT object_key,value FROM fixture_copy;"), f"{winning_key}|two")
        expect(sql("SELECT state,count(*) FROM nd_payload GROUP BY state ORDER BY state;"), "DELETED|2\nLIVE|1")
        expect(call("batch", retry, other_port), (200, body))
        expect(sql("""
            SELECT source_resource, source_key, external_idempotency_key, i.external_key, i.value, target_id
            FROM nd_migration_mapping m JOIN fixture_import i USING (target_id) ORDER BY source_resource;
        """), f"legacy-a|42|message-a:42|message-a:42|one|{first_target}\n"
              f"legacy-b|42|message-b:42|message-b:42|two|{second_target}")
        expect(call("batch", "controller|third|2|2|3|two||legacy-b|changed-key:42"), (409, b"CONFLICT"))
        expect(call("batch", "controller|third|2|2|3|changed||legacy-b|message-b:42"), (409, b"CONFLICT"))
        expect(snapshot(), "2|2|-|FROZEN|2|2")
        expect(call("verify", f"controller|1|{digest_one}"), (409, b"CONFLICT"))
        expect(call("activate", f"controller|1|{digest_one}"), (409, b"CONFLICT"))
        contents = sql("SELECT string_agg(source_id::text || ':' || value,',' ORDER BY source_id) FROM fixture_import;")
        expect(contents, "1:one,2:two")
        manifest = sql("""
            SELECT b.object_key, b.digest, b.size_bytes FROM nd_migration_batch_payload b
            JOIN fixture_copy c USING (object_key)
            WHERE b.digest=encode(sha256(convert_to(c.value,'UTF8')),'hex') AND b.size_bytes=octet_length(c.value);
        """)
        expect(manifest, f"{winning_key}|{hashlib.sha256(b'two').hexdigest()}|3")
        digest = hashlib.sha256(f"{contents}|{manifest}|{first_target}|{second_target}".encode()).hexdigest()
        reject_deferred_change(sql, call, "verify", f"controller|2|{digest}",
                               "UPDATE nd_migration_control SET verified_digest=repeat('c',64)")
        reject_deferred_change(sql, call, "verify", f"controller|2|{digest}", late_binding)
        expect(call("verify", f"controller|2|{digest}"), (200, b"VERIFIED"))
        reject_deferred_change(sql, call, "activate", f"controller|2|{digest}", late_binding)
        expect(sql("SELECT count(*) FROM nd_migration_cutover;"), "0")
        reject_failed_join("activate", f"controller|2|{digest}", "nd_migration_control")
        reject_deferred_change(sql, call, "activate", f"controller|2|{digest}",
                               "CREATE TABLE public.nd_payload_restore_quarantine(reason text)")
        reject_deferred_change(sql, call, "activate", f"controller|2|{digest}",
                               "UPDATE nd_migration_control SET cursor_pos=cursor_pos+1")
        activation_key = f"controller|2|{digest}"
        reject_before_flush(sql, "nd_migration_control", lambda: call("activate-child", activation_key))
        expect(snapshot(), "2|2|2|FROZEN|2|2")
        expect(call("activate", activation_key), (200, b"ACTIVATED"))
        finish_flush_probe(sql, "nd_migration_control")
        expect(call("batch", "controller|third|2|2|3|three"), (409, b"CONFLICT"))
        expect(snapshot(), "2|2|2|ACTIVATED|2|2")
        print("DC-50 PASS: no partial checkpoint, concurrent replay, commit recovery, stale manifest cannot activate")
        print("DC-34 PASS: scoped legacy ID mapping, distinct UUIDs, unchanged external keys, no duplicate import")
        print("DC-53 PASS: fresh attempt after lost receipt returns original binding, orphan is collected, changed content conflicts")


def controller_recovery(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("migration"))
        auth = secrets.token_hex(32)
        old_worker, port_a = start(stack, binary, "migration", uri, auth)
        _, port_b = start(stack, binary, "migration", uri, auth)

        def call(op, body, port=port_b):
            return request(port, f"/migration/{op}", body, auth)

        def phase():
            return sql("SELECT phase,cursor_pos,manifest_version,coalesce(verified_version::text,'-') FROM nd_migration_control;")

        initial = hashlib.sha256(b"").hexdigest()
        expect(call("verify", f"controller|0|{initial}"), (200, b"VERIFIED"))
        expect(call("takeover", "controller"), (409, b"CONFLICT"))
        expect(call("misuse", "controller"), (409, b"CONFLICT"))
        expect(phase(), "FROZEN|0|0|0")

        with ThreadPoolExecutor(max_workers=1) as pool:
            with hold_table(sql, "migration_commit_gate") as blocked:
                sql("UPDATE nd_migration_control SET controller_until=clock_timestamp()+interval '2 seconds';")
                pending = pool.submit(call, "batch", "controller|locked|0|0|1|locked", port_a)
                blocked(1)
                # Shared gate has been acquired. Both maintenance paths must return rather than wait on the row.
                expect(call("renew", "controller"), (409, b"CONFLICT"))
                expect(call("activate", f"controller|0|{initial}"), (409, b"CONFLICT"))
                deadline = time.monotonic() + 4
                while sql("SELECT controller_until<=clock_timestamp() FROM nd_migration_control;") != "t":
                    if time.monotonic() >= deadline:
                        raise AssertionError("controller did not expire while holding the gate")
                    time.sleep(.03)
                expect(call("takeover", "controller"), (409, b"CONFLICT"))
                expect(phase(), "FROZEN|0|0|0")
            status, receipt = pending.result()
            expect(status, 200)
        expect(phase(), "FROZEN|1|1|-")
        reject_deferred_change(sql, call, "takeover", "controller",
                               "UPDATE nd_migration_control SET controller_token='substituted'")
        reject_deferred_change(sql, call, "takeover", "controller",
                               "UPDATE nd_migration_control SET manifest_version=manifest_version+1")
        status, body = call("takeover", "controller")
        expect(status, 200)
        token = body.decode()
        if token == "controller":
            raise AssertionError("takeover reused the old controller token")
        expect(call("takeover", "controller"), (409, b"CONFLICT"))
        expect(call("batch", "controller|old|1|1|2|stale", port_a), (409, b"CONFLICT"))
        expect(call("verify", f"controller|1|{initial}", port_a), (409, b"CONFLICT"))
        expect(call("batch", f"{token}|locked|0|0|1|locked"), (200, receipt))
        expect(call("verify", f"{token}|0|{initial}"), (409, b"CONFLICT"))
        expect(call("activate", f"{token}|0|{initial}"), (409, b"CONFLICT"))
        reject_deferred_change(sql, call, "renew", token,
                               "UPDATE nd_migration_control SET controller_until=controller_until+interval '1 hour'")
        expect(call("renew", token), (200, b"RENEWED"))
        expect(call("batch", f"{token}|locked|0|0|1|locked"), (200, receipt))
        print("DC-46/DC-50 PASS: deferred token, lease and checkpoint replacement rolled back; receipt unchanged")
        old_worker.kill()
        old_worker.wait(timeout=5)
        _, port_a = start(stack, binary, "migration", uri, auth)
        expect(call("batch", "controller|old|1|1|2|stale", port_a), (409, b"CONFLICT"))
        expect(phase(), "FROZEN|1|1|-")
        expect(sql("SELECT source_id,value FROM fixture_import;"), "1|locked")
        print("DC-46/DC-47/DC-49 target PASS: bounded gate, valid locked batch survives expiry, old token fenced, no automatic activation")


def cross_db_cutover(binary):
    with ExitStack() as stack:
        auth = secrets.token_hex(32)
        source, source_sql = stack.enter_context(database("migration"))
        target_a, sql_a = stack.enter_context(database("migration"))
        target_b, sql_b = stack.enter_context(database("migration"))
        plan = dict(migration="plan", planDigest="a" * 64, sourceResource="origin", sourceEpoch=7,
                    targetResource="dest-a", targetIncarnation="aaaaaaaa-aaaa-4aaa-aaaa-aaaaaaaaaaaa",
                    targetEpoch=8, sourceSnapshotDigest=hashlib.sha256(b"frozen origin").hexdigest())
        other = dict(plan, planDigest="b" * 64, targetResource="dest-b",
                     targetIncarnation="bbbbbbbb-bbbb-4bbb-bbbb-bbbbbbbbbbbb")
        digest = hashlib.sha256(b"verified imported manifest").hexdigest()

        def provision(sql, local, identity):
            sql("""
                INSERT INTO nd_migration_control(resource_id,migration_id,plan_digest,controller_token,controller_until,phase)
                VALUES (:'local',:'migration',:'planDigest','controller',clock_timestamp()+interval '1 hour','FROZEN');
                INSERT INTO nd_migration_cutover(resource_id,migration_id,source_resource,source_epoch,target_resource,
                    target_incarnation,target_epoch,source_snapshot_digest)
                VALUES (:'local',:'migration',:'sourceResource',:'sourceEpoch',:'targetResource',
                    :'targetIncarnation',:'targetEpoch',:'sourceSnapshotDigest');
            """, local=local, **identity)

        def launch(uri, local, peer=None):
            config = {"RESOURCE": local}
            if peer is not None:
                config["PEER"] = f"http://127.0.0.1:{peer}"
            return start(stack, binary, "migration", uri, auth, cutover=config)

        def body(identity=plan, token="controller", manifest=digest):
            return json.dumps(dict(plan=identity, token=token, version=1, digest=manifest)).encode()

        def call(port, op, payload=None):
            return request(port, f"/migration/cutover/{op}", body() if payload is None else payload, auth)

        provision(source_sql, "origin", plan)
        provision(sql_a, "dest-a", plan)
        provision(sql_b, "dest-b", other)
        # Stop just before the source transaction publishes retirement.
        source_sql("""
            CREATE TRIGGER hold_retirement BEFORE UPDATE OF phase ON nd_migration_control
            FOR EACH ROW WHEN (NEW.phase='RETIRED') EXECUTE FUNCTION hold_migration_commit();
        """)
        _, reserve_a = launch(target_a, "dest-a")
        _, reserve_b = launch(target_b, "dest-b")
        _, origin_a = launch(source, "origin", reserve_a)
        _, origin_b = launch(source, "origin", reserve_b)
        worker, dest_a = launch(target_a, "dest-a", origin_a)
        _, dest_b = launch(target_b, "dest-b", origin_b)
        status, reservation = call(reserve_b, "reservation", body(other))
        expect(status, 200)
        expect(json.loads(reservation), other)
        expect(call(dest_a, "activate"), (409, b"CONFLICT"))
        expect(call(origin_a, "retirement"), (404, b"NOT_FOUND"))
        expect(call(origin_a, "retire"), (409, b"CONFLICT"))  # No verified source snapshot.
        expect(request(origin_a, "/migration/verify", f"controller|0|{plan['sourceSnapshotDigest']}", auth),
               (200, b"VERIFIED"))
        expect(request(dest_a, "/migration/batch", "controller|copy|0|0|1|imported", auth)[0], 200)
        expect(request(dest_a, "/migration/verify", f"controller|1|{digest}", auth), (200, b"VERIFIED"))
        expect(request(dest_a, "/migration/activate", f"controller|1|{digest}", auth), (409, b"CONFLICT"))
        expect(call(dest_a, "activate"), (409, b"CONFLICT"))  # Verified target alone cannot open.

        source_sql("""
            CREATE SEQUENCE bad_retirement;
            CREATE FUNCTION substitute_manifest() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                NEW.outbox_manifest := repeat('a',64);
                PERFORM nextval('bad_retirement');
                RETURN NEW;
            END $$;
            CREATE TRIGGER substitute_manifest BEFORE INSERT ON nd_migration_retirement
                FOR EACH ROW EXECUTE FUNCTION substitute_manifest();
        """)
        expect(call(origin_a, "retire"), (409, b"CONFLICT"))
        expect(source_sql("""
            SELECT is_called,phase,(SELECT count(*) FROM nd_migration_retirement)
            FROM bad_retirement CROSS JOIN nd_migration_control WHERE resource_id='origin';
        """), "t|FROZEN|0")
        source_sql("DROP TRIGGER substitute_manifest ON nd_migration_retirement;")
        # V014 must reject receipt replacement itself. Then change a writable control
        # field to prove the runtime checks the same transaction after deferred writes.
        reject_deferred_change(source_sql, lambda op, data: call(origin_a, op, data), "retire", body(), """
            BEGIN
                UPDATE nd_migration_retirement SET receipt_id=gen_random_uuid();
                RAISE EXCEPTION 'retirement receipt was mutable';
            EXCEPTION WHEN check_violation THEN
                UPDATE nd_migration_control SET controller_until=controller_until+interval '1 hour';
            END
        """)
        expect(source_sql("SELECT count(*) FROM nd_migration_retirement;"), "0")
        expect(call(dest_a, "activate"), (409, b"CONFLICT"))

        with ThreadPoolExecutor(max_workers=1) as pool:
            with hold_table(source_sql, "migration_commit_gate") as blocked:
                pending = pool.submit(call, origin_a, "retire")
                blocked(1)
                expect(call(origin_b, "retire", body(other)), (409, b"CONFLICT"))
                expect(call(origin_a, "retirement"), (404, b"NOT_FOUND"))
                expect(call(dest_a, "activate"), (409, b"CONFLICT"))
                expect(source_sql("SELECT count(*) FROM nd_migration_retirement;"), "0")
            status, receipt_wire = pending.result()
        expect(status, 200)
        retirement = json.loads(receipt_wire)
        expect(retirement["plan"], plan)
        expect(source_sql("SELECT receipt_id::text FROM nd_migration_retirement;"), retirement["receiptId"])
        expect(call(origin_b, "retire", body(other)), (409, b"CONFLICT"))
        expect(call(dest_b, "activate", body(other)), (409, b"CONFLICT"))
        expect(call(dest_a, "activate", body(manifest="f" * 64)), (409, b"CONFLICT"))
        expect(call(dest_a, "activate", body(dict(plan, targetIncarnation=other["targetIncarnation"]))),
               (409, b"CONFLICT"))

        sql_a("""
            CREATE SEQUENCE bad_activation;
            CREATE FUNCTION substitute_proof() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                NEW.retirement_id := gen_random_uuid();
                PERFORM nextval('bad_activation');
                RETURN NEW;
            END $$;
            CREATE TRIGGER substitute_proof BEFORE INSERT ON nd_migration_activation
                FOR EACH ROW EXECUTE FUNCTION substitute_proof();
        """)
        expect(call(dest_a, "activate"), (409, b"CONFLICT"))
        expect(sql_a("""
            SELECT is_called,phase,(SELECT count(*) FROM nd_migration_activation),
                (SELECT count(*) FROM fixture_import WHERE value='opened')
            FROM bad_activation CROSS JOIN nd_migration_control WHERE resource_id='dest-a';
        """), "t|FROZEN|0|0")
        sql_a("DROP TRIGGER substitute_proof ON nd_migration_activation;")
        reject_deferred_change(sql_a, lambda op, data: call(dest_a, op, data), "activate", body(), """
            BEGIN
                UPDATE nd_migration_activation SET retirement_id=gen_random_uuid();
                RAISE EXCEPTION 'activation proof was mutable';
            EXCEPTION WHEN check_violation THEN
                UPDATE nd_migration_control SET cursor_pos=cursor_pos+1;
            END
        """)
        expect(sql_a("SELECT count(*) FROM nd_migration_activation;"), "0")
        expect(sql_a("SELECT count(*) FROM fixture_import WHERE value='opened';"), "0")
        expect(call(origin_a, "retirement"), (200, receipt_wire))
        print("DC-47/DC-48 PASS: substituted retirement manifest and activation proof cannot commit")

        # Rebuild the same logical target in a separate database, with a registered new
        # incarnation and epoch. Both targets reach the same authoritative source.
        rebuilt, rebuilt_sql = stack.enter_context(database("migration"))
        new_generation = dict(plan, planDigest="c" * 64, targetEpoch=plan["targetEpoch"] + 1,
                              targetIncarnation="cccccccc-cccc-4ccc-accc-cccccccccccc")
        provision(rebuilt_sql, "dest-a", new_generation)
        # The legacy batch fixture hardcodes the original plan digest. Seed the rebuilt
        # import and its checkpoint together, then verify through the cutover endpoint.
        rebuilt_sql("""
            BEGIN;
            INSERT INTO fixture_import(source_id,value) VALUES (1,'imported');
            INSERT INTO nd_migration_batch(resource_id,migration_id,batch_id,request_digest,
                cursor_before,cursor_after,manifest_version)
            VALUES ('dest-a','plan','copy',:'batch_digest',0,1,1);
            UPDATE nd_migration_control SET cursor_pos=1,manifest_version=1 WHERE resource_id='dest-a';
            COMMIT;
        """, batch_digest=hashlib.sha256(b"plan:v1|0|1|imported").hexdigest())
        _, rebuilt_port = launch(rebuilt, "dest-a", origin_a)
        status, reservation = call(rebuilt_port, "reservation", body(new_generation))
        expect(status, 200)
        expect(json.loads(reservation), new_generation)
        expect(call(rebuilt_port, "verify", body(new_generation)), (200, b"VERIFIED"))
        expect(call(origin_a, "retirement"), (200, receipt_wire))
        expect(call(rebuilt_port, "activate"), (409, b"CONFLICT"))
        expect(call(rebuilt_port, "activate", body(new_generation)), (409, b"CONFLICT"))
        expect(call(rebuilt_port, "activation", body(new_generation)), (404, b"NOT_FOUND"))

        payload = body()
        reject_before_flush(sql_a, "fixture_import", lambda: call(dest_a, "activate-child", payload))
        expect(sql_a("SELECT count(*) FROM nd_migration_activation;"), "0")
        expect(sql_a("SELECT count(*) FROM fixture_import WHERE source_id=0;"), "0")
        expect(call(dest_a, "activation"), (404, b"NOT_FOUND"))

        # Drop the response after a PostgreSQL witness sees the original activation receipt and local effect.
        with socket.create_connection(("127.0.0.1", dest_a), timeout=10) as conn:
            head = (f"POST /migration/cutover/activate HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer {auth}\r\n"
                    f"Content-Type: application/json\r\nContent-Length: {len(payload)}\r\nConnection: close\r\n\r\n").encode()
            conn.sendall(head + payload)
            deadline = time.monotonic() + 7
            while True:
                activation = sql_a("""
                    SELECT a.receipt_id,a.retirement_id FROM nd_migration_activation a
                    JOIN nd_migration_control c USING (resource_id,migration_id)
                    WHERE c.phase='ACTIVATED' AND EXISTS (SELECT 1 FROM fixture_import WHERE value='opened');
                """)
                if activation:
                    break
                if time.monotonic() >= deadline:
                    raise AssertionError("target activation did not commit atomically")
                time.sleep(.03)
            worker.kill()
            worker.wait(timeout=5)

        finish_flush_probe(sql_a, "fixture_import")
        sql_a("UPDATE nd_migration_control SET controller_until=clock_timestamp() WHERE resource_id='dest-a';")
        _, dest_a = launch(target_a, "dest-a")  # No source round trip is needed to recover original receipt.
        status, original = call(dest_a, "activation", body(token=""))
        expect(status, 200)
        receipt = json.loads(original)
        expect(receipt, dict(plan=plan, retirementId=retirement["receiptId"], receiptId=activation.split("|")[0],
                             manifestVersion=1, manifestDigest=digest))
        expect(activation.split("|")[1], retirement["receiptId"])
        expect(call(dest_a, "activate"), (200, original))
        expect(call(rebuilt_port, "activation"), (409, b"CONFLICT"))
        expect(call(rebuilt_port, "activate"), (409, b"CONFLICT"))
        expect(call(rebuilt_port, "activate", body(new_generation)), (409, b"CONFLICT"))
        expect(rebuilt_sql("SELECT phase FROM nd_migration_control WHERE resource_id='dest-a';"), "FROZEN")
        expect(rebuilt_sql("SELECT count(*) FROM nd_migration_activation;"), "0")
        expect(rebuilt_sql("SELECT value FROM fixture_import ORDER BY source_id;"), "imported")
        expect(call(dest_a, "activation", body(manifest="f" * 64)), (409, b"CONFLICT"))
        expect(call(origin_b, "retire", body(other)), (409, b"CONFLICT"))
        expect(call(origin_a, "retirement"), (200, receipt_wire))
        expect(request(origin_a, "/migration/takeover", "controller", auth), (409, b"CONFLICT"))
        expect(request(origin_a, "/migration/batch", "controller|late|0|0|1|late", auth), (409, b"CONFLICT"))
        expect(request(dest_a, "/migration/batch", "controller|late|1|1|2|late", auth), (409, b"CONFLICT"))
        expect(source_sql("SELECT phase FROM nd_migration_control WHERE resource_id='origin';"), "RETIRED")
        expect(sql_a("SELECT value FROM fixture_import ORDER BY source_id;"), "opened\nimported")
        expect(sql_b("SELECT phase FROM nd_migration_control WHERE resource_id='dest-b';"), "FROZEN")
        expect(sql_b("SELECT count(*) FROM nd_migration_activation;"), "0")
        print("DC-48 cutover PASS: one destination, source stays retired, original activation recovered after response loss")
        print("DC-52 target generation PASS: rebuilt target stayed frozen, original target replay recovered its receipt")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    binary = parser.parse_args().binary.resolve(strict=True)
    run(binary)
    controller_recovery(binary)
    cross_db_cutover(binary)
