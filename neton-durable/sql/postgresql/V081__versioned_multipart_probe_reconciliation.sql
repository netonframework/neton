-- Extend V080 to read-only probes on nonce-bound versioned multipart uploads.
-- A release never authorizes a mutation, certifies absence or clears a direct upload.
ALTER TABLE nd_multipart_probe_drain
    DROP CONSTRAINT nd_multipart_probe_drain_kind_check,
    ADD CONSTRAINT nd_multipart_probe_drain_kind_check CHECK (kind IN (
        'MULTIPART_LIFECYCLE_INITIATE','MULTIPART_LIFECYCLE_ABORT','MULTIPART_EXPIRED_PART',
        'MULTIPART_FIND_VERSION','MULTIPART_VERIFY','VERSION_DELETE_PROOF'));

CREATE OR REPLACE FUNCTION nd_release_multipart_probe(scope_tenant text, payload_key uuid, probe_token uuid)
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
        WHERE p.tenant=scope_tenant AND p.object_key=payload_key AND p.multipart_nonce IS NOT NULL
        FOR UPDATE;
    IF NOT FOUND THEN RETURN false; END IF;
    DELETE FROM nd_payload_external_probe x USING nd_multipart_probe_drain d, nd_payload p
        WHERE x.tenant=scope_tenant AND x.object_key=payload_key AND x.token=probe_token
          AND (d.tenant,d.object_key,d.token,d.kind)=(x.tenant,x.object_key,x.token,x.kind)
          AND CASE
              WHEN d.kind IN ('MULTIPART_LIFECYCLE_INITIATE','MULTIPART_LIFECYCLE_ABORT') THEN p.multipart_lifecycle_recovery
              WHEN d.kind='MULTIPART_EXPIRED_PART' THEN to_jsonb(p)->>'multipart_part_recovery'='true'
              ELSE d.kind IN ('MULTIPART_FIND_VERSION','MULTIPART_VERIFY','VERSION_DELETE_PROOF')
          END
          AND (p.tenant,p.object_key,p.multipart_store,p.multipart_nonce)=(d.tenant,d.object_key,d.store,d.nonce);
    RETURN FOUND;
END;
$$;
