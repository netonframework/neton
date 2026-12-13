package neton.durable

import neton.core.annotations.InternalNetonApi
import neton.database.api.DbContext
import neton.database.sql.PostgresDialect

/** Select only features installed on this database. No DDL or connection pool is created. */
enum class DurableStorageFeature(internal vararg val relations: String) {
    INBOX("nd_dc03_inbox:digest,expires_at,is_alias:namespace,tenant,source_id,target_id,message_id;receipt_id;" +
        "namespace,tenant,source_id,target_id,invocation_id?is_alias IS NULL"),
    ASYNC_INBOX("nd_async_inbox:digest,accept_until,received_at,payload,result,rejection,owner_token,owner_until,canonical_message_id:" +
        "namespace,tenant,source_id,target_id,message_id;receipt_id;namespace,tenant,source_id,target_id,invocation_id?canonical_message_id IS NULL"),
    RESULT("nd_async_result_outbox:namespace,tenant,source_id,target_id,wire,send_until,state,attempts,next_attempt_at,lease_token,lease_until:receipt_id"),
    OUTBOX(
        "nd_outbox_writer:resource_id,generation,writable,dispatch_limit,drain_deadline:singleton",
        "nd_submission:request_digest,retention_until,details_compacted:namespace,tenant,caller_scope,submission_key;operation_id",
        "nd_outbox:namespace,tenant,caller_scope,destination,target_id,subscription_version,operation_type,schema_version," +
            "kind,reply_mode,payload,accept_until,execute_until,delivery_state,attempts,next_attempt_at,lease_token,lease_until," +
            "receipt_id,last_outcome,replay_limit,evidence_applied,evidence_conflict:message_id;operation_id"
    ),
    FAN_OUT("nd_outbox:fanout_invocation_id:fanout_invocation_id,target_id?fanout_invocation_id IS NOT NULL"),
    MANAGEMENT(
        "nd_management_command:digest,outcome:scope,actor,command_id;receipt_id",
        "nd_management_audit:outcome,decided_at:receipt_id"
    ),
    TIMERS(
        "nd_timer_owner:incarnation,generation:scope,slot",
        "nd_timer:due_ms,state,token,lease_until,version:scope,slot,incarnation,generation"
    ),
    PAYLOAD(
        "nd_payload:upload_token,upload_until,retain_until,state,digest,upload_phase,cleanup_final:tenant,object_key;object_key",
        "nd_payload_ref:owner:tenant,object_key,owner",
        "nd_payload_reader:expires_at:tenant,object_key,token"
    ),
    MIGRATION(
        "nd_migration_control:migration_id,plan_digest,controller_token,controller_until,phase,cursor_pos,manifest_version,verified_version,verified_digest:resource_id",
        "nd_migration_batch:request_digest,cursor_before,cursor_after,manifest_version:resource_id,migration_id,batch_id;receipt_id"
    )
}

/** Run on the selected primary after migrations. Runtime transaction and writer fences remain mandatory. */
@OptIn(InternalNetonApi::class)
suspend fun DbContext.verifyDurableStorage(vararg features: DurableStorageFeature): PostgresDurability {
    require(features.isNotEmpty())
    val policy = verifyPostgresDurability()
    requireDurableRelations(*features.distinct().flatMap { it.relations.asList() }.toTypedArray())
    return policy
}

// Internal module descriptors: table:columns:unique-key;unique-key?predicate. Never interpolate SQL.
@InternalNetonApi
suspend fun DbContext.requireDurableRelations(vararg relations: String) {
    require(dialect is PostgresDialect && relations.isNotEmpty())
    check(!inTransaction()) { "Durable schema validation must precede business transactions" }
    val mismatch = fetchAll("""
        WITH required AS (
            SELECT ord,split_part(spec,':',1) AS name,
                string_to_array(split_part(spec,':',2),',') AS columns,
                string_to_array(split_part(spec,':',3),';') AS keys
            FROM unnest(string_to_array(:specs,'|')) WITH ORDINALITY AS r(spec,ord)
        )
        SELECT r.name FROM required r
        LEFT JOIN pg_catalog.pg_class c ON c.oid=pg_catalog.to_regclass(r.name)
        WHERE c.oid IS NULL OR c.relkind<>'r' OR c.relpersistence<>'p'
           OR NOT r.columns <@ ARRAY(
                SELECT a.attname::text FROM pg_catalog.pg_attribute a
                WHERE a.attrelid=c.oid AND a.attnum>0 AND NOT a.attisdropped
           )
           OR EXISTS (
                SELECT FROM unnest(r.keys) AS k(signature) WHERE NOT EXISTS (
                    SELECT FROM pg_catalog.pg_index i
                    WHERE i.indrelid=c.oid AND i.indisunique AND i.indimmediate
                      AND i.indisvalid AND i.indisready AND i.indislive AND i.indexprs IS NULL
                      AND COALESCE(pg_catalog.pg_get_expr(i.indpred,i.indrelid),'') =
                          CASE WHEN strpos(k.signature,'?')=0 THEN ''
                               ELSE '(' || split_part(k.signature,'?',2) || ')' END
                      AND string_to_array(split_part(k.signature,'?',1),',') = ARRAY(
                          SELECT a.attname::text FROM unnest(i.indkey) WITH ORDINALITY AS p(num,pos)
                          JOIN pg_catalog.pg_attribute a ON a.attrelid=c.oid AND a.attnum=p.num
                          WHERE p.pos<=i.indnkeyatts ORDER BY p.pos
                      )
                )
           )
        ORDER BY r.ord LIMIT 1
    """.trimIndent(), mapOf("specs" to relations.joinToString("|"))).singleOrNull()
    check(mismatch == null) { "Durable schema mismatch: ${mismatch?.string("name")}" }
}
