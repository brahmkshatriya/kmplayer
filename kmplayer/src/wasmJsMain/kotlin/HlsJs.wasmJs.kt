@file:OptIn(ExperimentalWasmJsInterop::class)

package dev.brahmkshatriya.kmplayer.internal

import dev.brahmkshatriya.kmplayer.KMPlayerError
import dev.brahmkshatriya.kmplayer.KMResult
import kotlinx.coroutines.suspendCancellableCoroutine
import org.w3c.dom.HTMLMediaElement
import kotlin.coroutines.resume

@JsModule("hls.js")
private external class HlsExternal {
    constructor()
    constructor(config: JsAny)

    fun attachMedia(media: HTMLMediaElement)
    fun loadSource(url: String)
    fun destroy()

    companion object {
        fun isSupported(): Boolean
    }
}

private class WasmHlsController(private val hls: HlsExternal) : HlsJs {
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
private fun readHlsBitrateBpsJs(hls: HlsExternal): Int = js("""(() => {
    try {
        const levels = hls && hls.levels;
        if (!levels || !levels.length) return 0;
        let idx = typeof hls.currentLevel === 'number' && hls.currentLevel >= 0 ? hls.currentLevel : hls.loadLevel;
        if (typeof idx !== 'number' || idx < 0 || idx >= levels.length) idx = 0;
        const level = levels[idx];
        const bps = level && (level.bitrate || level.maxBitrate || 0);
        return typeof bps === 'number' && isFinite(bps) && bps > 0 ? Math.round(bps) : 0;
    } catch (_) { return 0; }
})()""")

@Suppress("unused")
private fun readHlsAudioCodecJs(hls: HlsExternal): String = js("""(() => {
    try {
        const levels = hls && hls.levels;
        if (!levels || !levels.length) return '';
        let idx = typeof hls.currentLevel === 'number' && hls.currentLevel >= 0 ? hls.currentLevel : hls.loadLevel;
        if (typeof idx !== 'number' || idx < 0 || idx >= levels.length) idx = 0;
        const level = levels[idx];
        const codec = level && (level.audioCodec || level.codecSet || '');
        return typeof codec === 'string' ? codec : '';
    } catch (_) { return ''; }
})()""")

@Suppress("unused")
private fun readHlsBandwidthEstimateJs(hls: HlsExternal): Double = js("""(() => {
    try {
        const bw = hls && hls.bandwidthEstimate;
        return typeof bw === 'number' && isFinite(bw) && bw > 0 ? bw : 0;
    } catch (_) { return 0; }
})()""")

@Suppress("unused")
private fun createHlsConfigJs(headersJson: String): JsAny = js("""(() => {
    const pairs = JSON.parse(headersJson);
    return {
        xhrSetup: function(xhr) {
            for (const pair of pairs) {
                xhr.setRequestHeader(pair[0], pair[1]);
            }
        },
        fetchSetup: function(context, initParams) {
            const init = initParams ? Object.assign({}, initParams) : {};
            const headers = new Headers(init.headers || {});
            for (const pair of pairs) {
                headers.set(pair[0], pair[1]);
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
): Unit = js("""(() => {
    const pairs = JSON.parse(headersJson);
    const headers = new Headers();
    for (const pair of pairs) {
        headers.set(pair[0], pair[1]);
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

private fun createPartsArrayJs(): JsAny = js("[]")
@Suppress("unused")
private fun allocJsBytes(size: Int): JsAny = js("new Uint8Array(size)")
@Suppress("unused")
private fun setJsUint32(arr: JsAny, byteOffset: Int, value: Int): Unit = js("""(() => {
    arr[byteOffset] = value & 255;
    arr[byteOffset + 1] = (value >>> 8) & 255;
    arr[byteOffset + 2] = (value >>> 16) & 255;
    arr[byteOffset + 3] = (value >>> 24) & 255;
})()""")
@Suppress("unused")
private fun setJsByte(arr: JsAny, index: Int, value: Int): Unit = js("(() => { arr[index] = value & 255; })()")
@Suppress("unused")
private fun pushJsPart(parts: JsAny, chunk: JsAny): Unit = js("(() => { parts.push(chunk); })()")
@Suppress("unused")
private fun finishBlobUrlJs(parts: JsAny, mimeType: String): String = js("""(() => {
    const blob = mimeType ? new Blob(parts, { type: mimeType }) : new Blob(parts);
    return URL.createObjectURL(blob);
})()""")

private class WasmBlobUrlBuilder : BlobUrlBuilder {
    private val parts = createPartsArrayJs()

    override fun append(chunk: ByteArray) {
        val len = chunk.size
        if (len == 0) return
        val jsArr = allocJsBytes(len)
        var i = 0
        val wordLimit = len and 3.inv()
        while (i < wordLimit) {
            val packed = (chunk[i].toInt() and 0xff) or
                ((chunk[i + 1].toInt() and 0xff) shl 8) or
                ((chunk[i + 2].toInt() and 0xff) shl 16) or
                ((chunk[i + 3].toInt() and 0xff) shl 24)
            setJsUint32(jsArr, i, packed)
            i += 4
        }
        while (i < len) {
            setJsByte(jsArr, i, chunk[i].toInt() and 0xff)
            i++
        }
        pushJsPart(parts, jsArr)
    }

    override fun finish(mimeType: String?): String = finishBlobUrlJs(parts, mimeType.orEmpty())
}

internal actual fun createBlobUrlBuilder(): BlobUrlBuilder = WasmBlobUrlBuilder()

internal actual fun createHlsJs(headers: Map<String, String>): HlsJs? {
    if (!HlsExternal.isSupported()) return null
    val instance = if (headers.isEmpty()) {
        HlsExternal()
    } else {
        HlsExternal(createHlsConfigJs(encodeHeadersJson(headers)))
    }
    return WasmHlsController(instance)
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
