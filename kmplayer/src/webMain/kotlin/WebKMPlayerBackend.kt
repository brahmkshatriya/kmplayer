@file:OptIn(ExperimentalWasmJsInterop::class)

package dev.brahmkshatriya.kmplayer.internal

import kotlin.js.ExperimentalWasmJsInterop

import dev.brahmkshatriya.kmplayer.KMBackendKind
import dev.brahmkshatriya.kmplayer.KMAudioAnalyzer
import dev.brahmkshatriya.kmplayer.KMAudioAnalyzerConfig
import dev.brahmkshatriya.kmplayer.KMMediaSource
import dev.brahmkshatriya.kmplayer.KMMediaStatus
import dev.brahmkshatriya.kmplayer.KMPlayerCapabilities
import dev.brahmkshatriya.kmplayer.KMPlayerConfig
import dev.brahmkshatriya.kmplayer.KMPlayerError
import dev.brahmkshatriya.kmplayer.KMPlayerEvent
import dev.brahmkshatriya.kmplayer.KMPlayerMaxVolume
import dev.brahmkshatriya.kmplayer.KMPlayerState
import dev.brahmkshatriya.kmplayer.KMResult
import kotlinx.browser.document
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.w3c.dom.CanPlayTypeResult
import org.w3c.dom.EMPTY
import org.w3c.dom.HTMLMediaElement
import org.w3c.dom.HTMLVideoElement
import org.w3c.dom.events.Event
import kotlin.math.roundToLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

internal class WebKMPlayerBackend internal constructor(
    internal var media: HTMLMediaElement,
    private val videoAllowed: Boolean,
    initialVideoEnabled: Boolean,
) : KMPlayerBackend {
    private val mutableState = MutableStateFlow(KMPlayerState())
    private val mutableEvents = MutableSharedFlow<KMPlayerEvent>(extraBufferCapacity = 16)
    private val listeners = mutableListOf<Pair<String, (Event) -> Unit>>()
    private var hls: HlsJs? = null
    private var currentSource: KMMediaSource? = null
    private var activeObjectUrl: String? = null
    private var videoEnabled: Boolean = initialVideoEnabled
    private var pendingSeekSeconds: Double? = null
    private var requestedVolume: Double = 100.0
    private var muted: Boolean = false
    private var webAudioAttached: Boolean = false
    private var closed = false
    private var analyzer: WebAudioAnalyzer? = null

    private fun effectiveGain(): Double = if (muted) 0.0 else requestedVolume / 100.0

    override fun createAudioAnalyzer(config: KMAudioAnalyzerConfig): KMResult<KMAudioAnalyzer> {
        if (closed) return fail("released", "KMPlayer has been released")
        if (analyzer != null) return fail("audio-analyzer-active", "Close the existing analyzer first")
        // Web Audio cannot inspect cross-origin media fetched without CORS.
        // Opt in only when a consumer requests analysis or >100% gain, before its next load.
        if (!media.hasAttribute("crossorigin")) media.setAttribute("crossorigin", "anonymous")
        return when (val source = openWebSpectrumReader(media, config, effectiveGain())) {
            is KMResult.Success -> {
                webAudioAttached = true
                // Keep the HTMLMediaElement unattenuated so AnalyserNode stays pre-volume/pre-mute.
                media.volume = 1.0
                media.muted = false
                setWebAudioGain(media, effectiveGain())
                val created = WebAudioAnalyzer(config, { analyzer = null }, source.value)
                analyzer = created
                KMResult.Success(created)
            }
            is KMResult.Failure -> source
        }
    }

    override val state: StateFlow<KMPlayerState> = mutableState.asStateFlow()
    override val events: SharedFlow<KMPlayerEvent> = mutableEvents.asSharedFlow()
    override val capabilities: KMPlayerCapabilities = KMPlayerCapabilities(
        backend = KMBackendKind.HtmlMedia,
        video = videoAllowed,
        hls = nativeHlsSupported() || createHlsJs()?.also { it.destroy() } != null,
        nativeVideoSurface = videoAllowed,
    )

    init {
        configureMediaElement()
    }

    override suspend fun load(source: KMMediaSource, playWhenReady: Boolean): KMResult<Unit> = actionResult {
        releaseActiveObjectUrl()
        currentSource = source
        val headers = source.headers.toMap()
        val isHttp = source.uri.startsWith("http://", ignoreCase = true) ||
            source.uri.startsWith("https://", ignoreCase = true)
        val resolvedUri = if (!source.isHls && headers.isNotEmpty() && isHttp) {
            when (val fetched = fetchMediaObjectUrl(source.uri, headers)) {
                is KMResult.Success -> {
                    if (closed) {
                        revokeMediaObjectUrl(fetched.value)
                        return@actionResult fail("released", "KMPlayer has been released")
                    }
                    activeObjectUrl = fetched.value
                    fetched.value
                }
                is KMResult.Failure -> {
                    mutableState.update {
                        it.copy(
                            mediaStatus = KMMediaStatus.Error,
                            isBuffering = false,
                            playWhenReady = false,
                            error = fetched.error,
                        )
                    }
                    mutableEvents.tryEmit(KMPlayerEvent.PlaybackError(fetched.error))
                    return@actionResult fetched
                }
            }
        } else {
            source.uri
        }
        loadIntoMedia(source, resolvedUri, playWhenReady)
    }

    override fun play(): KMResult<Unit> = action {
        resumeWebAudioMedia(media)
        media.play()
        mutableState.update { it.copy(playWhenReady = true) }
    }

    override fun pause(): KMResult<Unit> = action {
        media.pause()
        mutableState.update { it.copy(playWhenReady = false) }
    }

    override fun stop(): KMResult<Unit> = action {
        media.pause()
        if (media.seekable.length > 0) media.currentTime = 0.0
        mutableState.update { it.copy(mediaStatus = KMMediaStatus.Idle, playWhenReady = false) }
    }

    override fun seekTo(position: Duration): KMResult<Unit> = action {
        media.currentTime = position.inWholeMilliseconds.coerceAtLeast(0L).toDouble() / 1000.0
        refreshState()
    }

    override fun setVolume(volume: Double): KMResult<Unit> {
        if (!volume.isFinite() || volume !in 0.0..KMPlayerMaxVolume) {
            return fail("invalid-volume", "volume must be between 0 and ${KMPlayerMaxVolume.toInt()}")
        }
        return actionResult {
            if (webAudioAttached) {
                requestedVolume = volume
                media.volume = 1.0
                media.muted = false
                setWebAudioGain(media, effectiveGain())
            } else if (volume > 100.0) {
                if (!media.hasAttribute("crossorigin")) media.setAttribute("crossorigin", "anonymous")
                val nextGain = if (muted) 0.0 else volume / 100.0
                if (!attachWebAudioGain(media, nextGain)) {
                    return@actionResult fail(
                        "audio-context-unavailable",
                        "Web Audio is unavailable for volume amplification above 100%",
                    )
                }
                webAudioAttached = true
                requestedVolume = volume
                media.volume = 1.0
                media.muted = false
            } else {
                requestedVolume = volume
                media.volume = volume / 100.0
            }
            mutableState.update { it.copy(volume = requestedVolume) }
            KMResult.Success(Unit)
        }
    }

    override fun setMuted(muted: Boolean): KMResult<Unit> = action {
        this.muted = muted
        if (webAudioAttached) {
            media.volume = 1.0
            media.muted = false
            setWebAudioGain(media, effectiveGain())
        } else {
            media.muted = muted
        }
        mutableState.update { it.copy(muted = muted) }
    }

    override fun setSpeed(speed: Double): KMResult<Unit> {
        if (!speed.isFinite() || speed <= 0.0) return fail("invalid-speed", "speed must be a positive finite value")
        return action {
            media.playbackRate = speed
            mutableState.update { it.copy(speed = speed) }
        }
    }

    override fun setVideoEnabled(enabled: Boolean): KMResult<Unit> = actionResult {
        if (enabled && !videoAllowed) return@actionResult fail("video-disabled", "Video is disabled for this player.")
        if (videoEnabled == enabled) return@actionResult KMResult.Success(Unit)

        val old = media
        val source = currentSource
        val wasPlaying = mutableState.value.playWhenReady
        val oldPosition = old.currentTime.takeIf { it.isFinite() && it >= 0.0 }
        if (!webAudioAttached) {
            requestedVolume = old.volume * 100.0
            muted = old.muted
        }
        val needsWebAudio = webAudioAttached || analyzer != null || requestedVolume > 100.0
        val speed = old.playbackRate

        removeListeners(old)
        hls?.destroy()
        hls = null
        old.pause()
        old.removeAttribute("src")
        old.load()

        videoEnabled = enabled
        media = createMediaElement(enabled) ?: return@actionResult fail("html-media", "Unable to create HTMLMediaElement")
        if (needsWebAudio && !media.hasAttribute("crossorigin")) media.setAttribute("crossorigin", "anonymous")
        webAudioAttached = false
        val gain = effectiveGain()
        if (analyzer != null) {
            analyzer?.reattach(media, gain)
            webAudioAttached = hasWebAudioMedia(media)
        } else if (needsWebAudio) {
            webAudioAttached = attachWebAudioGain(media, gain)
        }
        releaseWebAudioMedia(old)
        if (webAudioAttached) {
            media.volume = 1.0
            media.muted = false
            setWebAudioGain(media, gain)
        } else {
            media.volume = requestedVolume / 100.0
            media.muted = muted
        }
        media.playbackRate = speed
        pendingSeekSeconds = oldPosition
        configureMediaElement()
        if (source != null) loadIntoMedia(source, activeObjectUrl ?: source.uri, wasPlaying) else KMResult.Success(Unit)
    }

    override fun close() {
        if (closed) return
        closed = true
        analyzer?.close()
        releaseWebAudioMedia(media)
        removeListeners(media)
        hls?.destroy()
        hls = null
        releaseActiveObjectUrl()
        media.pause()
        media.removeAttribute("src")
        media.load()
        mutableState.update { it.copy(mediaStatus = KMMediaStatus.Released) }
    }

    private fun releaseActiveObjectUrl() {
        val current = activeObjectUrl ?: return
        activeObjectUrl = null
        revokeMediaObjectUrl(current)
    }

    private fun configureMediaElement() {
        media.preload = "metadata"
        listen("loadstart") { mutableState.update { it.copy(mediaStatus = KMMediaStatus.Opening, isBuffering = true, error = null) } }
        listen("loadedmetadata") {
            pendingSeekSeconds?.let { seconds ->
                if (media.seekable.length > 0 || media.duration.isFinite()) media.currentTime = seconds
                pendingSeekSeconds = null
            }
            refreshState()
        }
        listen("canplay") {
            refreshState()
            mutableState.update { it.copy(mediaStatus = KMMediaStatus.Ready, isBuffering = false) }
            mutableEvents.tryEmit(KMPlayerEvent.MediaLoaded)
        }
        listen("waiting") { mutableState.update { it.copy(isBuffering = true) } }
        listen("playing") { mutableState.update { it.copy(mediaStatus = KMMediaStatus.Ready, isBuffering = false, playWhenReady = true) } }
        listen("pause") { if (!media.ended) mutableState.update { it.copy(playWhenReady = false) } }
        listen("ended") {
            mutableState.update { it.copy(mediaStatus = KMMediaStatus.Ended, playWhenReady = false, isBuffering = false) }
            mutableEvents.tryEmit(KMPlayerEvent.MediaEnded)
        }
        listen("durationchange") { refreshState() }
        listen("progress") { refreshState() }
        listen("timeupdate") { refreshState() }
        listen("error") {
            val mediaError = media.error
            val error = KMPlayerError(
                code = "html-media-${mediaError?.code ?: 0}",
                message = "Browser media playback failed (media error ${mediaError?.code ?: 0})",
            )
            mutableState.update { it.copy(mediaStatus = KMMediaStatus.Error, isBuffering = false, error = error) }
            mutableEvents.tryEmit(KMPlayerEvent.PlaybackError(error))
        }
    }

    private fun loadIntoMedia(
        source: KMMediaSource,
        resolvedUri: String,
        playWhenReady: Boolean,
    ): KMResult<Unit> {
        hls?.destroy()
        hls = null
        media.pause()
        media.removeAttribute("src")
        mutableState.update {
            it.copy(
                mediaStatus = KMMediaStatus.Opening,
                playWhenReady = playWhenReady,
                bufferedPosition = null,
                isBuffering = true,
                uri = source.uri,
                error = null,
            )
        }
        val headers = source.headers.toMap()
        if (source.isHls && (headers.isNotEmpty() || !nativeHlsSupported())) {
            val controller = createHlsJs(headers)
                ?: return fail(
                    if (headers.isNotEmpty()) "headers-unsupported" else "hls-unavailable",
                    if (headers.isNotEmpty()) {
                        "Custom HTTP headers for HLS require MediaSource/hls.js support in this browser"
                    } else {
                        "This browser has neither native HLS nor MediaSource support for hls.js"
                    },
                )
            hls = controller
            controller.attachMedia(media)
            controller.loadSource(resolvedUri)
        } else {
            media.src = resolvedUri
            media.load()
        }
        if (playWhenReady) {
            resumeWebAudioMedia(media)
            media.play()
        }
        return KMResult.Success(Unit)
    }

    private fun nativeHlsSupported(): Boolean =
        media.canPlayType("application/vnd.apple.mpegurl") != CanPlayTypeResult.EMPTY ||
            media.canPlayType("application/x-mpegURL") != CanPlayTypeResult.EMPTY

    private fun refreshState() {
        if (closed) return
        val duration = media.duration.takeIf { it.isFinite() && it >= 0.0 }
        val video = media as? HTMLVideoElement
        val currentSeconds = media.currentTime.coerceAtLeast(0.0)
        // The end must belong to a range containing the playhead: a range at
        // another seek position is not buffered playback from here.
        var bufferedEnd: Double? = null
        for (index in 0 until media.buffered.length) {
            val start = media.buffered.start(index)
            val end = media.buffered.end(index)
            if (start <= currentSeconds + 0.1 && end >= currentSeconds) {
                bufferedEnd = end
                break
            }
        }
        if (!webAudioAttached) {
            requestedVolume = media.volume * 100.0
            muted = media.muted
        }
        mutableState.update {
            it.copy(
                position = (media.currentTime.coerceAtLeast(0.0) * 1000.0).roundToLong().milliseconds,
                bufferedPosition = bufferedEnd?.let { seconds ->
                    (seconds * 1000.0).roundToLong().milliseconds
                },
                duration = duration?.let { seconds -> (seconds * 1000.0).roundToLong().milliseconds },
                volume = requestedVolume,
                muted = muted,
                speed = media.playbackRate,
                seekable = media.seekable.length > 0,
                videoWidth = video?.videoWidth?.takeIf { width -> width > 0 },
                videoHeight = video?.videoHeight?.takeIf { height -> height > 0 },
                isLive = media.duration.isInfinite(),
            )
        }
    }

    private fun listen(type: String, block: (Event) -> Unit) {
        val listener: (Event) -> Unit = { event -> block(event) }
        media.addEventListener(type, listener)
        listeners += type to listener
    }

    private fun removeListeners(element: HTMLMediaElement) {
        listeners.forEach { (type, listener) -> element.removeEventListener(type, listener) }
        listeners.clear()
    }

    private inline fun actionResult(block: () -> KMResult<Unit>): KMResult<Unit> {
        if (closed) return fail("released", "KMPlayer has been released")
        return try { block() } catch (error: Throwable) {
            fail("html-media", error.message ?: "Browser media operation failed", error)
        }
    }

    private inline fun action(block: () -> Unit): KMResult<Unit> {
        if (closed) return fail("released", "KMPlayer has been released")
        return try {
            block()
            KMResult.Success(Unit)
        } catch (error: Throwable) {
            fail("html-media", error.message ?: "Browser media operation failed", error)
        }
    }

    private fun fail(code: String, message: String, cause: Throwable? = null): KMResult.Failure =
        KMResult.Failure(KMPlayerError(code, message, cause))
}

private fun createMediaElement(video: Boolean): HTMLMediaElement? =
    document.createElement(if (video) "video" else "audio") as? HTMLMediaElement

internal actual fun createPlatformKMPlayerBackend(config: KMPlayerConfig): KMResult<KMPlayerBackend> {
    val videoEnabled = config.audioOnly == false
    val media = createMediaElement(videoEnabled)
        ?: return KMResult.Failure(KMPlayerError("html-media", "Unable to create HTMLMediaElement"))
    return KMResult.Success(
        WebKMPlayerBackend(
            media = media,
            videoAllowed = config.audioOnly != true,
            initialVideoEnabled = videoEnabled,
        ),
    )
}
