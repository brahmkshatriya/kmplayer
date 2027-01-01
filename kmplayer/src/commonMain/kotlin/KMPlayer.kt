package dev.brahmkshatriya.kmplayer

import dev.brahmkshatriya.kmplayer.internal.KMPlayerBackend
import dev.brahmkshatriya.kmplayer.internal.KMMediaCache
import dev.brahmkshatriya.kmplayer.internal.createPlatformKMPlayerBackend
import dev.brahmkshatriya.kmplayer.internal.createPlatformMediaCache
import dev.brahmkshatriya.kmplayer.internal.isLoopbackHttpUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration

public enum class KMMediaStatus {
    Idle,
    Opening,
    Ready,
    Ended,
    Error,
    Released,
}

public enum class KMBackendKind {
    Media3,
    AvFoundation,
    MediaFoundation,
    GStreamer,
    HtmlMedia,
}

internal const val KM_PLAYER_MAX_VOLUME: Double = 1000.0

public enum class KMMediaSourceType {
    Auto,
    Hls,
    Dash,
}

/** Video scaling policy shared by native and Compose surfaces. */
public enum class KMVideoScale {
    Fit,
    Crop,
    Fill,
}

internal fun validateMediaHeaders(headers: Map<String, String>) {
    headers.forEach { (key, value) ->
        require(key.isNotBlank()) { "Header name must not be blank" }
        require(
            key.none {
                it == ':' || it == '\r' || it == '\n' || it == '\u0000' ||
                    it.code <= 0x20 || it.code >= 0x7f
            },
        ) { "Invalid HTTP header name: $key" }
        require(value.none { it == '\r' || it == '\n' || it == '\u0000' }) {
            "Invalid HTTP header value for $key"
        }
    }
}

/**
 * Custom byte-stream media source backed by caller-provided byte ranges (for example,
 * encrypted, procedurally generated, or extension-bridged media).
 */
public interface KMByteStream {
    /** Total length in bytes when known, or `null` for an unbounded or unknown-length stream. */
    public val contentLength: Long?

    /** Whether [open] supports non-zero `offset` values for seeking. */
    public val seekable: Boolean

    /** Opens a streaming [KMByteReader] starting at byte [offset], optionally bounded to [length] bytes. */
    public suspend fun open(offset: Long = 0L, length: Long? = null): KMByteReader
}

/** Active byte reader returned by [KMByteStream.open]. */
public interface KMByteReader {
    /** Reads up to [maxBytes] bytes, or returns `null` at end of stream. */
    public suspend fun read(maxBytes: Int = 64 * 1024): ByteArray?

    /** Releases underlying resources held by this reader. */
    public suspend fun close()
}

public data class KMMediaSource(
    val uri: String,
    val mimeType: String? = null,
    val type: KMMediaSourceType = KMMediaSourceType.Auto,
    val headers: Map<String, String> = emptyMap(),
    val rawStream: KMByteStream? = null,
    val mergedAudio: KMMediaSource? = null,
    val mergedVideo: KMMediaSource? = null,
) {
    init {
        validateMediaHeaders(headers)
        require((mergedAudio == null) == (mergedVideo == null)) {
            "Both mergedAudio and mergedVideo must be provided together"
        }
        require(!(rawStream != null && mergedAudio != null)) {
            "A KMMediaSource cannot combine rawStream with mergedAudio/mergedVideo"
        }
        if (mergedAudio != null && mergedVideo != null) {
            require(!mergedAudio.isMerged && !mergedVideo.isMerged) {
                "Nested merged KMMediaSource instances are not supported"
            }
        }
    }

    public val isRaw: Boolean
        get() = rawStream != null

    public val isMerged: Boolean
        get() = mergedAudio != null && mergedVideo != null

    public val isHls: Boolean
        get() = !isRaw && !isMerged && (
            type == KMMediaSourceType.Hls ||
                mimeType.equals("application/vnd.apple.mpegurl", ignoreCase = true) ||
                mimeType.equals("application/x-mpegurl", ignoreCase = true) ||
                uri.substringBefore('?').substringBefore('#').endsWith(".m3u8", ignoreCase = true)
            )

    public val isDash: Boolean
        get() = !isRaw && !isMerged && (
            type == KMMediaSourceType.Dash ||
                mimeType.equals("application/dash+xml", ignoreCase = true) ||
                uri.substringBefore('?').substringBefore('#').endsWith(".mpd", ignoreCase = true)
            )

    public companion object {
        public fun raw(
            stream: KMByteStream,
            mimeType: String? = null,
            uri: String = "kmplayer-raw://stream",
        ): KMMediaSource {
            require(uri.isNotBlank()) { "Raw media URI identifier must not be blank" }
            return KMMediaSource(
                uri = uri,
                mimeType = mimeType,
                type = KMMediaSourceType.Auto,
                rawStream = stream,
            )
        }

        public fun merged(
            audio: KMMediaSource,
            video: KMMediaSource,
            uri: String = video.uri.ifBlank { audio.uri }.ifBlank { "kmplayer-merged://stream" },
        ): KMMediaSource {
            require(uri.isNotBlank()) { "Merged media URI identifier must not be blank" }
            return KMMediaSource(
                uri = uri,
                mimeType = video.mimeType ?: audio.mimeType,
                type = KMMediaSourceType.Auto,
                mergedAudio = audio,
                mergedVideo = video,
            )
        }
    }
}

public data class KMPlayerCapabilities(
    val backend: KMBackendKind,
    val audio: Boolean = true,
    val video: Boolean = true,
    val hls: Boolean,
    val dash: Boolean = false,
    val seeking: Boolean = true,
    val playbackRate: Boolean = true,
    val nativeVideoSurface: Boolean = true,
    val maxVolume: Double = KM_PLAYER_MAX_VOLUME,
    val customHeaders: Boolean = true,
    val rawByteStream: Boolean = true,
    val mergedSources: Boolean = true,
)

public data class KMAudioStreamInfo(
    val bitrateBps: Int? = null,
    val bitrateEstimated: Boolean = false,
    val sampleRateHz: Int? = null,
    val bitDepth: Int? = null,
    val channelCount: Int? = null,
    val codec: String? = null,
    val mimeType: String? = null,
)

public data class KMPlayerState(
    val mediaStatus: KMMediaStatus = KMMediaStatus.Idle,
    val playWhenReady: Boolean = false,
    val isBuffering: Boolean = false,
    /** End of a contiguous buffered interval from the playhead, or null if unknown. */
    val bufferedPosition: Duration? = null,
    val position: Duration = Duration.ZERO,
    val duration: Duration? = null,
    val volume: Double = 100.0,
    val muted: Boolean = false,
    val speed: Double = 1.0,
    val seekable: Boolean = false,
    val uri: String? = null,
    val title: String? = null,
    val videoWidth: Int? = null,
    val videoHeight: Int? = null,
    val isLive: Boolean = false,
    val audioInfo: KMAudioStreamInfo? = null,
    val estimatedBandwidthBps: Long? = null,
    val error: KMPlayerError? = null,
) {
    public val isPlaying: Boolean
        get() = mediaStatus == KMMediaStatus.Ready && playWhenReady && !isBuffering
}

public sealed interface KMPlayerEvent {
    public data object MediaLoaded : KMPlayerEvent
    public data object MediaEnded : KMPlayerEvent
    public data class PlaybackError(val error: KMPlayerError) : KMPlayerEvent
}

/**
 * Persistent caching for finite HTTP(S) media. HLS/live streams are not downloaded.
 *
 * [baseDirectory] is the parent cache directory on native platforms. When null,
 * the platform's default KMPlayer cache parent is used. [cacheName] is the
 * cache's subdirectory. On web, the two fields form a Cache Storage namespace;
 * browsers manage the physical location themselves.
 */
public data class KMCacheConfig(
    val maxSizeBytes: Long = 256L * 1024 * 1024,
    val maxTrackBytes: Long = 48L * 1024 * 1024,
    val baseDirectory: String? = null,
    val cacheName: String = "media",
) {
    init {
        require(maxSizeBytes > 0L && maxTrackBytes in 1..maxSizeBytes) {
            "Cache limits must be positive and maxTrackBytes must not exceed maxSizeBytes"
        }
        require(baseDirectory == null || baseDirectory.isNotBlank()) {
            "Cache base directory must not be blank; use null for the default"
        }
        require(cacheName.isNotBlank() && cacheName != "." && cacheName != ".." &&
            cacheName == cacheName.trim() && cacheName.none { it in "/\\<>:\"|?*" || it.code < 32 } &&
            !cacheName.endsWith('.')) {
            "Cache name must be a valid single directory name"
        }
    }
}

public data class KMPlayerConfig(
    /** Refuse to construct a backend that cannot play HLS. */
    val requireHls: Boolean = true,
    /**
     * Video policy for this player instance.
     *
     * `null` (default) is automatic: video stays disabled while no KMPlayer-managed video
     * surface is attached and is enabled while at least one surface is attached.
     * `true` forces audio-only playback. `false` keeps video enabled even without a surface.
     */
    val audioOnly: Boolean? = null,
    /** On by default. Set to null to disable persistent HTTP media caching. */
    val cache: KMCacheConfig? = KMCacheConfig(),
    /**
     * Whether hardware compressed audio offload is allowed on supported platforms (Android).
     * Disabled by default for compatibility across device audio HALs. Even when enabled,
     * offload is bypassed automatically while video, an audio analyzer, or volume boost is active.
     */
    val audioOffload: Boolean = false,
)

/**
 * Cross-platform system media player.
 *
 * Backends:
 * Android -> Media3/ExoPlayer
 * Apple -> AVFoundation
 * Windows -> Media Foundation / IMFMediaEngine
 * Linux -> GStreamer
 * JS/Wasm -> HTMLMediaElement with hls.js fallback
 */
public class KMPlayer internal constructor(
    internal val platformBackend: KMPlayerBackend,
    public val config: KMPlayerConfig,
    cacheOverride: KMMediaCache? = null,
) : AutoCloseable {
    private val cacheScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val cacheDelegate = lazy { cacheOverride ?: config.cache?.let(::createPlatformMediaCache) }
    private val mediaCache: KMMediaCache? get() = cacheDelegate.value
    private val localUriMapping = MutableStateFlow<Pair<String, String>?>(null)
    private val activeCacheJob = MutableStateFlow<Job?>(null)
    private val loadMutex = Mutex()
    /** Preserve the requested URL and expose completed cached files as fully buffered. */
    public val state: StateFlow<KMPlayerState> = combine(platformBackend.state, localUriMapping) { value, mapping ->
        if (mapping != null && value.uri == mapping.first) value.copy(
            uri = mapping.second,
            bufferedPosition = value.bufferedPosition ?: value.duration,
        )
        else value
    }.stateIn(cacheScope, SharingStarted.Eagerly, platformBackend.state.value)
    public val events: SharedFlow<KMPlayerEvent> get() = platformBackend.events
    public val capabilities: KMPlayerCapabilities get() = platformBackend.capabilities

    /** Current playback position. Use [seekTo] to change it. */
    public val position: Duration get() = platformBackend.livePosition()

    /** Duration of the current item, or `null` while unknown/live. */
    public val duration: Duration? get() = state.value.duration

    public val isPlaying: Boolean get() = state.value.isPlaying
    public val isBuffering: Boolean get() = state.value.isBuffering
    public val isLive: Boolean get() = state.value.isLive
    public val seekable: Boolean get() = state.value.seekable

    private var videoSurfaceCount: Int = 0

    /**
     * Player volume as a percentage in the `0..1000` range. Values above `100` apply
     * software amplification.
     *
     * Property assignment is the convenient API and throws if the platform rejects the change.
     * Use [setVolume] when explicit [KMResult] handling is preferred.
     */
    public var volume: Double
        get() = state.value.volume
        set(value) {
            setVolume(value).getOrThrow()
        }

    public var muted: Boolean
        get() = state.value.muted
        set(value) {
            setMuted(value).getOrThrow()
        }

    public var speed: Double
        get() = state.value.speed
        set(value) {
            setSpeed(value).getOrThrow()
        }

    public suspend fun load(
        uri: String,
        playWhenReady: Boolean = false,
        mimeType: String? = null,
        type: KMMediaSourceType = KMMediaSourceType.Auto,
        headers: Map<String, String> = emptyMap(),
    ): KMResult<Unit> = load(KMMediaSource(uri, mimeType, type, headers), playWhenReady)

    public suspend fun load(
        stream: KMByteStream,
        playWhenReady: Boolean = false,
        mimeType: String? = null,
        uri: String = "kmplayer-raw://stream",
    ): KMResult<Unit> = load(KMMediaSource.raw(stream, mimeType, uri), playWhenReady)

    public suspend fun loadMerged(
        audio: KMMediaSource,
        video: KMMediaSource,
        playWhenReady: Boolean = false,
        uri: String = video.uri.ifBlank { audio.uri }.ifBlank { "kmplayer-merged://stream" },
    ): KMResult<Unit> = load(KMMediaSource.merged(audio, video, uri), playWhenReady)

    public suspend fun load(source: KMMediaSource, playWhenReady: Boolean = false): KMResult<Unit> =
        loadMutex.withLock {
            cancelActiveCacheStore()
            // HLS, raw streams, merged sources, and loopback proxies cannot be cached as a single static HTTP file.
            val cache = mediaCache?.takeIf {
                !source.isRaw && !source.isMerged && !source.isHls &&
                    (source.uri.startsWith("https://") || source.uri.startsWith("http://")) &&
                    !isLoopbackHttpUrl(source.uri)
            }
            val requestHeaders = source.headers.toMap()
            val previousMapping = localUriMapping.value
            try {
                val localUri = cache?.cachedUri(source.uri, requestHeaders)
                if (localUri != null) {
                    localUriMapping.value = localUri to source.uri
                    val cachedResult = platformBackend.load(
                        source.copy(uri = localUri, headers = emptyMap()),
                        playWhenReady,
                    )
                    if (cachedResult is KMResult.Success) return@withLock cachedResult
                    // A cached file may be unsupported or damaged; retry the original URL.
                    cache.invalidate(source.uri, requestHeaders)
                }
                localUriMapping.value = null
                val result = platformBackend.load(source, playWhenReady)
                if (result is KMResult.Success) {
                    if (cache != null) scheduleCacheStore(cache, source.uri, requestHeaders)
                } else {
                    localUriMapping.value = previousMapping
                }
                result
            } catch (cancelled: CancellationException) {
                localUriMapping.value = previousMapping
                throw cancelled
            }
        }

    private fun cancelActiveCacheStore() {
        activeCacheJob.getAndUpdate { null }?.cancel()
    }

    private fun scheduleCacheStore(
        cache: KMMediaCache,
        sourceUrl: String,
        headers: Map<String, String>,
    ) {
        val job = cacheScope.launch {
            val settled = platformBackend.state.first { current ->
                current.uri == sourceUrl && (
                    (current.mediaStatus == KMMediaStatus.Ready && !current.isBuffering) ||
                        current.mediaStatus == KMMediaStatus.Error ||
                        current.mediaStatus == KMMediaStatus.Released
                    )
            }
            if (settled.mediaStatus == KMMediaStatus.Ready && !settled.isBuffering) {
                cache.store(sourceUrl, headers)
            }
        }
        activeCacheJob.getAndUpdate { job }?.cancel()
    }

    public fun play(): KMResult<Unit> = platformBackend.play()
    public fun pause(): KMResult<Unit> = platformBackend.pause()
    public fun stop(): KMResult<Unit> {
        cancelActiveCacheStore()
        return platformBackend.stop()
    }
    public fun seekTo(position: Duration): KMResult<Unit> = platformBackend.seekTo(position)
    public fun setVolume(volume: Double): KMResult<Unit> = platformBackend.setVolume(volume)
    public fun setMuted(muted: Boolean): KMResult<Unit> = platformBackend.setMuted(muted)
    public fun setSpeed(speed: Double): KMResult<Unit> = platformBackend.setSpeed(speed)

    /** Select a player-specific output where supported (macOS AVFoundation).
     * Pass null to return to the system default. Other backends may reject the request.
     */
    public fun setAudioOutputDevice(deviceId: String?): KMResult<Unit> = platformBackend.setAudioOutputDevice(deviceId)

    /** Analyze decoded audio from this player without capturing other applications' sound.
     * Frames reflect decoded audio independently of player volume and mute settings.
     * Analysis is optional and may disable hardware offload on some platforms.
     * Backends without a compatible audio tap report audio-analysis-unavailable. */
    public fun createAudioAnalyzer(config: KMAudioAnalyzerConfig = KMAudioAnalyzerConfig()): KMResult<KMAudioAnalyzer> {
        if (!config.isValid()) return KMResult.Failure(KMPlayerError(
            "invalid-audio-analyzer-config", "fftSize must be a power of two from 256 to 8192, updateRateHz 1..60, and smoothing in [0, 1).",
        ))
        return platformBackend.createAudioAnalyzer(config)
    }

    /**
     * Registers a video surface with this player.
     *
     * Compose's `KMVideoSurface` does this automatically. Custom/native video integrations
     * should keep the returned registration alive while their surface is attached.
     */
    public fun registerVideoSurface(): KMResult<KMVideoSurfaceRegistration> {
        if (!capabilities.video) {
            return KMResult.Failure(
                KMPlayerError("video-disabled", "This KMPlayer was created in forced audio-only mode."),
            )
        }
        videoSurfaceCount += 1
        if (videoSurfaceCount == 1 && config.audioOnly == null) {
            when (val result = platformBackend.setVideoEnabled(true)) {
                is KMResult.Success -> Unit
                is KMResult.Failure -> {
                    videoSurfaceCount -= 1
                    return result
                }
            }
        }
        return KMResult.Success(KMVideoSurfaceRegistration(this))
    }

    internal fun unregisterVideoSurface() {
        if (videoSurfaceCount <= 0) return
        videoSurfaceCount -= 1
        if (videoSurfaceCount == 0 && config.audioOnly == null) {
            platformBackend.setVideoEnabled(false)
        }
    }

    override fun close() {
        cancelActiveCacheStore()
        cacheScope.cancel()
        if (cacheDelegate.isInitialized()) mediaCache?.close()
        platformBackend.close()
    }

    public companion object {
        @Suppress("ConstPropertyName")
        public const val MaxVolume: Double = KM_PLAYER_MAX_VOLUME

        public fun create(config: KMPlayerConfig = KMPlayerConfig()): KMResult<KMPlayer> =
            when (val backend = createPlatformKMPlayerBackend(config)) {
                is KMResult.Success -> {
                    if (config.requireHls && !backend.value.capabilities.hls) {
                        backend.value.close()
                        KMResult.Failure(
                            KMPlayerError(
                                code = "hls-unavailable",
                                message = "The platform backend is available but HLS support is not installed.",
                            ),
                        )
                    } else {
                        KMResult.Success(KMPlayer(backend.value, config))
                    }
                }
                is KMResult.Failure -> backend
            }
    }
}

public class KMVideoSurfaceRegistration internal constructor(
    private val player: KMPlayer,
) : AutoCloseable {
    private var closed: Boolean = false

    override fun close() {
        if (closed) return
        closed = true
        player.unregisterVideoSurface()
    }
}
