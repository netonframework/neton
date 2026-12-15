"""PostgreSQL V084 cutover and invariant tests. Use only with disposable local PostgreSQL."""
import concurrent.futures
from pathlib import Path
import subprocess
import tempfile

from durable_dc03 import ROOT, database, expect

SCHEMA = ROOT / "neton-durable/sql/postgresql"
ACTIVATE = (SCHEMA / "maintenance/activate_event_writer.sql").read_text()


def activate(sql, seal, generation):
    sql(ACTIVATE, source_seal=seal, target_database=sql("SELECT current_database()"),
        next_generation=generation, resource="outbox-fixture")


def rejected(call):
    try:
        call()
    except subprocess.CalledProcessError:
        return
    raise AssertionError("unexpectedly accepted")


def handoff(sql, expected_count, generation, verify=None):
    """Restore a sealed, full snapshot. Check the same external seal after a failed activation."""
    sql("UPDATE nd_outbox_writer SET writable=false")
    seal = sql("SELECT nd_event_seal()")
    with tempfile.TemporaryDirectory() as work, database("empty_restore") as (_, target):
        archive = Path(work) / "sealed.dump"
        subprocess.run(["pg_dump", "-h", "127.0.0.1", "-Fc", "-f", archive, sql("SELECT current_database()")], check=True)
        subprocess.run(["pg_restore", "-h", "127.0.0.1", "--single-transaction", "--exit-on-error", "-d",
                        target("SELECT current_database()"), archive], check=True)
        expect(target("SELECT nd_event_seal()"), seal)
        with database("empty_restore") as (_, quarantine):
            script = Path(work) / "restore.sql"
            subprocess.run(["pg_restore", "--no-owner", "--no-privileges", "-f", script, archive], check=True)
            name = quarantine("SELECT current_database()")
            subprocess.run(["psql", "-Xqw", "-h", "127.0.0.1", "-d", name, "--single-transaction",
                            "-v", "ON_ERROR_STOP=1", "-v", f"restored_database={name}",
                            "-v", f"restored_generation={generation+1}", "-v", "restored_resource=outbox-fixture",
                            "-f", SCHEMA/"backup/prepare_outbox_restore.sql", "-f", script,
                            "-f", SCHEMA/"backup/quarantine_restored_outbox.sql"], check=True,
                           stdout=subprocess.DEVNULL)
            expect(quarantine("SELECT writable FROM nd_outbox_writer"), "f")
            rejected(lambda: quarantine("UPDATE nd_outbox_writer SET writable=true"))
            print("PASS recovery quarantine rejects writes")
        expect(target("SELECT count(*) FROM nd_submission"), str(expected_count))
        rejected(lambda: activate(target, "0"*64, generation+1))
        rejected(lambda: activate(target, seal, generation))
        expect(target("SELECT writable FROM nd_outbox_writer"), "f")
        activate(target, seal, generation+1)
        expect(target("SELECT writable,generation FROM nd_outbox_writer"), f"t|{generation+1}")
        if verify:
            verify(target("SELECT current_database()"), generation+1)
        expect(sql("SELECT writable FROM nd_outbox_writer"), "f")
        print(f"PASS full database restore, wrong seal/generation refused, {expected_count} identities")


def main():
    with database("outbox") as (_, sql):
        install = next(SCHEMA.glob("V084__*.sql")).read_text()
        sql(next(SCHEMA.glob("V079__*.sql")).read_text())
        rejected(lambda: sql(install))
        seed = """
            WITH submitted AS (
                INSERT INTO nd_submission(namespace,tenant,caller_scope,submission_key,request_digest,
                    retention_until,details_compacted)
                VALUES ('n','t','c','key','v1:sha256:'||repeat('0',64),1,true)
                ON CONFLICT DO NOTHING RETURNING *
            )
            INSERT INTO nd_outbox(namespace,tenant,caller_scope,operation_id,destination,target_id,
                subscription_version,operation_type,schema_version,kind,reply_mode,payload,
                accept_until,execute_until,delivery_state,receipt_id,attempts)
            SELECT namespace,tenant,caller_scope,operation_id,'history','record',1,'delivered',1,
                'EVENT','NONE','',1,1,'HANDED_OFF','receipt',1 FROM submitted;
        """
        sql(seed)
        sql("UPDATE nd_outbox_writer SET writable=false")
        sql(install)
        expect(sql("SELECT identities,occupied,available FROM nd_event_capacity"), "1|1|4095")
        seal = sql("SELECT nd_event_seal()")
        activate(sql, seal, 2)
        rejected(lambda: sql(seed.replace("'key'", "'old-writer'")))
        guarded = "BEGIN; SET LOCAL neton.event_writer='84'; " + seed.replace("'key'", "'parallel'") + " COMMIT;"
        with concurrent.futures.ThreadPoolExecutor(max_workers=8) as pool:
            list(pool.map(sql, [guarded]*8))
        expect(sql("SELECT identities,occupied,available FROM nd_event_capacity"), "2|2|4094")
        retire = """UPDATE nd_submission_slot SET operation_id=NULL WHERE operation_id IS NOT NULL;
            UPDATE nd_submission SET retired=true;"""
        sql("BEGIN;" + retire + "ROLLBACK;")
        expect(sql("SELECT occupied FROM nd_event_capacity"), "2")
        sql("BEGIN;" + retire + "COMMIT;")
        expect(sql("SELECT identities,retired,available FROM nd_event_capacity"), "2|2|4096")
        rejected(lambda: sql("DELETE FROM nd_submission"))
        rejected(lambda: sql("UPDATE nd_submission SET retired=false"))
        rejected(lambda: sql("UPDATE nd_outbox SET delivery_state='READY',receipt_id=NULL"))
        sql("UPDATE nd_outbox_writer SET writable=false")
        rejected(lambda: activate(sql, seal, 3))
        print("PASS backfill, concurrent same key, rollback, stale writer and immutable retirement")
        handoff(sql, 2, 2)

    with database("outbox") as (_, sql):
        # An old compacted roster can be only partly delivered. A single-member
        # release must roll back even if the member itself has an intact receipt.
        sql(next(SCHEMA.glob("V079__*.sql")).read_text())
        sql(seed)
        sql(seed.replace("'key'", "'peer'").replace("'record'", "'count'"))
        sql("""UPDATE nd_outbox SET fanout_invocation_id=(
                   SELECT operation_id FROM nd_submission WHERE submission_key='key');
               UPDATE nd_submission SET details_compacted=false WHERE submission_key='peer';
               UPDATE nd_outbox SET delivery_state='READY',receipt_id=NULL,payload='pending'
                   WHERE target_id='count';
               UPDATE nd_outbox_writer SET writable=false""")
        sql(install)
        activate(sql, sql("SELECT nd_event_seal()"), 2)
        rejected(lambda: sql("""BEGIN;
            UPDATE nd_submission_slot SET operation_id=NULL WHERE operation_id IN
                (SELECT operation_id FROM nd_submission WHERE submission_key='key');
            UPDATE nd_submission SET retired=true WHERE submission_key='key';
            COMMIT;"""))
        expect(sql("SELECT occupied,retired FROM nd_event_capacity"), "2|0")
        print("PASS partial roster refused without losing the first member's slot")
        sql("UPDATE nd_outbox_writer SET writable=false")
        seal = sql("SELECT nd_event_seal()")
        sql("ALTER TABLE nd_submission DISABLE TRIGGER nd_keep_identity")
        rejected(lambda: activate(sql, seal, 3))
        expect(sql("SELECT writable FROM nd_outbox_writer"), "f")
        print("PASS incomplete restore schema stays fenced")

    with database("outbox") as (_, sql):
        sql(next(SCHEMA.glob("V079__*.sql")).read_text())
        sql("UPDATE nd_outbox_writer SET writable=false")
        sql(install)
        activate(sql, sql("SELECT nd_event_seal()"), 2)
        bulk = seed.replace("VALUES ('n','t','c','key'", "SELECT 'n','t','c','key-'||i").replace(
            ",1,true)", ",1,true FROM generate_series(1,4096) i")
        sql("BEGIN; SET LOCAL neton.event_writer='84';" + bulk + "COMMIT;")
        expect(sql("SELECT occupied,available FROM nd_event_capacity"), "4096|0")
        rejected(lambda: sql(guarded))
        sql("""BEGIN;
            UPDATE nd_submission_slot SET operation_id=NULL WHERE operation_id IN
                (SELECT operation_id FROM nd_submission WHERE submission_key='key-1');
            UPDATE nd_submission SET retired=true WHERE submission_key='key-1';
            COMMIT;""")
        with concurrent.futures.ThreadPoolExecutor(max_workers=8) as pool:
            list(pool.map(sql, [guarded]*8))
        expect(sql("SELECT identities,occupied,available FROM nd_event_capacity"), "4097|4096|0")
        print("PASS full capacity, concurrent reuse of last slot, 4097 identities")


if __name__ == "__main__":
    main()
