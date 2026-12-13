package neton.durable

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import neton.core.annotations.InternalNetonApi
import neton.core.config.getEnv
import neton.database.adapter.sqlx.SqlxDatabase
import neton.database.api.DbContext
import neton.database.config.DatabaseConfig
import neton.database.config.DatabaseDriver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val TENANT = "payload-external-proof"

@OptIn(InternalNetonApi::class)
class PayloadExternalReclamationTest {
    @Test
    fun durableClosureAndLastOwnerBackpressure() = runBlocking {
        val uri = getEnv("NETON_PAYLOAD_TEST_URI") ?: return@runBlocking
        require(Regex("postgresql://[^:@/]+:[^@/]+@127\\.0\\.0\\.1:[0-9]+/dc03_payload_[a-f0-9]{32}").matches(uri))
        val config = DatabaseConfig(DatabaseDriver.POSTGRESQL, uri)
        val uploads = SqlxDatabase.withIsolatedContext(config) { db ->
            val minio = Fixture(db)
            val catalog = PayloadCatalog(db, TENANT, minio.verifier)
            val late = catalog.beginExternal(60_000, 60_000)
            val live = catalog.beginExternal(60_000, 60_000)
            val owned = catalog.beginExternal("owner", 60_000, 60_000)
            val expiredOwned = catalog.beginExternal("owner", 60_000, 60_000)
            assertFalse(catalog.claimExternalUpload(owned))
            assertFalse(catalog.claimExternalUpload("other", owned))
            assertFalse(PayloadCatalog(db, "other-tenant", minio.verifier).claimExternalUpload("owner", owned))
            assertTrue(catalog.claimExternalUpload("owner", owned))
            assertTrue(catalog.claimExternalUpload("owner", expiredOwned))
            assertFalse(catalog.claimExternalUpload("owner", owned))
            assertEquals("stored", minio.call("put", TENANT, owned.key, owned.token))
            assertFalse(catalog.closeExternalUpload(late))
            assertFalse(catalog.claimExternalUpload(late.copy(token = live.token)))
            coroutineScope {
                val left = async { catalog.claimExternalUpload(late) }
                val right = async { catalog.claimExternalUpload(late) }
                assertEquals(1, listOf(left.await(), right.await()).count { it })
            }
            assertFalse(catalog.uploadOnce(late) { error("Managed path must not issue a PUT") })
            assertTrue(catalog.claimExternalUpload(live))
            assertEquals("stored", minio.call("put", TENANT, live.key, live.token))
            db.expire(late.key)
            assertFalse(catalog.stage(late, "a".repeat(64)))
            assertFalse(catalog.collect(late.key) { error("DELETE before closure") })
            assertEquals(0, catalog.cleanupBatch(10, 100) { error("Sweep before closure") })
            assertFails { db.execute("UPDATE nd_payload SET state='RETIRING' WHERE object_key=CAST(:key AS uuid)", mapOf("key" to late.key)) }
            assertEquals("stored", minio.call("put", TENANT, late.key, late.token))
            assertFalse(catalog.closeExternalUpload(late))
            assertEquals("present", minio.call("exists", late.key))
            db.expire(expiredOwned.key)
            assertEquals("stored", minio.call("put", TENANT, expiredOwned.key, expiredOwned.token))
            assertFalse(catalog.closeExternalUpload("owner", expiredOwned))
            assertFalse(catalog.collect(expiredOwned.key) { error("Expired owner-bound PUT has not drained") })
            listOf(late, live, owned, expiredOwned)
        }

        SqlxDatabase.withIsolatedContext(config) { db ->
            val (late, live, owned, expiredOwned) = uploads
            val minio = Fixture(db)
            val catalog = PayloadCatalog(db, TENANT, minio.verifier)
            assertFalse(PayloadCatalog(db, TENANT).closeExternalUpload(late))
            assertFalse(catalog.collect(late.key) { error("Restart lost the closure obligation") })
            assertEquals("rotated", minio.call("rotate"))
            assertFalse(catalog.closeExternalUpload(expiredOwned))
            assertFalse(catalog.closeExternalUpload("other", expiredOwned))
            assertTrue(catalog.closeExternalUpload("owner", expiredOwned))
            assertFalse(catalog.stageExternal("owner", expiredOwned, minio.call("digest", expiredOwned.key)))
            assertFalse(db.transaction(catalog) { catalog.attachExternal("owner", expiredOwned) })
            assertTrue(catalog.collect(expiredOwned.key) { assertEquals("deleted", minio.call("delete", it)) })
            assertEquals("missing", minio.call("exists", expiredOwned.key))
            assertFalse(catalog.closeExternalUpload(owned))
            assertFalse(catalog.closeExternalUpload("other", owned))
            assertTrue(catalog.closeExternalUpload("owner", owned))
            val digest = minio.call("digest", owned.key)
            assertFalse(catalog.stage(owned, digest))
            assertFalse(catalog.stageExternal("other", owned, digest))
            assertFalse(catalog.stageExternal("owner", owned.copy(token = live.token), digest))
            assertTrue(catalog.stageExternal("owner", owned, digest))
            assertFalse(db.transaction(catalog) { catalog.attach(owned.key, "owner") })
            assertFailsWith<IllegalStateException> { db.transaction { catalog.attachExternal("owner", owned) } }
            assertFails {
                db.transaction(catalog) {
                    assertTrue(catalog.attachExternal("owner", owned))
                    error("Roll back owner write")
                }
            }
            assertFalse(catalog.prepareRead(owned.key, "owner", owned.token, 5_000, 10_000))
            db.transaction(catalog) {
                assertFalse(catalog.attachExternal("other", owned))
                assertTrue(db.transaction(catalog) { catalog.attachExternal("owner", owned) })
                assertFalse(catalog.detach(owned.key, "owner"))
                assertFalse(catalog.detachExternal("other", owned))
            }
            assertFalse(catalog.prepareRead(owned.key, "other", owned.token, 5_000, 10_000))
            verifyOwnerAndLease(db, catalog, owned, live.token, minio, digest)
            assertTrue(db.transaction(catalog) { catalog.detachExternal("owner", owned) })
            db.expire(owned.key)
            verifyDeleteRestart(db, catalog, owned, minio)
            assertFalse(catalog.closeExternalUpload(late.copy(token = live.token)))
            assertTrue(catalog.closeExternalUpload(late))
            assertTrue(catalog.closeExternalUpload(late))
            assertFalse(catalog.stage(late, "a".repeat(64)))
            assertEquals(1, catalog.cleanupBatch(10, 100) { key ->
                assertEquals(late.key, key)
                assertEquals("deleted", minio.call("delete", key))
            })
            assertEquals("missing", minio.call("exists", late.key))
            assertTrue(catalog.collect(late.key) { error("A finalized tombstone must not issue DELETE again") })

            assertTrue(catalog.closeExternalUpload(live))
            assertTrue(catalog.stage(live, minio.call("digest", live.key)))
            assertFailsWith<IllegalStateException> { db.transaction { catalog.attach(live.key, "first") } }
            val otherCatalog = PayloadCatalog(db, TENANT, minio.verifier)
            val rollback = IllegalStateException("fixture rollback")
            assertTrue(runCatching {
                db.transaction<Unit>(catalog) {
                    assertFailsWith<IllegalStateException> { transaction(otherCatalog) { true } }
                    val pin = "neton-migration:${live.token}"
                    assertFalse(catalog.attach(live.key, pin))
                    assertTrue(catalog.pinMigrationBatch(live.key, live.token))
                    assertFalse(catalog.detach(live.key, pin))
                    assertTrue(transaction(catalog) { catalog.attach(live.key, "first") })
                    throw rollback
                }
            }.exceptionOrNull() === rollback)
            val reader = live.token
            assertFalse(catalog.prepareRead(live.key, "first", reader, 30_000, 60_000))
            db.transaction(catalog) {
                assertTrue(catalog.attach(live.key, "first"))
                assertTrue(catalog.attach(live.key, "last"))
            }
            assertFailsWith<IllegalStateException> { db.transaction { catalog.detach(live.key, "first") } }
            assertTrue(runCatching {
                db.transaction<Unit>(catalog) {
                    assertTrue(transaction(catalog) { catalog.detach(live.key, "first") })
                    throw rollback
                }
            }.exceptionOrNull() === rollback)
            assertTrue(catalog.prepareRead(live.key, "last", reader, 30_000, 60_000))
            db.expire(live.key)
            db.execute("""
                INSERT INTO nd_payload (tenant,upload_until,retain_until,upload_phase)
                SELECT :tenant,now(),now(),'UNCLAIMED' FROM generate_series(1,99)
            """.trimIndent(), mapOf("tenant" to TENANT))
            val finalSlot = catalog.beginExternal(60_000, 60_000)
            assertTrue(db.transaction(catalog) { catalog.detach(live.key, "first") })
            assertFalse(db.transaction(catalog) { catalog.detach(live.key, "last") })
            assertFalse(catalog.collect(live.key) { error("Full budget must leave the owner reference intact") })
            db.expire(finalSlot.key)
            assertFalse(catalog.claimExternalUpload(finalSlot))
            assertTrue(catalog.collect(finalSlot.key) { assertEquals("missing", minio.call("exists", it)) })

            coroutineScope {
                val detached = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val transaction = async {
                    db.transaction(catalog) {
                        assertTrue(catalog.detach(live.key, "last"))
                        detached.complete(Unit)
                        release.await()
                    }
                }
                withTimeout(5_000) { detached.await() }
                try {
                    assertFailsWith<PayloadUploadUnavailable> { catalog.beginExternal(60_000, 60_000) }
                } finally {
                    release.complete(Unit)
                }
                transaction.await()
            }
            assertFailsWith<PayloadUploadUnavailable> { catalog.begin(60_000, 60_000, managed = true) }
            assertFalse(catalog.collect(live.key) { error("An active reader must survive last-owner removal") })
            db.execute("UPDATE nd_payload_reader SET expires_at=now() WHERE token=CAST(:token AS uuid)", mapOf("token" to reader))
            assertFails { catalog.collect(live.key) { error("simulated DELETE failure") } }
            assertTrue(catalog.collect(live.key) { assertEquals("deleted", minio.call("delete", it)) })
            assertEquals("missing", minio.call("exists", live.key))
            catalog.beginExternal(60_000, 60_000)

            val managed = PayloadCatalog(db, "legacy-managed")
            val unknown = managed.begin(60_000, 60_000, managed = true)
            assertFails { managed.uploadOnce(unknown) { error("unknown managed PUT result") } }
            db.expire(unknown.key)
            assertTrue(managed.collect(unknown.key) { assertEquals("missing", minio.call("exists", it)) })
            assertFalse(db.fetchAll("SELECT cleanup_final FROM nd_payload WHERE object_key=CAST(:key AS uuid)",
                mapOf("key" to unknown.key)).single().boolean("cleanup_final"))
        }
        println("NETON_PAYLOAD_EXTERNAL_MINIO_EXECUTED")
    }

    private suspend fun verifyOwnerAndLease(db: DbContext, catalog: PayloadCatalog, upload: PayloadUpload,
        reader: String, minio: Fixture, digest: String) {
        val key = upload.key
        assertTrue(catalog.prepareRead(key, "owner", reader, 30_000, 60_000))
        // Simulate a restored reference and reservation inconsistent with the direct binding.
        suspend fun bind(owner: String) {
            assertEquals(1L, db.execute("UPDATE nd_payload SET direct_owner=:owner WHERE object_key=CAST(:key AS uuid)",
                mapOf("key" to key, "owner" to owner)))
        }
        bind("other")
        assertFalse(catalog.prepareRead(key, "owner", upload.token, 30_000, 60_000))
        assertNull(catalog.read<Unit>(key, "owner", upload.token, 30_000) { _, _ -> error("Foreign GET") })
        assertNull(catalog.readPrepared<Unit>(key, "owner", reader, 30_000) { _, _, _ -> error("Stale GET") })
        bind("owner")
        assertEquals(digest, catalog.readPrepared(key, "owner", reader, 30_000) { objectKey, expected, lease ->
            db.transaction(catalog) {
                assertTrue(catalog.attachExternal("owner", upload))
                assertFailsWith<IllegalStateException> { lease.renew() }
                var entered = false
                assertFailsWith<IllegalStateException> {
                    catalog.read(key, "owner", upload.token, 30_000) { _, _ -> entered = true }
                }
                assertFalse(entered)
            }
            lease.renew()
            assertEquals(digest, expected)
            minio.call("digest", objectKey)
        })
    }

    private class LostDeleteAck : Exception()

    private suspend fun verifyDeleteRestart(db: DbContext, catalog: PayloadCatalog, upload: PayloadUpload, minio: Fixture) {
        val key = upload.key
        assertFailsWith<LostDeleteAck> {
            catalog.collect(key) {
                assertFalse(db.transaction(catalog) { catalog.attachExternal("owner", upload) })
                assertEquals("deleted", minio.call("delete", it))
                throw LostDeleteAck()
            }
        }
        val restarted = PayloadCatalog(db, TENANT, minio.verifier)
        assertEquals("missing", minio.call("exists", key))
        val args = mapOf("tenant" to TENANT, "key" to key, "pin" to "neton-migration:${upload.token}")
        assertEquals(1L, db.execute("""
            INSERT INTO nd_payload_ref(tenant,object_key,owner)
            SELECT tenant,object_key,:pin FROM nd_payload
            WHERE tenant=:tenant AND object_key=CAST(:key AS uuid) AND state='RETIRING'
        """.trimIndent(), args))
        assertFalse(restarted.collect(key) { error("Retry ignored a restored pin") })
        assertEquals(1L, db.execute("""
            DELETE FROM nd_payload_ref WHERE tenant=:tenant AND object_key=CAST(:key AS uuid) AND owner=:pin
        """.trimIndent(), args))
        assertTrue(restarted.collect(key) { assertEquals("deleted", minio.call("delete", it)) })
        assertTrue(restarted.collect(key) { error("Repeated finalized DELETE") })
    }

    private suspend fun DbContext.expire(key: String) {
        execute("UPDATE nd_payload SET upload_until=now(),retain_until=now() WHERE object_key=CAST(:key AS uuid)", mapOf("key" to key))
    }

    private class Fixture(private val db: DbContext) {
        val verifier = PayloadUploadClosureVerifier { tenant, upload ->
            call("verify", tenant, upload.key, upload.token) == "closed"
        }

        suspend fun call(vararg args: String): String {
            check(!db.inTransaction())
            val id = db.fetchAll("INSERT INTO payload_minio_request (request) VALUES (:request) RETURNING id",
                mapOf("request" to args.joinToString("|"))).single().long("id")
            return withTimeout(25_000) { awaitResponse(id) }
        }

        private suspend fun awaitResponse(id: Long): String {
            while (true) {
                val row = db.fetchAll("SELECT response FROM payload_minio_request WHERE id=:id", mapOf("id" to id)).single()
                row.stringOrNull("response")?.let { return it }
                delay(30)
            }
        }
    }
}
