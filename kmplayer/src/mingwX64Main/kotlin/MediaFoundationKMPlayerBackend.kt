@file:OptIn(ExperimentalForeignApi::class)

package dev.brahmkshatriya.kmplayer.internal

import cnames.structs.kmplayer_mf_player
import dev.brahmkshatriya.kmplayer.KMBackendKind
import dev.brahmkshatriya.kmplayer.KMByteReader
import dev.brahmkshatriya.kmplayer.KMByteStream
import dev.brahmkshatriya.kmplayer.KMAudioAnalyzer
import dev.brahmkshatriya.kmplayer.KMAudioAnalyzerConfig
import dev.brahmkshatriya.kmplayer.KMMediaSource
import dev.brahmkshatriya.kmplayer.KMMediaStatus
import dev.brahmkshatriya.kmplayer.KMPlayerCapabilities
import dev.brahmkshatriya.kmplayer.KMPlayerConfig
import dev.brahmkshatriya.kmplayer.KMPlayerError
import dev.brahmkshatriya.kmplayer.KMPlayerEvent
import dev.brahmkshatriya.kmplayer.KM_PLAYER_MAX_VOLUME
import dev.brahmkshatriya.kmplayer.KMPlayerState
import dev.brahmkshatriya.kmplayer.KMResult
import dev.brahmkshatriya.kmplayer.KMVideoScale
import dev.brahmkshatriya.kmplayer.mediafoundation.KMPLAYER_MF_EVENT_BUFFERING_ENDED
import dev.brahmkshatriya.kmplayer.mediafoundation.KMPLAYER_MF_EVENT_BUFFERING_STARTED
import dev.brahmkshatriya.kmplayer.mediafoundation.KMPLAYER_MF_EVENT_ENDED
import dev.brahmkshatriya.kmplayer.mediafoundation.KMPLAYER_MF_EVENT_ERROR
import dev.brahmkshatriya.kmplayer.mediafoundation.KMPLAYER_MF_EVENT_NONE
import dev.brahmkshatriya.kmplayer.mediafoundation.KMPLAYER_MF_EVENT_READY
import dev.brahmkshatriya.kmplayer.mediafoundation.kmplayer_mf_player_create
import dev.brahmkshatriya.kmplayer.mediafoundation.kmplayer_mf_player_destroy
import dev.brahmkshatriya.kmplayer.mediafoundation.kmplayer_mf_player_duration_ms
import dev.brahmkshatriya.kmplayer.mediafoundation.kmplayer_mf_player_buffered_end_ms
import dev.brahmkshatriya.kmplayer.mediafoundation.kmplayer_mf_player_engine
import dev.brahmkshatriya.kmplayer.mediafoundation.kmplayer_mf_player_has_hls
import dev.brahmkshatriya.kmplayer.mediafoundation.kmplayer_mf_player_is_live
import dev.brahmkshatriya.kmplayer.mediafoundation.kmplayer_mf_player_is_seekable
import dev.brahmkshatriya.kmplayer.mediafoundation.kmplayer_mf_player_load
import dev.brahmkshatriya.kmplayer.mediafoundation.kmplayer_mf_player_load_raw
import dev.brahmkshatriya.kmplayer.mediafoundation.kmplayer_mf_player_load_with_headers
import dev.brahmkshatriya.kmplayer.mediafoundation.kmplayer_mf_player_pause
import dev.brahmkshatriya.kmplayer.mediafoundation.kmplayer_mf_player_play
import dev.brahmkshatriya.kmplayer.mediafoundation.kmplayer_mf_player_poll_event
import dev.brahmkshatriya.kmplayer.mediafoundation.kmplayer_mf_player_set_audio_analysis
import dev.brahmkshatriya.kmplayer.mediafoundation.kmplayer_mf_player_copy_audio_samples
import dev.brahmkshatriya.kmplayer.mediafoundation.kmplayer_mf_player_position_ms
import dev.brahmkshatriya.kmplayer.mediafoundation.kmplayer_mf_player_render_bgra
import dev.brahmkshatriya.kmplayer.mediafoundation.kmplayer_mf_player_seek_ms
import dev.brahmkshatriya.kmplayer.mediafoundation.kmplayer_mf_player_set_muted
import dev.brahmkshatriya.kmplayer.mediafoundation.kmplayer_mf_player_set_speed
import dev.brahmkshatriya.kmplayer.mediafoundation.kmplayer_mf_player_set_volume
import dev.brahmkshatriya.kmplayer.mediafoundation.kmplayer_mf_player_stop
import dev.brahmkshatriya.kmplayer.mediafoundation.kmplayer_mf_player_video_height
import dev.brahmkshatriya.kmplayer.mediafoundation.kmplayer_mf_player_video_width
import dev.brahmkshatriya.kmplayer.mediafoundation.kmplayer_mf_raw_callbacks
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.convert
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.set
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import platform.posix.memcpy
import kotlin.concurrent.Volatile
import kotlin.math.abs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

internal class MediaFoundationKMPlayerBackend(
    private var handle: CPointer<kmplayer_mf_player>,
    hls: Boolean,
    private val videoAllowed: Boolean,
    initialVideoEnabled: Boolean,
) : KMPlayerBackend {
    private val mutableState = MutableStateFlow(KMPlayerState())
    private val mutableEvents = MutableSharedFlow<KMPlayerEvent>(extraBufferCapacity = 16)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Mutex()
    private var audioHandle: CPointer<kmplayer_mf_player>? = null
    @Volatile private var closed = false
    private var videoEnabled: Boolean = initialVideoEnabled
    private var currentSource: KMMediaSource? = null
    private var pendingSeekMs: Long? = null
    private var resumeAfterReconfigure: Boolean = false
    private var audioReady: Boolean = false
    private var videoReady: Boolean = false
    private var audioBuffering: Boolean = false
    private var videoBuffering: Boolean = false
    private var analyzer: KMPcmSpectrumAnalyzer? = null
    private var analyzerPollIntervalMs: Long = 16L

    private val isMergedMode: Boolean get() = audioHandle != null
    private val masterHandle: CPointer<kmplayer_mf_player> get() = audioHandle ?: handle

    override fun createAudioAnalyzer(config: KMAudioAnalyzerConfig): KMResult<KMAudioAnalyzer> = withNativeLock {
        if (closed) return@withNativeLock failure("released", "KMPlayer has been released")
        if (analyzer != null) return@withNativeLock failure("audio-analyzer-active", "Close the existing analyzer first")
        if (kmplayer_mf_player_set_audio_analysis(masterHandle, 1) == 0) {
            return@withNativeLock failure("audio-analysis-unavailable", "Media Foundation could not install an audio sample tap")
        }
        val created = KMPcmSpectrumAnalyzer(config) {
            if (!closed) {
                withNativeLock {
                    if (!closed) {
                        kmplayer_mf_player_set_audio_analysis(handle, 0)
                        audioHandle?.let { kmplayer_mf_player_set_audio_analysis(it, 0) }
                    }
                    analyzer = null
                }
            }
        }
        analyzerPollIntervalMs = (1000L / config.updateRateHz).coerceIn(4L, 16L)
        analyzer = created
        KMResult.Success(created)
    }

    override val state: StateFlow<KMPlayerState> = mutableState.asStateFlow()
    override val events: SharedFlow<KMPlayerEvent> = mutableEvents.asSharedFlow()
    override val capabilities: KMPlayerCapabilities = KMPlayerCapabilities(
        backend = KMBackendKind.MediaFoundation,
        video = videoAllowed,
        hls = hls,
        nativeVideoSurface = videoAllowed,
    )

    override fun livePosition(): Duration = withNativeLock {
        if (closed) return@withNativeLock mutableState.value.position
        val liveMs = kmplayer_mf_player_position_ms(masterHandle)
        if (liveMs >= 0L) liveMs.milliseconds else mutableState.value.position
    }

    internal val engineHandle: ULong?
        get() = withNativeLock { if (closed) null else kmplayer_mf_player_engine(handle).takeIf { it != 0UL } }

    internal fun renderBgra(
        pixels: COpaquePointer,
        width: Int,
        height: Int,
        stride: Int,
        scale: KMVideoScale,
    ): Boolean = withNativeLock {
        if (closed) false else kmplayer_mf_player_render_bgra(
            handle,
            pixels,
            width,
            height,
            stride,
            scale.ordinal,
        ) != 0
    }

    private val pollingJob: Job = scope.launch {
        var progressTick = 0
        var syncTick = 0
        while (isActive && !closed) {
            val pollDelayMs = lock.withLock {
                if (closed) return@withLock 100L
                val activePollMs = if (analyzer != null) analyzerPollIntervalMs else 100L
                val refreshCadence = (100L / activePollMs).toInt().coerceAtLeast(1)
                val shouldRefresh = analyzer == null || progressTick++ % refreshCadence == 0
                val shouldSync = shouldRefresh && syncTick++ % 5 == 0
                pollOnceLocked(shouldRefresh = shouldRefresh, shouldSync = shouldSync)
                activePollMs
            }
            if (closed) break
            delay(pollDelayMs.milliseconds)
        }
    }

    private fun pollOnceLocked(shouldRefresh: Boolean, shouldSync: Boolean) {
        val mergedAudio = audioHandle
        if (mergedAudio != null) {
            pollMergedAudioEvents(mergedAudio)
            if (videoEnabled) pollMergedVideoEvents(handle, mergedAudio)
            captureAudio(mergedAudio)
            if (shouldRefresh) {
                refreshMergedProgress(mergedAudio, handle)
                if (shouldSync && videoEnabled && audioReady && videoReady && mutableState.value.playWhenReady) {
                    syncMergedVideo(mergedAudio, handle)
                }
            }
        } else {
            pollEvents()
            captureAudio(handle)
            if (shouldRefresh) refreshProgress()
        }
    }

    private fun captureAudio(target: CPointer<kmplayer_mf_player>) {
        val active = analyzer ?: return
        val samples = FloatArray(8192)
        val received = memScoped {
            val rate = alloc<IntVar>()
            val count = samples.usePinned { pinned ->
                kmplayer_mf_player_copy_audio_samples(target, pinned.addressOf(0), samples.size, rate.ptr)
            }
            count to rate.value
        }
        if (received.first > 0 && received.second > 0) {
            active.offerOwned(samples.copyOf(received.first), received.second)
        }
    }

    override suspend fun load(source: KMMediaSource, playWhenReady: Boolean): KMResult<Unit> = lock.withLock {
        if (closed) return@withLock failure("released", "KMPlayer has been released")
        val previous = mutableState.value

        if (source.isMerged) {
            val audioSrc = requireNotNull(source.mergedAudio)
            val videoSrc = requireNotNull(source.mergedVideo)

            val nextAudio = createMediaFoundationHandle(audioOnly = true)
                ?: return@withLock failure("media-foundation-create", "Unable to create companion audio IMFMediaEngine for merged playback")

            kmplayer_mf_player_set_volume(nextAudio, previous.volume / 100.0)
            kmplayer_mf_player_set_muted(nextAudio, if (previous.muted) 1 else 0)
            kmplayer_mf_player_set_speed(nextAudio, previous.speed)
            if (analyzer != null && kmplayer_mf_player_set_audio_analysis(nextAudio, 1) == 0) {
                kmplayer_mf_player_destroy(nextAudio)
                return@withLock failure("audio-analysis-unavailable", "Media Foundation could not install an audio sample tap")
            }

            if (loadSingleNative(nextAudio, audioSrc, playWhenReady = false) == 0) {
                kmplayer_mf_player_destroy(nextAudio)
                return@withLock failure("media-foundation-load", "Media Foundation rejected the merged audio source")
            }

            val nextVideo = createMediaFoundationHandle(audioOnly = !videoEnabled)
            if (nextVideo == null) {
                kmplayer_mf_player_destroy(nextAudio)
                return@withLock failure("media-foundation-create", "Unable to create video IMFMediaEngine for merged playback")
            }

            kmplayer_mf_player_set_muted(nextVideo, 1)
            kmplayer_mf_player_set_volume(nextVideo, 0.0)
            kmplayer_mf_player_set_speed(nextVideo, previous.speed)
            if (videoEnabled && loadSingleNative(nextVideo, videoSrc, playWhenReady = false) == 0) {
                kmplayer_mf_player_destroy(nextVideo)
                kmplayer_mf_player_destroy(nextAudio)
                return@withLock failure("media-foundation-load", "Media Foundation rejected the merged video source")
            }

            val oldHandle = handle
            val oldAudio = audioHandle
            handle = nextVideo
            audioHandle = nextAudio
            oldAudio?.let(::kmplayer_mf_player_destroy)
            kmplayer_mf_player_destroy(oldHandle)

            analyzer?.reset()
            currentSource = source
            audioReady = false
            videoReady = !videoEnabled
            audioBuffering = true
            videoBuffering = videoEnabled
            pendingSeekMs = null
            resumeAfterReconfigure = false
            mutableState.value = KMPlayerState(
                mediaStatus = KMMediaStatus.Opening,
                playWhenReady = playWhenReady,
                isBuffering = true,
                volume = previous.volume,
                muted = previous.muted,
                speed = previous.speed,
                uri = source.uri,
            )
            return@withLock KMResult.Success(Unit)
        }

        val nextHandle = createMediaFoundationHandle(audioOnly = !videoEnabled)
            ?: return@withLock failure("media-foundation-create", "Unable to create IMFMediaEngine for media playback")

        kmplayer_mf_player_set_volume(nextHandle, previous.volume / 100.0)
        kmplayer_mf_player_set_muted(nextHandle, if (previous.muted) 1 else 0)
        kmplayer_mf_player_set_speed(nextHandle, previous.speed)
        if (analyzer != null && kmplayer_mf_player_set_audio_analysis(nextHandle, 1) == 0) {
            kmplayer_mf_player_destroy(nextHandle)
            return@withLock failure("audio-analysis-unavailable", "Media Foundation could not install an audio sample tap")
        }

        val ok = loadSingleNative(nextHandle, source, playWhenReady)
        if (ok == 0) {
            kmplayer_mf_player_destroy(nextHandle)
            return@withLock failure("media-foundation-load", "Media Foundation rejected the media source")
        }

        val oldHandle = handle
        val oldAudio = audioHandle
        handle = nextHandle
        audioHandle = null
        oldAudio?.let(::kmplayer_mf_player_destroy)
        kmplayer_mf_player_destroy(oldHandle)

        analyzer?.reset()
        currentSource = source
        audioReady = false
        videoReady = false
        audioBuffering = true
        videoBuffering = false
        pendingSeekMs = null
        resumeAfterReconfigure = false
        mutableState.value = KMPlayerState(
            mediaStatus = KMMediaStatus.Opening,
            playWhenReady = playWhenReady,
            isBuffering = true,
            volume = previous.volume,
            muted = previous.muted,
            speed = previous.speed,
            uri = source.uri,
        )
        KMResult.Success(Unit)
    }

    private fun loadSingleNative(
        target: CPointer<kmplayer_mf_player>,
        source: KMMediaSource,
        playWhenReady: Boolean,
    ): Int = memScoped {
        val readyFlag = if (playWhenReady) 1 else 0
        val rawStream = source.rawStream
        if (rawStream != null) {
            val ref = StableRef.create(NativeMfRawBridge(rawStream))
            val cb = alloc<kmplayer_mf_raw_callbacks>()
            cb.content_length = rawStream.contentLength ?: -1L
            cb.seekable = if (rawStream.seekable) 1 else 0
            cb.open = staticCFunction(::mfRawOpenCallback)
            cb.read = staticCFunction(::mfRawReadCallback)
            cb.close_reader = staticCFunction(::mfRawCloseReaderCallback)
            cb.destroy = staticCFunction(::mfRawDestroyCallback)
            cb.user_data = ref.asCPointer()
            val mimePtr = source.mimeType?.cstr?.getPointer(this)
            val loaded = kmplayer_mf_player_load_raw(target, mimePtr, cb.ptr, readyFlag)
            if (loaded == 0) {
                ref.dispose()
            }
            return@memScoped loaded
        }
        val headers = source.headers
        if (headers.isEmpty()) {
            kmplayer_mf_player_load(target, source.uri.cstr.ptr, readyFlag)
        } else {
            val entries = headers.entries.toList()
            val names = allocArray<CPointerVar<ByteVar>>(entries.size)
            val values = allocArray<CPointerVar<ByteVar>>(entries.size)
            entries.forEachIndexed { index, entry ->
                names[index] = entry.key.cstr.ptr
                values[index] = entry.value.cstr.ptr
            }
            kmplayer_mf_player_load_with_headers(target, source.uri.cstr.ptr, names, values, entries.size, readyFlag)
        }
    }

    override fun play(): KMResult<Unit> = nativeAction("media-foundation-play") {
        val res = kmplayer_mf_player_play(masterHandle)
        if (res != 0) {
            if (isMergedMode && videoEnabled && videoReady) {
                kmplayer_mf_player_seek_ms(handle, kmplayer_mf_player_position_ms(masterHandle).coerceAtLeast(0L))
                kmplayer_mf_player_play(handle)
            }
            mutableState.update {
                val nextStatus = if (it.mediaStatus == KMMediaStatus.Ended) KMMediaStatus.Ready else it.mediaStatus
                it.copy(mediaStatus = nextStatus, playWhenReady = true)
            }
        }
        res
    }

    override fun pause(): KMResult<Unit> = nativeAction("media-foundation-pause") {
        if (isMergedMode) kmplayer_mf_player_pause(handle)
        val res = kmplayer_mf_player_pause(masterHandle)
        if (res != 0) mutableState.update { it.copy(playWhenReady = false, isBuffering = false) }
        res
    }

    override fun stop(): KMResult<Unit> = nativeAction("media-foundation-stop") {
        analyzer?.reset()
        pendingSeekMs = null
        resumeAfterReconfigure = false
        if (isMergedMode) kmplayer_mf_player_stop(handle)
        val res = kmplayer_mf_player_stop(masterHandle)
        if (res != 0) {
            mutableState.update {
                it.copy(
                    mediaStatus = KMMediaStatus.Idle,
                    playWhenReady = false,
                    isBuffering = false,
                    position = Duration.ZERO,
                )
            }
        }
        res
    }

    override fun seekTo(position: Duration): KMResult<Unit> = nativeAction("media-foundation-seek") {
        analyzer?.reset()
        val ms = position.inWholeMilliseconds.coerceAtLeast(0L)
        val res = kmplayer_mf_player_seek_ms(masterHandle, ms)
        if (res != 0) {
            if (isMergedMode && videoEnabled && videoReady) {
                kmplayer_mf_player_seek_ms(handle, ms)
            }
            mutableState.update {
                val nextStatus = if (it.mediaStatus == KMMediaStatus.Ended) KMMediaStatus.Ready else it.mediaStatus
                it.copy(mediaStatus = nextStatus, position = ms.milliseconds)
            }
        }
        res
    }

    override fun setVolume(volume: Double): KMResult<Unit> {
        if (!volume.isFinite() || volume !in 0.0..KM_PLAYER_MAX_VOLUME) {
            return failure("invalid-volume", "volume must be between 0 and ${KM_PLAYER_MAX_VOLUME.toInt()}")
        }
        return nativeAction("media-foundation-volume") {
            val res = kmplayer_mf_player_set_volume(masterHandle, volume / 100.0)
            if (res != 0) mutableState.update { it.copy(volume = volume) }
            res
        }
    }

    override fun setMuted(muted: Boolean): KMResult<Unit> = nativeAction("media-foundation-mute") {
        val res = kmplayer_mf_player_set_muted(masterHandle, if (muted) 1 else 0)
        if (res != 0) mutableState.update { it.copy(muted = muted) }
        res
    }

    override fun setSpeed(speed: Double): KMResult<Unit> {
        if (!speed.isFinite() || speed <= 0.0) {
            return failure("invalid-speed", "speed must be a positive finite value")
        }
        return nativeAction("media-foundation-speed") {
            val res = kmplayer_mf_player_set_speed(masterHandle, speed)
            if (res != 0) {
                if (isMergedMode && videoEnabled && videoReady) {
                    kmplayer_mf_player_set_speed(handle, speed)
                }
                mutableState.update { it.copy(speed = speed) }
            }
            res
        }
    }

    override fun setVideoEnabled(enabled: Boolean): KMResult<Unit> = withNativeLock {
        if (closed) return@withNativeLock failure("released", "KMPlayer has been released")
        if (enabled && !videoAllowed) return@withNativeLock failure("video-disabled", "Video is disabled for this player.")
        if (videoEnabled == enabled) return@withNativeLock KMResult.Success(Unit)

        val previous = handle
        val snapshot = mutableState.value
        val newHandle = createMediaFoundationHandle(audioOnly = !enabled)
            ?: return@withNativeLock failure("media-foundation-video-mode", "Unable to recreate Media Foundation player for video mode change")

        if (isMergedMode) {
            val videoSrc = currentSource?.mergedVideo
            kmplayer_mf_player_set_muted(newHandle, 1)
            kmplayer_mf_player_set_volume(newHandle, 0.0)
            kmplayer_mf_player_set_speed(newHandle, snapshot.speed)
            if (enabled && videoSrc != null && loadSingleNative(newHandle, videoSrc, playWhenReady = false) == 0) {
                kmplayer_mf_player_destroy(newHandle)
                return@withNativeLock failure("media-foundation-video-mode", "Media Foundation rejected the merged video source")
            }
            videoEnabled = enabled
            handle = newHandle
            videoReady = !enabled
            videoBuffering = enabled
            if (!enabled || videoSrc == null) {
                mutableState.update { it.copy(videoWidth = null, videoHeight = null, isBuffering = audioBuffering) }
            }
            kmplayer_mf_player_destroy(previous)
            return@withNativeLock KMResult.Success(Unit)
        }

        if (analyzer != null && kmplayer_mf_player_set_audio_analysis(newHandle, 1) == 0) {
            kmplayer_mf_player_destroy(newHandle)
            return@withNativeLock failure("audio-analysis-unavailable", "Unable to restore audio analysis after switching video mode")
        }

        kmplayer_mf_player_set_volume(newHandle, snapshot.volume / 100.0)
        kmplayer_mf_player_set_muted(newHandle, if (snapshot.muted) 1 else 0)
        kmplayer_mf_player_set_speed(newHandle, snapshot.speed)

        val src = currentSource
        if (src != null) {
            if (loadSingleNative(newHandle, src, playWhenReady = false) == 0) {
                kmplayer_mf_player_destroy(newHandle)
                return@withNativeLock failure("media-foundation-video-mode", "Media Foundation rejected the media source while switching video mode")
            }
            pendingSeekMs = snapshot.position.inWholeMilliseconds.coerceAtLeast(0L)
            resumeAfterReconfigure = snapshot.playWhenReady
            mutableState.update { it.copy(isBuffering = true, videoWidth = null, videoHeight = null) }
        }
        analyzer?.reset()
        videoEnabled = enabled
        handle = newHandle
        kmplayer_mf_player_destroy(previous)
        KMResult.Success(Unit)
    }

    override fun close() {
        var alreadyClosed = false
        val activeAnalyzer = withNativeLock {
            if (closed) {
                alreadyClosed = true
                null
            } else {
                closed = true
                val currentAnalyzer = analyzer
                analyzer = null
                currentAnalyzer
            }
        }
        if (alreadyClosed) return
        activeAnalyzer?.close()
        pollingJob.cancel()
        mutableState.update {
            it.copy(mediaStatus = KMMediaStatus.Released, playWhenReady = false, isBuffering = false)
        }
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                activeAnalyzer?.awaitClosed()
                pollingJob.join()
                scope.cancel()
            } finally {
                lock.withLock {
                    audioHandle?.let { kmplayer_mf_player_destroy(it) }
                    audioHandle = null
                    kmplayer_mf_player_destroy(handle)
                }
            }
        }
    }

    private inline fun <T> withNativeLock(crossinline block: () -> T): T = runBlocking {
        lock.withLock { block() }
    }

    private inline fun nativeAction(code: String, crossinline block: () -> Int): KMResult<Unit> =
        withNativeLock {
            if (closed) failure("released", "KMPlayer has been released")
            else if (block() != 0) KMResult.Success(Unit)
            else failure(code, "Media Foundation operation failed")
        }

    private fun refreshProgress(
        mediaStatus: KMMediaStatus? = null,
        isBuffering: Boolean? = null,
        clearError: Boolean = false,
    ) {
        if (mediaStatus == null && mutableState.value.mediaStatus !in setOf(KMMediaStatus.Ready, KMMediaStatus.Opening)) {
            return
        }
        val position = kmplayer_mf_player_position_ms(handle)
        val duration = kmplayer_mf_player_duration_ms(handle)
        val buffered = kmplayer_mf_player_buffered_end_ms(handle)
        val seekable = kmplayer_mf_player_is_seekable(handle) != 0
        val isLive = kmplayer_mf_player_is_live(handle) != 0
        val width = kmplayer_mf_player_video_width(handle)
        val height = kmplayer_mf_player_video_height(handle)
        mutableState.update {
            it.copy(
                mediaStatus = mediaStatus ?: it.mediaStatus,
                isBuffering = isBuffering ?: it.isBuffering,
                error = if (clearError) null else it.error,
                position = position.coerceAtLeast(0L).milliseconds,
                bufferedPosition = buffered.takeIf { value -> value >= 0L }?.milliseconds,
                duration = duration.takeIf { value -> value >= 0L }?.milliseconds,
                seekable = seekable,
                isLive = isLive,
                videoWidth = width.takeIf { value -> value > 0 },
                videoHeight = height.takeIf { value -> value > 0 },
            )
        }
    }

    private fun refreshMergedProgress(
        audio: CPointer<kmplayer_mf_player>,
        video: CPointer<kmplayer_mf_player>,
        mediaStatus: KMMediaStatus? = null,
        isBuffering: Boolean? = null,
        clearError: Boolean = false,
    ) {
        if (mediaStatus == null && mutableState.value.mediaStatus !in setOf(KMMediaStatus.Ready, KMMediaStatus.Opening)) {
            return
        }
        val position = kmplayer_mf_player_position_ms(audio)
        val audioDur = kmplayer_mf_player_duration_ms(audio).takeIf { it >= 0L }
        val videoDur = if (videoEnabled && videoReady) kmplayer_mf_player_duration_ms(video).takeIf { it >= 0L } else null
        val duration = listOfNotNull(audioDur, videoDur).maxOrNull()
        val buffered = kmplayer_mf_player_buffered_end_ms(audio)
        val seekable = kmplayer_mf_player_is_seekable(audio) != 0
        val isLive = kmplayer_mf_player_is_live(audio) != 0
        val width = if (videoEnabled) kmplayer_mf_player_video_width(video) else 0
        val height = if (videoEnabled) kmplayer_mf_player_video_height(video) else 0
        mutableState.update {
            it.copy(
                mediaStatus = mediaStatus ?: it.mediaStatus,
                isBuffering = isBuffering ?: it.isBuffering,
                error = if (clearError) null else it.error,
                position = position.coerceAtLeast(0L).milliseconds,
                bufferedPosition = buffered.takeIf { value -> value >= 0L }?.milliseconds,
                duration = duration?.milliseconds,
                seekable = seekable,
                isLive = isLive,
                videoWidth = width.takeIf { value -> value > 0 },
                videoHeight = height.takeIf { value -> value > 0 },
            )
        }
    }

    private fun syncMergedVideo(audio: CPointer<kmplayer_mf_player>, video: CPointer<kmplayer_mf_player>) {
        val audioPos = kmplayer_mf_player_position_ms(audio)
        val videoPos = kmplayer_mf_player_position_ms(video)
        if (audioPos >= 0L && videoPos >= 0L && abs(videoPos - audioPos) > 200L) {
            val videoDur = kmplayer_mf_player_duration_ms(video)
            val target = if (videoDur > 0L) audioPos.coerceIn(0L, videoDur) else audioPos
            kmplayer_mf_player_seek_ms(video, target)
        }
    }

    private fun pollMergedAudioEvents(audio: CPointer<kmplayer_mf_player>) {
        repeat(16) {
            val message = ByteArray(1024)
            val event = message.usePinned { pinned ->
                kmplayer_mf_player_poll_event(audio, pinned.addressOf(0), message.size.toULong())
            }
            if (event == KMPLAYER_MF_EVENT_NONE.toInt()) return
            when (event) {
                KMPLAYER_MF_EVENT_READY.toInt() -> handleMergedAudioReady(audio)
                KMPLAYER_MF_EVENT_ENDED.toInt() -> {
                    if (mutableState.value.mediaStatus in setOf(KMMediaStatus.Idle, KMMediaStatus.Error, KMMediaStatus.Ended)) {
                        return@repeat
                    }
                    kmplayer_mf_player_pause(handle)
                    audioBuffering = false
                    videoBuffering = false
                    mutableState.update {
                        it.copy(
                            mediaStatus = KMMediaStatus.Ended,
                            playWhenReady = false,
                            isBuffering = false,
                            position = it.duration ?: it.position,
                        )
                    }
                    mutableEvents.tryEmit(KMPlayerEvent.MediaEnded)
                }
                KMPLAYER_MF_EVENT_ERROR.toInt() -> {
                    val text = message.usePinned { it.addressOf(0).toKString() }
                    val error = KMPlayerError("media-foundation", text.ifBlank { "Media Foundation playback failed" })
                    mutableState.update { it.copy(mediaStatus = KMMediaStatus.Error, isBuffering = false, error = error) }
                    mutableEvents.tryEmit(KMPlayerEvent.PlaybackError(error))
                }
                KMPLAYER_MF_EVENT_BUFFERING_STARTED.toInt() -> {
                    if (mutableState.value.mediaStatus in setOf(KMMediaStatus.Idle, KMMediaStatus.Error, KMMediaStatus.Ended)) {
                        return@repeat
                    }
                    audioBuffering = true
                    kmplayer_mf_player_pause(handle)
                    mutableState.update { it.copy(isBuffering = true) }
                }
                KMPLAYER_MF_EVENT_BUFFERING_ENDED.toInt() -> {
                    if (mutableState.value.mediaStatus in setOf(KMMediaStatus.Idle, KMMediaStatus.Error, KMMediaStatus.Ended)) {
                        return@repeat
                    }
                    audioBuffering = false
                    if (mutableState.value.playWhenReady && videoEnabled && videoReady) kmplayer_mf_player_play(handle)
                    refreshMergedProgress(
                        audio = audio,
                        video = handle,
                        isBuffering = videoEnabled && videoBuffering,
                    )
                }
            }
        }
    }

    private fun handleMergedAudioReady(audio: CPointer<kmplayer_mf_player>) {
        if (mutableState.value.mediaStatus in setOf(KMMediaStatus.Idle, KMMediaStatus.Error, KMMediaStatus.Ended)) {
            return
        }
        val first = !audioReady
        audioReady = true
        audioBuffering = false
        kmplayer_mf_player_set_speed(audio, mutableState.value.speed)
        if (mutableState.value.playWhenReady) {
            kmplayer_mf_player_play(audio)
            if (videoEnabled && videoReady) {
                kmplayer_mf_player_seek_ms(handle, kmplayer_mf_player_position_ms(audio).coerceAtLeast(0L))
                kmplayer_mf_player_play(handle)
            }
        }
        refreshMergedProgress(
            audio = audio,
            video = handle,
            mediaStatus = KMMediaStatus.Ready,
            isBuffering = videoEnabled && videoBuffering,
            clearError = true,
        )
        if (first) mutableEvents.tryEmit(KMPlayerEvent.MediaLoaded)
    }

    private fun pollMergedVideoEvents(video: CPointer<kmplayer_mf_player>, audio: CPointer<kmplayer_mf_player>) {
        repeat(16) {
            val message = ByteArray(1024)
            val event = message.usePinned { pinned ->
                kmplayer_mf_player_poll_event(video, pinned.addressOf(0), message.size.toULong())
            }
            if (event == KMPLAYER_MF_EVENT_NONE.toInt()) return
            when (event) {
                KMPLAYER_MF_EVENT_READY.toInt() -> {
                    videoReady = true
                    videoBuffering = false
                    kmplayer_mf_player_set_muted(video, 1)
                    kmplayer_mf_player_set_volume(video, 0.0)
                    kmplayer_mf_player_set_speed(video, mutableState.value.speed)
                    val target = if (audioReady) kmplayer_mf_player_position_ms(audio).coerceAtLeast(0L) else 0L
                    if (target > 0L) kmplayer_mf_player_seek_ms(video, target)
                    if (mutableState.value.playWhenReady && audioReady && !audioBuffering) {
                        kmplayer_mf_player_play(video)
                    } else {
                        kmplayer_mf_player_pause(video)
                    }
                    mutableState.update { it.copy(isBuffering = audioBuffering) }
                }
                KMPLAYER_MF_EVENT_ENDED.toInt() -> {
                    videoBuffering = false
                }
                KMPLAYER_MF_EVENT_ERROR.toInt() -> {
                    val text = message.usePinned { it.addressOf(0).toKString() }
                    val error = KMPlayerError("media-foundation", text.ifBlank { "Media Foundation video playback failed" })
                    mutableState.update { it.copy(mediaStatus = KMMediaStatus.Error, isBuffering = false, error = error) }
                    mutableEvents.tryEmit(KMPlayerEvent.PlaybackError(error))
                }
                KMPLAYER_MF_EVENT_BUFFERING_STARTED.toInt() -> {
                    videoBuffering = true
                    mutableState.update { it.copy(isBuffering = true) }
                }
                KMPLAYER_MF_EVENT_BUFFERING_ENDED.toInt() -> {
                    videoBuffering = false
                    mutableState.update { it.copy(isBuffering = audioBuffering) }
                }
            }
        }
    }

    private fun pollEvents() {
        repeat(16) {
            val message = ByteArray(1024)
            val event = message.usePinned { pinned ->
                kmplayer_mf_player_poll_event(handle, pinned.addressOf(0), message.size.toULong())
            }
            if (event == KMPLAYER_MF_EVENT_NONE.toInt()) return

            when (event) {
                KMPLAYER_MF_EVENT_READY.toInt() -> handleSingleReady()
                KMPLAYER_MF_EVENT_ENDED.toInt() -> handleSingleEnded()
                KMPLAYER_MF_EVENT_ERROR.toInt() -> {
                    val text = message.usePinned { it.addressOf(0).toKString() }
                    val error = KMPlayerError(
                        code = "media-foundation",
                        message = text.ifBlank { "Media Foundation playback failed" },
                    )
                    mutableState.update { it.copy(mediaStatus = KMMediaStatus.Error, isBuffering = false, error = error) }
                    mutableEvents.tryEmit(KMPlayerEvent.PlaybackError(error))
                }
                KMPLAYER_MF_EVENT_BUFFERING_STARTED.toInt() -> {
                    if (mutableState.value.mediaStatus !in setOf(KMMediaStatus.Idle, KMMediaStatus.Error, KMMediaStatus.Ended)) {
                        mutableState.update { it.copy(isBuffering = true) }
                    }
                }
                KMPLAYER_MF_EVENT_BUFFERING_ENDED.toInt() -> {
                    if (mutableState.value.mediaStatus !in setOf(KMMediaStatus.Idle, KMMediaStatus.Error, KMMediaStatus.Ended)) {
                        refreshProgress(isBuffering = false)
                    }
                }
            }
        }
    }

    private fun handleSingleReady() {
        if (mutableState.value.mediaStatus in setOf(KMMediaStatus.Idle, KMMediaStatus.Error, KMMediaStatus.Ended)) {
            return
        }
        val firstLoad = !audioReady
        audioReady = true
        pendingSeekMs?.let { value ->
            kmplayer_mf_player_seek_ms(handle, value)
            pendingSeekMs = null
        }
        if (resumeAfterReconfigure) {
            kmplayer_mf_player_play(handle)
            resumeAfterReconfigure = false
        }
        refreshProgress(
            mediaStatus = KMMediaStatus.Ready,
            isBuffering = false,
            clearError = true,
        )
        if (firstLoad) mutableEvents.tryEmit(KMPlayerEvent.MediaLoaded)
    }

    private fun handleSingleEnded() {
        if (mutableState.value.mediaStatus in setOf(KMMediaStatus.Idle, KMMediaStatus.Error, KMMediaStatus.Ended)) {
            return
        }
        mutableState.update {
            it.copy(
                mediaStatus = KMMediaStatus.Ended,
                playWhenReady = false,
                isBuffering = false,
                position = it.duration ?: it.position,
            )
        }
        mutableEvents.tryEmit(KMPlayerEvent.MediaEnded)
    }

    private fun failure(code: String, message: String): KMResult.Failure =
        KMResult.Failure(KMPlayerError(code, message))
}

internal class NativeMfRawBridge(
    private val stream: KMByteStream,
) {
    fun openReader(offset: Long, length: Long): NativeMfRawReader? = try {
        val reader = runBlocking { stream.open(offset = offset, length = length.takeIf { it >= 0L }) }
        NativeMfRawReader(reader)
    } catch (_: Throwable) {
        null
    }
}

internal class NativeMfRawReader(
    private val reader: KMByteReader,
) {
    private var buffered: ByteArray? = null
    private var bufferedOffset: Int = 0

    fun readInto(dst: CPointer<UByteVar>, maxBytes: Int): Int {
        if (maxBytes <= 0) return 0
        return try {
            var chunk = buffered
            while (chunk == null || bufferedOffset >= chunk.size) {
                val next = runBlocking { reader.read(maxBytes.coerceIn(4096, 64 * 1024)) } ?: return 0
                if (next.isEmpty()) continue
                chunk = next
                buffered = next
                bufferedOffset = 0
            }
            val toCopy = minOf(maxBytes, chunk.size - bufferedOffset)
            chunk.usePinned { pinned ->
                memcpy(dst, pinned.addressOf(bufferedOffset), toCopy.convert())
            }
            bufferedOffset += toCopy
            if (bufferedOffset >= chunk.size) {
                buffered = null
                bufferedOffset = 0
            }
            toCopy
        } catch (_: Throwable) {
            -1
        }
    }

    fun close() {
        buffered = null
        bufferedOffset = 0
        runBlocking { runCatching { reader.close() } }
    }
}

private fun mfRawOpenCallback(userData: COpaquePointer?, offset: Long, length: Long): COpaquePointer? {
    if (userData == null) return null
    val bridge = userData.asStableRef<NativeMfRawBridge>().get()
    val reader = bridge.openReader(offset, length) ?: return null
    return StableRef.create(reader).asCPointer()
}

private fun mfRawReadCallback(readerHandle: COpaquePointer?, buffer: CPointer<UByteVar>?, maxBytes: Int): Int {
    if (readerHandle == null || buffer == null || maxBytes <= 0) return -1
    return readerHandle.asStableRef<NativeMfRawReader>().get().readInto(buffer, maxBytes)
}

private fun mfRawCloseReaderCallback(readerHandle: COpaquePointer?) {
    if (readerHandle == null) return
    val ref = readerHandle.asStableRef<NativeMfRawReader>()
    runCatching { ref.get().close() }
    ref.dispose()
}

private fun mfRawDestroyCallback(userData: COpaquePointer?) {
    if (userData == null) return
    userData.asStableRef<NativeMfRawBridge>().dispose()
}

internal fun createMediaFoundationHandle(audioOnly: Boolean): CPointer<kmplayer_mf_player>? {
    val errorBuffer = ByteArray(1024)
    return errorBuffer.usePinned { pinned ->
        kmplayer_mf_player_create(
            if (audioOnly) 1 else 0,
            pinned.addressOf(0),
            errorBuffer.size.toULong(),
        )
    }
}

internal actual fun createPlatformKMPlayerBackend(config: KMPlayerConfig): KMResult<KMPlayerBackend> {
    val initialVideoEnabled = config.audioOnly == false
    val handle = createMediaFoundationHandle(audioOnly = !initialVideoEnabled)
        ?: return KMResult.Failure(
            KMPlayerError(
                code = "media-foundation-create",
                message = "Unable to create IMFMediaEngine. Windows N editions may require the Media Feature Pack.",
            ),
        )
    val hls = kmplayer_mf_player_has_hls(handle) != 0
    if (config.requireHls && !hls) {
        kmplayer_mf_player_destroy(handle)
        return KMResult.Failure(
            KMPlayerError(
                code = "hls-unavailable",
                message = "Windows Media Foundation is present, but this installation does not report HLS playback support.",
            ),
        )
    }
    return KMResult.Success(
        MediaFoundationKMPlayerBackend(
            handle = handle,
            hls = hls,
            videoAllowed = config.audioOnly != true,
            initialVideoEnabled = initialVideoEnabled,
        ),
    )
}
