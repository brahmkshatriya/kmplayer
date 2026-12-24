package dev.brahmkshatriya.kmplayer.internal

import dev.brahmkshatriya.kmplayer.KMPlayerError
import dev.brahmkshatriya.kmplayer.KMResult
import kotlinx.coroutines.suspendCancellableCoroutine
import org.w3c.dom.HTMLMediaElement
import kotlin.coroutines.resume

@JsModule("hls.js")
@JsNonModule
private external class HlsExternal {
    constructor()
    constructor(config: Any)

    fun attachMedia(media: HTMLMediaElement)
    fun loadSource(url: String)
    fun destroy()

    companion object {
        fun isSupported(): Boolean
    }
}

private class JsHlsController(private val hls: HlsExternal) : HlsJs {
    override fun attachMedia(media: HTMLMediaElement) {
        hls.attachMedia(media)
    }

    override fun loadSource(uri: String) {
        hls.loadSource(uri)
    }

    override fun currentStats(): HlsStreamStats? {
        val bitrate = readHlsBitrateBpsJs(hls)
        val codec = readHlsAudioCodecJs(hls).takeIf { it.isNotBlank() }
        val bw = readHlsBandwidthEstimateJs(hls).toLong().takeIf { it > 0L }
        if (bitrate <= 0 && codec == null && bw == null) return null
        return HlsStreamStats(
            bitrateBps = bitrate.takeIf { it > 0 },
            codec = codec,
            bandwidthEstimateBps = bw,
        )
    }

    override fun destroy() {
        hls.destroy()
    }
}

@Suppress("unused")
private fun readHlsBitrateBpsJs(hls: HlsExternal): Int = js("""(function() {
    try {
        var levels = hls && hls.levels;
        if (!levels || !levels.length) return 0;
        var idx = typeof hls.currentLevel === 'number' && hls.currentLevel >= 0 ? hls.currentLevel : hls.loadLevel;
        if (typeof idx !== 'number' || idx < 0 || idx >= levels.length) idx = 0;
        var level = levels[idx];
        var bps = level && (level.bitrate || level.maxBitrate || 0);
        return typeof bps === 'number' && isFinite(bps) && bps > 0 ? Math.round(bps) : 0;
    } catch (e) { return 0; }
})()""")

@Suppress("unused")
private fun readHlsAudioCodecJs(hls: HlsExternal): String = js("""(function() {
    try {
        var levels = hls && hls.levels;
        if (!levels || !levels.length) return '';
        var idx = typeof hls.currentLevel === 'number' && hls.currentLevel >= 0 ? hls.currentLevel : hls.loadLevel;
        if (typeof idx !== 'number' || idx < 0 || idx >= levels.length) idx = 0;
        var level = levels[idx];
        var codec = level && (level.audioCodec || level.codecSet || '');
        return typeof codec === 'string' ? codec : '';
    } catch (e) { return ''; }
})()""")

@Suppress("unused")
private fun readHlsBandwidthEstimateJs(hls: HlsExternal): Double = js("""(function() {
    try {
        var bw = hls && hls.bandwidthEstimate;
        return typeof bw === 'number' && isFinite(bw) && bw > 0 ? bw : 0;
    } catch (e) { return 0; }
})()""")

@Suppress("unused")
private fun createHlsConfigJs(headersJson: String): Any = js("""(function() {
    var pairs = JSON.parse(headersJson);
    return {
        xhrSetup: function(xhr) {
            for (var i = 0; i < pairs.length; i++) {
                xhr.setRequestHeader(pairs[i][0], pairs[i][1]);
            }
        },
        fetchSetup: function(context, initParams) {
            var init = initParams ? Object.assign({}, initParams) : {};
            var headers = new Headers(init.headers || {});
            for (var i = 0; i < pairs.length; i++) {
                headers.set(pairs[i][0], pairs[i][1]);
            }
            init.headers = headers;
            return new Request(context.url, init);
        }
    };
})()""")

@Suppress("unused")
private fun fetchMediaObjectUrlJs(
    uri: String,
    headersJson: String,
    onSuccess: (String, Double) -> Unit,
    onError: (String) -> Unit,
): Unit = js("""(function() {
    var pairs = JSON.parse(headersJson);
    var headers = new Headers();
    for (var i = 0; i < pairs.length; i++) {
        headers.set(pairs[i][0], pairs[i][1]);
    }
    fetch(uri, { mode: 'cors', headers: headers })
        .then(function(response) {
            if (!response.ok) {
                throw new Error('HTTP ' + response.status + (response.statusText ? ' ' + response.statusText : ''));
            }
            return response.blob();
        })
        .then(function(blob) { onSuccess(URL.createObjectURL(blob), blob.size || 0); })
        .catch(function(err) { onError(String((err && err.message) || err || 'Fetch failed')); });
})()""")

@Suppress("unused")
private fun revokeMediaObjectUrlJs(url: String): Unit = js("URL.revokeObjectURL(url)")

private fun createPartsArrayJs(): Any = js("[]")

@Suppress("unused")
private fun pushChunkJs(parts: Any, chunk: ByteArray): Unit = js("""(function() {
    var copy = new Uint8Array(chunk.byteLength);
    copy.set(new Uint8Array(chunk.buffer, chunk.byteOffset, chunk.byteLength));
    parts.push(copy);
})()""")

@Suppress("unused")
private fun finishBlobUrlJs(parts: Any, mimeType: String): String = js("""(function() {
    var blob = mimeType ? new Blob(parts, { type: mimeType }) : new Blob(parts);
    return URL.createObjectURL(blob);
})()""")

private class JsBlobUrlBuilder : BlobUrlBuilder {
    private val parts = createPartsArrayJs()
    override fun append(chunk: ByteArray) {
        if (chunk.isNotEmpty()) pushChunkJs(parts, chunk)
    }
    override fun finish(mimeType: String?): String = finishBlobUrlJs(parts, mimeType.orEmpty())
}

internal actual fun createBlobUrlBuilder(): BlobUrlBuilder = JsBlobUrlBuilder()

internal actual fun createHlsJs(headers: Map<String, String>): HlsJs? {
    if (!HlsExternal.isSupported()) return null
    val instance = if (headers.isEmpty()) {
        HlsExternal()
    } else {
        HlsExternal(createHlsConfigJs(encodeHeadersJson(headers)))
    }
    return JsHlsController(instance)
}

internal actual suspend fun fetchMediaObjectUrl(
    uri: String,
    headers: Map<String, String>,
): KMResult<FetchedObjectUrl> = suspendCancellableCoroutine { continuation ->
    val headersJson = encodeHeadersJson(headers)
    fetchMediaObjectUrlJs(
        uri = uri,
        headersJson = headersJson,
        onSuccess = { objectUrl, blobSize ->
            if (continuation.isActive) {
                continuation.resume(
                    KMResult.Success(
                        FetchedObjectUrl(
                            url = objectUrl,
                            byteLength = blobSize.toLong().takeIf { it > 0L },
                        ),
                    ),
                )
            } else {
                revokeMediaObjectUrlJs(objectUrl)
            }
        },
        onError = { message ->
            if (continuation.isActive) {
                continuation.resume(
                    KMResult.Failure(
                        KMPlayerError("html-media-headers", "Failed to load media with custom headers: $message"),
                    ),
                )
            }
        },
    )
}

internal actual fun revokeMediaObjectUrl(url: String): Unit = revokeMediaObjectUrlJs(url)
