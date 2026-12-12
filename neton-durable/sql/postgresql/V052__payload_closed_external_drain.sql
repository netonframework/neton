-- The external admission trigger must already share the drain gate (V043).
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_trigger WHERE tgrelid='nd_payload'::regclass
        AND tgname='nd_payload_external_drain_exclusion' AND tgenabled IN ('O','A')) THEN
        RAISE EXCEPTION 'CLOSED_EXTERNAL drain requires V043 external admission';
    END IF;
END $$;

-- The existing V031 triggers keep both profile values immutable after insertion.
ALTER TABLE nd_payload_io_drain
    ADD COLUMN profile text NOT NULL DEFAULT 'MANAGED' CHECK (profile IN ('MANAGED','CLOSED_EXTERNAL')),
    ADD UNIQUE (tenant,profile);
ALTER TABLE nd_payload_migration_quiescence
    ADD COLUMN profile text NOT NULL DEFAULT 'MANAGED' CHECK (profile IN ('MANAGED','CLOSED_EXTERNAL')),
    ADD FOREIGN KEY (tenant,profile) REFERENCES nd_payload_io_drain (tenant,profile);

CREATE TABLE nd_payload_external_probe (
    tenant text NOT NULL,
    object_key uuid NOT NULL,
    token uuid NOT NULL DEFAULT gen_random_uuid(),
    kind text NOT NULL,
    PRIMARY KEY (tenant,object_key),
    FOREIGN KEY (tenant,object_key) REFERENCES nd_payload (tenant,object_key)
);

-- Parsed at migration time: direct_owner requires V042; multipart fields require V040.
CREATE FUNCTION nd_payload_closed_external_eligible(scope_tenant text) RETURNS boolean
LANGUAGE sql STABLE
RETURN NOT EXISTS (SELECT 1 FROM nd_payload_external_probe WHERE tenant=scope_tenant)
    AND NOT EXISTS (
        SELECT 1 FROM nd_payload p WHERE p.tenant=scope_tenant AND (
            p.upload_phase IN ('EXTERNAL_RESERVED','EXTERNAL_CLAIMED')
            OR (p.upload_phase='EXTERNAL_CLOSED' AND (
                (p.cleanup_final AND (p.state<>'DELETED' OR EXISTS (
                    SELECT 1 FROM nd_payload_ref r WHERE (r.tenant,r.object_key)=(p.tenant,p.object_key))))
                OR (NOT p.cleanup_final AND (
                    p.state<>'LIVE' OR (p.digest ~ '^[0-9a-f]{64}$') IS NOT TRUE OR p.integrity_problem IS NOT NULL
                    OR NOT ((p.direct_owner IS NOT NULL AND p.multipart_owner IS NULL)
                        OR (p.direct_owner IS NULL AND p.multipart_owner IS NOT NULL
                            AND p.multipart_store IS NOT NULL AND p.multipart_step IS NOT DISTINCT FROM 'VERIFIED'))
                    OR NOT EXISTS (SELECT 1 FROM nd_payload_ref r
                        WHERE (r.tenant,r.object_key)=(p.tenant,p.object_key)
                          AND r.owner=COALESCE(p.direct_owner,p.multipart_owner))
                    OR EXISTS (SELECT 1 FROM nd_payload_ref r
                        WHERE (r.tenant,r.object_key)=(p.tenant,p.object_key)
                          AND r.owner<>COALESCE(p.direct_owner,p.multipart_owner))
                ))
            ))
        )
    );
