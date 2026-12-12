package neton.storage.s3

import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withTimeoutOrNull
import neton.core.http.HttpHeaders
import neton.http.client.HttpClient
import neton.http.client.HttpClientBody
import neton.http.client.HttpClientError
import neton.http.client.HttpClientException
import neton.http.client.HttpClientMethod
import neton.http.client.HttpClientRequest
import neton.http.client.HttpClientResponse
import neton.http.client.HttpClientStreamChunk
import neton.logging.Logger
import neton.storage.*
import neton.storage.internal.guessMimeType
import neton.storage.internal.ManagedStorageOperator
import kotlin.time.Duration

/**
 * S3 over Neton's own [HttpClient] (spec zh-hans/spec/http-engine.md rule 4):
 * the framework has exactly one outbound HTTP path, and this module used to be
 * the one place that bypassed it with a direct Ktor client.
 *
 * The client is borrowed from the application, which created it and closes it;
 * [close] therefore does not touch it. Closing a borrowed client would tear
 * down every other user of it, silently, at storage shutdown.
 */
internal class S3StorageOperator(
    override val name: String,
    private val endpoint: String,
    private val region: String,
    private val bucket: String,
    private val accessKey: String,
    private val secretKey: String,
    private val pathStyle: Boolean,
    private val httpClient: HttpClient,
    private val logger: Logger?,
    override val baseUrl: String = "",
) : S3VersionedMultipartStorage, ManagedStorageOperator {

    override val scheme: String = "s3"

    override fun close() {
        // Borrowed client: the application owns its lifecycle.
    }

    override suspend fun write(path: String, data: ByteArray, options: WriteOptions) {
        putObject(path, data, options, versioned = false)
    }

    override suspend fun writeVersioned(path: String, data: ByteArray, options: WriteOptions): StorageObjectVersion {
        val response = putObject(path, data, options, versioned = true)
        if (response.statusCode != 200) throw StorageException("S3 PUT did not return a confirmed version receipt")
        return versionReceipt(response.headers)
    }

    private suspend fun putObject(path: String, data: ByteArray, options: WriteOptions, versioned: Boolean): HttpClientResponse {
        val url = if (versioned) versionedUrl(path) else S3Utils.buildS3Url(endpoint, bucket, path, pathStyle)
        val host = S3Utils.buildHostHeader(endpoint, bucket, pathStyle)

        val contentType = options.contentType ?: guessMimeType(path) ?: "application/octet-stream"

        val reqHeaders = mutableMapOf("Host" to host, "Content-Type" to contentType)
        if (!options.overwrite) {
            reqHeaders["If-None-Match"] = "*"
        }

        val signedHeaders = AwsV4Signer.sign("PUT", url, reqHeaders, data, accessKey, secretKey, region, canonicalUrl = versioned)

        val response = send(
            HttpClientMethod.Put, url, reqHeaders + signedHeaders,
            body = HttpClientBody.Bytes(data, contentType),
        )

        when (response.statusCode) {
            in 200..299 -> return response

            412 -> throw StorageAlreadyExistsException(path)
            403 -> throw StorageAccessDeniedException(path)
            else -> throw StorageException("S3 PUT failed: ${response.statusCode} for $path")
        }
    }

    override suspend fun read(path: String): ByteArray = readBytes(path, Int.MAX_VALUE)

    override suspend fun readVersion(path: String, version: StorageObjectVersion, maxBytes: Int): ByteArray {
        require(maxBytes >= 0)
        return readBytes(path, maxBytes, version)
    }

    private fun versionedUrl(path: String): String {
        require(path.isNotEmpty() && path.split('/').none { it == "." || it == ".." }) { "Invalid versioned object path" }
        return S3Utils.buildS3BaseUrl(endpoint, bucket, pathStyle) + "/" + AwsV4Signer.percentEncodePath(path)
    }

    private fun versionedUrl(path: String, version: StorageObjectVersion): String =
        versionedUrl(path) + "?versionId=" + AwsV4Signer.percentEncodeValue(version.id)

    private fun HttpHeaders.hasNoDeleteMarker(): Boolean = getAll("x-amz-delete-marker").let {
        it.isEmpty() || it == listOf("false")
    }

    private fun versionReceipt(headers: HttpHeaders): StorageObjectVersion {
        val id = headers.getAll("x-amz-version-id").singleOrNull()
            ?: throw StorageException("S3 response is missing a unique object version")
        if (!headers.hasNoDeleteMarker())
            throw StorageException("S3 response cannot prove a readable object version")
        return try {
            StorageObjectVersion(id)
        } catch (_: IllegalArgumentException) {
            throw StorageException("S3 response did not identify a concrete object version")
        }
    }

    private suspend fun readBytes(path: String, maxBytes: Int, version: StorageObjectVersion? = null): ByteArray {
        val url = if (version == null) S3Utils.buildS3Url(endpoint, bucket, path, pathStyle)
            else versionedUrl(path, version)
        val host = S3Utils.buildHostHeader(endpoint, bucket, pathStyle)

        val reqHeaders = mapOf("Host" to host)
        val signedHeaders = AwsV4Signer.sign("GET", url, reqHeaders, ByteArray(0), accessKey, secretKey, region,
            canonicalUrl = version != null)

        // Objects are bytes. `request()` hands back a String body, which would
        // corrupt anything that is not UTF-8 text, so the object body is read
        // through the streaming path and assembled here.
        val request = HttpClientRequest(
            method = HttpClientMethod.Get,
            url = url,
            headers = toHeaders(reqHeaders + signedHeaders),
        )
        val chunks = mutableListOf<ByteArray>()
        var size = 0
        var started = false
        var ended = false
        var contentLength: Long? = null
        try {
            httpClient.stream(request).collect { chunk ->
                if (version != null) when (chunk) {
                    is HttpClientStreamChunk.Start -> {
                        if (started || chunk.statusCode != 200 || versionReceipt(chunk.headers) != version)
                            throw StorageException("S3 response does not match the requested object version")
                        val lengths = chunk.headers.getAll("Content-Length")
                        if (lengths.isNotEmpty()) {
                            val length = lengths.singleOrNull()?.toLongOrNull()?.takeIf { it >= 0 }
                                ?: throw StorageException("Invalid S3 object content length")
                            if (length > maxBytes) throw StorageException("S3 read exceeds byte limit")
                            contentLength = length
                        }
                        started = true
                    }
                    is HttpClientStreamChunk.End -> {
                        if (!started || ended) throw StorageException("Invalid S3 object response framing")
                        ended = true
                    }
                    is HttpClientStreamChunk.Bytes ->
                        if (!started || ended) throw StorageException("Invalid S3 object response framing")
                    is HttpClientStreamChunk.Text -> throw StorageException("S3 version requires a binary response body")
                }
                val bytes = when (chunk) {
                    is HttpClientStreamChunk.Bytes -> chunk.bytes
                    is HttpClientStreamChunk.Text -> chunk.text.encodeToByteArray()
                    is HttpClientStreamChunk.Start, is HttpClientStreamChunk.End -> null
                }
                if (bytes != null) {
                    if (bytes.size > maxBytes - size) throw StorageException("S3 read exceeds byte limit")
                    if (bytes.isNotEmpty()) chunks.add(bytes)
                    size += bytes.size
                }
            }
        } catch (e: HttpClientException) {
            val http = e.error as? HttpClientError.Http ?: if (version != null)
                throw StorageException("S3 exact-version GET failed")
            else throw StorageException("S3 GET failed for $path: ${e.error.message}", e)
            when (http.statusCode) {
                404 -> {
                    if (version == null || isExactVersionMissing(http)) throw StorageNotFoundException(path)
                    throw StorageException("S3 exact-version GET did not prove object absence")
                }
                403 -> throw StorageAccessDeniedException(path)
                else -> throw StorageException("S3 GET failed: ${http.statusCode} for $path")
            }
        }
        if (version != null && (!ended || (contentLength != null && contentLength != size.toLong())))
            throw StorageException("Incomplete S3 object version response")
        return ByteArray(size).also { bytes ->
            var offset = 0
            for (chunk in chunks) {
                chunk.copyInto(bytes, offset)
                offset += chunk.size
            }
        }
    }

    private fun isExactVersionMissing(error: HttpClientError.Http): Boolean {
        if (!error.headers.hasNoDeleteMarker()) return false
        val xml = error.body?.trim()?.replaceFirst(XML_DECLARATION, "") ?: return false
        val content = S3_ERROR.matchEntire(xml)?.groupValues?.get(1) ?: return false
        return when (xmlField(content, "Code")) {
            "NoSuchVersion", "NoSuchKey" -> true
            else -> false
        }
    }

    override suspend fun probeVersionAbsence(path: String, version: StorageObjectVersion): StorageVersionAbsence {
        val url = versionedUrl(path, version)
        val headers = mapOf("Host" to S3Utils.buildHostHeader(endpoint, bucket, pathStyle))
        val signature = AwsV4Signer.sign("GET", url, headers, ByteArray(0), accessKey, secretKey, region, canonicalUrl = true)
        val request = HttpClientRequest(HttpClientMethod.Get, url, toHeaders(headers + signature))
        return try {
            // Only the response head is needed to prove presence. Neton's streaming client caps error bodies.
            val start = withTimeoutOrNull(VERSION_ABSENCE_TIMEOUT_MS) { httpClient.stream(request).firstOrNull() }
                as? HttpClientStreamChunk.Start
            if (start?.statusCode == 200 && versionReceipt(start.headers) == version) StorageVersionAbsence.PRESENT
            else StorageVersionAbsence.INCONCLUSIVE
        } catch (e: HttpClientException) {
            val http = e.error as? HttpClientError.Http
            if (http != null && provesVersionAbsence(http, path, version)) StorageVersionAbsence.CONFIRMED_ABSENT
            else StorageVersionAbsence.INCONCLUSIVE
        } catch (_: StorageException) {
            StorageVersionAbsence.INCONCLUSIVE
        }
    }

    private fun provesVersionAbsence(error: HttpClientError.Http, path: String, version: StorageObjectVersion): Boolean {
        if (error.statusCode != 404 || !error.headers.hasNoDeleteMarker()) return false
        val ids = error.headers.getAll("x-amz-version-id")
        if (ids.isNotEmpty() && ids != listOf(version.id)) return false
        val xml = error.body?.takeIf { it.length <= VERSION_ABSENCE_ERROR_LIMIT }?.trim()
            ?.replaceFirst(XML_DECLARATION, "") ?: return false
        val errorXml = S3_ERROR.matchEntire(xml)?.groupValues?.get(1) ?: return false
        val fields = s3XmlChildren(errorXml) ?: return false
        fun values(name: String) = fields.filter { it.first == name }.map { decodeS3XmlText(it.second) }
        val bodyIds = values("VersionId")
        return values("Code") == listOf("NoSuchVersion") && values("BucketName") == listOf(bucket) &&
            values("Key") == listOf(path) && (bodyIds.isEmpty() || bodyIds == listOf(version.id))
    }

    override suspend fun deleteVersion(path: String, version: StorageObjectVersion) {
        val url = versionedUrl(path, version)
        val headers = mapOf("Host" to S3Utils.buildHostHeader(endpoint, bucket, pathStyle))
        val signature = AwsV4Signer.sign("DELETE", url, headers, ByteArray(0), accessKey, secretKey, region, canonicalUrl = true)
        val request = HttpClientRequest(HttpClientMethod.Delete, url, toHeaders(headers + signature))
        val acknowledged = try {
            withTimeoutOrNull(VERSION_DELETE_TIMEOUT_MS) {
                var started = false
                var ended = false
                httpClient.stream(request).collect { chunk ->
                    when (chunk) {
                        is HttpClientStreamChunk.Start -> {
                            val ids = chunk.headers.getAll("x-amz-version-id")
                            if (started || chunk.statusCode != 204 || !chunk.headers.hasNoDeleteMarker() ||
                                (ids.isNotEmpty() && ids != listOf(version.id)))
                                throw StorageException("Invalid S3 exact-version delete acknowledgement")
                            started = true
                        }
                        is HttpClientStreamChunk.End -> {
                            if (!started || ended) throw StorageException("Invalid S3 exact-version delete response framing")
                            ended = true
                        }
                        else -> throw StorageException("Unexpected S3 exact-version delete response body")
                    }
                }
                started && ended
            }
        } catch (e: HttpClientException) {
            if ((e.error as? HttpClientError.Http)?.statusCode == 403) throw StorageAccessDeniedException(path)
            throw StorageException("S3 exact-version DELETE failed or has an unknown outcome")
        }
        if (acknowledged != true) throw StorageException("S3 exact-version DELETE was not acknowledged")
    }

    override val multipartNamespace: String get() = "${endpoint.trimEnd('/')}/$bucket/$pathStyle"

    override suspend fun createMultipart(path: String): String = createMultipart(path, nonce = null)

    override suspend fun createMultipartVersioned(path: String, nonce: String): String {
        require(MULTIPART_NONCE.matches(nonce)) { "Invalid multipart recovery nonce" }
        return createMultipart(path, nonce)
    }

    private suspend fun createMultipart(path: String, nonce: String?): String {
        val response = multipartRequest(HttpClientMethod.Post, path, "uploads=", ByteArray(0),
            versioned = nonce != null, nonce = nonce)
        val result = multipartResult(response, "InitiateMultipartUploadResult", path)
        return xmlField(result, "UploadId").takeIf(minioUploadId::matches)
            ?: throw StorageException("Unsupported MinIO multipart upload ID")
    }

    override suspend fun putMultipartPart(path: String, uploadId: String, number: Int, bytes: ByteArray): S3CompletedPart {
        require(number in 1..4 && bytes.size in 1..8 * 1024 * 1024)
        val response = multipartRequest(HttpClientMethod.Put, path, "partNumber=$number&${uploadQuery(uploadId)}", bytes)
        val etag = response.headers.get("ETag")
        if (response.statusCode != 200 || etag == null) throw StorageException("No successful MinIO part receipt")
        return S3CompletedPart(number, etag)
    }

    override suspend fun completeMultipart(path: String, uploadId: String, parts: List<S3CompletedPart>) {
        completeMultipart(path, uploadId, parts, versioned = false)
    }

    override suspend fun completeMultipartVersioned(path: String, uploadId: String,
        parts: List<S3CompletedPart>): StorageObjectVersion =
        versionReceipt(completeMultipart(path, uploadId, parts, versioned = true).headers)

    private suspend fun completeMultipart(path: String, uploadId: String, parts: List<S3CompletedPart>,
        versioned: Boolean): HttpClientResponse {
        require(parts.size in 1..4 && parts.zipWithNext().all { (left, right) -> left.number < right.number })
        val body = parts.joinToString("", "<CompleteMultipartUpload>", "</CompleteMultipartUpload>") {
            "<Part><PartNumber>${it.number}</PartNumber><ETag>${it.etag}</ETag></Part>"
        }.encodeToByteArray()
        val response = multipartRequest(HttpClientMethod.Post, path, uploadQuery(uploadId), body,
            complete = true, versioned = versioned)
        val result = multipartResult(response, "CompleteMultipartUploadResult", path)
        val etag = xmlField(result, "ETag").replace("&#34;", "\"").replace("&quot;", "\"")
        if (!Regex("\"[0-9a-fA-F-]{1,128}\"").matches(etag))
            throw StorageException("No successful MinIO completion receipt")
        return response
    }

    override suspend fun findMultipartVersion(path: String, nonce: String, maxCandidates: Int): S3MultipartVersionLookup {
        require(MULTIPART_KEY.matches(path)) { "Multipart requires a catalog UUID key" }
        require(MULTIPART_NONCE.matches(nonce) && maxCandidates in 1..100)
        return try {
            withTimeoutOrNull(MULTIPART_LOOKUP_TIMEOUT_MS) {
                val base = S3Utils.buildS3BaseUrl(endpoint, bucket, pathStyle).let { if (pathStyle) it else "$it/" }
                val list = multipartSignedRequest(HttpClientMethod.Get,
                    "$base?encoding-type=url&max-keys=$maxCandidates&prefix=$path&versions=")
                val xml = boundedMultipartResponse(list, MULTIPART_LIST_MAX_BYTES).body
                val candidates = multipartVersionCandidates(xml, bucket, path, maxCandidates)
                    ?: return@withTimeoutOrNull S3MultipartVersionLookup.ScanIncomplete
                var match: StorageObjectVersion? = null
                for (version in candidates) {
                    val head = multipartSignedRequest(HttpClientMethod.Head, versionedUrl(path, version))
                    val response = boundedMultipartResponse(head, 0)
                    if (versionReceipt(response.headers) != version)
                        return@withTimeoutOrNull S3MultipartVersionLookup.ScanIncomplete
                    val markers = response.headers.getAll(MULTIPART_NONCE_HEADER)
                    if (markers.isEmpty()) continue
                    val marker = markers.singleOrNull()?.takeIf(MULTIPART_NONCE::matches)
                        ?: return@withTimeoutOrNull S3MultipartVersionLookup.ScanIncomplete
                    if (marker != nonce) continue
                    if (match != null) return@withTimeoutOrNull S3MultipartVersionLookup.MultipleMatches
                    match = version
                }
                match?.let { S3MultipartVersionLookup.Unique(it) } ?: S3MultipartVersionLookup.NoMatch
            } ?: S3MultipartVersionLookup.ScanIncomplete
        } catch (_: StorageException) {
            S3MultipartVersionLookup.ScanIncomplete
        }
    }

    override suspend fun findMultipartUpload(path: String, maxUploads: Int): S3MultipartUploadLookup {
        require(MULTIPART_KEY.matches(path)) { "Multipart requires a catalog UUID key" }
        require(maxUploads in 1..100)
        val base = S3Utils.buildS3BaseUrl(endpoint, bucket, pathStyle).let { if (pathStyle) it else "$it/" }
        val request = multipartSignedRequest(HttpClientMethod.Get, "$base?max-uploads=$maxUploads&prefix=$path&uploads=")
        return try {
            withTimeoutOrNull(MULTIPART_LOOKUP_TIMEOUT_MS) {
                multipartUploads(boundedMultipartResponse(request, MULTIPART_LIST_MAX_BYTES).body, bucket, path, maxUploads)
            } ?: S3MultipartUploadLookup.Incomplete
        } catch (_: StorageException) {
            S3MultipartUploadLookup.Incomplete
        }
    }

    override suspend fun probeMultipartUploadAbsence(path: String, uploadId: String): S3MultipartUploadAbsence {
        require(MULTIPART_KEY.matches(path)) { "Multipart requires a catalog UUID key" }
        val base = S3Utils.buildS3Url(endpoint, bucket, path, pathStyle)
        val request = multipartSignedRequest(HttpClientMethod.Get, "$base?max-parts=1&${uploadQuery(uploadId)}")
        return try {
            val response = withTimeoutOrNull(MULTIPART_LOOKUP_TIMEOUT_MS) {
                boundedMultipartResponse(request, MULTIPART_RECEIPT_MAX_BYTES, preserveHttpError = true)
            }
            if (response != null && hasExactMultipartUpload(response.body, bucket, path, uploadId))
                S3MultipartUploadAbsence.PRESENT else S3MultipartUploadAbsence.INCONCLUSIVE
        } catch (e: HttpClientException) {
            val http = e.error as? HttpClientError.Http
            if (http != null && provesMultipartUploadAbsence(http, path, uploadId))
                S3MultipartUploadAbsence.CONFIRMED_ABSENT else S3MultipartUploadAbsence.INCONCLUSIVE
        } catch (_: StorageException) {
            S3MultipartUploadAbsence.INCONCLUSIVE
        }
    }

    private fun provesMultipartUploadAbsence(error: HttpClientError.Http, path: String, uploadId: String): Boolean {
        if (error.statusCode != 404 || !error.headers.hasNoDeleteMarker()) return false
        val xml = error.body?.takeIf { it.length <= MULTIPART_RECEIPT_MAX_BYTES }?.trim()
            ?.replaceFirst(XML_DECLARATION, "") ?: return false
        val errorXml = S3_ERROR.matchEntire(xml)?.groupValues?.get(1) ?: return false
        val fields = s3XmlChildren(errorXml) ?: return false
        val ids = fields.texts("UploadId")
        return fields.texts("Code") == listOf("NoSuchUpload") && fields.texts("BucketName") == listOf(bucket) &&
            fields.texts("Key") == listOf(path) && (ids.isEmpty() || ids == listOf(uploadId))
    }

    override suspend fun abortMultipart(path: String, uploadId: String) {
        val response = multipartRequest(HttpClientMethod.Delete, path, uploadQuery(uploadId), ByteArray(0))
        if (response.statusCode != 204) throw StorageException("No successful MinIO abort receipt")
    }

    override suspend fun multipartSha256(path: String): String =
        AwsV4Signer.hexEncode(AwsV4Signer.sha256(readBytes(path, MULTIPART_OBJECT_MAX_BYTES)))

    override suspend fun multipartVersionSha256(path: String, version: StorageObjectVersion): String {
        require(MULTIPART_KEY.matches(path)) { "Multipart requires a catalog UUID key" }
        return AwsV4Signer.hexEncode(AwsV4Signer.sha256(readVersion(path, version, MULTIPART_OBJECT_MAX_BYTES)))
    }

    override suspend fun deleteMultipartObject(path: String) {
        val response = multipartRequest(HttpClientMethod.Delete, path, "", ByteArray(0))
        if (response.statusCode != 204) throw StorageException("No successful MinIO object delete receipt")
    }

    private fun uploadQuery(id: String): String {
        require(minioUploadId.matches(id))
        return "uploadId=$id"
    }

    private suspend fun multipartRequest(
        method: HttpClientMethod, path: String, query: String, bytes: ByteArray, complete: Boolean = false,
        versioned: Boolean = false, nonce: String? = null,
    ): HttpClientResponse {
        require(MULTIPART_KEY.matches(path)) { "Multipart requires a catalog UUID key" }
        val base = S3Utils.buildS3Url(endpoint, bucket, path, pathStyle)
        val url = if (query.isEmpty()) base else "$base?$query"
        val headers = mutableMapOf("Host" to S3Utils.buildHostHeader(endpoint, bucket, pathStyle))
        val contentType = if (complete) "application/xml" else "application/octet-stream"
        if (complete) headers["If-None-Match"] = "*"
        if (bytes.isNotEmpty()) headers["Content-Type"] = contentType
        if (nonce != null) headers[MULTIPART_NONCE_HEADER] = nonce
        if (versioned) {
            val request = multipartSignedRequest(method, url, headers, bytes)
            return withTimeoutOrNull(MULTIPART_MUTATION_TIMEOUT_MS) { boundedMultipartResponse(request, MULTIPART_RECEIPT_MAX_BYTES) }
                ?: throw StorageException("MinIO multipart request has an unknown outcome")
        }
        val signed = AwsV4Signer.sign(method.name.uppercase(), url, headers, bytes, accessKey, secretKey, region)
        // Don't include the request URL (and multipart ID) in failures.
        return try {
            httpClient.request(HttpClientRequest(method, url, toHeaders(headers + signed),
                body = if (bytes.isEmpty()) null else HttpClientBody.Bytes(bytes, contentType)))
        } catch (_: HttpClientException) {
            throw StorageException("MinIO multipart request failed or has an unknown outcome")
        }
    }

    private fun multipartSignedRequest(method: HttpClientMethod, url: String,
        headers: Map<String, String> = mapOf("Host" to S3Utils.buildHostHeader(endpoint, bucket, pathStyle)),
        bytes: ByteArray = ByteArray(0)): HttpClientRequest {
        val signed = AwsV4Signer.sign(method.name.uppercase(), url, headers, bytes, accessKey, secretKey, region, canonicalUrl = true)
        return HttpClientRequest(method, url, toHeaders(headers + signed),
            if (bytes.isEmpty()) null else HttpClientBody.Bytes(bytes, headers.getValue("Content-Type")))
    }

    private suspend fun boundedMultipartResponse(request: HttpClientRequest, limit: Int,
        preserveHttpError: Boolean = false): HttpClientResponse {
        val buffer = ByteArray(limit)
        var size = 0
        var headers: HttpHeaders? = null
        var ended = false
        try {
            httpClient.stream(request).collect { chunk ->
                when (chunk) {
                    is HttpClientStreamChunk.Start -> {
                        if (headers != null || chunk.statusCode != 200)
                            throw StorageException("Invalid MinIO multipart response status or framing")
                        headers = chunk.headers
                    }
                    is HttpClientStreamChunk.Bytes -> {
                        if (headers == null || ended || chunk.bytes.size > limit - size)
                            throw StorageException("Invalid or oversized MinIO multipart response body")
                        chunk.bytes.copyInto(buffer, size)
                        size += chunk.bytes.size
                    }
                    is HttpClientStreamChunk.Text -> throw StorageException("MinIO multipart response requires wire bytes")
                    is HttpClientStreamChunk.End -> {
                        if (headers == null || ended) throw StorageException("Invalid MinIO multipart response framing")
                        ended = true
                    }
                }
            }
        } catch (e: HttpClientException) {
            if (preserveHttpError) throw e
            throw StorageException("MinIO multipart request failed or has an unknown outcome")
        }
        if (!ended) throw StorageException("Incomplete MinIO multipart response")
        val body = runCatching { buffer.decodeToString(endIndex = size, throwOnInvalidSequence = true) }.getOrNull()
            ?: throw StorageException("Invalid MinIO multipart response encoding")
        return HttpClientResponse(200, checkNotNull(headers), body)
    }

    private fun multipartResult(response: HttpClientResponse, tag: String, path: String): String {
        // A completion response can contain an Error even with HTTP 200. Accept only the MinIO receipt.
        val xml = response.body.trim().replaceFirst(Regex("""^<\?xml[^?]*\?>\s*"""), "")
        val match = Regex("""<$tag(?: xmlns="http://s3\.amazonaws\.com/doc/2006-03-01/")?>([\s\S]*)</$tag>""")
            .matchEntire(xml)
        val result = match?.groupValues?.get(1)
        if (response.statusCode != 200 || result == null || "<Error" in result ||
            xmlField(result, "Bucket") != bucket || xmlField(result, "Key") != path) {
            throw StorageException("No successful MinIO multipart receipt")
        }
        return result
    }

    private fun xmlField(xml: String, name: String): String =
        Regex("""<$name>([^<]+)</$name>""").findAll(xml).singleOrNull()?.groupValues?.get(1).orEmpty()

    override suspend fun delete(path: String) {
        val url = S3Utils.buildS3Url(endpoint, bucket, path, pathStyle)
        val host = S3Utils.buildHostHeader(endpoint, bucket, pathStyle)

        val reqHeaders = mapOf("Host" to host)
        val signedHeaders = AwsV4Signer.sign("DELETE", url, reqHeaders, ByteArray(0), accessKey, secretKey, region)

        val response = send(HttpClientMethod.Delete, url, reqHeaders + signedHeaders)

        when (response.statusCode) {
            in 200..299 -> { /* success */
            }

            404 -> { /* idempotent delete */
            }

            403 -> throw StorageAccessDeniedException(path)
            else -> throw StorageException("S3 DELETE failed: ${response.statusCode} for $path")
        }
    }

    override suspend fun exists(path: String): Boolean {
        val url = S3Utils.buildS3Url(endpoint, bucket, path, pathStyle)
        val host = S3Utils.buildHostHeader(endpoint, bucket, pathStyle)

        val reqHeaders = mapOf("Host" to host)
        val signedHeaders = AwsV4Signer.sign("HEAD", url, reqHeaders, ByteArray(0), accessKey, secretKey, region)

        val response = send(HttpClientMethod.Head, url, reqHeaders + signedHeaders)

        return when (response.statusCode) {
            in 200..299 -> true
            404 -> false
            403 -> throw StorageAccessDeniedException(path)
            else -> throw StorageException("S3 HEAD failed: ${response.statusCode} for $path")
        }
    }

    override suspend fun stat(path: String): FileStat {
        val url = S3Utils.buildS3Url(endpoint, bucket, path, pathStyle)
        val host = S3Utils.buildHostHeader(endpoint, bucket, pathStyle)

        val reqHeaders = mapOf("Host" to host)
        val signedHeaders = AwsV4Signer.sign("HEAD", url, reqHeaders, ByteArray(0), accessKey, secretKey, region)

        val response = send(HttpClientMethod.Head, url, reqHeaders + signedHeaders)

        return when (response.statusCode) {
            in 200..299 -> {
                val size = response.headers.get("Content-Length")?.toLongOrNull() ?: 0
                val contentType = response.headers.get("Content-Type")
                val lastModified = response.headers.get("Last-Modified")?.let { parseHttpDate(it) } ?: 0
                FileStat(
                    path = path,
                    size = size,
                    lastModified = lastModified,
                    isDirectory = false,
                    contentType = contentType
                )
            }

            404 -> throw StorageNotFoundException(path)
            403 -> throw StorageAccessDeniedException(path)
            else -> throw StorageException("S3 HEAD failed: ${response.statusCode} for $path")
        }
    }

    override suspend fun list(path: String, options: ListOptions): List<FileEntry> {
        val results = mutableListOf<FileEntry>()
        var continuationToken: String? = null

        do {
            val baseUrl = S3Utils.buildS3BaseUrl(endpoint, bucket, pathStyle)
            val host = S3Utils.buildHostHeader(endpoint, bucket, pathStyle)

            val queryParams = mutableListOf<String>()
            queryParams.add("list-type=2")
            if (path.isNotEmpty()) {
                val prefix = if (path.endsWith("/")) path else "$path/"
                queryParams.add("prefix=${AwsV4Signer.percentEncodeValue(prefix)}")
            }
            if (!options.recursive) {
                queryParams.add("delimiter=%2F")
            }
            queryParams.add("max-keys=${options.maxResults}")
            if (continuationToken != null) {
                queryParams.add("continuation-token=${AwsV4Signer.percentEncodeValue(continuationToken)}")
            }

            val url = "$baseUrl?${queryParams.joinToString("&")}"

            val reqHeaders = mapOf("Host" to host)
            val signedHeaders = AwsV4Signer.sign("GET", url, reqHeaders, ByteArray(0), accessKey, secretKey, region)

            val response = send(HttpClientMethod.Get, url, reqHeaders + signedHeaders)

            when (response.statusCode) {
                in 200..299 -> {
                    val parsed = S3Utils.parseListObjectsV2Response(response.body)

                    for (obj in parsed.contents) {
                        results.add(
                            FileEntry(
                                path = obj.key,
                                size = obj.size,
                                lastModified = S3Utils.parseIso8601ToEpochMillis(obj.lastModified),
                                isDirectory = false
                            )
                        )
                    }

                    for (prefix in parsed.commonPrefixes) {
                        results.add(
                            FileEntry(
                                path = prefix,
                                size = 0,
                                lastModified = 0,
                                isDirectory = true
                            )
                        )
                    }

                    continuationToken = if (parsed.isTruncated) parsed.nextContinuationToken else null
                }

                403 -> throw StorageAccessDeniedException(path)
                else -> throw StorageException("S3 LIST failed: ${response.statusCode} for $path")
            }
        } while (continuationToken != null && results.size < options.maxResults)

        return results.take(options.maxResults)
    }

    override suspend fun copy(src: String, dst: String) {
        val url = S3Utils.buildS3Url(endpoint, bucket, dst, pathStyle)
        val host = S3Utils.buildHostHeader(endpoint, bucket, pathStyle)

        val encodedSrc = "/$bucket/${AwsV4Signer.percentEncodePath(src)}"
        val reqHeaders = mutableMapOf(
            "Host" to host,
            "x-amz-copy-source" to encodedSrc
        )

        val signedHeaders = AwsV4Signer.sign("PUT", url, reqHeaders, ByteArray(0), accessKey, secretKey, region)

        val response = send(HttpClientMethod.Put, url, reqHeaders + signedHeaders)

        when (response.statusCode) {
            in 200..299 -> { /* success */
            }

            404 -> throw StorageNotFoundException(src)
            403 -> throw StorageAccessDeniedException(src)
            else -> throw StorageException("S3 COPY failed: ${response.statusCode} for $src -> $dst")
        }
    }

    override suspend fun move(src: String, dst: String) {
        copy(src, dst)
        delete(src)
    }

    override suspend fun presignRead(path: String, ttl: Duration): String {
        val url = S3Utils.buildS3Url(endpoint, bucket, path, pathStyle)
        val host = S3Utils.buildHostHeader(endpoint, bucket, pathStyle)
        return AwsV4Signer.presign("GET", url, mapOf("Host" to host), accessKey, secretKey, region, ttl)
    }

    override suspend fun presignWrite(path: String, ttl: Duration): String {
        val url = S3Utils.buildS3Url(endpoint, bucket, path, pathStyle)
        val host = S3Utils.buildHostHeader(endpoint, bucket, pathStyle)
        return AwsV4Signer.presign("PUT", url, mapOf("Host" to host), accessKey, secretKey, region, ttl)
    }

    /** Transport failures become [StorageException]; HTTP statuses are the caller's to interpret. */
    private suspend fun send(
        method: HttpClientMethod,
        url: String,
        headers: Map<String, String>,
        body: HttpClientBody? = null,
    ): HttpClientResponse = try {
        httpClient.request(HttpClientRequest(method = method, url = url, headers = toHeaders(headers), body = body))
    } catch (e: HttpClientException) {
        throw StorageException("S3 ${method.name.uppercase()} failed for $url: ${e.error.message}", e)
    }

    private fun toHeaders(map: Map<String, String>): HttpHeaders = HttpHeaders.from(map)

    /**
     * Simple HTTP date parser (e.g., "Fri, 14 Feb 2026 09:30:00 GMT").
     * Falls back to 0 on parse failure.
     */
    private fun parseHttpDate(dateStr: String): Long {
        return try {
            // Format: "Day, DD Mon YYYY HH:MM:SS GMT"
            val parts = dateStr.split(" ")
            if (parts.size < 5) return 0
            val day = parts[1].toIntOrNull() ?: return 0
            val month = MONTH_MAP[parts[2].lowercase()] ?: return 0
            val year = parts[3].toIntOrNull() ?: return 0
            val timeParts = parts[4].split(":")
            val hour = timeParts.getOrNull(0)?.toIntOrNull() ?: 0
            val minute = timeParts.getOrNull(1)?.toIntOrNull() ?: 0
            val second = timeParts.getOrNull(2)?.toIntOrNull() ?: 0

            val iso = "${year.toString().padStart(4, '0')}-${month.toString().padStart(2, '0')}-${
                day.toString().padStart(2, '0')
            }T${hour.toString().padStart(2, '0')}:${minute.toString().padStart(2, '0')}:${
                second.toString().padStart(2, '0')
            }Z"
            S3Utils.parseIso8601ToEpochMillis(iso)
        } catch (_: Exception) {
            0
        }
    }

    companion object {
        private const val VERSION_DELETE_TIMEOUT_MS = 8_000L
        private const val VERSION_ABSENCE_TIMEOUT_MS = 8_000L
        private const val VERSION_ABSENCE_ERROR_LIMIT = 16 * 1024
        private const val MULTIPART_LOOKUP_TIMEOUT_MS = 10_000L
        private const val MULTIPART_MUTATION_TIMEOUT_MS = 30_000L
        private const val MULTIPART_RECEIPT_MAX_BYTES = 16 * 1024
        private const val MULTIPART_LIST_MAX_BYTES = 128 * 1024
        private const val MULTIPART_OBJECT_MAX_BYTES = 32 * 1024 * 1024
        private const val MULTIPART_NONCE_HEADER = "x-amz-meta-neton-upload-nonce"
        private val MULTIPART_NONCE = Regex("[A-Za-z0-9_-]{32,128}")
        private val XML_DECLARATION = Regex("""^<\?xml[^?]*\?>\s*""")
        private val S3_ERROR = Regex("""<Error(?: xmlns="http://s3\.amazonaws\.com/doc/2006-03-01/")?>([\s\S]*)</Error>""")
        private val MULTIPART_KEY = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        private val MONTH_MAP = mapOf(
            "jan" to 1, "feb" to 2, "mar" to 3, "apr" to 4,
            "may" to 5, "jun" to 6, "jul" to 7, "aug" to 8,
            "sep" to 9, "oct" to 10, "nov" to 11, "dec" to 12
        )
    }
}
