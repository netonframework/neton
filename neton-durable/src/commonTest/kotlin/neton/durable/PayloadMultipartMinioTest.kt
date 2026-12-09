package neton.durable

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import neton.core.annotations.InternalNetonApi
import neton.core.config.getEnv
import neton.database.adapter.sqlx.SqlxDatabase
import neton.database.api.DbContext
import neton.database.config.DatabaseConfig
import neton.database.config.DatabaseDriver
import neton.http.client.HttpClient
import neton.http.client.HttpClientMethod
import neton.http.client.HttpClientRequest
import neton.http.client.HttpClientResponse
import neton.http.client.create
import neton.storage.SourceConfig
import neton.storage.StorageException
import neton.storage.StorageOperatorFactory
import neton.storage.s3.S3MultipartStorage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(InternalNetonApi::class)
class PayloadMultipartMinioTest {
    @Test
    fun realMultipartDrainClosureAndOwnerBinding() = runBlocking {
        val uri = getEnv("NETON_MULTIPART_TEST_URI") ?: return@runBlocking
        require(Regex("postgresql://[^:@/]+:[^@/]+@127\\.0\\.0\\.1:[0-9]+/dc03_payload_[a-f0-9]{32}").matches(uri))
        val endpoint = checkNotNull(getEnv("NETON_MULTIPART_TEST_ENDPOINT"))
        require(Regex("http://127\\.0\\.0\\.1:[0-9]+").matches(endpoint))
        val client = HttpClient.create()
        val transport = AfterReply(client)
        val storage = StorageOperatorFactory.create(SourceConfig(
            name = "multipart", type = "s3", endpoint = endpoint, region = "us-east-1", pathStyle = true,
            bucket = "neton-payload-proof", accessKey = checkNotNull(getEnv("NETON_MULTIPART_TEST_ACCESS")),
            secretKey = checkNotNull(getEnv("NETON_MULTIPART_TEST_SECRET")),
        ), transport) as S3MultipartStorage
        val config = DatabaseConfig(DatabaseDriver.POSTGRESQL, uri)
        try {
            val unknown = SqlxDatabase.withIsolatedContext(config) { db ->
                val catalog = PayloadCatalog(db, TENANT, PayloadUploadClosureVerifier { _, _ -> error("Legacy verifier bypass") })
                val broker = catalog.multipart(storage)
                val upload = broker.begin(OWNER, 60_000, 60_000)
                val id = assertNotNull(db.row(upload).stringOrNull("multipart_id"))
                val wrongToken = upload.copy(token = upload.key)
                val wrongStore = catalog.multipart(object : S3MultipartStorage by storage {
                    override val multipartNamespace = "different-store"
                })
                assertNull(broker.putPart("other-owner", upload, 1, BYTES))
                assertNull(broker.putPart(OWNER, wrongToken, 1, BYTES))
                assertNull(broker.putPart(OWNER, upload.copy(key = upload.token), 1, BYTES))
                assertNull(PayloadCatalog(db, "other-tenant").multipart(storage).putPart(OWNER, upload, 1, BYTES))
                assertNull(wrongStore.putPart(OWNER, upload, 1, BYTES))
                assertFalse(catalog.closeExternalUpload(upload))
                assertFalse(broker.abort("other-owner", upload))

                val part = assertNotNull(broker.putPart(OWNER, upload, 1, ByteArray(5 * 1024 * 1024) { 97 }))
                val tail = assertNotNull(broker.putPart(OWNER, upload, 2, BYTES))
                val parts = listOf(part, tail)
                pauseAfter(transport, HttpClientMethod.Post, action = {
                    assertTrue(broker.complete(OWNER, upload, parts))
                }) {
                    assertTrue(storage.exists(upload.key))
                    assertEquals("COMPLETING", db.row(upload).string("multipart_step"))
                    db.expire(upload)
                    assertFalse(broker.collect(upload.key))
                    assertEquals(0, broker.cleanupBatch(10, 100))
                    db.execute("""
                        UPDATE nd_payload SET upload_until=now()+interval '1 minute',retain_until=now()+interval '1 minute'
                        WHERE object_key=CAST(:key AS uuid)
                    """.trimIndent(), mapOf("key" to upload.key))
                    assertNull(broker.putPart(OWNER, upload, 2, BYTES))
                    assertFalse(broker.abort(OWNER, upload))
                    assertFalse(broker.complete(OWNER, upload, parts))
                }
                assertFalse(catalog.stage(upload, DIGEST))
                assertFalse(broker.stage("other-owner", upload, DIGEST))
                assertFalse(broker.stage(OWNER, upload, "0".repeat(64)))
                assertTrue(broker.stage(OWNER, upload, DIGEST))
                db.transaction {
                    assertFalse(catalog.attach(upload.key, OWNER))
                    assertFalse(broker.attach("other-owner", upload))
                    assertFalse(broker.attach(OWNER, wrongToken))
                    assertFalse(wrongStore.attach(OWNER, upload))
                    assertTrue(broker.attach(OWNER, upload))
                }
                db.expire(upload)
                assertFalse(broker.collect(upload.key))
                assertTrue(db.transaction { catalog.detach(upload.key, OWNER) })
                assertNull(broker.putPart(OWNER, upload, 1, BYTES))
                assertFalse(broker.complete(OWNER, upload, parts))
                assertFalse(catalog.collect(upload.key) { error("Generic collector must not touch multipart objects") })
                assertEquals(0, catalog.cleanupBatch(10, 100) { error("Generic sweep must not touch multipart objects") })
                assertFalse(wrongStore.collect(upload.key))
                assertTrue(broker.collect(upload.key))
                assertFailsWith<StorageException> { storage.putMultipartPart(upload.key, id, 1, BYTES) }
                assertFailsWith<StorageException> { storage.completeMultipart(upload.key, id, parts) }
                assertFalse(storage.exists(upload.key))
                assertTrue(db.row(upload).boolean("cleanup_final"))

                val abandoned = broker.begin(OWNER, 60_000, 60_000)
                val abandonedId = assertNotNull(db.row(abandoned).stringOrNull("multipart_id"))
                var acceptedPart = part
                pauseAfter(transport, HttpClientMethod.Put, action = {
                    acceptedPart = assertNotNull(broker.putPart(OWNER, abandoned, 1, BYTES))
                }) {
                    db.expire(abandoned)
                    assertFalse(broker.abort(OWNER, abandoned))
                    assertFalse(broker.complete(OWNER, abandoned, listOf(part)))
                    assertFalse(broker.collect(abandoned.key))
                    assertEquals(0, broker.cleanupBatch(10, 100))
                }
                assertNull(broker.putPart(OWNER, abandoned, 2, BYTES))
                pauseAfter(transport, HttpClientMethod.Delete, action = {
                    assertTrue(broker.abort(OWNER, abandoned))
                }) {
                    assertFalse(broker.collect(abandoned.key))
                    assertFalse(broker.complete(OWNER, abandoned, listOf(acceptedPart)))
                }
                assertEquals(1, broker.cleanupBatch(10, 100))
                assertFailsWith<StorageException> { storage.putMultipartPart(abandoned.key, abandonedId, 1, BYTES) }
                assertFailsWith<StorageException> { storage.completeMultipart(abandoned.key, abandonedId, listOf(acceptedPart)) }
                assertFalse(storage.exists(abandoned.key))
                assertTrue(db.row(abandoned).boolean("cleanup_final"))

                val missing = broker.begin(OWNER, 60_000, 60_000)
                // Simulate external/lifecycle removal without a trusted abort receipt in the catalog.
                storage.abortMultipart(missing.key, assertNotNull(db.row(missing).stringOrNull("multipart_id")))
                db.expire(missing)
                assertFalse(storage.exists(missing.key))
                assertFalse(broker.collect(missing.key))
                // MinIO can return an idempotent 204 here. Losing it still must not certify closure.
                transport.after = { request -> if (request.method == HttpClientMethod.Delete) error("Lost abort response") }
                try {
                    assertFailsWith<IllegalStateException> { broker.abort(OWNER, missing) }
                } finally {
                    transport.after = {}
                }
                assertFalse(broker.abort(OWNER, missing))
                assertFalse(broker.collect(missing.key))

                val lost = broker.begin(OWNER, 60_000, 60_000)
                val lostPart = assertNotNull(broker.putPart(OWNER, lost, 1, BYTES))
                transport.after = { request -> if (request.method == HttpClientMethod.Post) error("Lost completion response") }
                try {
                    assertFailsWith<IllegalStateException> { broker.complete(OWNER, lost, listOf(lostPart)) }
                } finally {
                    transport.after = {}
                }
                db.expire(lost)
                assertTrue(storage.exists(lost.key))
                lost
            }
            SqlxDatabase.withIsolatedContext(config) { db ->
                val broker = PayloadCatalog(db, TENANT).multipart(storage)
                assertFalse(broker.abort(OWNER, unknown))
                assertFalse(broker.collect(unknown.key))
                assertEquals(0, broker.cleanupBatch(10, 100))
            }
        } finally {
            client.close()
        }
        println("NETON_PAYLOAD_MULTIPART_MINIO_EXECUTED")
    }

    private suspend fun pauseAfter(transport: AfterReply, method: HttpClientMethod,
        action: suspend () -> Unit, whilePaused: suspend () -> Unit) = coroutineScope {
        val replied = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        transport.after = { request ->
            if (request.method == method && "uploadId=" in request.url) {
                replied.complete(Unit)
                release.await()
            }
        }
        val running = async { action() }
        try {
            withTimeout(5_000) { replied.await() }
            whilePaused()
        } finally {
            transport.after = {}
            release.complete(Unit)
        }
        running.await()
    }

    private class AfterReply(private val delegate: HttpClient) : HttpClient by delegate {
        var after: suspend (HttpClientRequest) -> Unit = {}
        override suspend fun request(request: HttpClientRequest): HttpClientResponse =
            delegate.request(request).also { after(request) }
    }

    private suspend fun DbContext.row(upload: PayloadUpload) = fetchAll("""
        SELECT multipart_step,multipart_id,cleanup_final FROM nd_payload WHERE object_key=CAST(:key AS uuid)
    """.trimIndent(), mapOf("key" to upload.key)).single()

    private suspend fun DbContext.expire(upload: PayloadUpload) {
        execute("UPDATE nd_payload SET upload_until=now(),retain_until=now() WHERE object_key=CAST(:key AS uuid)",
            mapOf("key" to upload.key))
    }

    private companion object {
        const val TENANT = "multipart-proof"
        const val OWNER = "owner-a"
        val BYTES = "hello".encodeToByteArray()
        const val DIGEST = "92247fa6420614258c48adf19dbcbcd6f39cfe79d789828f396d4518e38ce7f9"
    }
}
