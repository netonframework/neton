"""Crash-window checks for owner-bound, versioned direct upload probes."""
import hashlib
import uuid
from pathlib import Path
from tempfile import TemporaryDirectory

from durable_dc03 import _hold_fixture_lock, expect
from durable_external_payload_migration import archive_target, restore_quarantined_target


def block_release(sql, kind):
    sql("""
        CREATE FUNCTION block_direct_probe() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
            IF OLD.kind=TG_ARGV[0] THEN RETURN NULL; END IF;
            RETURN OLD;
        END $$;
        CREATE TRIGGER block_direct_probe BEFORE DELETE ON nd_payload_external_probe
            FOR EACH ROW EXECUTE FUNCTION block_direct_probe(:'kind');
    """, kind=kind)


def reconcile(stack, uri, sql, upload, kind, deletion=None, *, restore=False):
    key, token = upload.split("|")
    probe = sql("SELECT token FROM nd_payload_external_probe WHERE object_key=:'key' AND kind=:'kind';",
                key=key, kind=kind)
    uuid.UUID(probe)
    sql("DROP TRIGGER block_direct_probe ON nd_payload_external_probe; DROP FUNCTION block_direct_probe();")
    args = dict(tenant="payload-external-proof", key=key, owner="owner", kind=kind, probe=probe,
                digest=hashlib.sha256(token.encode()).hexdigest(), deletion=deletion or "", evidence="executor-drained")
    release = """
        SELECT nd_release_direct_probe(:'tenant',:'key',:'owner',:'digest',:'kind',:'probe',
            NULLIF(:'deletion','')::uuid,:'evidence');
    """
    audit = "SELECT count(*) FROM nd_direct_probe_drain WHERE token=:'probe';"
    with _hold_fixture_lock(sql, "SELECT pg_backend_pid() FROM pg_advisory_xact_lock("
                            "hashtextextended('neton-payload-io-drain:payload-external-proof',0));",
                            "direct probe drain"):
        expect(sql(release, **args), "f")
    for wrong in (dict(owner="other"), dict(tenant="other"), dict(digest="0"*64),
                  dict(probe=str(uuid.uuid4())), dict(deletion=str(uuid.uuid4())), dict(evidence=""),
                  dict(kind="DIRECT_CLOSE" if kind != "DIRECT_CLOSE" else "DIRECT_VERIFY")):
        expect(sql(release, **(args | wrong)), "f")
    if restore:
        with TemporaryDirectory() as directory:
            archive = Path(directory) / "probe.dump"
            archive_target(uri, sql, archive, profile="payload")
            _, sealed = restore_quarantined_target(stack, archive, profile="payload", empty=True)
            expect(sealed(release, **args), "f")
            expect(sealed(audit, probe=probe), "0")
            if kind == "DIRECT_VERIFY":
                expect(sealed("SELECT kind,evidence_id FROM nd_direct_probe_drain ORDER BY witnessed_at;"),
                       "DIRECT_CLOSE|executor-drained\nDIRECT_CLOSE|exit-witness")
                expect(sealed("SELECT count(*) FROM nd_direct_probe_attestation;"), "2")
                expect(sealed("SELECT count(*) FROM pg_trigger WHERE tgrelid='nd_direct_probe_attestation'::regclass "
                              "AND tgname='nd_restored_payload_seal' AND tgenabled='A';"), "1")
            expect(sealed("SELECT token FROM nd_payload_external_probe;"), probe)
            expect(sealed("SELECT count(*) FROM pg_trigger WHERE tgrelid='nd_direct_probe_drain'::regclass "
                          "AND tgname='nd_restored_payload_seal' AND tgenabled='A';"), "1")
    sql("""
        CREATE FUNCTION suppress_direct_audit() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN RETURN NULL; END $$;
        CREATE TRIGGER suppress_direct_audit BEFORE INSERT ON nd_direct_probe_drain
            FOR EACH ROW EXECUTE FUNCTION suppress_direct_audit();
        DO $$ DECLARE p nd_payload; x nd_payload_external_probe;
        BEGIN
            SELECT * INTO STRICT x FROM nd_payload_external_probe;
            SELECT * INTO STRICT p FROM nd_payload WHERE tenant=x.tenant AND object_key=x.object_key;
            PERFORM nd_release_direct_probe(x.tenant,x.object_key,p.direct_owner,
                encode(sha256(convert_to(p.upload_token::text,'UTF8')),'hex'),x.kind,x.token,
                (SELECT attempt_id FROM nd_payload_version_delete WHERE object_key=p.object_key),'missing-audit');
            RAISE EXCEPTION 'expected rollback';
        EXCEPTION WHEN raise_exception THEN
            IF SQLERRM <> 'direct probe release did not preserve the exact decision' THEN RAISE; END IF;
        END $$;
        DROP TRIGGER suppress_direct_audit ON nd_direct_probe_drain;
        DROP FUNCTION suppress_direct_audit();
    """)
    expect(sql(audit, probe=probe), "0")
    expect(sql("SELECT token FROM nd_payload_external_probe;"), probe)
    expect(sql(release, **args), "t")
    expect(sql(release, **args), "f")
    expect(sql(audit, probe=probe), "1")
    expect(sql("SELECT count(*) FROM nd_payload_external_probe;"), "0")
    print(f"DC-38 direct probe PASS: {kind} exact audited release after executor exit")
