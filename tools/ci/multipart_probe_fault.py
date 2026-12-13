"""Interrupt witness deletion after the payload UPDATE, without simulating storage."""
import uuid

from durable_dc03 import ROOT, expect


def suppress_release(sql, kind, step):
    for number in (80, 81):
        migration, = (ROOT / "neton-durable/sql/postgresql").glob(f"V{number:03d}__*.sql")
        sql(migration.read_text())
    sql("""
        CREATE SEQUENCE blocked_probe;
        CREATE FUNCTION block_probe() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
            IF OLD.kind=TG_ARGV[0] AND EXISTS (
                SELECT FROM nd_payload WHERE tenant=OLD.tenant AND object_key=OLD.object_key
                  AND multipart_step=TG_ARGV[1]
            ) THEN
                PERFORM nextval('blocked_probe');
                RETURN NULL;
            END IF;
            RETURN OLD;
        END $$;
        CREATE TRIGGER block_probe BEFORE DELETE ON nd_payload_external_probe
            FOR EACH ROW EXECUTE FUNCTION block_probe(:'kind',:'step');
    """, kind=kind, step=step)


def release_after_exit(sql, key, kind):
    expect(sql("SELECT is_called FROM blocked_probe;"), "t")
    token = sql("SELECT token FROM nd_payload_external_probe WHERE object_key=:'key' AND kind=:'kind';",
                key=key, kind=kind)
    uuid.UUID(token)
    sql("DROP TRIGGER block_probe ON nd_payload_external_probe;")
    release = "SELECT nd_release_multipart_probe(tenant,object_key,:'token') FROM nd_payload WHERE object_key=:'key';"
    expect(sql(release, token=token, key=key), "f")
    record = """
        INSERT INTO nd_multipart_probe_drain(tenant,object_key,store,nonce,kind,token,evidence_id)
        SELECT tenant,object_key,multipart_store,multipart_nonce,kind,token,'isolated-after-read'
        FROM nd_payload JOIN nd_payload_external_probe USING(tenant,object_key) WHERE token=:'token';
    """
    expect(sql("BEGIN; " + record.replace("multipart_nonce", "gen_random_uuid()") + release + " ROLLBACK;",
               token=token, key=key), "f")
    sql(record, token=token)
    expect(sql(release, token=token, key=key), "t")
    expect(sql(release, token=token, key=key), "f")
    expect(sql("SELECT kind FROM nd_multipart_probe_drain WHERE token=:'token';", token=token), kind)
