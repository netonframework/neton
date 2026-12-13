package neton.saga

import neton.core.annotations.InternalNetonApi
import neton.database.api.DbContext
import neton.durable.requireDurableRelations
import neton.durable.verifyPostgresDurability

/** Verify the serial coordinator before serving requests or starting workers.
 * Pass the runtime's capacity configuration to also verify pooled admission.
 * Recovery, migration and archival schemas are outside this core check.
 */
@OptIn(InternalNetonApi::class)
public suspend fun DbContext.verifySerialSagaStartup(capacity: SerialSagaCapacity? = null) {
    verifyPostgresDurability()
    requireDurableRelations(
        "ns_saga_start:namespace,tenant,caller_scope,flow_name,start_key,flow_version,input_digest,saga_id:" +
            "namespace,tenant,caller_scope,flow_name,start_key;saga_id",
        "ns_serial_saga:saga_id,input_json,revision,state,current_invocation,stop_reason,attention_reason," +
            "trace_id,start_span_id:saga_id",
        "ns_serial_saga_intent:invocation_id,saga_id,ordinal,step_id,direction,participant,operation," +
            "input_schema,result_schema,payload_json,compensation_contract,deadline_ms,due_ms,attempt_limit," +
            "retry_ms,lease_ms,attempt,lease_until_ms,result_json,succeeded,abandoned,conflicting_result_seen," +
            "drain_result_json:invocation_id;saga_id,ordinal,direction;saga_id,invocation_id",
    )
    if (capacity != null) requireDurableRelations(
        "ns_serial_saga_capacity_profile:scope,pending_limit,pending_compensation,pending_result," +
            "worker_limit,worker_compensation,worker_result:scope",
        "ns_serial_saga_pending_capacity:scope,invocation_id,lane:scope,invocation_id",
        "ns_serial_saga_worker_capacity:scope,invocation_id,lane,attempt,token,lease_until_ms:scope,invocation_id",
        "ns_serial_saga_scope_capacity:namespace,tenant,caller_scope,pool:namespace,tenant,caller_scope",
    )
}
