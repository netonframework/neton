package neton.durable

import neton.database.api.DbContext

enum class PayloadIoDrainStatus { WAITING, QUIESCENT, DEADLINE_EXCEEDED }

/** Optional, one-way buffered I/O drain. Every actor of this catalog tenant must enable it. */
internal class PayloadIoDrain(private val db: DbContext, private val tenant: String, private val closedExternal: Boolean = false) {
    private val scoped = mapOf("tenant" to tenant)
    // The managed path also supports catalogs that have not yet applied V052.
    private val managedProfile = "COALESCE(to_jsonb(d)->>'profile','MANAGED')='MANAGED'"
    private val closedExternalQuiescent = """
        nd_payload_closed_external_eligible(:tenant)
        AND NOT EXISTS (SELECT 1 FROM nd_payload_reader WHERE tenant=:tenant AND NOT available)
        AND NOT EXISTS (SELECT 1 FROM nd_payload WHERE tenant=:tenant
            AND (upload_phase IN ('LEGACY','IN_FLIGHT') OR (NOT cleanup_final AND state='RETIRING')))
    """.trimIndent()

    private suspend fun DbContext.gate(shared: Boolean): Boolean {
        val lock = if (shared) "pg_try_advisory_xact_lock_shared" else "pg_try_advisory_xact_lock"
        return fetchAll("""
            SELECT CASE WHEN $migrationRestoreOpen
                THEN $lock(hashtextextended('neton-payload-io-drain:'||:tenant,0)) ELSE false END AS held
        """.trimIndent(), scoped)
            .single().boolean("held")
    }

    // Call before locking a payload or reader. The exclusive cut takes no payload or reader locks.
    suspend fun admit(tx: DbContext): Boolean = with(tx) {
        gate(shared = true) && fetchAll("SELECT 1 FROM nd_payload_io_drain WHERE tenant=:tenant", scoped).isEmpty()
    }

    suspend fun admitReferenceChange(tx: DbContext): Boolean {
        check(tx.fetchAll("SELECT current_setting('transaction_isolation') AS level").single().string("level") == "read committed") {
            "Managed payload reference changes require READ COMMITTED for the drain fence"
        }
        return admit(tx)
    }

    // A missing drain has no delivery cutoff; a failed gate permits no delivery.
    suspend fun remainingDeliveryMillis(tx: DbContext): Long? = with(tx) {
        if (!gate(shared = true)) return@with 0L
        fetchAll("""
            SELECT GREATEST(0, floor(extract(epoch FROM deadline-clock_timestamp())*1000)::bigint) AS remaining
            FROM nd_payload_io_drain WHERE tenant=:tenant
        """.trimIndent(), scoped).singleOrNull()?.long("remaining")
    }

    // INSERT ... SELECT can fire statement triggers even when admission is refused.
    private suspend fun DbContext.insertFact(sql: String, args: Map<String, Any>) {
        execute("SAVEPOINT nd_payload_drain_fact")
        if (execute(sql, args) == 0L) execute("ROLLBACK TO SAVEPOINT nd_payload_drain_fact")
        else flushDurableWrites()
        execute("RELEASE SAVEPOINT nd_payload_drain_fact")
    }

    suspend fun start(id: String, timeoutMillis: Long): PayloadIoDrainStatus? {
        require(id.length in 1..128 && timeoutMillis in 1..120_000)
        return storageTransaction {
            execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
            limitDurableWaits(statementMillis = 5_000)
            if (!gate(shared = false)) return@storageTransaction null
            if (fetchAll("SELECT 1 FROM nd_payload_io_drain WHERE tenant=:tenant", scoped).isNotEmpty())
                return@storageTransaction status(this, id, timeoutMillis)
            insertFact(if (closedExternal) """
                INSERT INTO nd_payload_io_drain(tenant,drain_id,timeout_ms,deadline,profile)
                SELECT :tenant,:id,:timeout,clock_timestamp()+CAST(:timeout AS bigint)*interval '1 millisecond','CLOSED_EXTERNAL'
                WHERE nd_payload_closed_external_eligible(:tenant)
                ON CONFLICT DO NOTHING
            """.trimIndent() else """
                INSERT INTO nd_payload_io_drain(tenant,drain_id,timeout_ms,deadline)
                SELECT :tenant,:id,:timeout,clock_timestamp()+CAST(:timeout AS bigint)*interval '1 millisecond'
                WHERE NOT EXISTS (SELECT 1 FROM nd_payload WHERE tenant=:tenant
                    AND NOT cleanup_final AND upload_phase IN ('EXTERNAL_RESERVED','EXTERNAL_CLAIMED','EXTERNAL_CLOSED'))
                ON CONFLICT DO NOTHING
            """.trimIndent(), scoped + mapOf("id" to id, "timeout" to timeoutMillis))
            status(this, id, timeoutMillis)
        }
    }

    suspend fun status(id: String): PayloadIoDrainStatus? = status(db, id, null)

    // A seal is a durable source fact, not a status-poll result. Expired reader rows
    // still block sealing: expiry alone does not prove the reader released its lease.
    suspend fun seal(retirement: MigrationRetirementReceipt): Boolean = storageTransaction {
        execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
        limitDurableWaits(statementMillis = 5_000)
        val args = scoped + mapOf("id" to retirement.plan.migration, "receipt" to retirement.receiptId)
        if (closedExternal) {
            if (!gate(shared = false)) return@storageTransaction false
            return@storageTransaction sealClosedExternal(this, args)
        }
        if (hasSeal(this, args)) return@storageTransaction true
        if (!gate(shared = false)) return@storageTransaction false
        if (hasSeal(this, args)) return@storageTransaction true
        insertFact("""
            WITH now AS MATERIALIZED (SELECT clock_timestamp() AS ts)
            INSERT INTO nd_payload_migration_quiescence(retirement_id,tenant,drain_id,proved_at,deadline)
            SELECT CAST(:receipt AS uuid),d.tenant,d.drain_id,now.ts,d.deadline
            FROM nd_payload_io_drain d CROSS JOIN now
            WHERE d.tenant=:tenant AND d.drain_id=:id AND now.ts<d.deadline AND $managedProfile
              AND NOT EXISTS (SELECT 1 FROM nd_payload_reader WHERE tenant=:tenant)
              AND NOT EXISTS (SELECT 1 FROM nd_payload WHERE tenant=:tenant
                AND (upload_phase IN ('LEGACY','IN_FLIGHT') OR (NOT cleanup_final AND
                  (state='RETIRING' OR upload_phase IN ('EXTERNAL_RESERVED','EXTERNAL_CLAIMED','EXTERNAL_CLOSED')))))
            ON CONFLICT DO NOTHING
        """.trimIndent(), args)
        hasSeal(this, args)
    }

    private suspend fun sealClosedExternal(context: DbContext, args: Map<String, String>): Boolean = with(context) {
        val proof = """
            SELECT 1 FROM nd_payload_migration_quiescence q JOIN nd_payload_io_drain d USING (tenant,drain_id,profile)
            WHERE q.retirement_id=CAST(:receipt AS uuid) AND q.tenant=:tenant AND q.drain_id=:id
              AND q.profile='CLOSED_EXTERNAL' AND $migrationRestoreOpen AND $closedExternalQuiescent
        """.trimIndent()
        if (fetchAll(proof, args).isNotEmpty()) return@with true
        insertFact("""
            WITH now AS MATERIALIZED (SELECT clock_timestamp() AS ts)
            INSERT INTO nd_payload_migration_quiescence(retirement_id,tenant,drain_id,proved_at,deadline,profile)
            SELECT CAST(:receipt AS uuid),d.tenant,d.drain_id,now.ts,d.deadline,d.profile
            FROM nd_payload_io_drain d CROSS JOIN now
            WHERE d.tenant=:tenant AND d.drain_id=:id AND d.profile='CLOSED_EXTERNAL' AND now.ts<d.deadline
              AND $closedExternalQuiescent
            ON CONFLICT DO NOTHING
        """.trimIndent(), args)
        fetchAll(proof, args).isNotEmpty()
    }

    // No catalog writer can change the inventory after this one-way drain. Read it under
    // the same gate as the seal, not through an ordinary reader lease or a pre-copy view.
    suspend fun matchesFrozenExternal(
        retirement: MigrationRetirementReceipt,
        expected: List<FrozenExternalPayload>,
    ): Boolean = storageTransaction {
        check(closedExternal)
        val byKey = expected.associateBy { it.objectKey }
        if (expected.size !in 1..100 || byKey.size != expected.size)
            return@storageTransaction false
        execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
        limitDurableWaits(statementMillis = 5_000)
        if (!gate(shared = false)) return@storageTransaction false
        val args = scoped + mapOf("id" to retirement.plan.migration, "receipt" to retirement.receiptId)
        if (!sealClosedExternal(this, args)) return@storageTransaction false
        val inventory = fetchAll("""
            SELECT object_key::text AS object_key,state,upload_phase,digest,direct_owner,multipart_owner,multipart_store,
                CASE WHEN isfinite(retain_until) THEN ceil(extract(epoch FROM retain_until)*1000)::bigint END AS retain_ms
            FROM nd_payload WHERE tenant=:tenant AND NOT cleanup_final AND $migrationRestoreOpen
            LIMIT 101
        """.trimIndent(), scoped)
        if (inventory.size != expected.size) return@storageTransaction false
        inventory.all { row ->
            val entry = byKey[row.string("object_key")] ?: return@all false
            row.string("state") == "LIVE" &&
                row.string("upload_phase") == "EXTERNAL_CLOSED" && row.stringOrNull("digest") == entry.digest &&
                row.longOrNull("retain_ms") == entry.retainUntilEpochMillis &&
                when (entry.profile) {
                    MigrationExternalProfile.OWNER_DIRECT ->
                        row.stringOrNull("direct_owner") == entry.owner && row.stringOrNull("multipart_owner") == null &&
                            entry.multipartStore == null
                    MigrationExternalProfile.BROKER_MULTIPART ->
                        row.stringOrNull("direct_owner") == null && row.stringOrNull("multipart_owner") == entry.owner &&
                            row.stringOrNull("multipart_store") == entry.multipartStore
                    MigrationExternalProfile.MANAGED_IMMUTABLE -> false
                }
        }
    }

    private suspend fun <R> storageTransaction(block: suspend DbContext.() -> R): R =
        durableStorageBoundary { db.transaction(block) }

    private suspend fun hasSeal(context: DbContext, args: Map<String, String>): Boolean = context.fetchAll("""
        SELECT 1 FROM nd_payload_migration_quiescence d
        WHERE retirement_id=CAST(:receipt AS uuid) AND tenant=:tenant AND drain_id=:id
          AND $migrationRestoreOpen AND $managedProfile
    """.trimIndent(), args).isNotEmpty()

    private suspend fun status(context: DbContext, id: String, timeoutMillis: Long?): PayloadIoDrainStatus? {
        val row = context.fetchAll(if (closedExternal) """
            SELECT timeout_ms, CASE WHEN deadline<=statement_timestamp() THEN 'DEADLINE_EXCEEDED'
              WHEN $closedExternalQuiescent THEN 'QUIESCENT' ELSE 'WAITING' END AS status
            FROM nd_payload_io_drain WHERE tenant=:tenant AND drain_id=:id AND profile='CLOSED_EXTERNAL'
              AND $migrationRestoreOpen
        """.trimIndent() else """
            SELECT timeout_ms, CASE WHEN deadline<=statement_timestamp() THEN 'DEADLINE_EXCEEDED'
              WHEN EXISTS (SELECT 1 FROM nd_payload_reader WHERE tenant=:tenant AND expires_at>statement_timestamp())
                OR EXISTS (SELECT 1 FROM nd_payload WHERE tenant=:tenant AND upload_phase IN ('LEGACY','IN_FLIGHT'))
                OR EXISTS (SELECT 1 FROM nd_payload WHERE tenant=:tenant AND NOT cleanup_final AND
                    (state='RETIRING' OR upload_phase IN ('EXTERNAL_RESERVED','EXTERNAL_CLAIMED','EXTERNAL_CLOSED')))
                THEN 'WAITING' ELSE 'QUIESCENT' END AS status
            FROM nd_payload_io_drain d WHERE tenant=:tenant AND drain_id=:id AND $managedProfile
              AND $migrationRestoreOpen
        """.trimIndent(), scoped + ("id" to id)).singleOrNull() ?: return null
        if (timeoutMillis != null && row.long("timeout_ms") != timeoutMillis) return null
        return PayloadIoDrainStatus.valueOf(row.string("status"))
    }
}
