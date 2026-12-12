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
