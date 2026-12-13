-- Optional after V052 and V061. The attesting operator must be independent of the worker.
CREATE TABLE nd_direct_probe_drain (
    tenant text NOT NULL,
    object_key uuid NOT NULL,
    direct_owner text NOT NULL,
    upload_digest text NOT NULL CHECK (upload_digest ~ '^[0-9a-f]{64}$'),
    kind text NOT NULL CHECK (kind IN ('DIRECT_CLOSE','DIRECT_VERIFY','VERSION_DELETE_PROOF')),
    token uuid NOT NULL,
    delete_attempt uuid REFERENCES nd_payload_version_delete(attempt_id),
    evidence_id text NOT NULL CHECK (evidence_id COLLATE "C" ~ '^[!-~]{1,128}$'),
    witnessed_by name NOT NULL DEFAULT current_user,
    witnessed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant,object_key,token),
    FOREIGN KEY (tenant,object_key) REFERENCES nd_payload(tenant,object_key),
    CHECK ((kind='VERSION_DELETE_PROOF')=(delete_attempt IS NOT NULL))
);
CREATE TRIGGER nd_keep_direct_probe_drain BEFORE UPDATE OR DELETE OR TRUNCATE ON nd_direct_probe_drain
    FOR EACH STATEMENT EXECUTE FUNCTION nd_migration_keep_cutover_fact();

-- Removing an abandoned lookup only permits another lookup, not a provider mutation.
CREATE FUNCTION nd_release_direct_probe(scope_tenant text, payload_key uuid, bound_owner text,
    upload_hash text, probe_kind text, probe_token uuid, deletion uuid, evidence text)
RETURNS boolean LANGUAGE plpgsql SECURITY INVOKER SET search_path = pg_catalog, public, pg_temp AS $$
BEGIN
    IF (evidence COLLATE "C" ~ '^[!-~]{1,128}$') IS NOT TRUE
       OR current_setting('transaction_isolation') <> 'read committed'
       OR to_regclass('public.nd_payload_restore_quarantine') IS NOT NULL
       OR to_regclass('public.nd_inbox_restore_quarantine') IS NOT NULL
       OR to_regprocedure('public.nd_reject_restored_outbox_writer_change()') IS NOT NULL
       OR NOT pg_try_advisory_xact_lock_shared(hashtextextended('neton-payload-io-drain:'||scope_tenant,0))
    THEN RETURN false; END IF;
    IF EXISTS (SELECT FROM nd_payload_io_drain WHERE tenant=scope_tenant) THEN RETURN false; END IF;

    PERFORM 1 FROM nd_payload p WHERE p.tenant=scope_tenant AND p.object_key=payload_key
        AND p.direct_owner=bound_owner AND p.multipart_owner IS NULL
        AND encode(sha256(convert_to(p.upload_token::text,'UTF8')),'hex')=upload_hash
        AND CASE probe_kind
            WHEN 'DIRECT_CLOSE' THEN deletion IS NULL AND p.upload_phase='EXTERNAL_CLAIMED'
            WHEN 'DIRECT_VERIFY' THEN deletion IS NULL AND p.upload_phase='EXTERNAL_CLOSED' AND p.state='UPLOADING'
            WHEN 'VERSION_DELETE_PROOF' THEN p.state='RETIRING' AND NOT p.cleanup_final AND EXISTS (
                SELECT FROM nd_payload_version_delete d WHERE (d.tenant,d.object_key)=(p.tenant,p.object_key)
                  AND d.attempt_id=deletion AND d.version_id=p.provider_version AND d.settled_at IS NULL)
            ELSE false END
        FOR UPDATE;
    IF NOT FOUND THEN RETURN false; END IF;
    DELETE FROM nd_payload_external_probe WHERE tenant=scope_tenant AND object_key=payload_key
        AND kind=probe_kind AND token=probe_token;
    IF NOT FOUND THEN RETURN false; END IF;
    INSERT INTO nd_direct_probe_drain(tenant,object_key,direct_owner,upload_digest,kind,token,delete_attempt,evidence_id)
        VALUES (scope_tenant,payload_key,bound_owner,upload_hash,probe_kind,probe_token,deletion,evidence);
    IF NOT FOUND OR NOT EXISTS (SELECT FROM nd_direct_probe_drain WHERE tenant=scope_tenant AND object_key=payload_key
        AND token=probe_token AND direct_owner=bound_owner AND upload_digest=upload_hash AND kind=probe_kind
        AND delete_attempt IS NOT DISTINCT FROM deletion AND evidence_id=evidence AND witnessed_by=current_user)
       OR EXISTS (SELECT FROM nd_payload_external_probe WHERE tenant=scope_tenant AND object_key=payload_key)
    THEN RAISE EXCEPTION 'direct probe release did not preserve the exact decision'; END IF;
    RETURN true;
END;
$$;
REVOKE ALL ON nd_direct_probe_drain FROM PUBLIC;
REVOKE EXECUTE ON FUNCTION nd_release_direct_probe(text,uuid,text,text,text,uuid,uuid,text) FROM PUBLIC;
