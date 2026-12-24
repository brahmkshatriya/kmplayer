package dev.brahmkshatriya.kmplayer.internal

import dev.brahmkshatriya.kmplayer.KMResult
import org.w3c.dom.HTMLMediaElement

internal data class HlsStreamStats(
    val bitrateBps: Int? = null,
    val codec: String? = null,
    val bandwidthEstimateBps: Long? = null,
)

internal interface HlsJs {
    fun attachMedia(media: HTMLMediaElement)
    fun loadSource(uri: String)
    fun currentStats(): HlsStreamStats? = null
    fun destroy()
}

internal data class FetchedObjectUrl(
    val url: String,
    val byteLength: Long? = null,
)

internal expect fun createHlsJs(headers: Map<String, String> = emptyMap()): HlsJs?

internal expect suspend fun fetchMediaObjectUrl(
    uri: String,
    headers: Map<String, String>,
): KMResult<FetchedObjectUrl>

internal expect fun revokeMediaObjectUrl(url: String)

internal interface BlobUrlBuilder {
    fun append(chunk: ByteArray)
    fun finish(mimeType: String?): String
}

internal expect fun createBlobUrlBuilder(): BlobUrlBuilder

internal fun encodeHeadersJson(headers: Map<String, String>): String =
    buildString {
        append('[')
        var first = true
        headers.forEach { (key, value) ->
            if (!first) append(',')
            first = false
            append('[')
            appendJsonString(key)
            append(',')
            appendJsonString(value)
            append(']')
        }
        append(']')
    }

private fun StringBuilder.appendJsonString(value: String) {
    append('"')
    for (ch in value) {
        when (ch) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\b' -> append("\\b")
            '\u000C' -> append("\\f")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> {
                if (ch.code < 0x20) {
                    append("\\u")
                    append(ch.code.toString(16).padStart(4, '0'))
                } else {
                    append(ch)
                }
            }
        }
    }
    append('"')
}
