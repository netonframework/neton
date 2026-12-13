package neton.durable

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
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
import neton.storage.StorageObjectVersion
import neton.storage.StorageOperatorFactory
import neton.storage.StorageVersionAbsence
import neton.storage.s3.S3CompletedPart
import neton.storage.s3.S3MultipartStorage
import neton.storage.s3.S3MultipartUploadAbsence
import neton.storage.s3.S3VersionedMultipartStorage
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
            when (getEnv("NETON_MULTIPART_CRASH_PHASE")) {
                "cancel-part" -> {
                    cancelPartRecovery(config, storage as S3VersionedMultipartStorage)
                    println("NETON_PAYLOAD_CANCEL_PART_EXECUTED")
                    return@runBlocking
                }
                "cancel-delete" -> {
                    for (multipart in listOf(false, true)) {
                        cancelDeleteWorker(config, storage as S3VersionedMultipartStorage, multipart)
                    }
                    println("NETON_PAYLOAD_CANCEL_DELETE_EXECUTED")
                    return@runBlocking
                }
                "seed" -> seedBeforeCrash(config, storage)
                "recover" -> {
                    recoverAfterCrash(config, storage, transport)
                    println("NETON_PAYLOAD_MULTIPART_CRASH_RECOVERY_EXECUTED")
                    return@runBlocking
                }
            }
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
                val oldTail = assertNotNull(broker.putPart(OWNER, upload, 2, byteArrayOf(42)))
                val tail = assertNotNull(broker.putPart(OWNER, upload, 2, BYTES))
                val parts = listOf(part, tail)
                val shortPrefix = assertNotNull(broker.putPart(OWNER, upload, 3, BYTES))
                val lastPart = assertNotNull(broker.putPart(OWNER, upload, 4, BYTES))
                transport.after = { request ->
                    check(request.method != HttpClientMethod.Post || "uploadId=" !in request.url) {
                        "Rejected manifest must not reach MinIO"
                    }
                }
                try {
                    SqlxDatabase.withIsolatedContext(config) { peerDb ->
                        val peer = PayloadCatalog(peerDb, TENANT).multipart(storage)
                        assertFalse(peer.complete(OWNER, upload, listOf(part, oldTail)))
                        assertFalse(peer.complete(OWNER, upload, listOf(S3CompletedPart(1, tail.etag), tail)))
                        assertFalse(peer.complete(OWNER, upload, listOf(shortPrefix, lastPart)))
                    }
                    assertEquals("OPEN", db.row(upload).string("multipart_step"))
                } finally {
                    transport.after = {}
                }
                pauseAfter(transport, HttpClientMethod.Post, action = {
                    assertTrue(broker.complete(OWNER, upload, parts))
                }) {
                    assertTrue(storage.exists(upload.key))
                    assertEquals("COMPLETING", db.row(upload).string("multipart_step"))
                    db.expire(upload)
                    assertEquals(0, broker.abortExpiredBatch(10))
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
                assertFailsWith<IllegalStateException> { db.transaction { broker.attach(OWNER, upload) } }
                assertFailsWith<IllegalStateException> { db.transaction { catalog.attach(upload.key, OWNER) } }
                assertFalse(db.transaction(catalog) { catalog.attach(upload.key, OWNER) })
                assertFalse(db.transaction(wrongStore) { wrongStore.attach(OWNER, upload) })
                db.transaction(broker) {
                    assertFailsWith<IllegalStateException> { catalog.attach(upload.key, OWNER) }
                    assertFailsWith<IllegalStateException> { transaction(catalog) { true } }
                    assertFalse(broker.attach("other-owner", upload))
                    assertFalse(broker.attach(OWNER, wrongToken))
                    assertFailsWith<IllegalStateException> { wrongStore.attach(OWNER, upload) }
                    assertTrue(transaction(broker) { broker.attach(OWNER, upload) })
                }
                db.expire(upload)
                assertFalse(broker.collect(upload.key))
                assertFailsWith<IllegalStateException> { db.transaction { catalog.detach(upload.key, OWNER) } }
                assertFalse(db.transaction(catalog) { catalog.detach(upload.key, OWNER) })
                assertFailsWith<IllegalStateException> { db.transaction { broker.detach(OWNER, upload) } }
                assertFalse(db.transaction(wrongStore) { wrongStore.detach(OWNER, upload) })
                val rollback = IllegalStateException("fixture rollback")
                assertTrue(runCatching {
                    db.transaction<Unit>(broker) {
                        assertFailsWith<IllegalStateException> { catalog.detach(upload.key, OWNER) }
                        assertFalse(broker.detach("other-owner", upload))
                        assertFalse(broker.detach(OWNER, wrongToken))
                        assertTrue(broker.detach(OWNER, upload))
                        throw rollback
                    }
                }.exceptionOrNull() === rollback)
                assertFalse(broker.collect(upload.key))
                assertTrue(db.transaction(broker) { broker.detach(OWNER, upload) })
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

                val expiredCompletion = broker.begin(OWNER, 60_000, 60_000)
                val expiredId = assertNotNull(db.row(expiredCompletion).stringOrNull("multipart_id"))
                val expiredPart = assertNotNull(broker.putPart(OWNER, expiredCompletion, 1, BYTES))
                transport.before = { request ->
                    if (request.method == HttpClientMethod.Post && "uploadId=" in request.url) {
                        // Cross the DB deadline after admission but before the real MinIO completion.
                        assertEquals("COMPLETING", db.row(expiredCompletion).string("multipart_step"))
                        db.expire(expiredCompletion)
                    }
                }
                try {
                    pauseAfter(transport, HttpClientMethod.Post, action = {
                        assertTrue(broker.complete(OWNER, expiredCompletion, listOf(expiredPart)))
                    }) {
                        // MinIO has finished but PostgreSQL does not yet have closure proof.
                        assertTrue(storage.exists(expiredCompletion.key))
                        SqlxDatabase.withIsolatedContext(config) { peerDb ->
                            val peer = PayloadCatalog(peerDb, TENANT).multipart(storage)
                            assertFalse(peer.stage(OWNER, expiredCompletion, HELLO_DIGEST))
                            assertFalse(peerDb.transaction(peer) { peer.attach(OWNER, expiredCompletion) })
                            assertFalse(peer.collect(expiredCompletion.key))
                            assertEquals(0, peer.cleanupBatch(10, 100))
                        }
                        assertEquals("COMPLETING", db.row(expiredCompletion).string("multipart_step"))
                    }
                } finally {
                    transport.before = {}
                }
                SqlxDatabase.withIsolatedContext(config) { peerDb ->
                    val peer = PayloadCatalog(peerDb, TENANT).multipart(storage)
                    assertEquals("COMPLETE", peerDb.row(expiredCompletion).string("multipart_step"))
                    assertTrue(storage.exists(expiredCompletion.key))
                    assertFalse(peer.stage(OWNER, expiredCompletion, HELLO_DIGEST))
                    assertFalse(peerDb.transaction(peer) { peer.attach(OWNER, expiredCompletion) })
                    assertTrue(peer.collect(expiredCompletion.key))
                    assertTrue(peerDb.row(expiredCompletion).boolean("cleanup_final"))
                    assertFalse(peerDb.transaction(peer) { peer.attach(OWNER, expiredCompletion) })
                }
                assertFalse(storage.exists(expiredCompletion.key))
                assertFailsWith<StorageException> { storage.putMultipartPart(expiredCompletion.key, expiredId, 1, BYTES) }

                val abandoned = broker.begin(OWNER, 60_000, 60_000)
                val abandonedId = assertNotNull(db.row(abandoned).stringOrNull("multipart_id"))
                var acceptedPart = part
                pauseAfter(transport, HttpClientMethod.Put, action = {
                    acceptedPart = assertNotNull(broker.putPart(OWNER, abandoned, 1, BYTES))
                }) {
                    db.expire(abandoned)
                    assertEquals(0, broker.abortExpiredBatch(10))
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

    private suspend fun seedBeforeCrash(config: DatabaseConfig, storage: S3MultipartStorage): Nothing =
        SqlxDatabase.withIsolatedContext(config) { db ->
            val broker = PayloadCatalog(db, CRASH_TENANT).multipart(object : S3MultipartStorage by storage {
                override suspend fun abortMultipart(path: String, uploadId: String) {
                    storage.abortMultipart(path, uploadId)
                    db.execute("INSERT INTO multipart_crash_barrier VALUES (true)")
                    awaitCancellation()
                }
            })
            val open = broker.begin(OWNER, 600_000, 600_000)
            assertNotNull(broker.putPart(OWNER, open, 1, BYTES))
            val uncertain = broker.begin(UNKNOWN_OWNER, 600_000, 600_000)
            assertNotNull(broker.putPart(UNKNOWN_OWNER, uncertain, 1, BYTES))
            broker.abort(UNKNOWN_OWNER, uncertain)
            error("Expected the fixture process to be killed before persisting the abort receipt")
        }

    private suspend fun recoverAfterCrash(config: DatabaseConfig, storage: S3MultipartStorage, transport: AfterReply) =
        SqlxDatabase.withIsolatedContext(config) { db ->
            val catalog = PayloadCatalog(db, CRASH_TENANT)
            val broker = catalog.multipart(storage)
            val open = db.crashUpload(OWNER)
            val uncertain = db.crashUpload(UNKNOWN_OWNER)
            val id = assertNotNull(db.row(open).stringOrNull("multipart_id"))
            assertEquals("OPEN", db.row(open).string("multipart_step"))
            assertEquals("ABORTING", db.row(uncertain).string("multipart_step"))
            assertEquals(0, broker.abortExpiredBatch(1))
            db.execute("UPDATE nd_payload SET upload_until=clock_timestamp() WHERE tenant=:tenant",
                mapOf("tenant" to CRASH_TENANT))
            assertEquals(0, PayloadCatalog(db, TENANT).multipart(storage).abortExpiredBatch(1))
            assertEquals(0, catalog.multipart(object : S3MultipartStorage by storage {
                override val multipartNamespace = "different-store"
            }).abortExpiredBatch(1))
            assertFailsWith<IllegalStateException> { db.transaction { broker.abortExpiredBatch(1) } }
            val replacement = broker.begin(OWNER, 60_000, 60_000)
            assertTrue(replacement.key != open.key)
            val part = assertNotNull(broker.putPart(OWNER, replacement, 1, BYTES))
            assertTrue(broker.complete(OWNER, replacement, listOf(part)))
            assertTrue(broker.stage(OWNER, replacement, HELLO_DIGEST))
            assertTrue(db.transaction(broker) { broker.attach(OWNER, replacement) })
            assertFalse(broker.collect(open.key))
            pauseAfter(transport, HttpClientMethod.Delete, action = {
                assertEquals(1, broker.abortExpiredBatch(1))
            }) {
                SqlxDatabase.withIsolatedContext(config) { peerDb ->
                    val peer = PayloadCatalog(peerDb, CRASH_TENANT).multipart(storage)
                    assertEquals("ABORTING", peerDb.row(open).string("multipart_step"))
                    assertEquals(0, peer.abortExpiredBatch(1))
                    assertFalse(peer.abort(OWNER, open))
                    assertNull(peer.putPart(OWNER, open, 1, BYTES))
                    assertFalse(peer.collect(open.key))
                }
            }
            assertEquals("ABORTED", db.row(open).string("multipart_step"))
            assertFalse(broker.stage(OWNER, open, DIGEST))
            assertFalse(db.transaction(broker) { broker.attach(OWNER, open) })
            assertFailsWith<StorageException> { storage.putMultipartPart(open.key, id, 1, BYTES) }
            assertEquals(0, broker.cleanupBatch(10, 100)) // Abort does not shorten retention.
            db.expire(open)
            db.expire(uncertain)
            db.expire(replacement)
            val anotherOpen = broker.begin("auto-owner", 60_000, 60_000)
            val anotherId = assertNotNull(db.row(anotherOpen).stringOrNull("multipart_id"))
            assertNotNull(broker.putPart("auto-owner", anotherOpen, 1, BYTES))
            db.expire(anotherOpen)
            val failedAbort = broker.begin("failed-auto-owner", 60_000, 60_000)
            db.execute("UPDATE nd_payload SET upload_until=clock_timestamp()-interval '1 hour' WHERE object_key=CAST(:key AS uuid)",
                mapOf("key" to failedAbort.key))
            val observedFailure = CompletableDeferred<Unit>()
            val janitor = catalog.multipart(object : S3MultipartStorage by storage {
                override suspend fun abortMultipart(path: String, uploadId: String) {
                    check(path != failedAbort.key) { "Simulated storage failure" }
                    storage.abortMultipart(path, uploadId)
                }
            })
            assertFailsWith<IllegalStateException> { db.transaction { broker.runCleanup() } }
            coroutineScope {
                val worker = launch { janitor.runCleanup(pollMillis = 10, retryMillis = 100) { observedFailure.complete(Unit) } }
                try {
                    withTimeout(5_000) {
                        observedFailure.await()
                        while (!db.row(open).boolean("cleanup_final") || !db.row(anotherOpen).boolean("cleanup_final")) delay(20)
                    }
                } finally {
                    worker.cancelAndJoin()
                }
                assertTrue(worker.isCancelled)
            }
            assertEquals("ABORTED", db.row(anotherOpen).string("multipart_step"))
            assertFailsWith<StorageException> { storage.putMultipartPart(anotherOpen.key, anotherId, 1, BYTES) }
            assertEquals("ABORTING", db.row(failedAbort).string("multipart_step"))
            assertFalse(db.row(failedAbort).boolean("cleanup_final"))
            assertTrue(db.row(open).boolean("cleanup_final"))
            assertFalse(broker.collect(replacement.key))
            assertEquals(HELLO_DIGEST, storage.multipartSha256(replacement.key))
            assertEquals(0, broker.abortExpiredBatch(10))
            assertFalse(broker.abort(UNKNOWN_OWNER, uncertain))
            assertFalse(broker.collect(uncertain.key))
            assertEquals("ABORTING", db.row(uncertain).string("multipart_step"))
            assertFalse(db.row(uncertain).boolean("cleanup_final"))
        }

    private class StopGate {
        val entered = CompletableDeferred<Unit>()
        private val release = CompletableDeferred<Unit>()

        suspend fun returnAfterStop() {
            withContext(NonCancellable) {
                entered.complete(Unit)
                release.await()
            }
        }

        suspend fun stop(action: suspend () -> Unit) = coroutineScope {
            val worker = launch { action() }
            try {
                withTimeout(10_000) { entered.await() }
                worker.cancel()
            } finally {
                release.complete(Unit)
                worker.cancelAndJoin()
            }
            assertTrue(worker.isCancelled)
        }
    }

    private suspend fun cancelPartRecovery(config: DatabaseConfig, storage: S3VersionedMultipartStorage) {
        val tenant = "cancel-part"
        val partReply = StopGate()
        val abortReply = StopGate()
        val partProof = StopGate()
        val abortProof = StopGate()
        var parts = 0
        var aborts = 0
        var absenceChecks = 0
        var lateResults = 0
        var original: PayloadMultipartPartAttempt? = null
        val transport = object : S3VersionedMultipartStorage by storage {
            override suspend fun putMultipartPart(path: String, uploadId: String, number: Int, bytes: ByteArray): S3CompletedPart {
                parts++
                val receipt = storage.putMultipartPart(path, uploadId, number, bytes)
                partReply.returnAfterStop()
                return receipt
            }
            override suspend fun abortMultipart(path: String, uploadId: String) {
                aborts++
                assertEquals(assertNotNull(original).uploadId, uploadId)
                storage.abortMultipart(path, uploadId)
                abortReply.returnAfterStop()
            }
            override suspend fun probeMultipartUploadAbsence(path: String, uploadId: String): S3MultipartUploadAbsence {
                absenceChecks++
                return storage.probeMultipartUploadAbsence(path, uploadId)
            }
        }
        val partVerifier = object : PayloadMultipartPartQuiescenceVerifier {
            override suspend fun verify(attempt: PayloadMultipartPartAttempt): String {
                if (original == null) {
                    original = attempt
                    partProof.returnAfterStop()
                    lateResults++
                    return "late-evidence"
                }
                assertEquals(original, attempt)
                return "part-joined"
            }
        }
        val lifecycleVerifier = object : PayloadMultipartQuiescenceVerifier {
            override suspend fun verify(attempt: PayloadMultipartMutationAttempt): String {
                val part = assertNotNull(original)
                assertEquals(PayloadMultipartMutationAttempt(tenant, part.objectKey, part.storageId, part.nonce,
                    PayloadMultipartMutation.ABORT, part.uploadId), attempt)
                if (!abortProof.entered.isCompleted) {
                    abortProof.returnAfterStop()
                    lateResults++
                    return "late-evidence"
                }
                return "abort-joined"
            }
        }
        fun broker(db: DbContext) = PayloadCatalog.closedExternalDrain(db, tenant)
            .recoverableMultipartParts(transport, lifecycleVerifier, partVerifier)
        suspend fun DbContext.releaseJoinedProbe(kind: String) {
            assertEquals(0, broker(this).releaseDrainedProbes(1))
            assertEquals(1L, execute("""
                INSERT INTO nd_multipart_probe_drain(tenant,object_key,store,nonce,kind,token,evidence_id)
                SELECT tenant,object_key,multipart_store,multipart_nonce,kind,token,'verifier-joined'
                FROM nd_payload JOIN nd_payload_external_probe USING (tenant,object_key)
                WHERE tenant=:tenant AND kind=:kind
            """.trimIndent(), mapOf("tenant" to tenant, "kind" to kind)))
            assertEquals(1, broker(this).releaseDrainedProbes(1))
        }
        val upload = SqlxDatabase.withIsolatedContext(config) { db ->
            val worker = broker(db)
            val session = worker.begin(OWNER, 60_000, 60_000)
            partReply.stop { worker.putPart(OWNER, session, 1, BYTES) }
            db.expire(session)
            partProof.stop { worker.reconcileExpiredParts(1, 500) }
            assertEquals(1, lateResults)
            assertEquals(0, aborts)
            assertEquals("PART", db.row(session).string("multipart_step"))
            val pending = db.fetchAll("""
                SELECT multipart_part_attempt::text AS attempt, multipart_receipts='{}'::jsonb AS empty_receipts
                FROM nd_payload WHERE tenant=:tenant AND object_key=CAST(:key AS uuid)
            """.trimIndent(), mapOf("tenant" to tenant, "key" to session.key)).single()
            assertEquals(assertNotNull(original).attemptId, pending.string("attempt"))
            assertTrue(pending.boolean("empty_receipts"))
            assertFalse(worker.collect(session.key))
            session
        }
        SqlxDatabase.withIsolatedContext(config) { db ->
            val worker = broker(db)
            assertFalse(worker.abortExpiredPart(OWNER, upload))
            db.releaseJoinedProbe("MULTIPART_EXPIRED_PART")
            abortReply.stop { worker.abortExpiredPart(OWNER, upload) }
            abortProof.stop { worker.reconcileLifecycle(1, 500) }
            assertEquals(2, lateResults)
            assertEquals(0, absenceChecks)
            assertEquals("ABORTING", db.row(upload).string("multipart_step"))
            assertFalse(worker.collect(upload.key))
        }
        SqlxDatabase.withIsolatedContext(config) { db ->
            val worker = broker(db)
            assertFalse(worker.recoverLifecycle(OWNER, upload, PayloadMultipartMutation.ABORT))
            db.releaseJoinedProbe("MULTIPART_LIFECYCLE_ABORT")
            assertTrue(worker.recoverLifecycle(OWNER, upload, PayloadMultipartMutation.ABORT))
            assertTrue(worker.recoverLifecycle(OWNER, upload, PayloadMultipartMutation.ABORT))
            assertEquals("ABORTED", db.row(upload).string("multipart_step"))
            assertTrue(worker.collect(upload.key))
            assertTrue(db.row(upload).boolean("cleanup_final"))
            assertEquals(assertNotNull(original).attemptId, db.fetchAll("""
                SELECT attempt_id::text AS attempt FROM nd_payload_multipart_part_proof
                WHERE tenant=:tenant AND object_key=CAST(:key AS uuid)
            """.trimIndent(), mapOf("tenant" to tenant, "key" to upload.key)).single().string("attempt"))
            assertEquals(1, parts)
            assertEquals(1, aborts)
            assertEquals(1, absenceChecks)
        }
    }

    private suspend fun cancelDeleteWorker(config: DatabaseConfig, storage: S3VersionedMultipartStorage,
        multipart: Boolean) {
        val tenant = if (multipart) "cancel-multipart" else "cancel-direct"
        val deleted = CompletableDeferred<PayloadVersionDeleteAttempt>()
        val release = CompletableDeferred<Unit>()
        val deletes = mutableListOf<PayloadVersionDeleteAttempt>()
        val probes = mutableListOf<PayloadVersionDeleteAttempt>()
        val collector = object : PayloadVersionCollectionStorage {
            override val storageId = storage.multipartNamespace
            override suspend fun deleteOnce(attempt: PayloadVersionDeleteAttempt) {
                deletes.add(attempt)
                storage.deleteVersion(attempt.objectKey, StorageObjectVersion(attempt.versionId))
                // Model a provider returning its successful receipt despite a concurrent stop.
                withContext(NonCancellable) {
                    deleted.complete(attempt)
                    release.await()
                }
            }
            override suspend fun proveAbsent(attempt: PayloadVersionDeleteAttempt): Boolean {
                probes.add(attempt)
                return storage.probeVersionAbsence(attempt.objectKey, StorageObjectVersion(attempt.versionId)) ==
                    StorageVersionAbsence.CONFIRMED_ABSENT
            }
        }
        var drained = false
        val verifier = PayloadDeleteQuiescenceVerifier { drained && it == deleted.await() }
        val attempt = SqlxDatabase.withIsolatedContext(config) { db ->
            var finished: PayloadUpload? = null
            val catalog = PayloadCatalog.closedExternalDrain(db, tenant, PayloadUploadClosureVerifier { scope, upload ->
                scope == tenant && upload == finished
            })
            val broker = catalog.versionedMultipart(storage, collector, verifier)
            val direct = catalog.recoverableVersionCollection(collector, verifier)
            val upload = if (multipart) {
                val session = broker.begin(OWNER, 60_000, 60_000)
                val part = assertNotNull(broker.putPart(OWNER, session, 1, BYTES))
                assertTrue(broker.complete(OWNER, session, listOf(part)))
                assertTrue(broker.stage(OWNER, session, HELLO_DIGEST))
                session
            } else {
                val session = catalog.beginExternal(OWNER, 60_000, 60_000)
                assertTrue(catalog.claimExternalUpload(OWNER, session))
                val version = storage.writeVersioned(session.key, BYTES)
                finished = session
                assertTrue(catalog.closeExternalUpload(OWNER, session))
                assertTrue(catalog.stageExternalVersion(OWNER, session, version.id) { key, id ->
                    assertTrue(storage.readVersion(key, StorageObjectVersion(id), BYTES.size).contentEquals(BYTES))
                    HELLO_DIGEST
                })
                session
            }
            db.expire(upload)
            coroutineScope {
                val worker = launch {
                    if (multipart) broker.runCleanup(limit = 1, pollMillis = 100, retryMillis = 500)
                    else direct.cleanupBatch(1, 500)
                }
                try {
                    val original = withTimeout(10_000) { deleted.await() }
                    assertEquals(upload.key, original.objectKey)
                    worker.cancel()
                    release.complete(Unit)
                    withTimeout(5_000) { worker.join() }
                    assertTrue(worker.isCancelled)
                    assertTrue(probes.isEmpty(), "Cancelled worker started a version probe")
                    original
                } finally {
                    release.complete(Unit)
                    worker.cancelAndJoin()
                }
            }
        }
        SqlxDatabase.withIsolatedContext(config) { db ->
            val catalog = PayloadCatalog.closedExternalDrain(db, tenant)
            val broker = catalog.versionedMultipart(storage, collector, verifier)
            val direct = catalog.recoverableVersionCollection(collector, verifier)
            suspend fun recover() = if (multipart) broker.recoverCollection(attempt.objectKey) else direct.recover(attempt.objectKey)
            suspend fun evidence(settled: Boolean) {
                val row = db.fetchAll("""
                    SELECT state,cleanup_final,attempt_id::text AS attempt,version_id,settled_at IS NOT NULL AS settled
                    FROM nd_payload JOIN nd_payload_version_delete USING (tenant,object_key)
                    WHERE tenant=:tenant AND object_key=CAST(:key AS uuid)
                """.trimIndent(), mapOf("tenant" to tenant, "key" to attempt.objectKey)).single()
                assertEquals(attempt.attemptId, row.string("attempt"))
                assertEquals(attempt.versionId, row.string("version_id"))
                assertEquals(if (settled) "DELETED" else "RETIRING", row.string("state"))
                assertEquals(settled, row.boolean("cleanup_final"))
                assertEquals(settled, row.boolean("settled"))
            }
            evidence(false)
            assertFalse(recover())
            assertTrue(probes.isEmpty())
            evidence(false)
            drained = true
            assertTrue(recover())
            assertTrue(recover())
            evidence(true)
            assertEquals(listOf(attempt), deletes)
            assertEquals(listOf(attempt), probes)
        }
    }

    private suspend fun DbContext.crashUpload(owner: String): PayloadUpload = fetchAll("""
        SELECT object_key::text AS key,upload_token::text AS token FROM nd_payload
        WHERE tenant=:tenant AND multipart_owner=:owner
    """.trimIndent(), mapOf("tenant" to CRASH_TENANT, "owner" to owner))
        .single().let { PayloadUpload(it.string("key"), it.string("token")) }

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
        var before: suspend (HttpClientRequest) -> Unit = {}
        var after: suspend (HttpClientRequest) -> Unit = {}
        override suspend fun request(request: HttpClientRequest): HttpClientResponse {
            before(request)
            return delegate.request(request).also { after(request) }
        }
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
        const val CRASH_TENANT = "multipart-crash-proof"
        const val OWNER = "owner-a"
        const val UNKNOWN_OWNER = "unknown-owner"
        val BYTES = "hello".encodeToByteArray()
        const val HELLO_DIGEST = "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824"
        const val DIGEST = "92247fa6420614258c48adf19dbcbcd6f39cfe79d789828f396d4518e38ce7f9"
    }
}
