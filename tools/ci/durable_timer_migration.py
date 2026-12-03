"""Interrupt timer cutover inside the destination transaction and resume by the original plan."""
import argparse
import os
import subprocess
from contextlib import ExitStack
from pathlib import Path

from durable_dc03 import database, expect, hold_table


def run(binary):
    with database("control") as (source, origin), database("control") as (target, destination):
        env = dict(os.environ, DC03_INBOX_SOURCE=source, DC03_INBOX_TARGET=target)
        entry = [binary, "--verify-timer-migration"]

        def step(stage):
            subprocess.run(entry, env=dict(env, DC03_TIMER_STEP=stage), check=True, timeout=20)

        step("prepare")
        old = origin("SELECT incarnation,generation,token,version FROM nd_timer WHERE slot='pending';")
        draining = origin("SELECT incarnation,generation,token,version FROM nd_timer WHERE slot='draining';")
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
               "draining|FIRED\nfinished|FIRED\nfuture|SCHEDULED\npending|SCHEDULED")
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
        env.update(DC03_TIMER_OLD=old, DC03_TIMER_RECEIPT=receipt)
        step("verify")
        expect(destination("SELECT slot,outcome FROM fixture_timer_effect;"), "pending|FIRED")
        expect(destination("SELECT count(*) FROM nd_timer WHERE state='FIRED';"), "3")
        expect(origin("SELECT slot,outcome FROM fixture_timer_effect;"), "draining|FIRED")
        print("Timer cutover PASS: interrupted import rolls back, same plan and owner resume, stale token and duplicate effect rejected")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    run(parser.parse_args().binary.resolve(strict=True))
