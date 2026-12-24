@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package neton.http.config

import kotlinx.cinterop.*
import kotlinx.serialization.json.*
import neton.core.config.ConfigReleaseCache
import neton.openssl.Crypto
import neton.openssl.DigestAlgorithm
import platform.posix.*
import kotlin.time.Clock

/** Use a private directory, a deployment-owned MAC key and an explicit non-secret document allowlist. */
class PosixConfigCache(
    private val path: String,
    service: String,
    environment: String,
    source: String,
    nonSecretFiles: Set<String>,
    key: ByteArray,
    private val maxAgeMillis: Long,
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) : ConfigReleaseCache {
    private val allowed = nonSecretFiles.toSet()
    private val secret = key.copyOf()
    private val scope = buildJsonArray { add(1); add(service); add(environment); add(source) }

    init {
        require(path.startsWith("/") && '\u0000' !in path && key.size >= 32 && maxAgeMillis > 0)
        require(service.isNotBlank() && environment.isNotBlank() && source.isNotBlank() && allowed.isNotEmpty())
    }

    private fun mac(bytes: ByteArray) = ByteArray(32).also {
        Crypto.hmac(DigestAlgorithm.SHA256, secret, bytes, it)
    }

    override fun store(release: String, files: Map<String, String>) =
        replace(release, files) {}

    internal fun replace(release: String, files: Map<String, String>, beforeRename: () -> Unit) {
        require(files.keys == allowed)
        val body = buildJsonObject {
            put("scope", scope)
            put("time", now())
            put("release", release)
            put("files", JsonObject(files.mapValues { JsonPrimitive(it.value) }))
        }.toString().encodeToByteArray()
        require(body.size <= MAX_BYTES)
        val bytes = mac(body) + body
        memScoped {
            val template = "$path.XXXXXX".cstr.getPointer(this)
            val fd = mkstemp(template)
            check(fd >= 0)
            var closed = false
            var committed = false
            try {
                bytes.usePinned { pinned ->
                    var offset = 0
                    while (offset < bytes.size) {
                        val count = write(fd, pinned.addressOf(offset), (bytes.size - offset).convert()).toInt()
                        check(count > 0)
                        offset += count
                    }
                }
                check(fsync(fd) == 0)
                closed = true
                check(close(fd) == 0)
                beforeRename()
                check(rename(template.toKString(), path) == 0)
                committed = true
            } finally {
                if (!closed) close(fd)
                if (!committed) unlink(template.toKString())
            }
        }
    }

    override fun restore(): Pair<String, Map<String, String>> {
        val fd = open(path, O_RDONLY or O_NOFOLLOW or O_NONBLOCK)
        check(fd >= 0)
        val bytes = try {
            val size = lseek(fd, 0, SEEK_END)
            require(size in 33L..(MAX_BYTES + 32L))
            check(lseek(fd, 0, SEEK_SET) == 0L)
            ByteArray(size.toInt()).also { data ->
                data.usePinned { check(read(fd, it.addressOf(0), data.size.convert()).toInt() == data.size) }
            }
        } finally {
            close(fd)
        }
        val body = bytes.copyOfRange(32, bytes.size)
        check(Crypto.constantTimeEquals(bytes.copyOfRange(0, 32), mac(body)))
        val doc = Json.parseToJsonElement(body.decodeToString(throwOnInvalidSequence = true)).jsonObject
        require(doc["scope"] == scope)
        val written = doc.getValue("time").jsonPrimitive.long
        val current = now()
        require(written in 1..current && current - written < maxAgeMillis)
        val files = doc.getValue("files").jsonObject.mapValues { it.value.jsonPrimitive.content }
        require(files.keys == allowed)
        return doc.getValue("release").jsonPrimitive.content to files
    }

    private companion object { const val MAX_BYTES = 4 * 1024 * 1024 }
}
