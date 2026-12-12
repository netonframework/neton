-- Install with writers stopped. For historical scopes without a cutover plan,
-- supply the verified original pool explicitly before resuming writes.
CREATE TABLE ns_serial_saga_scope_capacity (
    namespace text NOT NULL,
    tenant text NOT NULL,
    caller_scope text NOT NULL,
    pool text REFERENCES ns_serial_saga_capacity_profile(scope),
    PRIMARY KEY (namespace, tenant, caller_scope)
);

INSERT INTO ns_serial_saga_scope_capacity(namespace, tenant, caller_scope, pool)
SELECT namespace, tenant, caller_scope, plan::jsonb->>'capacityPool'
FROM ns_serial_saga_cutover;
