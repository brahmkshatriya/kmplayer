@file:Suppress("UnnecessaryOptInAnnotation")
@file:OptIn(ExperimentalWasmJsInterop::class)

package dev.brahmkshatriya.kmplayer.internal

import kotlin.js.ExperimentalWasmJsInterop
import dev.brahmkshatriya.kmplayer.KMBackendKind
import dev.brahmkshatriya.kmplayer.KMAudioAnalyzer
import dev.brahmkshatriya.kmplayer.KMAudioAnalyzerConfig
import dev.brahmkshatriya.kmplayer.KMAudioStreamInfo
import dev.brahmkshatriya.kmplayer.KMByteStream
import dev.brahmkshatriya.kmplayer.KMMediaSource
import dev.brahmkshatriya.kmplayer.KMMediaStatus
import dev.brahmkshatriya.kmplayer.KMPlayerCapabilities
import dev.brahmkshatriya.kmplayer.KMPlayerConfig
import dev.brahmkshatriya.kmplayer.KMPlayerError
import dev.brahmkshatriya.kmplayer.KMPlayerEvent
import dev.brahmkshatriya.kmplayer.KM_PLAYER_MAX_VOLUME
import dev.brahmkshatriya.kmplayer.KMPlayerState
import dev.brahmkshatriya.kmplayer.KMResult
import kotlinx.browser.document
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import org.w3c.dom.CanPlayTypeResult
import org.w3c.dom.EMPTY
import org.w3c.dom.HTMLMediaElement
import org.w3c.dom.HTMLVideoElement
import org.w3c.dom.TimeRanges
import org.w3c.dom.events.Event
import kotlin.math.abs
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
    private val audioListeners = mutableListOf<Pair<String, (Event) -> Unit>>()
    private var hls: HlsJs? = null
    private var audioHls: HlsJs? = null
    private var audioMedia: HTMLMediaElement? = null
    private var currentSource: KMMediaSource? = null
    private var activeResolvedUri: String? = null
    private var activeResolvedVideoUri: String? = null
    private var activeResolvedAudioUri: String? = null
    private var currentAudioByteLength: Long? = null
    private val activeObjectUrls = mutableListOf<String>()
    private var videoEnabled: Boolean = initialVideoEnabled
    private var pendingSeekSeconds: Double? = null
    private var pendingVideoSeekSeconds: Double? = null
    private var requestedVolume: Double = 100.0
    private var muted: Boolean = false
    private var requestedSpeed: Double = 1.0
    private var webAudioElement: HTMLMediaElement? = null
    private var audioBuffering: Boolean = false
    private var videoBuffering: Boolean = false
    private var closed = false
    private var loadGeneration = 0L
    private var analyzer: WebAudioAnalyzer? = null

    private val isMergedMode: Boolean get() = audioMedia != null
    private val masterAudio: HTMLMediaElement get() = audioMedia ?: media

    private fun effectiveGain(): Double = if (muted) 0.0 else requestedVolume / 100.0

    override fun createAudioAnalyzer(config: KMAudioAnalyzerConfig): KMResult<KMAudioAnalyzer> {
        if (closed) return fail("released", "KMPlayer has been released")
        if (analyzer != null) return fail("audio-analyzer-active", "Close the existing analyzer first")
        val target = masterAudio
        // Web Audio cannot inspect cross-origin media fetched without CORS.
        // Opt in only when a consumer requests analysis or >100% gain, before its next load.
        if (!target.hasAttribute("crossorigin")) target.setAttribute("crossorigin", "anonymous")
        return when (val source = openWebSpectrumReader(target, config, effectiveGain())) {
            is KMResult.Success -> {
                webAudioElement = target
                // Keep the HTMLMediaElement unattenuated so AnalyserNode stays pre-volume/pre-mute.
                target.volume = 1.0
                target.muted = false
                setWebAudioGain(target, effectiveGain())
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
        configureSingleMediaElement()
    }

    override suspend fun load(source: KMMediaSource, playWhenReady: Boolean): KMResult<Unit> {
        if (closed) return fail("released", "KMPlayer has been released")
        val generation = ++loadGeneration
        val newObjectUrls = mutableListOf<String>()
        fun revokeNewObjectUrls() {
            newObjectUrls.forEach(::revokeMediaObjectUrl)
            newObjectUrls.clear()
        }
        fun checkActive(): KMResult.Failure? = when {
            closed -> {
                revokeNewObjectUrls()
                fail("released", "KMPlayer has been released")
            }
            generation != loadGeneration -> {
                revokeNewObjectUrls()
                fail("load-superseded", "Media load was superseded by a newer load")
            }
            else -> null
        }
        return try {
            if (source.isMerged) {
                val audioSrc = requireNotNull(source.mergedAudio)
                val videoSrc = requireNotNull(source.mergedVideo)
                val resolvedAudio = when (val res = resolveSourceToUrl(audioSrc, generation, newObjectUrls)) {
                    is KMResult.Success -> res.value
                    is KMResult.Failure -> {
                        revokeNewObjectUrls()
                        return checkActive() ?: emitLoadError(res)
                    }
                }
                checkActive()?.let { return it }
                val resolvedVideo = when (val res = resolveSourceToUrl(videoSrc, generation, newObjectUrls)) {
                    is KMResult.Success -> res.value
                    is KMResult.Failure -> {
                        revokeNewObjectUrls()
                        return checkActive() ?: emitLoadError(res)
                    }
                }
                checkActive()?.let { return it }
                releaseActiveObjectUrls()
                activeObjectUrls += newObjectUrls
                newObjectUrls.clear()
                currentSource = source
                activeResolvedUri = null
                activeResolvedAudioUri = resolvedAudio.url
                activeResolvedVideoUri = resolvedVideo.url
                currentAudioByteLength = resolvedAudio.byteLength
                audioBuffering = true
                videoBuffering = false
                loadMerged(source, audioSrc, resolvedAudio.url, videoSrc, resolvedVideo.url, playWhenReady)
            } else {
                val resolvedUri = when (val res = resolveSourceToUrl(source, generation, newObjectUrls)) {
                    is KMResult.Success -> res.value
                    is KMResult.Failure -> {
                        revokeNewObjectUrls()
                        return checkActive() ?: emitLoadError(res)
                    }
                }
                checkActive()?.let { return it }
                releaseActiveObjectUrls()
                activeObjectUrls += newObjectUrls
                newObjectUrls.clear()
                teardownMergedAudio()
                currentSource = source
                activeResolvedUri = resolvedUri.url
                activeResolvedAudioUri = null
                activeResolvedVideoUri = null
                currentAudioByteLength = resolvedUri.byteLength
                audioBuffering = true
                videoBuffering = false
                loadIntoSingleMedia(source, resolvedUri.url, playWhenReady)
            }
        } catch (cancelled: CancellationException) {
            revokeNewObjectUrls()
            throw cancelled
        } catch (error: Throwable) {
            revokeNewObjectUrls()
            checkActive() ?: fail("html-media", error.message ?: "Browser media operation failed", error)
        }
    }

    private suspend fun resolveSourceToUrl(
        source: KMMediaSource,
        generation: Long,
        createdObjectUrls: MutableList<String>,
    ): KMResult<FetchedObjectUrl> {
        val rawStream = source.rawStream
        if (rawStream != null) {
            return bufferRawStreamToObjectUrl(rawStream, source.mimeType, generation, createdObjectUrls)
        }

        val headers = source.headers.toMap()
        val isHttp = source.uri.startsWith("http://", ignoreCase = true) ||
            source.uri.startsWith("https://", ignoreCase = true)
        if (!source.isHls && headers.isNotEmpty() && isHttp) {
            return when (val fetched = fetchMediaObjectUrl(source.uri, headers)) {
                is KMResult.Success -> {
                    if (closed) {
                        revokeMediaObjectUrl(fetched.value.url)
                        fail("released", "KMPlayer has been released")
                    } else if (generation != loadGeneration) {
                        revokeMediaObjectUrl(fetched.value.url)
                        fail("load-superseded", "Media load was superseded by a newer load")
                    } else {
                        createdObjectUrls += fetched.value.url
                        fetched
                    }
                }
                is KMResult.Failure -> fetched
            }
        }
        return KMResult.Success(FetchedObjectUrl(url = source.uri, byteLength = null))
    }

    private suspend fun bufferRawStreamToObjectUrl(
        rawStream: KMByteStream,
        mimeType: String?,
        generation: Long,
        createdObjectUrls: MutableList<String>,
    ): KMResult<FetchedObjectUrl> = try {
        val builder = createBlobUrlBuilder()
        var totalBytes = 0L
        val reader = rawStream.open(offset = 0L, length = rawStream.contentLength)
        try {
            while (!closed && generation == loadGeneration) {
                val chunk = reader.read(64 * 1024) ?: break
                if (chunk.isNotEmpty()) {
                    builder.append(chunk)
                    totalBytes += chunk.size
                }
            }
        } finally {
            withContext(NonCancellable) {
                reader.close()
            }
        }
        val effectiveLength = totalBytes.takeIf { it > 0L } ?: rawStream.contentLength?.takeIf { it > 0L }
        when {
            closed -> fail("released", "KMPlayer has been released")
            generation != loadGeneration -> fail("load-superseded", "Media load was superseded by a newer load")
            else -> finalizeBufferedObjectUrl(builder, mimeType, effectiveLength, generation, createdObjectUrls)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Throwable) {
        fail("html-media-raw", "Failed to buffer raw byte stream: ${error.message}", error)
    }

    private fun finalizeBufferedObjectUrl(
        builder: BlobUrlBuilder,
        mimeType: String?,
        byteLength: Long?,
        generation: Long,
        createdObjectUrls: MutableList<String>,
    ): KMResult<FetchedObjectUrl> {
        val objectUrl = builder.finish(mimeType)
        if (closed || generation != loadGeneration) {
            revokeMediaObjectUrl(objectUrl)
            return if (closed) {
                fail("released", "KMPlayer has been released")
            } else {
                fail("load-superseded", "Media load was superseded by a newer load")
            }
        }
        createdObjectUrls += objectUrl
        return KMResult.Success(FetchedObjectUrl(url = objectUrl, byteLength = byteLength))
    }

    private fun emitLoadError(failure: KMResult.Failure): KMResult.Failure {
        mutableState.update {
            it.copy(
                mediaStatus = KMMediaStatus.Error,
                isBuffering = false,
                playWhenReady = false,
                error = failure.error,
            )
        }
        mutableEvents.tryEmit(KMPlayerEvent.PlaybackError(failure.error))
        return failure
    }

    override fun play(): KMResult<Unit> = action {
        val audio = masterAudio
        resumeWebAudioMedia(audio)
        audio.play()
        if (isMergedMode && videoEnabled) {
            syncVideoClock(audio.currentTime, force = true)
            media.play()
        }
        mutableState.update { it.copy(playWhenReady = true) }
    }

    override fun pause(): KMResult<Unit> = action {
        masterAudio.pause()
        if (isMergedMode) media.pause()
        mutableState.update { it.copy(playWhenReady = false) }
    }

    override fun stop(): KMResult<Unit> = action {
        val audio = masterAudio
        audio.pause()
        if (audio.seekable.isNotEmpty()) audio.currentTime = 0.0
        if (isMergedMode) {
            media.pause()
            if (media.seekable.isNotEmpty()) media.currentTime = 0.0
        }
        mutableState.update {
            it.copy(
                mediaStatus = KMMediaStatus.Idle,
                playWhenReady = false,
                audioInfo = null,
            )
        }
    }

    override fun seekTo(position: Duration): KMResult<Unit> = action {
        val seconds = position.inWholeMilliseconds.coerceAtLeast(0L).toDouble() / 1000.0
        masterAudio.currentTime = seconds
        if (isMergedMode && videoEnabled) {
            if (media.seekable.isNotEmpty() || media.duration.isFinite()) {
                media.currentTime = seconds
            } else {
                pendingVideoSeekSeconds = seconds
            }
        }
        refreshState()
    }

    override fun setVolume(volume: Double): KMResult<Unit> {
        if (!volume.isFinite() || volume !in 0.0..KM_PLAYER_MAX_VOLUME) {
            return fail("invalid-volume", "volume must be between 0 and ${KM_PLAYER_MAX_VOLUME.toInt()}")
        }
        return actionResult {
            val target = masterAudio
            if (webAudioElement === target) {
                requestedVolume = volume
                target.volume = 1.0
                target.muted = false
                setWebAudioGain(target, effectiveGain())
            } else if (volume > 100.0) {
                if (!target.hasAttribute("crossorigin")) target.setAttribute("crossorigin", "anonymous")
                val nextGain = if (muted) 0.0 else volume / 100.0
                if (!attachWebAudioGain(target, nextGain)) {
                    return@actionResult fail(
                        "audio-context-unavailable",
                        "Web Audio is unavailable for volume amplification above 100%",
                    )
                }
                webAudioElement = target
                requestedVolume = volume
                target.volume = 1.0
                target.muted = false
            } else {
                requestedVolume = volume
                target.volume = volume / 100.0
            }
            mutableState.update { it.copy(volume = requestedVolume) }
            KMResult.Success(Unit)
        }
    }

    override fun setMuted(muted: Boolean): KMResult<Unit> = action {
        this.muted = muted
        val target = masterAudio
        if (webAudioElement === target) {
            target.volume = 1.0
            target.muted = false
            setWebAudioGain(target, effectiveGain())
        } else {
            target.muted = muted
        }
        mutableState.update { it.copy(muted = muted) }
    }

    override fun setSpeed(speed: Double): KMResult<Unit> {
        if (!speed.isFinite() || speed <= 0.0) return fail("invalid-speed", "speed must be a positive finite value")
        return action {
            requestedSpeed = speed
            masterAudio.playbackRate = speed
            if (isMergedMode) media.playbackRate = speed
            mutableState.update { it.copy(speed = speed) }
        }
    }

    override fun setVideoEnabled(enabled: Boolean): KMResult<Unit> = actionResult {
        if (enabled && !videoAllowed) return@actionResult fail("video-disabled", "Video is disabled for this player.")
        if (videoEnabled == enabled) return@actionResult KMResult.Success(Unit)

        if (isMergedMode) {
            val oldVideo = media
            removeListeners(oldVideo, listeners)
            hls?.destroy()
            hls = null
            oldVideo.pause()
            oldVideo.removeAttribute("src")
            oldVideo.load()

            videoEnabled = enabled
            media = createMediaElement(enabled) ?: return@actionResult fail("html-media", "Unable to create HTMLMediaElement")
            media.muted = true
            media.volume = 0.0
            media.playbackRate = requestedSpeed
            configureMergedVideoElement()

            val videoSrc = currentSource?.mergedVideo
            val resolvedVideo = activeResolvedVideoUri
            if (enabled && videoSrc != null && resolvedVideo != null) {
                pendingVideoSeekSeconds = masterAudio.currentTime.takeIf { it.isFinite() && it >= 0.0 }
                attachSourceToElement(
                    element = media,
                    source = videoSrc,
                    resolvedUri = resolvedVideo,
                    setHls = { hls = it },
                ).let { if (it is KMResult.Failure) return@actionResult it }
                if (mutableState.value.playWhenReady) media.play()
            } else {
                videoBuffering = false
                mutableState.update { it.copy(videoWidth = null, videoHeight = null, isBuffering = audioBuffering) }
            }
            return@actionResult KMResult.Success(Unit)
        }

        val old = media
        val source = currentSource
        val wasPlaying = mutableState.value.playWhenReady
        val oldPosition = old.currentTime.takeIf { it.isFinite() && it >= 0.0 }
        if (webAudioElement !== old) {
            requestedVolume = old.volume * 100.0
            muted = old.muted
        }
        val needsWebAudio = webAudioElement === old || analyzer != null || requestedVolume > 100.0
        val speed = old.playbackRate

        removeListeners(old, listeners)
        hls?.destroy()
        hls = null
        old.pause()
        old.removeAttribute("src")
        old.load()

        videoEnabled = enabled
        media = createMediaElement(enabled) ?: return@actionResult fail("html-media", "Unable to create HTMLMediaElement")
        reattachWebAudio(from = old, to = media, needsWebAudio = needsWebAudio)
        media.playbackRate = speed
        pendingSeekSeconds = oldPosition
        configureSingleMediaElement()
        if (source != null) {
            loadIntoSingleMedia(source, activeResolvedUri ?: source.uri, wasPlaying)
        } else {
            KMResult.Success(Unit)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        loadGeneration++
        analyzer?.close()
        webAudioElement?.let(::releaseWebAudioMedia)
        webAudioElement = null
        teardownMergedAudio()
        removeListeners(media, listeners)
        hls?.destroy()
        hls = null
        releaseActiveObjectUrls()
        media.pause()
        media.removeAttribute("src")
        media.load()
        mutableState.update { it.copy(mediaStatus = KMMediaStatus.Released) }
    }

    private fun reattachWebAudio(from: HTMLMediaElement?, to: HTMLMediaElement, needsWebAudio: Boolean) {
        if (needsWebAudio && !to.hasAttribute("crossorigin")) to.setAttribute("crossorigin", "anonymous")
        val gain = effectiveGain()
        val attached = when {
            analyzer != null -> {
                analyzer?.reattach(to, gain)
                hasWebAudioMedia(to)
            }
            needsWebAudio -> attachWebAudioGain(to, gain)
            else -> false
        }
        if (from != null && from !== to) releaseWebAudioMedia(from)
        webAudioElement = if (attached) to else null
        if (attached) {
            to.volume = 1.0
            to.muted = false
            setWebAudioGain(to, gain)
        } else {
            to.volume = (requestedVolume / 100.0).coerceIn(0.0, 1.0)
            to.muted = muted
        }
    }

    private fun releaseActiveObjectUrls() {
        if (activeObjectUrls.isEmpty()) return
        activeObjectUrls.forEach(::revokeMediaObjectUrl)
        activeObjectUrls.clear()
    }

    private fun teardownMergedAudio() {
        val existing = audioMedia ?: return
        val needsWebAudio = webAudioElement === existing || analyzer != null || requestedVolume > 100.0
        removeListeners(existing, audioListeners)
        audioHls?.destroy()
        audioHls = null
        existing.pause()
        existing.removeAttribute("src")
        existing.load()
        audioMedia = null
        removeListeners(media, listeners)
        reattachWebAudio(from = existing, to = media, needsWebAudio = needsWebAudio)
        configureSingleMediaElement()
    }

    private fun loadMerged(
        source: KMMediaSource,
        audioSrc: KMMediaSource,
        resolvedAudioUri: String,
        videoSrc: KMMediaSource,
        resolvedVideoUri: String,
        playWhenReady: Boolean,
    ): KMResult<Unit> {
        hls?.destroy()
        hls = null
        audioHls?.destroy()
        audioHls = null
        media.pause()
        media.removeAttribute("src")

        val audio = audioMedia ?: (createMediaElement(video = false)
            ?: return fail("html-media", "Unable to create HTMLAudioElement for merged audio"))
        val previousAudioHolder = webAudioElement
        val needsWebAudio = previousAudioHolder != null || analyzer != null || requestedVolume > 100.0

        removeListeners(media, listeners)
        removeListeners(audio, audioListeners)
        audio.pause()
        audio.removeAttribute("src")
        audioMedia = audio

        reattachWebAudio(from = previousAudioHolder, to = audio, needsWebAudio = needsWebAudio)
        audio.playbackRate = requestedSpeed
        media.muted = true
        media.volume = 0.0
        media.playbackRate = requestedSpeed

        configureMergedAudioElement(audio)
        configureMergedVideoElement()

        mutableState.update {
            it.copy(
                mediaStatus = KMMediaStatus.Opening,
                playWhenReady = playWhenReady,
                bufferedPosition = null,
                isBuffering = true,
                uri = source.uri,
                audioInfo = null,
                error = null,
            )
        }

        attachSourceToElement(
            element = audio,
            source = audioSrc,
            resolvedUri = resolvedAudioUri,
            setHls = { audioHls = it },
        ).let { if (it is KMResult.Failure) return it }

        if (videoEnabled) {
            videoBuffering = true
            attachSourceToElement(
                element = media,
                source = videoSrc,
                resolvedUri = resolvedVideoUri,
                setHls = { hls = it },
            ).let { if (it is KMResult.Failure) return it }
        }

        if (playWhenReady) {
            resumeWebAudioMedia(audio)
            audio.play()
            if (videoEnabled) media.play()
        }
        return KMResult.Success(Unit)
    }

    private fun configureSingleMediaElement() {
        removeListeners(media, listeners)
        media.preload = "metadata"
        listen(media, listeners, "loadstart") {
            mutableState.update { it.copy(mediaStatus = KMMediaStatus.Opening, isBuffering = true, error = null) }
        }
        listen(media, listeners, "loadedmetadata") {
            pendingSeekSeconds?.let { seconds ->
                if (media.seekable.isNotEmpty() || media.duration.isFinite()) media.currentTime = seconds
                pendingSeekSeconds = null
            }
            refreshState()
        }
        listen(media, listeners, "canplay") {
            refreshState()
            mutableState.update { it.copy(mediaStatus = KMMediaStatus.Ready, isBuffering = false) }
            mutableEvents.tryEmit(KMPlayerEvent.MediaLoaded)
        }
        listen(media, listeners, "waiting") { mutableState.update { it.copy(isBuffering = true) } }
        listen(media, listeners, "playing") {
            mutableState.update { it.copy(mediaStatus = KMMediaStatus.Ready, isBuffering = false, playWhenReady = true) }
        }
        listen(media, listeners, "pause") { if (!media.ended) mutableState.update { it.copy(playWhenReady = false) } }
        listen(media, listeners, "ended") {
            mutableState.update { it.copy(mediaStatus = KMMediaStatus.Ended, playWhenReady = false, isBuffering = false) }
            mutableEvents.tryEmit(KMPlayerEvent.MediaEnded)
        }
        listen(media, listeners, "durationchange") { refreshState() }
        listen(media, listeners, "progress") { refreshState() }
        listen(media, listeners, "timeupdate") { refreshState() }
        listen(media, listeners, "error") { emitElementError(media) }
    }

    private fun configureMergedAudioElement(audio: HTMLMediaElement) {
        audio.preload = "metadata"
        listen(audio, audioListeners, "loadstart") {
            audioBuffering = true
            mutableState.update { it.copy(mediaStatus = KMMediaStatus.Opening, isBuffering = true, error = null) }
        }
        listen(audio, audioListeners, "loadedmetadata") { refreshState() }
        listen(audio, audioListeners, "canplay") {
            audioBuffering = false
            refreshState()
            mutableState.update { it.copy(mediaStatus = KMMediaStatus.Ready, isBuffering = videoEnabled && videoBuffering) }
            mutableEvents.tryEmit(KMPlayerEvent.MediaLoaded)
        }
        listen(audio, audioListeners, "waiting") {
            audioBuffering = true
            if (videoEnabled && !media.paused) media.pause()
            mutableState.update { it.copy(isBuffering = true) }
        }
        listen(audio, audioListeners, "playing") {
            audioBuffering = false
            if (videoEnabled) {
                syncVideoClock(audio.currentTime, force = false)
                if (media.paused && !media.ended) media.play()
            }
            mutableState.update {
                it.copy(mediaStatus = KMMediaStatus.Ready, isBuffering = videoEnabled && videoBuffering, playWhenReady = true)
            }
        }
        listen(audio, audioListeners, "pause") {
            if (videoEnabled && !media.paused) media.pause()
            if (!audio.ended) mutableState.update { it.copy(playWhenReady = false) }
        }
        listen(audio, audioListeners, "ended") {
            media.pause()
            audioBuffering = false
            videoBuffering = false
            mutableState.update { it.copy(mediaStatus = KMMediaStatus.Ended, playWhenReady = false, isBuffering = false) }
            mutableEvents.tryEmit(KMPlayerEvent.MediaEnded)
        }
        listen(audio, audioListeners, "durationchange") { refreshState() }
        listen(audio, audioListeners, "progress") { refreshState() }
        listen(audio, audioListeners, "timeupdate") {
            if (videoEnabled && mutableState.value.playWhenReady && !audio.paused) {
                syncVideoClock(audio.currentTime, force = false)
            }
            refreshState()
        }
        listen(audio, audioListeners, "error") { emitElementError(audio) }
    }

    private fun configureMergedVideoElement() {
        media.preload = "metadata"
        listen(media, listeners, "loadedmetadata") {
            pendingVideoSeekSeconds?.let { seconds ->
                if (media.seekable.isNotEmpty() || media.duration.isFinite()) media.currentTime = seconds
                pendingVideoSeekSeconds = null
            }
            refreshState()
        }
        listen(media, listeners, "canplay") {
            videoBuffering = false
            val audio = audioMedia
            if (audio != null && mutableState.value.playWhenReady && !audio.paused && media.paused && !media.ended) {
                syncVideoClock(audio.currentTime, force = false)
                media.play()
            }
            mutableState.update { it.copy(isBuffering = audioBuffering) }
            refreshState()
        }
        listen(media, listeners, "waiting") {
            videoBuffering = true
            mutableState.update { it.copy(isBuffering = true) }
        }
        listen(media, listeners, "playing") {
            videoBuffering = false
            mutableState.update { it.copy(isBuffering = audioBuffering) }
        }
        listen(media, listeners, "error") { emitElementError(media) }
    }

    private fun syncVideoClock(audioSeconds: Double, force: Boolean) {
        if (!videoEnabled || !audioSeconds.isFinite()) return
        val videoDuration = media.duration
        val target = if (videoDuration.isFinite() && videoDuration > 0.0) {
            audioSeconds.coerceIn(0.0, videoDuration)
        } else {
            audioSeconds.coerceAtLeast(0.0)
        }
        if (force || abs(media.currentTime - target) > 0.25) {
            if (media.seekable.isNotEmpty() || videoDuration.isFinite()) {
                media.currentTime = target
            }
        }
    }

    private fun emitElementError(element: HTMLMediaElement) {
        val mediaError = element.error
        val error = KMPlayerError(
            code = "html-media-${mediaError?.code ?: 0}",
            message = "Browser media playback failed (media error ${mediaError?.code ?: 0})",
        )
        mutableState.update { it.copy(mediaStatus = KMMediaStatus.Error, isBuffering = false, error = error) }
        mutableEvents.tryEmit(KMPlayerEvent.PlaybackError(error))
    }

    private fun loadIntoSingleMedia(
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
                audioInfo = null,
                error = null,
            )
        }
        attachSourceToElement(
            element = media,
            source = source,
            resolvedUri = resolvedUri,
            setHls = { hls = it },
        ).let { if (it is KMResult.Failure) return it }
        if (playWhenReady) {
            resumeWebAudioMedia(media)
            media.play()
        }
        return KMResult.Success(Unit)
    }

    private fun attachSourceToElement(
        element: HTMLMediaElement,
        source: KMMediaSource,
        resolvedUri: String,
        setHls: (HlsJs?) -> Unit,
    ): KMResult<Unit> {
        val headers = source.headers.toMap()
        if (source.isHls && (headers.isNotEmpty() || !nativeHlsSupported(element))) {
            val controller = createHlsJs(headers)
                ?: return fail(
                    if (headers.isNotEmpty()) "headers-unsupported" else "hls-unavailable",
                    if (headers.isNotEmpty()) {
                        "Custom HTTP headers for HLS require MediaSource/hls.js support in this browser"
                    } else {
                        "This browser has neither native HLS nor MediaSource support for hls.js"
                    },
                )
            setHls(controller)
            controller.attachMedia(element)
            controller.loadSource(resolvedUri)
        } else {
            element.src = resolvedUri
            element.load()
        }
        return KMResult.Success(Unit)
    }

    private fun nativeHlsSupported(element: HTMLMediaElement = media): Boolean =
        element.canPlayType("application/vnd.apple.mpegurl") != CanPlayTypeResult.EMPTY ||
            element.canPlayType("application/x-mpegURL") != CanPlayTypeResult.EMPTY

    private fun refreshState() {
        if (closed) return
        val audio = masterAudio
        val duration = audio.duration.takeIf { it.isFinite() && it >= 0.0 }
        val video = if (videoEnabled) media as? HTMLVideoElement else null
        val currentSeconds = audio.currentTime.coerceAtLeast(0.0)
        // The end must belong to a range containing the playhead: a range at
        // another seek position is not buffered playback from here.
        var bufferedEnd: Double? = null
        val bufferedRanges = audio.buffered
        val bufferedCount = bufferedRanges.length
        for (index in 0 until bufferedCount) {
            val start = bufferedRanges.start(index)
            val end = bufferedRanges.end(index)
            if (start <= currentSeconds + 0.1 && end >= currentSeconds) {
                bufferedEnd = end
                break
            }
        }
        if (webAudioElement !== audio) {
            requestedVolume = audio.volume * 100.0
            muted = audio.muted
        }
        val durationMs = duration?.let { seconds -> (seconds * 1000.0).roundToLong() }
        val activeHls = if (isMergedMode) audioHls else hls
        val hlsStats = activeHls?.currentStats()
        val audioSrc = currentSource?.let { if (it.isMerged) it.mergedAudio else it }
        val mime = audioSrc?.mimeType?.takeUnless(::isManifestMimeType)
        val codec = normalizeAudioCodecName(mime, hlsStats?.codec, audioSrc?.uri)
        val hlsBitrate = hlsStats?.bitrateBps
        val resolvedBitrate = when {
            hlsBitrate != null -> KMResolvedBitrate(hlsBitrate, estimated = false)
            else -> KMResolvedBitrate(estimateBitrateFromSizeBps(currentAudioByteLength, durationMs), estimated = true)
        }
        val bitrateBps = resolvedBitrate.bitrateBps
        val estimated = resolvedBitrate.estimated
        val audioInfo = if (bitrateBps != null || codec != null || mime != null) {
            KMAudioStreamInfo(
                bitrateBps = bitrateBps,
                bitrateEstimated = bitrateBps != null && estimated,
                codec = codec,
                mimeType = mime,
            )
        } else {
            null
        }
        val bandwidth = hlsStats?.bandwidthEstimateBps
        mutableState.update {
            it.copy(
                position = (audio.currentTime.coerceAtLeast(0.0) * 1000.0).roundToLong().milliseconds,
                bufferedPosition = bufferedEnd?.let { seconds ->
                    (seconds * 1000.0).roundToLong().milliseconds
                },
                duration = durationMs?.milliseconds,
                volume = requestedVolume,
                muted = muted,
                speed = audio.playbackRate,
                seekable = audio.seekable.isNotEmpty(),
                videoWidth = video?.videoWidth?.takeIf { width -> width > 0 },
                videoHeight = video?.videoHeight?.takeIf { height -> height > 0 },
                isLive = audio.duration.isInfinite(),
                audioInfo = audioInfo ?: it.audioInfo,
                estimatedBandwidthBps = bandwidth ?: it.estimatedBandwidthBps,
            )
        }
    }

    private fun listen(
        element: HTMLMediaElement,
        bucket: MutableList<Pair<String, (Event) -> Unit>>,
        type: String,
        block: (Event) -> Unit,
    ) {
        val listener: (Event) -> Unit = { event -> block(event) }
        element.addEventListener(type, listener)
        bucket += type to listener
    }

    private fun removeListeners(
        element: HTMLMediaElement,
        bucket: MutableList<Pair<String, (Event) -> Unit>>,
    ) {
        bucket.forEach { (first, second) -> element.removeEventListener(first, second) }
        bucket.clear()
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

private fun TimeRanges.isNotEmpty(): Boolean = length >= 1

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
