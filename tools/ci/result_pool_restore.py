"""Restore a copied RESULT pool target into an isolated, sealed fixture."""
import json
import subprocess
from pathlib import Path
from tempfile import TemporaryDirectory

from durable_dc03 import ROOT, expect
from durable_external_payload_migration import restore_quarantined_target


POOL_TABLES = (
    "nd_async_result_pool", "nd_async_result_pool_member", "nd_async_result_pool_charge",
    "nd_result_pool_move", "nd_result_pool_move_scope", "nd_result_pool_move_work",
)
EVIDENCE = POOL_TABLES + (
    "nd_inbox_cutover", "nd_async_inbox", "nd_async_result_outbox",
    "nd_migration_control", "nd_migration_cutover", "nd_migration_batch", "nd_migration_activation",
)


def _evidence(sql, extra=(), *, tables=EVIDENCE):
    # Compare whole rows, including original batch receipts, group binding and RESULT wire.
    return sql(" UNION ALL ".join(
        f"SELECT '{table}' AS relation, to_jsonb(t) AS evidence FROM public.{table} t"
        for table in tables + extra
    ) + " ORDER BY relation, evidence;")


def _check_target(sql, expected_charges, activated, successor=False):
    expect(sql("SELECT generation FROM nd_inbox_restore_quarantine;"), "1")
    expect(sql("SELECT count(*) FROM nd_result_pool_move_work;"), "0")
    expect(sql("""
        SELECT c.phase FROM nd_result_pool_move m
        JOIN nd_migration_control c USING (resource_id)
        JOIN nd_migration_cutover p USING (resource_id,migration_id)
        WHERE m.standby AND m.resource_id=p.target_resource AND m.snapshot->'offer'=m.offer
          AND c.manifest_version>0 AND c.verified_version=c.manifest_version
          AND c.verified_digest=p.source_snapshot_digest
          AND EXISTS (SELECT FROM nd_migration_batch b WHERE b.resource_id=c.resource_id
                      AND b.manifest_version=c.manifest_version AND b.cursor_after=c.cursor_pos);
    """), "ACTIVATED" if activated else "FROZEN")
    snapshot = json.loads(sql("SELECT snapshot FROM nd_result_pool_move;"))
    expect(snapshot["chargeIds"], expected_charges)
    expect(sql("SELECT receipt_id FROM nd_result_pool_move_required_charge ORDER BY receipt_id;").splitlines(),
           expected_charges)
    expect(sql("SELECT receipt_id FROM nd_async_result_pool_charge ORDER BY receipt_id;").splitlines(),
           expected_charges if activated else [])

    move = snapshot["offer"]["move"]
    roster = sorted((s["namespace"], s["tenant"], s["source"], s["target"]) for s in move["scopes"])
    for table in ("nd_result_pool_move_scope", "nd_inbox_cutover", "nd_async_result_pool_member"):
        rows = sql(f"SELECT json_build_array(namespace,tenant,source_id,target_id) FROM {table};")
        expect(sorted(tuple(json.loads(row)) for row in rows.splitlines()),
               [] if table == "nd_async_result_pool_member" and not activated else roster)
    expect(sql("SELECT bool_and(standby AND result_pool_managed AND opened=:'opened') FROM nd_inbox_cutover;",
               opened=activated and not successor), "t")
    expect(sql("SELECT pool_id,outstanding_limit FROM nd_async_result_pool;"),
           f"{move['poolId']}|{move['outstandingLimit']}" if activated else "")
    expect(sql("""
        SELECT a.manifest_version=c.manifest_version AND a.manifest_digest=c.verified_digest
        FROM nd_migration_activation a JOIN nd_migration_control c USING (resource_id,migration_id);
    """), "t" if activated else "")


def _check_seals(sql, extra=()):
    for table in POOL_TABLES + extra:
        key = "pool_id" if table.startswith("nd_async") else "resource_id"
        # BEFORE (2) + INSERT (4) + DELETE (8) + UPDATE (16) + TRUNCATE (32), no ROW bit.
        expect(sql(f"""
            SELECT tgenabled FROM pg_trigger WHERE tgrelid='public.{table}'::regclass
              AND tgname='nd_restored_inbox_seal' AND NOT tgisinternal AND tgtype=62;
        """), "A")
        # Ordinary immutability triggers can fire first. Isolate the seal without
        # requiring superuser privileges, and roll back even the trigger changes.
        sql(f"""
            BEGIN;
            SET LOCAL lock_timeout='5s';
            DO $$
            DECLARE guard text; probe text;
            BEGIN
                FOR guard IN SELECT tgname FROM pg_trigger WHERE tgrelid='public.{table}'::regclass
                    AND NOT tgisinternal AND tgname<>'nd_restored_inbox_seal'
                LOOP
                    EXECUTE format('ALTER TABLE public.{table} DISABLE TRIGGER %I',guard);
                END LOOP;
                FOREACH probe IN ARRAY ARRAY[
                    'INSERT INTO public.{table} SELECT * FROM public.{table} WHERE false',
                    'UPDATE public.{table} SET {key}={key} WHERE false',
                    'DELETE FROM public.{table} WHERE false',
                    'TRUNCATE public.{table} CASCADE'
                ] LOOP
                    BEGIN
                        EXECUTE probe;
                        RAISE EXCEPTION 'Unsealed restored pool: %',probe;
                    EXCEPTION WHEN SQLSTATE '55000' THEN
                        IF SQLERRM <> 'Restored Inbox is quarantined' THEN RAISE; END IF;
                    END;
                END LOOP;
            END $$;
            ROLLBACK;
        """)


def restore_current_pool(stack, uri, sql):
    """Compare current permits, not the obsolete inbound snapshot, after live dispatch."""
    tables = ("nd_async_inbox", "nd_async_result_outbox") + POOL_TABLES[:3]
    original = _evidence(sql, tables=tables)
    with TemporaryDirectory() as work:
        archive = Path(work) / "current.dump"
        subprocess.run(["pg_dump", "-h", "127.0.0.1", "--format=custom", "--file", archive, uri], check=True)
        restored, reader = restore_quarantined_target(stack, archive, empty=True)
    expect(reader("SELECT generation FROM nd_inbox_restore_quarantine;"), "1")
    if _evidence(reader, tables=tables) != original:
        raise AssertionError("Current RESULT pool changed on restore")
    return restored, reader


def reject_damaged_pool(archive, uri, sql, *, grouped=False):
    """Inject inconsistent facts only in the disposable second restore, never in the live database."""
    scripts = ROOT / "neton-durable/sql/postgresql/backup"
    statements = archive.with_suffix(".sql")
    subprocess.run(["pg_restore", "--clean", "--if-exists", "--no-owner", "--no-privileges",
                    "--file", statements, archive], check=True)
    command = ["psql", "-h", "127.0.0.1", "-Xq", "-v", "ON_ERROR_STOP=1", "--single-transaction", "-d", uri,
               "-v", f"restored_database={sql('SELECT current_database();')}", "-v", "restored_generation=2",
               "-f", scripts / "prepare_inbox_restore.sql", "-f", statements]
    prior = _evidence(sql, ("nd_result_pool_successor", "nd_migration_retirement"))
    faults = (
        ("nd_async_result_outbox", "DELETE FROM nd_async_result_outbox WHERE state<>'CONFIRMED'", "binding"),
        ("nd_async_result_pool_charge", "DELETE FROM nd_async_result_pool_charge", "charges"),
        ("nd_async_result_pool", "UPDATE nd_async_result_pool SET outstanding_limit=3", "configuration"),
        ("nd_async_result_pool_member", "DELETE FROM nd_async_result_pool_member WHERE namespace='dc03-empty'",
         "configuration"),
        ("nd_result_pool_successor", """UPDATE nd_result_pool_successor
            SET snapshot=jsonb_set(snapshot,'{chargeIds}','[]')""", "successor"),
        ("nd_async_result_outbox", """UPDATE nd_async_result_outbox
            SET recovery_audit=recovery_audit || jsonb_build_object('operationId',gen_random_uuid())
            WHERE recovery_audit IS NOT NULL""", "audit"),
        ("nd_async_result_outbox", """UPDATE nd_async_result_outbox
            SET recovery_audit=recovery_audit - 'auditId' WHERE recovery_audit IS NOT NULL""", "audit"),
    )
    if grouped:
        faults = (
            ("nd_result_pool_successor", "UPDATE nd_result_pool_successor SET group_receipts=group_receipts-1", "group"),
            ("nd_result_pool_successor", "UPDATE nd_result_pool_successor SET group_roster='[]'", "group"),
        )
    for table, mutation, error in faults:
        fault = (f"SET LOCAL search_path=pg_catalog,public; ALTER TABLE public.{table} DISABLE TRIGGER USER; "
                 f"{mutation}; ALTER TABLE public.{table} ENABLE TRIGGER USER; SET LOCAL search_path=pg_catalog;")
        result = subprocess.run(command + ["-c", fault, "-f", scripts / "quarantine_restored_inbox.sql"],
                                capture_output=True, text=True)
        assert result.returncode and f"Inconsistent restored RESULT {error}" in result.stderr, (
            f"Expected rejection of damaged {table}, got {result.returncode}", result.stderr[-600:])
        expect(sql("SELECT generation FROM nd_inbox_restore_quarantine;"), "1")
        expect(_evidence(sql, ("nd_result_pool_successor", "nd_migration_retirement")), prior)
    retry = subprocess.run(command + ["-f", scripts / "quarantine_restored_inbox.sql"], capture_output=True, text=True)
    assert retry.returncode == 0, retry.stderr
    expect(sql("SELECT generation FROM nd_inbox_restore_quarantine;"), "2")
    expect(_evidence(sql, ("nd_result_pool_successor", "nd_migration_retirement")), prior)
    print("DC-21 RESULT pool restore PASS: corrupt charges, configuration, successor or audit roll back with generation")


def restore_pool(stack, uri, sql, expected_charges, activated, *, successor=False, audited=False, grouped=False):
    """Return (restored_uri, restored_sql) owned by stack; only read the original target."""
    extra = ("nd_result_pool_successor", "nd_migration_retirement") if successor else ()
    original = _evidence(sql, extra)
    with TemporaryDirectory() as work:
        archive = Path(work) / "pool.dump"
        subprocess.run(["pg_dump", "-h", "127.0.0.1", "--format=custom", "--file", archive, uri], check=True)
        restored_uri, restored_sql = restore_quarantined_target(stack, archive, empty=True)
        _check_target(restored_sql, expected_charges, activated, successor)
        if audited or grouped:
            reject_damaged_pool(archive, restored_uri, restored_sql, grouped=grouped)
    if _evidence(restored_sql, extra) != original:
        raise AssertionError("Restored RESULT pool evidence differs from the archived target")
    _check_seals(restored_sql, extra)
    return restored_uri, restored_sql
