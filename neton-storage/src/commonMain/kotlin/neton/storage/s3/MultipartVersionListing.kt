package neton.storage.s3

import neton.storage.StorageObjectVersion

private val declaration = Regex("""^<\?xml[^?]*\?>\s*""")
private val listRoot = Regex("""<ListVersionsResult(?: xmlns="http://s3\.amazonaws\.com/doc/2006-03-01/")?>([\s\S]*)</ListVersionsResult>""")
private val uploadsRoot = Regex("""<ListMultipartUploadsResult(?: xmlns="http://s3\.amazonaws\.com/doc/2006-03-01/")?>([\s\S]*)</ListMultipartUploadsResult>""")
private val partsRoot = Regex("""<ListPartsResult(?: xmlns="http://s3\.amazonaws\.com/doc/2006-03-01/")?>([\s\S]*)</ListPartsResult>""")
private val tag = Regex("""</?([A-Za-z][A-Za-z0-9_-]*)\s*/?>""")
private val entity = Regex("""&(#x[0-9a-fA-F]+|#[0-9]+|amp|quot|apos|lt|gt);""")

/** A null result is an incomplete or unsupported listing, not evidence of absence. */
internal fun multipartVersionCandidates(xml: String, bucket: String, path: String,
    limit: Int): List<StorageObjectVersion>? {
    val root = listRoot.matchEntire(xml.trim().replaceFirst(declaration, ""))?.groupValues?.get(1) ?: return null
    val fields = s3XmlChildren(root) ?: return null
    fun field(name: String) = fields.filter { it.first == name }.singleOrNull()?.second
    if (field("Name") != bucket || field("Prefix") != path || field("EncodingType") != "url" ||
        field("IsTruncated") != "false") return null
    val markers = setOf("KeyMarker", "VersionIdMarker", "NextKeyMarker", "NextVersionIdMarker", "Delimiter")
    if (fields.any { (name, value) -> name in markers && value.isNotEmpty() }) return null
    val entries = fields.filter { it.first == "Version" || it.first == "DeleteMarker" }
    val allNames = fields.map { it.first }
    if (entries.size > limit || allNames.any { it !in markers && it !in listingFields } ||
        allNames.filterNot { it == "Version" || it == "DeleteMarker" }.let { it.size != it.toSet().size }) return null

    val versions = linkedSetOf<StorageObjectVersion>()
    for ((name, entry) in entries) {
        val content = s3XmlChildren(entry) ?: return null
        // Both the requested prefix and catalog key are canonical UUIDs (unreserved URI bytes).
        val key = content.filter { it.first == "Key" }.singleOrNull()?.second ?: return null
        if (!key.startsWith(path) || '<' in key) return null
        if (name == "DeleteMarker" || key != path) continue
        val encoded = content.filter { it.first == "VersionId" }.singleOrNull()?.second ?: return null
        val id = decodeS3XmlText(encoded) ?: return null
        val version = runCatching { StorageObjectVersion(id) }.getOrNull() ?: return null
        if (!versions.add(version)) return null
    }
    return versions.toList()
}

private val listingFields = setOf("Name", "Prefix", "EncodingType", "IsTruncated", "MaxKeys", "Version", "DeleteMarker")

internal val minioUploadId = Regex("[A-Za-z0-9_.-]{1,512}")
private val uploadMarkers = setOf("KeyMarker", "UploadIdMarker", "NextKeyMarker", "NextUploadIdMarker", "Delimiter")
private val uploadFields = uploadMarkers + setOf("Bucket", "Prefix", "IsTruncated", "MaxUploads", "Upload")

internal fun multipartUploads(xml: String, bucket: String, path: String, limit: Int): S3MultipartUploadLookup {
    val incomplete = S3MultipartUploadLookup.Incomplete
    val fields = xmlChildrenOf(xml, uploadsRoot) ?: return incomplete
    if (fields.texts("Bucket") != listOf(bucket) || fields.texts("Prefix") != listOf(path) ||
        fields.texts("MaxUploads") != listOf(limit.toString()) || fields.texts("IsTruncated") != listOf("false") ||
        fields.any { (name, value) -> name !in uploadFields || (name in uploadMarkers && value.isNotEmpty()) })
        return incomplete
    val singletonNames = fields.map { it.first }.filterNot { it == "Upload" }
    val uploads = fields.filter { it.first == "Upload" }
    if (singletonNames.size != singletonNames.toSet().size || uploads.size > limit) return incomplete
    val observed = mutableSetOf<Pair<String, String>>()
    var exact = 0
    var match: String? = null
    for ((_, upload) in uploads) {
        val entry = s3XmlChildren(upload) ?: return incomplete
        val key = entry.texts("Key").singleOrNull()?.takeIf { it.startsWith(path) } ?: return incomplete
        val id = entry.texts("UploadId").singleOrNull()?.takeIf(minioUploadId::matches) ?: return incomplete
        if (!observed.add(key to id)) return incomplete
        if (key == path) {
            exact++
            match = id
        }
    }
    return when (exact) {
        0 -> S3MultipartUploadLookup.NoMatch
        1 -> S3MultipartUploadLookup.Unique(checkNotNull(match))
        else -> S3MultipartUploadLookup.Multiple
    }
}

internal fun hasExactMultipartUpload(xml: String, bucket: String, path: String, uploadId: String): Boolean {
    val fields = xmlChildrenOf(xml, partsRoot) ?: return false
    return fields.texts("Bucket") == listOf(bucket) && fields.texts("Key") == listOf(path) &&
        fields.texts("UploadId") == listOf(uploadId) && fields.texts("MaxParts") == listOf("1") &&
        fields.texts("IsTruncated").singleOrNull() in setOf("true", "false") &&
        fields.count { it.first == "Part" } <= 1 && fields.none { it.first == "Error" }
}

private fun xmlChildrenOf(xml: String, root: Regex): List<Pair<String, String>>? =
    root.matchEntire(xml.trim().replaceFirst(declaration, ""))?.groupValues?.get(1)?.let(::s3XmlChildren)

internal fun List<Pair<String, String>>.texts(name: String): List<String?> =
    filter { it.first == name }.map { decodeS3XmlText(it.second) }

// Walk immediate children without silently skipping an entry with unsupported XML or invalid nesting.
internal fun s3XmlChildren(xml: String): List<Pair<String, String>>? {
    val result = mutableListOf<Pair<String, String>>()
    var cursor = 0
    while (cursor < xml.length) {
        if (xml[cursor].isWhitespace()) {
            cursor++
            continue
        }
        val start = tag.matchAt(xml, cursor) ?: return null
        if (start.value.startsWith("</")) return null
        val name = start.groupValues[1]
        cursor = start.range.last + 1
        if (start.value.endsWith("/>")) {
            result += name to ""
            continue
        }
        val contentStart = cursor
        val stack = mutableListOf(name)
        while (stack.isNotEmpty()) {
            val nextStart = xml.indexOf('<', cursor)
            if (nextStart < 0) return null
            val next = tag.matchAt(xml, nextStart) ?: return null
            val nextName = next.groupValues[1]
            cursor = next.range.last + 1
            if (next.value.startsWith("</")) {
                if (next.value.endsWith("/>") || stack.removeAt(stack.lastIndex) != nextName) return null
                if (stack.isEmpty()) result += name to xml.substring(contentStart, nextStart)
            } else if (!next.value.endsWith("/>")) {
                if (stack.size >= 8) return null
                stack += nextName
            }
        }
    }
    return result
}

internal fun decodeS3XmlText(value: String): String? {
    if ('<' in value) return null
    if ('&' !in value) return value
    val result = StringBuilder(value.length)
    var cursor = 0
    for (match in entity.findAll(value)) {
        val plain = value.substring(cursor, match.range.first)
        if ('&' in plain) return null
        val code = match.groupValues[1]
        val decoded = when (code) {
            "amp" -> '&'.code
            "quot" -> '"'.code
            "apos" -> '\''.code
            "lt" -> '<'.code
            "gt" -> '>'.code
            else -> (if (code.startsWith("#x")) code.drop(2).toIntOrNull(16) else code.drop(1).toIntOrNull())
                ?.takeIf { it == 9 || it == 10 || it == 13 || it in 0x20..0xD7FF || it in 0xE000..0xFFFD || it in 0x10000..0x10FFFF }
                ?: return null
        }
        result.append(plain)
        if (decoded <= 0xFFFF) result.append(decoded.toChar()) else {
            val supplementary = decoded - 0x10000
            result.append((0xD800 + (supplementary shr 10)).toChar())
            result.append((0xDC00 + (supplementary and 0x3FF)).toChar())
        }
        cursor = match.range.last + 1
    }
    val rest = value.substring(cursor)
    return if ('&' in rest) null else result.append(rest).toString()
}
