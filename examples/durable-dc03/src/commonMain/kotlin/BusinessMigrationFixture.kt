import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import neton.core.http.HttpStatus
import neton.core.interfaces.RequestEngine
import neton.database.api.DbContext
import neton.database.api.Row
import neton.durable.MigrationAuthority
import neton.durable.MigrationBatch
import neton.durable.MigrationBatchConflict
import neton.durable.MigrationBatches
import neton.durable.MigrationCutoverPlan
import neton.durable.MigrationGroupMember
import neton.durable.MigrationRetirementReceipt
import neton.durable.MigrationSourceIdentity
import neton.durable.MigrationSourceRecord
import neton.routing.post

@Serializable
private data class BusinessWrite(val key: String, val amount: Long, val legacyScope: String, val legacyId: Long)

@Serializable
private data class BusinessLookup(val key: String)

@Serializable
private data class BusinessRow(val key: String, val amount: Long, val receiptId: String, val legacyScope: String, val legacyId: Long)

@Serializable
private data class BusinessClaim(val key: String, val targetId: String, val receiptId: String)

@Serializable
private data class BusinessSnapshot(val rows: List<BusinessRow>, val digest: String)

@Serializable
private data class BusinessCopy(val member: MigrationGroupMember, val token: String, val rows: List<BusinessRow>)

@Serializable
private data class BusinessActivate(val member: MigrationGroupMember, val token: String)

/** One dedicated, bounded application resource; its gate is independent of the generic controller lease. */
internal class BusinessMigrationFixture(private val db: DbContext, private val resource: String, private val side: String) {
    init { require(side == "source" || side == "target") }

    private val batches = MigrationBatches(db, resource)
    private val writer = mapOf("resource" to resource, "side" to side)

    suspend fun initialize() = db.transaction {
        execute("""
            INSERT INTO fixture_business_gate(resource,side,phase) VALUES(:resource,:side,:phase)
            ON CONFLICT (singleton) DO NOTHING
        """.trimIndent(), writer + ("phase" to if (side == "source") "SOURCE" else "STANDBY"))
        gate()
        Unit
    }

    fun allowsCutover(operation: String): Boolean = when (side) {
        "source" -> operation in setOf("verify", "retire", "retirement")
        else -> operation in setOf("reservation", "activation")
    }

    /** The generic source control plane may only certify the already-frozen application snapshot. */
    suspend fun requireFrozenSource(plan: MigrationCutoverPlan, digest: String? = null) = db.transaction {
        val frozen = gate()
        if (side != "source" || plan.outboxManaged || plan.sourceResource != resource ||
            frozen.string("phase") != "FROZEN" || frozen.string("digest") != plan.sourceSnapshotDigest ||
            (digest != null && digest != plan.sourceSnapshotDigest)) throw MigrationBatchConflict()
    }

    private suspend fun write(input: BusinessWrite): BusinessRow {
        require(key.matches(input.key) && input.amount > 0 && key.matches(input.legacyScope) && input.legacyId > 0)
        return db.transaction {
            requireWriter()
            val prior = find(input.key)
            if (prior != null) {
                if (prior.amount != input.amount || prior.legacyScope != input.legacyScope || prior.legacyId != input.legacyId)
                    throw MigrationBatchConflict()
                return@transaction prior
            }
            val count = fetchAll("SELECT count(*) AS n FROM fixture_business_reservation").single().long("n")
            if (count >= maxRows) throw MigrationBatchConflict()
            fetchAll("""
                INSERT INTO fixture_business_reservation(reservation_key,amount,legacy_scope,legacy_id)
                VALUES (:key,:amount,:scope,:legacy) ON CONFLICT (legacy_scope,legacy_id) DO NOTHING
                RETURNING reservation_key,amount,receipt_id::text AS receipt,legacy_scope,legacy_id
            """.trimIndent(), mapOf("key" to input.key, "amount" to input.amount,
                "scope" to input.legacyScope, "legacy" to input.legacyId)).singleOrNull()?.businessRow()
                ?: throw MigrationBatchConflict()
        }
    }

    private suspend fun lookup(input: BusinessLookup): BusinessRow? {
        require(key.matches(input.key))
        return db.transaction {
            requireWriter()
            find(input.key)
        }
    }

    private suspend fun freeze(): BusinessSnapshot {
        if (side != "source") throw MigrationBatchConflict()
        return db.transaction {
            val gate = gate()
            if (gate.string("phase") == "FROZEN")
                return@transaction BusinessSnapshot(Json.decodeFromString(gate.string("snapshot")), gate.string("digest"))
            if (gate.string("phase") != "SOURCE") throw MigrationBatchConflict()
            val rows = rows()
            val snapshot = Json.encodeToString(rows)
            val digest = digest(snapshot)
            check(execute("""
                UPDATE fixture_business_gate SET phase='FROZEN',snapshot=:snapshot,digest=:digest
                WHERE singleton AND phase='SOURCE'
            """.trimIndent(), mapOf("snapshot" to snapshot, "digest" to digest)) == 1L)
            BusinessSnapshot(rows, digest)
        }
    }

    private suspend fun copy(input: BusinessCopy): String {
        val (member, token, receivedRows) = input
        val authority = targetAuthority(member, token)
        require(receivedRows.size <= maxRows && receivedRows.all {
            key.matches(it.key) && it.amount > 0 && uuid.matches(it.receiptId) && key.matches(it.legacyScope) && it.legacyId > 0
        })
        require(receivedRows.map { it.key }.distinct().size == receivedRows.size &&
            receivedRows.map { it.receiptId }.distinct().size == receivedRows.size &&
            receivedRows.distinctBy { it.legacyScope to it.legacyId }.size == receivedRows.size)
        val sorted = receivedRows.sortedBy { it.key }
        if (db.digest(Json.encodeToString(sorted)) != member.manifestDigest ||
            batches.reservation(member.plan) != member.plan) throw MigrationBatchConflict()
        val batch = MigrationBatch("business-rows", member.manifestDigest, 0, 0, 1)
        val records = sorted.map { row -> MigrationSourceRecord(MigrationSourceIdentity(row.legacyScope,
            "reservations", row.legacyId.toString(), "reservation-worker"), db.digest(Json.encodeToString(row)), row.key) }
        val receipt = batches.commit(authority, batch, emptyList(), records) { mappings ->
            if (gate().string("phase") != "STANDBY" || rows().isNotEmpty()) throw MigrationBatchConflict()
            val targets = mappings.associate { it.source.externalIdempotencyKey to it.targetId }
            for (row in sorted) {
                check(execute("""
                    INSERT INTO fixture_business_reservation(reservation_key,amount,receipt_id,legacy_scope,legacy_id,target_id)
                    VALUES (:key,:amount,CAST(:receipt AS uuid),:scope,:legacy,CAST(:target AS uuid))
                """.trimIndent(), mapOf("key" to row.key, "amount" to row.amount, "receipt" to row.receiptId,
                    "scope" to row.legacyScope, "legacy" to row.legacyId, "target" to targets.getValue(row.key))) == 1L)
            }
            if (digest(Json.encodeToString(rows())) != member.manifestDigest) throw MigrationBatchConflict()
        }
        // Verification uses the committed batch version; a retry after either commit reuses the original batch.
        if (receipt.cursor != 1L || receipt.manifestVersion != 1L ||
            !batches.recordVerified(authority, receipt.manifestVersion, member.manifestDigest)) throw MigrationBatchConflict()
        return Json.encodeToString(receipt)
    }

    private suspend fun activate(input: BusinessActivate,
        trustedRetirement: suspend (MigrationCutoverPlan) -> MigrationRetirementReceipt?): String {
        val (member, token) = input
        val authority = targetAuthority(member, token)
        val receipt = batches.activate(authority, member.plan, member.manifestVersion, member.manifestDigest, trustedRetirement) {
            if (gate().string("phase") != "STANDBY" ||
                digest(Json.encodeToString(rows())) != member.manifestDigest) throw MigrationBatchConflict()
            val closed = fetchAll("""
                SELECT NOT EXISTS (SELECT 1 FROM fixture_business_reservation r WHERE NOT EXISTS (
                    SELECT 1 FROM nd_migration_mapping m WHERE m.resource_id=:resource AND m.migration_id=:migration
                      AND m.source_table='reservations' AND m.source_consumer='reservation-worker'
                      AND m.source_resource=r.legacy_scope AND m.source_key=r.legacy_id::text
                      AND m.external_idempotency_key=r.reservation_key AND m.target_id=r.target_id
                )) AS closed
            """.trimIndent(), mapOf("resource" to resource, "migration" to member.plan.migration)).single().boolean("closed")
            if (!closed) throw MigrationBatchConflict()
            check(execute("UPDATE fixture_business_gate SET phase='ACTIVE' WHERE singleton AND phase='STANDBY'") == 1L)
        }
        db.transaction { requireWriter() }
        return Json.encodeToString(receipt)
    }

    private fun targetAuthority(member: MigrationGroupMember, token: String): MigrationAuthority {
        val plan = member.plan
        if (side != "target" || plan.outboxManaged || resource != plan.targetResource || member.manifestVersion != 1L ||
            member.manifestDigest != plan.sourceSnapshotDigest) throw MigrationBatchConflict()
        require(token.length in 1..128 && '\u0000' !in token)
        return MigrationAuthority(plan.migration, plan.planDigest, token)
    }

    private suspend fun DbContext.requireWriter() {
        val writable = if (side == "source") "SOURCE" else "ACTIVE"
        if (gate().string("phase") != writable) throw MigrationBatchConflict()
    }

    // Every application write/lookup and snapshot takes this gate before touching business rows.
    private suspend fun DbContext.gate() = fetchAll("""
        SELECT phase,snapshot,digest,current_setting('transaction_isolation') AS isolation FROM fixture_business_gate
        WHERE singleton AND resource=:resource AND side=:side FOR UPDATE
    """.trimIndent(), writer).singleOrNull()?.also {
        check(it.string("isolation") == "read committed") { "Business migration requires READ COMMITTED" }
    } ?: throw MigrationBatchConflict()

    private suspend fun DbContext.find(key: String) = fetchAll("""
        SELECT reservation_key,amount,receipt_id::text AS receipt,legacy_scope,legacy_id FROM fixture_business_reservation
        WHERE reservation_key=:key
    """.trimIndent(), mapOf("key" to key)).singleOrNull()?.businessRow()

    private suspend fun DbContext.rows(): List<BusinessRow> = fetchAll("""
        SELECT reservation_key,amount,receipt_id::text AS receipt,legacy_scope,legacy_id FROM fixture_business_reservation
        ORDER BY reservation_key COLLATE "C" LIMIT ${maxRows + 1}
    """.trimIndent()).map { it.businessRow() }.also { if (it.size > maxRows) throw MigrationBatchConflict() }

    private fun Row.businessRow() = BusinessRow(string("reservation_key"), long("amount"), string("receipt"),
        string("legacy_scope"), long("legacy_id"))

    private suspend fun claim(input: BusinessLookup): BusinessClaim? {
        require(key.matches(input.key))
        return db.transaction {
            if (side != "target") throw MigrationBatchConflict()
            requireWriter()
            val target = fetchAll("SELECT target_id::text AS target FROM fixture_business_reservation WHERE reservation_key=:key",
                mapOf("key" to input.key)).singleOrNull()?.stringOrNull("target") ?: return@transaction null
            execute("INSERT INTO fixture_business_claim(reservation_key) VALUES (:key) ON CONFLICT DO NOTHING",
                mapOf("key" to input.key))
            val receipt = fetchAll("SELECT receipt_id::text AS receipt FROM fixture_business_claim WHERE reservation_key=:key",
                mapOf("key" to input.key)).single().string("receipt")
            BusinessClaim(input.key, target, receipt)
        }
    }

    private suspend fun DbContext.digest(snapshot: String) = fetchAll(
        "SELECT encode(sha256(convert_to(:snapshot,'UTF8')),'hex') AS digest", mapOf("snapshot" to snapshot),
    ).single().string("digest")

    fun routes(router: RequestEngine, auth: String,
        trustedRetirement: suspend (MigrationCutoverPlan) -> MigrationRetirementReceipt?) = with(router) {
        for (operation in listOf("write", "lookup", "claim", "freeze", "copy", "activate")) post("/migration/business/$operation") { ctx ->
            if (ctx.request.headers["Authorization"] != auth) {
                ctx.response.status = HttpStatus.UNAUTHORIZED
                ctx.response.text("unauthorized")
            } else try {
                val body = ctx.request.text()
                require(body.length <= 131_072)
                val result = when (operation) {
                    "write" -> Json.encodeToString(write(Json.decodeFromString<BusinessWrite>(body)))
                    "lookup" -> lookup(Json.decodeFromString<BusinessLookup>(body))?.let { Json.encodeToString(it) }
                    "claim" -> claim(Json.decodeFromString<BusinessLookup>(body))?.let { Json.encodeToString(it) }
                    "freeze" -> {
                        require(body.isBlank())
                        Json.encodeToString(freeze())
                    }
                    "copy" -> copy(Json.decodeFromString(body))
                    else -> activate(Json.decodeFromString(body), trustedRetirement)
                }
                if (result == null) {
                    ctx.response.status = HttpStatus.NOT_FOUND
                    ctx.response.text("NOT_FOUND")
                } else ctx.response.text(result, "application/json; charset=utf-8")
            } catch (_: MigrationBatchConflict) {
                ctx.response.status = HttpStatus.CONFLICT
                ctx.response.text("CONFLICT")
            } catch (_: CutoverPeerUnavailable) {
                ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                ctx.response.text("UNKNOWN")
            } catch (_: IllegalArgumentException) {
                ctx.response.status = HttpStatus.BAD_REQUEST
                ctx.response.text("INVALID")
            }
        }
    }

    companion object {
        suspend fun isPinned(db: DbContext): Boolean =
            db.fetchAll("SELECT to_regclass('fixture_business_gate') IS NOT NULL AS installed").single().boolean("installed") &&
                db.fetchAll("SELECT EXISTS(SELECT 1 FROM fixture_business_gate) AS pinned").single().boolean("pinned")

        private const val maxRows = 128
        private val key = Regex("[A-Za-z0-9_.:-]{1,128}")
        private val uuid = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    }
}
