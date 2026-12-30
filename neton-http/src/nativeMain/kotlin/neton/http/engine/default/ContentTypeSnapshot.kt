package neton.http.engine.default

import neton.http.header.HeaderValue

/** Only the exact, single-header snapshots emitted by the standard response helpers. */
internal class ContentTypeSnapshot private constructor(value: String) {
    private val bytes = value.encodeToByteArray()
    val headers: Map<String, List<String>> = buildMap {
        put("Content-Type", buildList { add(value) })
    }

    // isSensitive belongs to each response. Only the private ASCII bytes are shared.
    fun newValue(): HeaderValue = HeaderValue.fromMaybeSharedUnchecked(bytes)

    companion object {
        private const val TEXT = "text/plain; charset=utf-8"
        private const val JSON = "application/json; charset=utf-8"
        private const val HTML = "text/html; charset=utf-8"
        private val text = ContentTypeSnapshot(TEXT)
        private val json = ContentTypeSnapshot(JSON)
        private val html = ContentTypeSnapshot(HTML)

        fun forValue(value: String): ContentTypeSnapshot? = when (value) {
            TEXT -> text
            JSON -> json
            HTML -> html
            else -> null
        }

        fun forHeaders(headers: Map<String, List<String>>): ContentTypeSnapshot? = when {
            headers === text.headers -> text
            headers === json.headers -> json
            headers === html.headers -> html
            else -> null
        }
    }
}
