package neton.storage.s3

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import neton.core.http.HttpHeaders
import neton.http.client.HttpClientError
import neton.http.client.HttpClientException
import neton.http.client.HttpClientMethod
import neton.http.client.HttpClientStreamChunk
import neton.http.testkit.ScriptedHttpClient
import neton.storage.StorageException
import neton.storage.StorageObjectVersion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class S3VersionedMultipartStorageTest {
    private val objectPath = "01234567-aaaa-bbbb-cccc-123456789abc"
    private val nonce = "58dabe54-00b7-4d34-b7cd-71dd60853901"
    private val base = "https://minio.example.test/bkt"
    private val objectUrl = "$base/$objectPath"
    private val listUrl = "$base?encoding-type=url&max-keys=32&prefix=$objectPath&versions="
    private val marker = "x-amz-meta-neton-upload-nonce"
    private val part = S3CompletedPart(1, "\"abcdef\"")

    private fun operator(client: ScriptedHttpClient): S3VersionedMultipartStorage = S3StorageOperator(
        name = "s3", endpoint = "https://minio.example.test", region = "us-east-1", bucket = "bkt",
        accessKey = "AKIA_TEST", secretKey = "secret", pathStyle = true, httpClient = client, logger = null,
    )

    private fun response(body: String = "", headers: HttpHeaders = HttpHeaders.EMPTY): List<HttpClientStreamChunk> =
        listOf(HttpClientStreamChunk.Start(200, headers)) +
            (if (body.isEmpty()) emptyList() else listOf(HttpClientStreamChunk.Bytes(body.encodeToByteArray()))) +
            HttpClientStreamChunk.End(HttpHeaders.EMPTY)

    private fun listingXml(entries: String, truncated: Boolean = false) = """
        <?xml version="1.0" encoding="UTF-8"?>
        <ListVersionsResult xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
          <Name>bkt</Name><Prefix>$objectPath</Prefix><KeyMarker/><VersionIdMarker></VersionIdMarker>
          <MaxKeys>32</MaxKeys><IsTruncated>$truncated</IsTruncated>$entries<EncodingType>url</EncodingType>
        </ListVersionsResult>
    """.trimIndent()

    private fun entry(version: String, path: String = objectPath, tag: String = "Version") =
        "<$tag><Key>$path</Key><VersionId>$version</VersionId><Owner><ID>owner</ID></Owner></$tag>"

    private fun ScriptedHttpClient.listing(entries: String, truncated: Boolean = false) =
        onStream(HttpClientMethod.Get, listUrl) { response(listingXml(entries, truncated)) }

    private fun ScriptedHttpClient.head(encoded: String, version: String, metadata: String? = nonce) =
        onStream(HttpClientMethod.Head, "$objectUrl?versionId=$encoded") {
            val headers = HttpHeaders.of("x-amz-version-id" to version)
            response(headers = if (metadata == null) headers else headers.add(marker, metadata))
        }

    @Test
    fun openUploadLookupSignsOneBoundedPageAndMatchesTheExactKey() = runTest {
        val url = "$base?max-uploads=2&prefix=$objectPath&uploads="
        fun upload(id: String, key: String = objectPath) = "<Upload><Key>$key</Key><UploadId>$id</UploadId></Upload>"
        fun page(entries: String = "", truncated: Boolean = false) = """
            <ListMultipartUploadsResult xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                <Bucket>bkt</Bucket><KeyMarker/><UploadIdMarker/><NextKeyMarker/><NextUploadIdMarker/>
                <Prefix>$objectPath</Prefix><MaxUploads>2</MaxUploads><IsTruncated>$truncated</IsTruncated>$entries
            </ListMultipartUploadsResult>
        """.trimIndent()
        suspend fun verify(expected: S3MultipartUploadLookup, body: String) {
            val http = ScriptedHttpClient().onStream(HttpClientMethod.Get, url) { response(body) }
            assertEquals(expected, operator(http).findMultipartUpload(objectPath, 2))
            assertTrue(http.recorded.single().headers.get("Authorization").orEmpty().startsWith("AWS4-HMAC-SHA256"))
        }
        val suffix = upload("unrelated", "$objectPath-suffix")
        val original = upload("original")
        verify(S3MultipartUploadLookup.NoMatch, page(suffix))
        verify(S3MultipartUploadLookup.Unique("original"), page(suffix + original))
        verify(S3MultipartUploadLookup.Multiple, page(original + upload("another")))
        verify(S3MultipartUploadLookup.Incomplete, page(original, truncated = true))
        verify(S3MultipartUploadLookup.Incomplete, page(original + original))
        verify(S3MultipartUploadLookup.Incomplete, page(suffix + original + upload("another")))
        verify(S3MultipartUploadLookup.Incomplete, page(original).replace("<Bucket>bkt</Bucket>", "<Bucket>wrong</Bucket>"))
        verify(S3MultipartUploadLookup.Incomplete, page(original).replace("<Prefix>$objectPath</Prefix>", "<Prefix/>"))
        verify(S3MultipartUploadLookup.Incomplete, page(upload("broken", "different")))
        verify(S3MultipartUploadLookup.Incomplete, page(upload("invalid/id")))
        verify(S3MultipartUploadLookup.Incomplete, page() + "x".repeat(128 * 1024))
        val stalled = ScriptedHttpClient().onStream(HttpClientMethod.Get, url) { awaitCancellation() }
        assertEquals(S3MultipartUploadLookup.Incomplete, operator(stalled).findMultipartUpload(objectPath, 2))
        assertEquals(1, stalled.recorded.size)
    }

    @Test
    fun exactUploadProbeRequiresPositiveMinioEvidenceAndDoesNotRetry() = runTest {
        val id = "exact-upload"
        val url = "$objectUrl?max-parts=1&uploadId=$id"
        val present = "<ListPartsResult><Bucket>bkt</Bucket><Key>$objectPath</Key><UploadId>$id</UploadId>" +
            "<MaxParts>1</MaxParts><IsTruncated>true</IsTruncated><Part><PartNumber>1</PartNumber></Part></ListPartsResult>"
        val http = ScriptedHttpClient().onStream(HttpClientMethod.Get, url) { response(present) }
        assertEquals(S3MultipartUploadAbsence.PRESENT, operator(http).probeMultipartUploadAbsence(objectPath, id))
        val wrong = ScriptedHttpClient().onStream(HttpClientMethod.Get, url) { response(present.replace(id, "other-id")) }
        assertEquals(S3MultipartUploadAbsence.INCONCLUSIVE, operator(wrong).probeMultipartUploadAbsence(objectPath, id))
        val identity = "<BucketName>bkt</BucketName><Key>$objectPath</Key>"
        fun error(code: String, facts: String = identity) =
            "<?xml version=\"1.0\"?><Error><Code>$code</Code>$facts</Error>"
        suspend fun verify(expected: S3MultipartUploadAbsence, status: Int, body: String?) {
            val client = ScriptedHttpClient().onStream(HttpClientMethod.Get, url) {
                throw HttpClientException(HttpClientError.Http(status, "status", body))
            }
            assertEquals(expected, operator(client).probeMultipartUploadAbsence(objectPath, id))
            assertTrue(client.recorded.single().headers.get("Authorization").orEmpty().startsWith("AWS4-HMAC-SHA256"))
        }
        verify(S3MultipartUploadAbsence.CONFIRMED_ABSENT, 404, error("NoSuchUpload"))
        verify(S3MultipartUploadAbsence.CONFIRMED_ABSENT, 404, error("NoSuchUpload", "$identity<UploadId>$id</UploadId>"))
        verify(S3MultipartUploadAbsence.INCONCLUSIVE, 404, null)
        verify(S3MultipartUploadAbsence.INCONCLUSIVE, 404, error("NoSuchBucket"))
        verify(S3MultipartUploadAbsence.INCONCLUSIVE, 404, error("NoSuchUpload", ""))
        verify(S3MultipartUploadAbsence.INCONCLUSIVE, 404, error("NoSuchUpload", "$identity<UploadId>other</UploadId>"))
        verify(S3MultipartUploadAbsence.INCONCLUSIVE, 404, error("NoSuchUpload", "$identity<Key>other</Key>"))
        verify(S3MultipartUploadAbsence.INCONCLUSIVE, 404, error("NoSuchUpload", identity.replace("bkt", "other")))
        verify(S3MultipartUploadAbsence.INCONCLUSIVE, 404, error("NoSuchUpload", identity.replace(objectPath, "other")))
        verify(S3MultipartUploadAbsence.INCONCLUSIVE, 404, error("NoSuchUpload") + "x".repeat(16 * 1024))
        verify(S3MultipartUploadAbsence.INCONCLUSIVE, 403, error("NoSuchUpload"))
    }

    @Test
    fun initiationSignsNonceAndCompletionReturnsTheVersionFromThatReply() = runTest {
        val completeUrl = "$objectUrl?uploadId=upload-id"
        val complete = "<CompleteMultipartUploadResult><Bucket>bkt</Bucket><Key>$objectPath</Key><ETag>&quot;abcd-1&quot;</ETag></CompleteMultipartUploadResult>"
        val http = ScriptedHttpClient().onStream(HttpClientMethod.Post, "$objectUrl?uploads=") {
            response("<InitiateMultipartUploadResult><Bucket>bkt</Bucket><Key>$objectPath</Key><UploadId>upload-id</UploadId></InitiateMultipartUploadResult>")
        }.onStream(HttpClientMethod.Post, completeUrl) {
            response(complete, HttpHeaders.of("x-amz-version-id" to "original"))
        }.onStream(HttpClientMethod.Get, "$objectUrl?versionId=original") {
            response("abc", HttpHeaders.of("x-amz-version-id" to "original"))
        }
        val storage = operator(http)
        val id = storage.createMultipartVersioned(objectPath, nonce)
        assertEquals("upload-id", id)
        val version = storage.completeMultipartVersioned(objectPath, id, listOf(part))
        assertEquals(StorageObjectVersion("original"), version)
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", storage.multipartVersionSha256(objectPath, version))
        assertEquals(nonce, http.recorded[0].headers.get(marker))
        assertTrue(http.recorded[0].headers.get("Authorization").orEmpty().contains(marker))
        assertEquals(completeUrl, http.recorded[1].url)
        assertEquals("*", http.recorded[1].headers.get("If-None-Match"))
        assertTrue(http.recorded[1].headers.get("Authorization").orEmpty().contains("if-none-match"))
        assertEquals(3, http.recorded.size)
    }

    @Test
    fun completionDoesNotRetryOnMissingHeaderEmbeddedErrorOrLostReply() = runTest {
        val url = "$objectUrl?uploadId=upload-id"
        val complete = "<CompleteMultipartUploadResult><Bucket>bkt</Bucket><Key>$objectPath</Key><ETag>&quot;abcd&quot;</ETag></CompleteMultipartUploadResult>"
        val unexpected = listOf(
            response(complete),
            response("<Error><Code>InternalError</Code></Error>", HttpHeaders.of("x-amz-version-id" to "original")),
            response(complete, HttpHeaders.of("x-amz-version-id" to "one", "x-amz-version-id" to "two")),
        ).map { chunks -> ScriptedHttpClient().onStream(HttpClientMethod.Post, url) { chunks } } +
            ScriptedHttpClient().onStream(HttpClientMethod.Post, url) { awaitCancellation() }
        for (http in unexpected) {
            assertFailsWith<StorageException> { operator(http).completeMultipartVersioned(objectPath, "upload-id", listOf(part)) }
            assertEquals(url, http.recorded.single().url)
        }
        val invalid = ScriptedHttpClient()
        assertFailsWith<IllegalArgumentException> { operator(invalid).createMultipartVersioned(objectPath, "caller text\r\n") }
        assertTrue(invalid.recorded.isEmpty())
    }

    @Test
    fun recoveryIgnoresDeleteMarkersAndPrefixNeighborsAndChecksExactVersion() = runTest {
        val xml = entry("latest") + entry("old/+&amp;") + entry("neighbor", "$objectPath-similar") + entry("deleted", tag = "DeleteMarker")
        val http = ScriptedHttpClient().listing(xml).head("latest", "latest", metadata = null)
            .head("old%2F%2B%26", "old/+&")
        assertEquals(S3MultipartVersionLookup.Unique(StorageObjectVersion("old/+&")), operator(http).findMultipartVersion(objectPath, nonce))
        assertEquals(listOf(listUrl, "$objectUrl?versionId=latest", "$objectUrl?versionId=old%2F%2B%26"), http.recorded.map { it.url })

        val absent = ScriptedHttpClient().listing(entry("latest")).head("latest", "latest", metadata = null)
        assertEquals(S3MultipartVersionLookup.NoMatch, operator(absent).findMultipartVersion(objectPath, nonce))
        val multiple = ScriptedHttpClient().listing(entry("a") + entry("b")).head("a", "a").head("b", "b")
        assertEquals(S3MultipartVersionLookup.MultipleMatches, operator(multiple).findMultipartVersion(objectPath, nonce))
    }

    @Test
    fun recoveryNeverChoosesAUniqueCandidateFromAnIncompleteScan() = runTest {
        val truncated = ScriptedHttpClient().listing(entry("a"), truncated = true)
        assertEquals(S3MultipartVersionLookup.ScanIncomplete, operator(truncated).findMultipartVersion(objectPath, nonce))
        assertEquals(listUrl, truncated.recorded.single().url)

        val malformed = ScriptedHttpClient().listing("<Version><Key>$objectPath</Key></Version>")
        assertEquals(S3MultipartVersionLookup.ScanIncomplete, operator(malformed).findMultipartVersion(objectPath, nonce))
        val incomplete = ScriptedHttpClient().listing(entry("a") + entry("b")).head("a", "a")
            .onStream(HttpClientMethod.Head, "$objectUrl?versionId=b") {
                throw HttpClientException(HttpClientError.Http(404, "HTTP 404", null))
            }
        assertEquals(S3MultipartVersionLookup.ScanIncomplete, operator(incomplete).findMultipartVersion(objectPath, nonce))
        val wrongHead = ScriptedHttpClient().listing(entry("a")).head("a", "latest")
        assertEquals(S3MultipartVersionLookup.ScanIncomplete, operator(wrongHead).findMultipartVersion(objectPath, nonce))
    }
}
