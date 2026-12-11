"""Interrupt timer cutover inside the destination transaction and resume by the original plan."""
import argparse
import os
import subprocess
import tempfile
from contextlib import ExitStack
from pathlib import Path

from durable_dc03 import ROOT, _hold_fixture_lock, database, expect, hold_table

RESTORE_LOCK = "SELECT pg_backend_pid() FROM pg_advisory_xact_lock(hashtextextended('neton:timer:backup-restore',0));"


def restore_timer_archive(entry, env, live_uri, side):
    scripts = ROOT / "neton-durable/sql/postgresql/backup"
    with database("control") as (uri, restored), tempfile.TemporaryDirectory() as work:
        dump, archive = Path(work) / "timer.dump", Path(work) / "timer.sql"
        subprocess.run(["pg_dump", "--format=custom", "--file", dump, live_uri], check=True)
        subprocess.run(["pg_restore", "--clean", "--if-exists", "--no-owner", "--no-privileges",
                        "--file", archive, dump], check=True)

        def restore(name, *, prepared=True):
            command = ["psql", "-Xqw", "-v", "ON_ERROR_STOP=1", "--single-transaction", "-d", uri,
                       "-v", f"restored_database={name}"]
            if prepared:
                command += ["-f", scripts / "prepare_timer_restore.sql"]
            return subprocess.run(command + ["-f", archive, "-f", scripts / "quarantine_restored_timer.sql"],
                                  capture_output=True, text=True, timeout=20)

        name = restored("SELECT current_database();")
        wrong = restore("wrong-target")
        assert wrong.returncode and "does not match reservation" in wrong.stderr, wrong.stderr
        unprepared = restore(name, prepared=False)
        assert unprepared.returncode and "must be prepared" in unprepared.stderr, unprepared.stderr
        expect(restored("SELECT count(*) FROM nd_timer;"), "0")
        expect(restored("SELECT to_regclass('public.nd_timer_restore_quarantine') IS NULL;"), "t")
        with _hold_fixture_lock(restored, RESTORE_LOCK, "competing timer restore"):
            busy = restore(name)
            assert busy.returncode and "already being restored" in busy.stderr, busy.stderr
        first = restore(name)
        assert first.returncode == 0, first.stderr
        expect(restored("SELECT phase FROM nd_timer_cutover;"), "ACTIVE" if side == "target" else "RETIRED")
        snapshot_sql = "SELECT slot,state,version FROM nd_timer ORDER BY slot,generation;"
        snapshot = restored(snapshot_sql)
        assert "pending|SCHEDULED|" in snapshot, snapshot
        for _ in range(2):
            subprocess.run(entry, env=dict(env, **{f"DC03_INBOX_{side.upper()}": uri},
                                          DC03_TIMER_STEP=f"restore-{side}"), check=True, timeout=20)
            expect(restored(snapshot_sql), snapshot)
        denied = subprocess.run(["psql", "-Xqw", "-v", "ON_ERROR_STOP=1", "-d", uri,
                                 "-c", "UPDATE nd_timer SET state='FIRED';"], capture_output=True, text=True)
        assert denied.returncode and "Restored timers are quarantined" in denied.stderr, denied.stderr


def run(binary):
    with database("control") as (source, origin), database("control") as (target, destination):
        env = dict(os.environ, DC03_INBOX_SOURCE=source, DC03_INBOX_TARGET=target)
        entry = [binary, "--verify-timer-migration"]

        def step(stage, timeout=20):
            subprocess.run(entry, env=dict(env, DC03_TIMER_STEP=stage), check=True, timeout=timeout)

        step("prepare")
        old = origin("SELECT incarnation,generation,token,version FROM nd_timer WHERE slot='pending';")
        draining = origin("SELECT incarnation,generation,token,version FROM nd_timer WHERE slot='draining';")
        env.update(DC03_TIMER_OLD=old,
                   DC03_TIMER_WRITE_KEY=origin("SELECT incarnation FROM nd_timer_owner WHERE slot='receipt-key';"))
        timer_lock = "hashtextextended('transfer',72669234)"
        with _hold_fixture_lock(origin, "SELECT pg_backend_pid() FROM "
                                f"pg_advisory_xact_lock({timer_lock});", "timer exclusive"):
            step("blocked-local-schedule", timeout=4)
            step("blocked-default-schedule", timeout=12)
            expect(origin("SELECT generation,due_ms FROM nd_timer WHERE slot='receipt-key';"),
                   "1|9223372036854775807")
        with _hold_fixture_lock(origin, "SELECT pg_backend_pid() FROM "
                                f"pg_advisory_xact_lock_shared({timer_lock});", "timer shared"):
            step("blocked-freeze", timeout=12)
            expect(origin("SELECT count(*) FROM nd_timer_cutover;"), "0")
            expect(origin("SELECT incarnation,generation,token,version FROM nd_timer WHERE slot='pending';"), old)
        with ExitStack() as workers:
            with hold_table(origin, "timer_fire_gate") as reached:
                firing = workers.enter_context(subprocess.Popen(entry, env=dict(env, DC03_TIMER_STEP="fire",
                                                                               DC03_TIMER_OLD=draining)))
                reached(1)
                moving = workers.enter_context(subprocess.Popen(entry, env=dict(env, DC03_TIMER_STEP="freeze")))
                reached(2)
                expect(origin("SELECT count(*) FROM nd_timer_cutover;"), "0")
            expect(firing.wait(timeout=10), 0)
            expect(moving.wait(timeout=10), 0)
        expect(origin("SELECT phase FROM nd_timer_cutover;"), "RETIRED")
        expect(origin("SELECT slot,state FROM nd_timer ORDER BY slot;"),
               "draining|FIRED\nfinished|FIRED\nfuture|SCHEDULED\npending|SCHEDULED\nreceipt-key|SCHEDULED")
        step("standby")
        destination("""
            CREATE FUNCTION hold_cutover() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN PERFORM 1 FROM timer_fire_gate WHERE id=1 FOR UPDATE; RETURN NEW; END $$;
            CREATE TRIGGER delay_cutover BEFORE UPDATE ON nd_timer_cutover FOR EACH ROW EXECUTE FUNCTION hold_cutover();
        """)
        with hold_table(destination, "timer_fire_gate") as reached:
            proc = subprocess.Popen(entry, env=dict(env, DC03_TIMER_STEP="activate"))
            try:
                reached(1)
                expect(destination("SELECT count(*) FROM nd_timer;"), "0")
                expect(destination("SELECT phase FROM nd_timer_cutover;"), "STANDBY")
            finally:
                proc.kill()
                proc.wait(timeout=5)
        expect(destination("SELECT count(*) FROM nd_timer;"), "0")
        destination("DROP TRIGGER delay_cutover ON nd_timer_cutover;")
        subprocess.run(entry, env=dict(env, DC03_TIMER_STEP="activate"), stdout=subprocess.DEVNULL,
                       check=True, timeout=20)
        receipt = destination("SELECT receipt_id FROM nd_timer_cutover WHERE phase='ACTIVE';")
        expect(destination("SELECT source_receipt_id FROM nd_timer_cutover;"),
               origin("SELECT receipt_id FROM nd_timer_cutover;"))
        env.update(DC03_TIMER_RECEIPT=receipt)
        with _hold_fixture_lock(origin, RESTORE_LOCK, "timer restore preparation on source"):
            step("restore-source", timeout=5)
        with _hold_fixture_lock(destination, RESTORE_LOCK, "timer restore preparation on target"):
            step("restore-target", timeout=5)
        restore_timer_archive(entry, env, source, "source")
        restore_timer_archive(entry, env, target, "target")
        print("DC-21 timer backup PASS: both copied proofs fenced, pending timer unchanged, original target still authoritative")
        with _hold_fixture_lock(destination, "SELECT pg_backend_pid() FROM "
                                f"pg_advisory_xact_lock({timer_lock});", "timer exclusive"):
            step("busy", timeout=5)
        step("write-without-ack")
        step("verify")
        expect(destination("SELECT slot,outcome FROM fixture_timer_effect;"), "pending|FIRED")
        expect(destination("SELECT count(*) FROM nd_timer WHERE state='FIRED';"), "3")
        expect(origin("SELECT slot,outcome FROM fixture_timer_effect;"), "draining|FIRED")
        expect(origin("SELECT generation,state FROM nd_timer WHERE slot='receipt-key';"), "1|SCHEDULED")
        expect(destination("SELECT generation,state FROM nd_timer WHERE slot='receipt-key' ORDER BY generation;"),
               "1|CANCELLED\n2|CANCELLED")
        print("Timer cutover PASS: interrupted import rolls back, same plan and owner resume, stale token and duplicate effect rejected")
        print("Timer authority PASS: original generation lookup after lost ack; no fallback on absent, mismatched, or busy authority;"
              " target-only writes; bounded schedule/freeze, tighter host limits preserved, and no lock upgrade")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    run(parser.parse_args().binary.resolve(strict=True))
