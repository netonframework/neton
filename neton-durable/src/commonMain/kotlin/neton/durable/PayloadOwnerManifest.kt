package neton.durable

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import neton.database.api.DbContext

// Activation and subsequent lookups must hash the same ordered V051/V053 wire representation.
@Serializable
internal data class PendingOwner(
    val payload: MigrationOwnedPayload, val batch: String, val receipt: String,
    val version: Long, val inputDigest: String, val retention: String,
)

@Serializable
internal data class ClosedExternalOwner(val pending: PendingOwner, val source: FrozenExternalPayload,
    val cursorBefore: Long, val cursorAfter: Long)

@Serializable
internal data class ClosedExternalOwners(val sourceResource: String, val sourceTenant: String,
    val owners: List<ClosedExternalOwner>)

internal suspend fun DbContext.ownerManifestDigest(owners: List<PendingOwner>): String =
    fetchAll("SELECT encode(sha256(convert_to(:wire,'UTF8')),'hex') AS digest",
        mapOf("wire" to ("neton-owned-payload-manifest-v1:" + Json.encodeToString(owners)))).single().string("digest")

internal suspend fun DbContext.closedExternalDigest(manifest: ClosedExternalOwners): String =
    fetchAll("SELECT encode(sha256(convert_to(:wire,'UTF8')),'hex') AS digest",
        mapOf("wire" to ("neton-closed-external-owner-manifest-v1:" + Json.encodeToString(manifest)))).single().string("digest")
