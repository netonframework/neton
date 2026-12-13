-- Optional after V082. A witness is not a release receipt. Keep the operator's
-- evidence separate so ambiguous commits can still be resolved via V082.
CREATE TABLE nd_direct_probe_attestation (
    LIKE nd_direct_probe_drain INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING INDEXES,
    FOREIGN KEY (tenant,object_key) REFERENCES nd_payload(tenant,object_key),
    FOREIGN KEY (delete_attempt) REFERENCES nd_payload_version_delete(attempt_id)
);
CREATE TRIGGER nd_keep_direct_probe_attestation BEFORE UPDATE OR DELETE OR TRUNCATE ON nd_direct_probe_attestation
    FOR EACH STATEMENT EXECUTE FUNCTION nd_migration_keep_cutover_fact();
REVOKE ALL ON nd_direct_probe_attestation FROM PUBLIC;
