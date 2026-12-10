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

    override fun destroy() {
        hls.destroy()
    }
}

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

private fun fetchMediaObjectUrlJs(
    uri: String,
    headersJson: String,
    onSuccess: (String) -> Unit,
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
    return JsHlsController(instance)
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
