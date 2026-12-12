package neton.storage.s3

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import neton.core.http.HttpHeaders
import neton.http.client.HttpClientBody
import neton.http.client.HttpClientError
import neton.http.client.HttpClientException
import neton.http.client.HttpClientMethod
import neton.http.client.HttpClientResponse
import neton.http.client.HttpClientStreamChunk
import neton.http.testkit.ScriptedHttpClient
import neton.storage.StorageException
import neton.storage.StorageNotFoundException
import neton.storage.StorageObjectVersion
import neton.storage.StorageVersionAbsence
import neton.storage.VersionedStorageOperator
import neton.storage.WriteOptions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * S3 through the contract-layer client, with no engine on the test classpath.
 * The transport swap is the whole change here, so these pin what crosses it:
 * bytes, signing headers, status mapping, and who owns the client.
 */
class S3StorageOperatorTest {

    private fun operator(http: ScriptedHttpClient) = S3StorageOperator(
        name = "s3", endpoint = "https://s3.example.test", region = "us-east-1", bucket = "bkt",
        accessKey = "AKIA_TEST", secretKey = "secret", pathStyle = true, httpClient = http, logger = null,
    )

    @Test
    fun writeSendsASignedPutWithTheBytesVerbatim() = runTest {
        val http = ScriptedHttpClient().on(HttpClientMethod.Put, "https://s3.example.test/bkt/") { HttpClientResponse(200, HttpHeaders.EMPTY, "") }
        val payload = ByteArray(64) { (it * 5).toByte() }.also { it[0] = 0; it[1] = 0xFF.toByte() }

        operator(http).write("dir/obj.bin", payload, WriteOptions(contentType = "application/octet-stream"))

        val sent = http.recorded.single()
        assertEquals("https://s3.example.test/bkt/dir/obj.bin", sent.url)
        assertEquals("s3.example.test", sent.headers.get("Host"))
        assertNotNull(sent.headers.get("Authorization"), "SigV4 signature must be attached")
        assertNotNull(sent.headers.get("x-amz-date"))
        val body = sent.body as HttpClientBody.Bytes
        assertTrue(body.bytes.contentEquals(payload), "object bytes changed in transit")
    }

    @Test
    fun readReturnsObjectBytesWithoutTextDecoding() = runTest {
        // Every byte value once: a String round-trip would corrupt most of them.
        val payload = ByteArray(256) { it.toByte() }
        val http = ScriptedHttpClient().onStream(HttpClientMethod.Get, "https://s3.example.test/bkt/") {
            listOf(
                HttpClientStreamChunk.Bytes(payload.copyOfRange(0, 100)),
                HttpClientStreamChunk.Bytes(payload.copyOfRange(100, 256)),
                HttpClientStreamChunk.End(HttpHeaders.EMPTY),
            )
        }

        val got = operator(http).read("blob")
        assertTrue(got.contentEquals(payload))
    }

    @Test
    fun readMaps404ToNotFound() = runTest {
        val http = ScriptedHttpClient().onStream(HttpClientMethod.Get, "https://s3.example.test/bkt/") {
            throw HttpClientException(HttpClientError.Http(404, "HTTP 404", "<Error/>"))
        }
        assertFailsWith<StorageNotFoundException> { operator(http).read("missing") }
    }

    @Test
    fun versionedWriteCapturesOnlyTheOriginalPutReceipt() = runTest {
        val url = "https://s3.example.test/bkt/object%20name%3F"
        val http = ScriptedHttpClient().on(HttpClientMethod.Put, url) {
            HttpClientResponse(200, HttpHeaders.of("x-amz-version-id" to "first/+=%&"), "")
        }
        val op: VersionedStorageOperator = operator(http)
        assertEquals(StorageObjectVersion("first/+=%&"), op.writeVersioned("object name?", byteArrayOf(1)))
        val put = http.recorded.single()
        assertEquals(url, put.url)
        assertEquals("*", put.headers.get("If-None-Match"))
        assertNotNull(put.headers.get("Authorization"))

        for (headers in listOf(HttpHeaders.EMPTY, HttpHeaders.of("x-amz-version-id" to "null"),
            HttpHeaders.of("X-Amz-Version-Id" to "first", "x-amz-version-id" to "first"))) {
            val invalid = ScriptedHttpClient().on(HttpClientMethod.Put, url) { HttpClientResponse(200, headers, "") }
            assertFailsWith<StorageException> { operator(invalid).writeVersioned("object name?", byteArrayOf(1)) }
            assertEquals(listOf(HttpClientMethod.Put), invalid.recorded.map { it.method })
        }
    }

    @Test
    fun exactReadSendsEncodedVersionAndNeverFallsBackToLatest() = runTest {
        val url = "https://s3.example.test/bkt/object%23name?versionId=first%2F%2B%3D%25%26"
        val version = StorageObjectVersion("first/+=%&")
        val body = byteArrayOf(0, -1, 7)
        val http = ScriptedHttpClient().onStream(HttpClientMethod.Get, url) {
            listOf(HttpClientStreamChunk.Start(200, HttpHeaders.of("X-Amz-Version-Id" to version.id, "Content-Length" to "3")),
                HttpClientStreamChunk.Bytes(body), HttpClientStreamChunk.End(HttpHeaders.EMPTY))
        }
        assertTrue(operator(http).readVersion("object#name", version, 3).contentEquals(body))
        assertEquals(url, http.recorded.single().url)
        assertNotNull(http.recorded.single().headers.get("Authorization"))

        val missing = ScriptedHttpClient().onStream(HttpClientMethod.Get, url) {
            throw HttpClientException(HttpClientError.Http(404, "HTTP 404", "<Error><Code>NoSuchVersion</Code></Error>"))
        }
        assertFailsWith<StorageNotFoundException> { operator(missing).readVersion("object#name", version, 3) }
        assertEquals(url, missing.recorded.single().url)
    }

    @Test
    fun exactReadDoesNotTreatAnAmbiguous404AsVersionAbsence() = runTest {
        val url = "https://s3.example.test/bkt/blob?versionId=original"
        val version = StorageObjectVersion("original")
        for ((body, headers) in listOf(
            "<Error><Code>NoSuchBucket</Code></Error>" to HttpHeaders.EMPTY,
            "not found" to HttpHeaders.EMPTY,
            "<Error><Code>NoSuchKey</Code></Error>" to HttpHeaders.of("x-amz-delete-marker" to "true"),
        )) {
            val http = ScriptedHttpClient().onStream(HttpClientMethod.Get, url) {
                throw HttpClientException(HttpClientError.Http(404, "HTTP 404", body, headers))
            }
            val error = assertFailsWith<StorageException> { operator(http).readVersion("blob", version, 10) }
            assertFalse(error is StorageNotFoundException)
            assertEquals(url, http.recorded.single().url)
        }
    }

    @Test
    fun absenceProbeRequiresMinioNoSuchVersionForTheExactBucketAndKey() = runTest {
        val path = "dir/object & name"
        val url = "https://s3.example.test/bkt/dir/object%20%26%20name?versionId=first%2F%2B"
        val version = StorageObjectVersion("first/+")
        val keyAndBucket = "<Key>dir/object &amp; name</Key><BucketName>bkt</BucketName>"
        fun evidence(code: String, fields: String = keyAndBucket) = """<?xml version="1.0" encoding="UTF-8"?>
            <Error><Code>$code</Code><Message>MinIO response</Message>$fields</Error>""".trimIndent()
        suspend fun verify(status: Int, body: String?, result: StorageVersionAbsence, headers: HttpHeaders = HttpHeaders.EMPTY) {
            val http = ScriptedHttpClient().onStream(HttpClientMethod.Get, url) {
                throw HttpClientException(HttpClientError.Http(status, "HTTP $status", body, headers))
            }
            assertEquals(result, operator(http).probeVersionAbsence(path, version))
            assertEquals(url, http.recorded.single().url)
            assertNotNull(http.recorded.single().headers.get("Authorization"))
        }
        verify(404, evidence("NoSuchVersion"), StorageVersionAbsence.CONFIRMED_ABSENT)
        verify(404, evidence("NoSuchVersion", "$keyAndBucket<VersionId>first/+</VersionId>"), StorageVersionAbsence.CONFIRMED_ABSENT)
        for ((status, body, headers) in listOf(
            Triple(404, null, HttpHeaders.EMPTY),
            Triple(404, evidence("NoSuchKey"), HttpHeaders.EMPTY),
            Triple(404, evidence("NoSuchBucket"), HttpHeaders.EMPTY),
            Triple(404, evidence("NoSuchVersion", "<Key>other</Key><BucketName>bkt</BucketName>"), HttpHeaders.EMPTY),
            Triple(404, evidence("NoSuchVersion", "<Key>dir/object &amp; name</Key><BucketName>other</BucketName>"), HttpHeaders.EMPTY),
            Triple(404, evidence("NoSuchVersion", "$keyAndBucket<Key>other</Key>"), HttpHeaders.EMPTY),
            Triple(404, evidence("NoSuchVersion", ""), HttpHeaders.EMPTY),
            Triple(404, evidence("NoSuchVersion", "$keyAndBucket<VersionId>other</VersionId>"), HttpHeaders.EMPTY),
            Triple(404, evidence("NoSuchVersion"), HttpHeaders.of("x-amz-version-id" to "other")),
            Triple(404, evidence("NoSuchVersion"), HttpHeaders.of("x-amz-delete-marker" to "true")),
            Triple(405, evidence("MethodNotAllowed"), HttpHeaders.of("x-amz-delete-marker" to "true")),
            Triple(403, evidence("AccessDenied"), HttpHeaders.EMPTY),
            Triple(404, "<Error><Details><Code>NoSuchVersion</Code></Details>$keyAndBucket</Error>", HttpHeaders.EMPTY),
            Triple(404, evidence("NoSuchVersion", "$keyAndBucket<Details>${"a".repeat(16 * 1024)}</Details>"), HttpHeaders.EMPTY),
        )) verify(status, body, StorageVersionAbsence.INCONCLUSIVE, headers)
    }

    @Test
    fun absenceProbeStopsAtTheExactResponseHeadAndBoundsUnknownOutcomes() = runTest {
        val url = "https://s3.example.test/bkt/blob?versionId=original"
        val version = StorageObjectVersion("original")
        for ((headers, expected) in listOf(
            HttpHeaders.of("x-amz-version-id" to "original", "Content-Length" to "999999") to StorageVersionAbsence.PRESENT,
            HttpHeaders.of("x-amz-version-id" to "latest") to StorageVersionAbsence.INCONCLUSIVE,
            HttpHeaders.of("x-amz-version-id" to "original", "x-amz-delete-marker" to "true") to StorageVersionAbsence.INCONCLUSIVE,
            HttpHeaders.EMPTY to StorageVersionAbsence.INCONCLUSIVE,
        )) {
            val http = ScriptedHttpClient().onStream(HttpClientMethod.Get, url) {
                listOf(HttpClientStreamChunk.Start(200, headers))
            }
            assertEquals(expected, operator(http).probeVersionAbsence("blob", version))
            assertEquals(url, http.recorded.single().url)
        }
        val stalled = ScriptedHttpClient().onStream(HttpClientMethod.Get, url) { awaitCancellation() }
        assertEquals(StorageVersionAbsence.INCONCLUSIVE, operator(stalled).probeVersionAbsence("blob", version))
        assertEquals(url, stalled.recorded.single().url)
    }

    @Test
    fun exactDeleteSignsEncodedVersionAndDoesNotFallBackToLatest() = runTest {
        val url = "https://s3.example.test/bkt/blob%23name?versionId=first%2F%2B%3D%25%26"
        val version = StorageObjectVersion("first/+=%&")
        val http = ScriptedHttpClient().onStream(HttpClientMethod.Delete, url) {
            listOf(HttpClientStreamChunk.Start(204, HttpHeaders.of("x-amz-version-id" to version.id)),
                HttpClientStreamChunk.End(HttpHeaders.EMPTY))
        }
        operator(http).deleteVersion("blob#name", version)
        val sent = http.recorded.single()
        assertEquals(url, sent.url)
        assertEquals(HttpClientMethod.Delete, sent.method)
        assertEquals(null, sent.body)
        assertNotNull(sent.headers.get("Authorization"))
    }

    @Test
    fun exactDeleteRejectsWrongVersionAndBoundsAnUnacknowledgedRequest() = runTest {
        val url = "https://s3.example.test/bkt/blob?versionId=original"
        val version = StorageObjectVersion("original")
        for (head in listOf(
            HttpClientStreamChunk.Start(204, HttpHeaders.of("x-amz-version-id" to "replacement")),
            HttpClientStreamChunk.Start(204, HttpHeaders.of("x-amz-delete-marker" to "true")),
            HttpClientStreamChunk.Start(200, HttpHeaders.EMPTY),
        )) {
            val http = ScriptedHttpClient().onStream(HttpClientMethod.Delete, url) {
                listOf(head, HttpClientStreamChunk.End(HttpHeaders.EMPTY))
            }
            assertFailsWith<StorageException> { operator(http).deleteVersion("blob", version) }
            assertEquals(url, http.recorded.single().url)
        }
        val stalled = ScriptedHttpClient().onStream(HttpClientMethod.Delete, url) { awaitCancellation() }
        assertFailsWith<StorageException> { operator(stalled).deleteVersion("blob", version) }
        assertEquals(url, stalled.recorded.single().url)
    }

    @Test
    fun exactReadRejectsAmbiguousVersionAndIncompleteOrOversizedBodies() = runTest {
        val path = "blob"
        val version = StorageObjectVersion("original")
        val headers = HttpHeaders.of("x-amz-version-id" to version.id)
        val bytes = HttpClientStreamChunk.Bytes(byteArrayOf(0, -1))
        val end = HttpClientStreamChunk.End(HttpHeaders.EMPTY)
        val failures = listOf(
            listOf(HttpClientStreamChunk.Start(200, HttpHeaders.EMPTY), end),
            listOf(HttpClientStreamChunk.Start(200, HttpHeaders.of("x-amz-version-id" to "replaced")), bytes, end),
            listOf(HttpClientStreamChunk.Start(200, HttpHeaders.of("x-amz-version-id" to version.id,
                "x-amz-version-id" to version.id)), end),
            listOf(HttpClientStreamChunk.Start(200, HttpHeaders.of("x-amz-version-id" to version.id,
                "x-amz-delete-marker" to "true")), end),
            listOf(HttpClientStreamChunk.Start(206, headers), bytes, end),
            listOf(HttpClientStreamChunk.Start(200, headers), bytes),
            listOf(HttpClientStreamChunk.Start(200, headers), bytes, bytes, end),
            listOf(HttpClientStreamChunk.Start(200, HttpHeaders.of("x-amz-version-id" to version.id,
                "Content-Length" to "3")), end),
            listOf(HttpClientStreamChunk.Start(200, HttpHeaders.of("x-amz-version-id" to version.id,
                "Content-Length" to "2")), end),
        )
        for (response in failures) {
            val http = ScriptedHttpClient().onStream(HttpClientMethod.Get, "https://s3.example.test/bkt/$path?versionId=original") {
                response
            }
            assertFailsWith<StorageException> { operator(http).readVersion(path, version, 2) }
            assertEquals(1, http.recorded.size)
        }
    }

    @Test
    fun existsUsesHeadAndReadsTheStatus() = runTest {
        val http = ScriptedHttpClient()
            .on(HttpClientMethod.Head, "https://s3.example.test/bkt/there") { HttpClientResponse(200, HttpHeaders.of("Content-Length" to "3"), "") }
            .on(HttpClientMethod.Head, "https://s3.example.test/bkt/gone") { HttpClientResponse(404, HttpHeaders.EMPTY, "") }
        val op = operator(http)
        assertTrue(op.exists("there"))
        assertFalse(op.exists("gone"))
        assertEquals(3L, op.stat("there").size)
    }

    @Test
    fun multipartRequiresPositiveTerminalReceipts() = runTest {
        val objectPath = "01234567-aaaa-bbbb-cccc-123456789abc"
        val url = "https://s3.example.test/bkt/$objectPath"
        val http = ScriptedHttpClient()
            .on(HttpClientMethod.Post, "$url?uploadId=upload-id") {
                HttpClientResponse(200, HttpHeaders.EMPTY, " \n<Error><Code>InternalError</Code></Error>")
            }
            .on(HttpClientMethod.Delete, "$url?uploadId=upload-id") {
                HttpClientResponse(404, HttpHeaders.EMPTY, "<Error><Code>NoSuchUpload</Code></Error>")
            }
            .on(HttpClientMethod.Delete, url) {
                HttpClientResponse(404, HttpHeaders.EMPTY, "<Error><Code>NoSuchBucket</Code></Error>")
            }
        val op = operator(http)
        assertFailsWith<StorageException> { op.completeMultipart(objectPath, "upload-id", listOf(S3CompletedPart(1, "\"abcd\""))) }
        assertFailsWith<StorageException> { op.abortMultipart(objectPath, "upload-id") }
        assertFailsWith<StorageException> { op.deleteMultipartObject(objectPath) }
        assertEquals(3, http.recorded.size)
        assertEquals("*", http.recorded.first().headers.get("If-None-Match"))
    }

    @Test
    fun closeDoesNotCloseTheBorrowedClient() = runTest {
        val http = ScriptedHttpClient()
        operator(http).close()
        // The application owns the client; storage tearing it down would take
        // every other user of it (neton-ai, webhooks) down with it.
        assertFalse(http.isClosed)
    }
}
