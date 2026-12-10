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

    override fun destroy() {
        hls.destroy()
    }
}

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

private fun fetchMediaObjectUrlJs(
    uri: String,
    headersJson: String,
    onSuccess: (String) -> Unit,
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
        .then(function(blob) { onSuccess(URL.createObjectURL(blob)); })
        .catch(function(err) { onError(String((err && err.message) || err || 'Fetch failed')); });
})()""")

private fun revokeMediaObjectUrlJs(url: String): Unit = js("URL.revokeObjectURL(url)")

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
): KMResult<String> = suspendCancellableCoroutine { continuation ->
    val headersJson = encodeHeadersJson(headers)
    fetchMediaObjectUrlJs(
        uri = uri,
        headersJson = headersJson,
        onSuccess = { objectUrl ->
            if (continuation.isActive) {
                continuation.resume(KMResult.Success(objectUrl))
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
