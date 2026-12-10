package dev.brahmkshatriya.kmplayer.internal

import dev.brahmkshatriya.kmplayer.KMCacheConfig
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/** Browser Cache Storage persists media across reloads; blob URIs live only for this player. */
internal class BrowserKMMediaCache(private val config: KMCacheConfig) : KMMediaCache {
    private val objectUrls = mutableSetOf<String>()
    private val cacheName = config.browserCacheName()

    override suspend fun cachedUri(sourceUrl: String, headers: Map<String, String>): String? {
        if (headers.isNotEmpty()) return null
        return suspendCancellableCoroutine { continuation ->
            browserCachedMedia(cacheName, sourceUrl) { uri ->
                if (uri != null) objectUrls += uri
                if (continuation.isActive) continuation.resume(uri)
            }
        }
    }

    override suspend fun store(sourceUrl: String, headers: Map<String, String>) {
        if (headers.isNotEmpty()) return
        suspendCancellableCoroutine { continuation ->
            browserStoreMedia(cacheName, sourceUrl, config.maxSizeBytes.toDouble(), config.maxTrackBytes.toDouble()) {
                if (continuation.isActive) continuation.resume(Unit)
            }
        }
    }

    override suspend fun invalidate(sourceUrl: String, headers: Map<String, String>) {
        if (headers.isNotEmpty()) return
        suspendCancellableCoroutine { continuation ->
            browserInvalidateMedia(cacheName, sourceUrl) {
                if (continuation.isActive) continuation.resume(Unit)
            }
        }
    }

    override fun close() {
        objectUrls.forEach(::browserReleaseMedia)
        objectUrls.clear()
    }
}

internal expect fun browserCachedMedia(cacheName: String, sourceUrl: String, done: (String?) -> Unit)
internal expect fun browserStoreMedia(cacheName: String, sourceUrl: String, maxBytes: Double, maxTrackBytes: Double, done: () -> Unit)
internal expect fun browserInvalidateMedia(cacheName: String, sourceUrl: String, done: () -> Unit)
internal expect fun browserReleaseMedia(uri: String)
