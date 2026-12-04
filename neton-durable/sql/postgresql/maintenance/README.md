# Retiring a legacy payload writer

Use this procedure for the PostgreSQL payload catalog in the `public` schema when upgrading to V023. It is an explicit deployment step, not an application startup hook or part of the versioned DDL.

1. Stop old ingress, dequeueing and background cleanup. Use a dedicated non-owner legacy database role distinct from the new writer and the migration operator. Audit indirect mutation through functions, views and role switching before cutover; the procedure only fences direct catalog privileges. Do not hand the new credentials to an old binary.
2. Against the intended database run `psql -X -v ON_ERROR_STOP=1 -v legacy_payload_role=OLD_ROLE -f fence_legacy_payload_role.sql` as the catalog owner. The transaction waits for existing catalog writes, then revokes the legacy role and checks remaining direct and column privileges. A failure (including a lock timeout or write permission inherited from `PUBLIC`) rolls back the fence. Keep the new writer stopped until this step is confirmed; rerunning the same operation is safe.
3. Drain or revoke the legacy object-store credentials and account for outstanding PUTs and DELETEs separately. PostgreSQL permissions cannot cancel external I/O or make an old process forget an already-authorized request.
4. Apply V023 in a committed migration transaction. Start only updated components using the new role. If the DDL fails after a successful fence, keep the old role fenced and retry the migration. Do not automatically re-grant privileges or roll back to a binary that ignores quarantine.
