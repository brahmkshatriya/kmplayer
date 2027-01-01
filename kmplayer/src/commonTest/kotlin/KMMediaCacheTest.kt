package dev.brahmkshatriya.kmplayer

import dev.brahmkshatriya.kmplayer.internal.KMMediaCache
import dev.brahmkshatriya.kmplayer.internal.KMPlayerBackend
import dev.brahmkshatriya.kmplayer.internal.browserCacheName
import dev.brahmkshatriya.kmplayer.internal.diskDirectory
import dev.brahmkshatriya.kmplayer.internal.isLoopbackHttpUrl
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class KMMediaCacheTest {
    @Test
    fun customLocationAndNameResolveToSeparateDirectory() {
        assertEquals("/custom/caches/EchoAudio", KMCacheConfig(
            baseDirectory = "/custom/caches", cacheName = "EchoAudio",
        ).diskDirectory("/unused"))
        assertEquals("/default/kmplayer/media", KMCacheConfig().diskDirectory("/default/kmplayer"))
    }

    @Test
    fun cacheStorageNamespaceIncludesConfiguredLocationAndName() {
        assertEquals("kmplayer-media-v1", KMCacheConfig().browserCacheName())
        assertEquals("kmplayer-project/EchoAudio-v1", KMCacheConfig(
            baseDirectory = "project", cacheName = "EchoAudio",
        ).browserCacheName())
    }

    @Test
    fun rejectsInvalidCacheNamesAndEmptyBaseDirectory() {
        for (name in listOf("", ".", "..", "../sibling", "nested/path", "bad\\name", "oops:name", "trailing.")) {
            assertFailsWith<IllegalArgumentException> { KMCacheConfig(cacheName = name) }
        }
        assertFailsWith<IllegalArgumentException> { KMCacheConfig(baseDirectory = "  ") }
    }

    @Test
    fun cachedFileLoadsButOriginalUrlRemainsVisible() = runBlocking {
        val url = "https://example.org/song.mp3"
        val cache = TestMediaCache(cached = "file:///tmp/cached-song.mp3")
        val backend = CacheTestBackend()
        val player = KMPlayer(backend, KMPlayerConfig(), cache)
        try {
            assertIs<KMResult.Success<Unit>>(player.load(url, playWhenReady = true))
            assertEquals(cache.cached, backend.loaded.single().uri)
            assertEquals(url, withTimeout(2.seconds) { player.state.first { it.uri == url } }.uri)
            assertTrue(cache.stored.isEmpty())
        } finally { player.close() }
        assertTrue(cache.closed)
    }

    @Test
    fun failedCachedLoadRetriesRemoteUrl() = runBlocking {
        val url = "https://example.org/song.mp3"
        val cache = TestMediaCache(cached = "file:///tmp/cached-song.mp3")
        val backend = CacheTestBackend(rejectLocalFiles = true)
        val player = KMPlayer(backend, KMPlayerConfig(), cache)
        try {
            assertIs<KMResult.Success<Unit>>(player.load(url))
            assertEquals(listOf(cache.cached, url), backend.loaded.map { it.uri })
            assertEquals(listOf(url to emptyMap()), cache.invalidated)
            withTimeout(2.seconds) {
                while (cache.stored.isEmpty()) delay(10.milliseconds)
            }
            assertEquals(listOf(url), cache.stored)
        } finally { player.close() }
    }

    @Test
    fun hlsIsNotStoredAsAnOrdinaryFile() = runBlocking {
        val cache = TestMediaCache(cached = "file:///tmp/not-a-playlist.mp3")
        val backend = CacheTestBackend()
        val player = KMPlayer(backend, KMPlayerConfig(), cache)
        try {
            val url = "https://example.org/master.m3u8"
            assertIs<KMResult.Success<Unit>>(player.load(url))
            assertEquals(url, backend.loaded.single().uri)
            assertTrue(cache.lookups.isEmpty())
            assertTrue(cache.stored.isEmpty())
        } finally { player.close() }
    }

    @Test
    fun passesHeadersToCacheAndStripsHeadersForCachedLocalPlayback() = runBlocking {
        val url = "https://example.org/protected.mp3"
        val headers = mapOf("Authorization" to "Bearer secret")
        val cache = TestMediaCache(cached = "file:///tmp/cached-protected.mp3")
        val backend = CacheTestBackend()
        val player = KMPlayer(backend, KMPlayerConfig(), cache)
        try {
            assertIs<KMResult.Success<Unit>>(player.load(url, playWhenReady = true, headers = headers))
            assertEquals(listOf(url to headers), cache.lookups)
            assertEquals(cache.cached, backend.loaded.single().uri)
            assertTrue(backend.loaded.single().headers.isEmpty())
        } finally { player.close() }
    }

    @Test
    fun failedCachedLoadWithHeadersRetriesRemoteWithHeadersAndStoresWithHeaders() = runBlocking {
        val url = "https://example.org/protected.mp3"
        val headers = mapOf("Authorization" to "Bearer secret", "X-Client" to "echo")
        val cache = TestMediaCache(cached = "file:///tmp/bad-cached.mp3")
        val backend = CacheTestBackend(rejectLocalFiles = true)
        val player = KMPlayer(backend, KMPlayerConfig(), cache)
        try {
            assertIs<KMResult.Success<Unit>>(player.load(url, headers = headers))
            assertEquals(2, backend.loaded.size)
            assertTrue(backend.loaded[0].headers.isEmpty())
            assertEquals(headers, backend.loaded[1].headers)
            assertEquals(listOf(url to headers), cache.invalidated)
            withTimeout(2.seconds) {
                while (cache.stored.isEmpty()) delay(10.milliseconds)
            }
            assertEquals(listOf(url to headers), cache.storedWithHeaders)
        } finally { player.close() }
    }

    @Test
    fun detectsLoopbackHttpUrlsAccurately() {
        assertTrue(isLoopbackHttpUrl("http://127.0.0.1:43210/raw-1/audio.webm"))
        assertTrue(isLoopbackHttpUrl("http://127.1.2.3/stream.mp3"))
        assertTrue(isLoopbackHttpUrl("https://localhost:8443/media.m4a"))
        assertTrue(isLoopbackHttpUrl("http://proxy.localhost/media.opus"))
        assertTrue(isLoopbackHttpUrl("http://[::1]:8080/raw-2/media.webm"))
        assertTrue(isLoopbackHttpUrl("http://0.0.0.0:9000/stream.mp3"))
        assertFalse(isLoopbackHttpUrl("https://cdn.example.org/song.mp3"))
        assertFalse(isLoopbackHttpUrl("https://localhost.example.com/song.mp3"))
        assertFalse(isLoopbackHttpUrl("http://127.0.0.999/song.mp3"))
        assertFalse(isLoopbackHttpUrl("file:///tmp/song.mp3"))
    }

    @Test
    fun loopbackProxyUrlsAreNeverLookedUpOrStored() = runBlocking {
        val cache = TestMediaCache(cached = "file:///tmp/should-not-use.mp3")
        val backend = CacheTestBackend()
        val player = KMPlayer(backend, KMPlayerConfig(), cache)
        try {
            val urls = listOf(
                "http://127.0.0.1:43210/raw-1/media.webm",
                "http://localhost:8080/stream.mp3",
                "http://[::1]:8080/stream.opus",
            )
            for (url in urls) {
                assertIs<KMResult.Success<Unit>>(player.load(url, playWhenReady = true))
            }
            delay(100.milliseconds)
            assertTrue(cache.lookups.isEmpty())
            assertTrue(cache.stored.isEmpty())
        } finally { player.close() }
    }

    @Test
    fun cacheStoreWaitsUntilReadyAndNotBuffering() = runBlocking {
        val url = "https://example.org/streaming-song.mp3"
        val cache = TestMediaCache(cached = null)
        val backend = CacheTestBackend(initialLoadStatus = KMMediaStatus.Opening)
        val player = KMPlayer(backend, KMPlayerConfig(), cache)
        try {
            assertIs<KMResult.Success<Unit>>(player.load(url, playWhenReady = true))
            delay(80.milliseconds)
            assertTrue(cache.stored.isEmpty())

            backend.emitState(KMPlayerState(mediaStatus = KMMediaStatus.Ready, isBuffering = true, uri = url))
            delay(80.milliseconds)
            assertTrue(cache.stored.isEmpty())

            backend.emitState(KMPlayerState(mediaStatus = KMMediaStatus.Ready, isBuffering = false, uri = url))
            withTimeout(2.seconds) {
                while (cache.stored.isEmpty()) delay(10.milliseconds)
            }
            assertEquals(listOf(url), cache.stored)
        } finally { player.close() }
    }

    @Test
    fun stopCancelsDeferredCacheStore() = runBlocking {
        val url = "https://example.org/abandoned-song.mp3"
        val cache = TestMediaCache(cached = null)
        val backend = CacheTestBackend(initialLoadStatus = KMMediaStatus.Opening)
        val player = KMPlayer(backend, KMPlayerConfig(), cache)
        try {
            assertIs<KMResult.Success<Unit>>(player.load(url, playWhenReady = true))
            delay(50.milliseconds)
            assertIs<KMResult.Success<Unit>>(player.stop())
            backend.emitState(KMPlayerState(mediaStatus = KMMediaStatus.Ready, isBuffering = false, uri = url))
            delay(100.milliseconds)
            assertTrue(cache.stored.isEmpty())
        } finally { player.close() }
    }
}

private class TestMediaCache(val cached: String?) : KMMediaCache {
    val lookups = mutableListOf<Pair<String, Map<String, String>>>()
    val stored = mutableListOf<String>()
    val storedWithHeaders = mutableListOf<Pair<String, Map<String, String>>>()
    val invalidated = mutableListOf<Pair<String, Map<String, String>>>()
    var closed = false
    override suspend fun cachedUri(sourceUrl: String, headers: Map<String, String>): String? {
        lookups.add(sourceUrl to headers)
        return cached
    }
    override suspend fun store(sourceUrl: String, headers: Map<String, String>) {
        stored.add(sourceUrl)
        storedWithHeaders.add(sourceUrl to headers)
    }
    override suspend fun invalidate(sourceUrl: String, headers: Map<String, String>) {
        invalidated.add(sourceUrl to headers)
    }
    override fun close() { closed = true }
}

private class CacheTestBackend(
    private val rejectLocalFiles: Boolean = false,
    private val initialLoadStatus: KMMediaStatus = KMMediaStatus.Ready,
) : KMPlayerBackend {
    private val mutableState = MutableStateFlow(KMPlayerState())
    override val state: StateFlow<KMPlayerState> = mutableState
    override val events: SharedFlow<KMPlayerEvent> = MutableSharedFlow()
    override val capabilities: KMPlayerCapabilities = KMPlayerCapabilities(backend = KMBackendKind.GStreamer, hls = true)
    val loaded = mutableListOf<KMMediaSource>()

    fun emitState(state: KMPlayerState) {
        mutableState.value = state
    }

    override suspend fun load(source: KMMediaSource, playWhenReady: Boolean): KMResult<Unit> {
        loaded += source
        if (rejectLocalFiles && source.uri.startsWith("file:")) {
            return KMResult.Failure(KMPlayerError("cached-file-bad", "Cannot read cached file"))
        }
        mutableState.value = KMPlayerState(mediaStatus = initialLoadStatus, uri = source.uri)
        return KMResult.Success(Unit)
    }
    override fun play(): KMResult<Unit> = KMResult.Success(Unit)
    override fun pause(): KMResult<Unit> = KMResult.Success(Unit)
    override fun stop(): KMResult<Unit> = KMResult.Success(Unit)
    override fun seekTo(position: Duration): KMResult<Unit> = KMResult.Success(Unit)
    override fun setVolume(volume: Double): KMResult<Unit> = KMResult.Success(Unit)
    override fun setMuted(muted: Boolean): KMResult<Unit> = KMResult.Success(Unit)
    override fun setSpeed(speed: Double): KMResult<Unit> = KMResult.Success(Unit)
    override fun setVideoEnabled(enabled: Boolean): KMResult<Unit> = KMResult.Success(Unit)
    override fun close() = Unit
}
