-- Optional after V065. Only an independent operator may attest to an abandoned
-- read-side probe. This is NOT evidence about the underlying Create or Abort.
CREATE TABLE nd_multipart_probe_drain (
    tenant text NOT NULL,
    object_key uuid NOT NULL,
    store text NOT NULL,
    nonce uuid NOT NULL,
    kind text NOT NULL CHECK (kind IN ('MULTIPART_LIFECYCLE_INITIATE','MULTIPART_LIFECYCLE_ABORT')),
    token uuid NOT NULL,
    evidence_id text NOT NULL CHECK (evidence_id COLLATE "C" ~ '^[!-~]{1,128}$'),
    witnessed_by name NOT NULL DEFAULT current_user,
    witnessed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant,object_key,token),
    FOREIGN KEY (tenant,object_key) REFERENCES nd_payload (tenant,object_key)
);

CREATE TRIGGER nd_keep_multipart_probe_drain BEFORE UPDATE OR DELETE OR TRUNCATE ON nd_multipart_probe_drain
    FOR EACH STATEMENT EXECUTE FUNCTION nd_migration_keep_cutover_fact();

CREATE FUNCTION nd_release_multipart_probe(scope_tenant text, payload_key uuid, probe_token uuid)
RETURNS boolean LANGUAGE plpgsql STRICT SECURITY INVOKER SET search_path = pg_catalog, public AS $$
BEGIN
    IF current_setting('transaction_isolation') <> 'read committed'
       OR to_regclass('public.nd_inbox_restore_quarantine') IS NOT NULL
       OR to_regclass('public.nd_payload_restore_quarantine') IS NOT NULL
       OR to_regprocedure('public.nd_reject_restored_outbox_writer_change()') IS NOT NULL
       OR NOT pg_try_advisory_xact_lock_shared(hashtextextended('neton-payload-io-drain:'||scope_tenant,0))
    THEN RETURN false; END IF;
    IF EXISTS (SELECT FROM nd_payload_io_drain WHERE tenant=scope_tenant) THEN RETURN false; END IF;

    PERFORM 1 FROM nd_payload p
        WHERE p.tenant=scope_tenant AND p.object_key=payload_key AND p.multipart_lifecycle_recovery
        FOR UPDATE;
    IF NOT FOUND THEN RETURN false; END IF;
    DELETE FROM nd_payload_external_probe x USING nd_multipart_probe_drain d, nd_payload p
        WHERE x.tenant=scope_tenant AND x.object_key=payload_key AND x.token=probe_token
          AND (d.tenant,d.object_key,d.token,d.kind)=(x.tenant,x.object_key,x.token,x.kind)
          AND (p.tenant,p.object_key,p.multipart_store,p.multipart_nonce)=(d.tenant,d.object_key,d.store,d.nonce);
    RETURN FOUND;
END;
$$;
REVOKE ALL ON nd_multipart_probe_drain FROM PUBLIC;
REVOKE EXECUTE ON FUNCTION nd_release_multipart_probe(text,uuid,uuid) FROM PUBLIC;
