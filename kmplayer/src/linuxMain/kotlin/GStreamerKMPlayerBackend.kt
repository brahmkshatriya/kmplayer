@file:OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class)

package dev.brahmkshatriya.kmplayer.internal

import cnames.structs.kmplayer_gst_player
import dev.brahmkshatriya.kmplayer.KM_PLAYER_MAX_VOLUME
import dev.brahmkshatriya.kmplayer.KMBackendKind
import dev.brahmkshatriya.kmplayer.KMByteReader
import dev.brahmkshatriya.kmplayer.KMByteStream
import dev.brahmkshatriya.kmplayer.KMAudioAnalyzer
import dev.brahmkshatriya.kmplayer.KMAudioAnalyzerConfig
import dev.brahmkshatriya.kmplayer.KMAudioStreamInfo
import dev.brahmkshatriya.kmplayer.KMMediaSource
import dev.brahmkshatriya.kmplayer.KMMediaStatus
import dev.brahmkshatriya.kmplayer.KMPlayerCapabilities
import dev.brahmkshatriya.kmplayer.KMPlayerConfig
import dev.brahmkshatriya.kmplayer.KMPlayerError
import dev.brahmkshatriya.kmplayer.KMPlayerEvent
import dev.brahmkshatriya.kmplayer.KMPlayerState
import dev.brahmkshatriya.kmplayer.KMResult
import dev.brahmkshatriya.kmplayer.KMVideoScale
import dev.brahmkshatriya.kmplayer.gstreamer.KMPLAYER_GST_EVENT_AUDIO_INFO
import dev.brahmkshatriya.kmplayer.gstreamer.KMPLAYER_GST_EVENT_BUFFERING
import dev.brahmkshatriya.kmplayer.gstreamer.KMPLAYER_GST_EVENT_CLOCK_LOST
import dev.brahmkshatriya.kmplayer.gstreamer.KMPLAYER_GST_EVENT_DURATION_CHANGED
import dev.brahmkshatriya.kmplayer.gstreamer.KMPLAYER_GST_EVENT_ENDED
import dev.brahmkshatriya.kmplayer.gstreamer.KMPLAYER_GST_EVENT_ERROR
import dev.brahmkshatriya.kmplayer.gstreamer.KMPLAYER_GST_EVENT_NONE
import dev.brahmkshatriya.kmplayer.gstreamer.KMPLAYER_GST_EVENT_READY
import dev.brahmkshatriya.kmplayer.gstreamer.KMPLAYER_GST_EVENT_STATE_CHANGED
import dev.brahmkshatriya.kmplayer.gstreamer.KMPLAYER_GST_EVENT_TITLE
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_audio_info
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_player_audio_info
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_player_set_pcm_callback
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_has_hls
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_init
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_player_create
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_player_destroy
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_player_duration_ms
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_player_buffered_end_ms
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_player_is_seekable
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_player_load
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_player_load_merged
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_player_load_raw
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_player_load_with_headers
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_player_pause
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_player_pipeline
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_player_play
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_player_poll_event
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_player_position_ms
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_player_render_bgra
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_player_running_time_us
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_player_seek_ms
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_player_set_muted
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_player_set_speed
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_player_set_video_enabled
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_player_set_volume
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_player_stop
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_player_wake_poll
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_raw_callbacks
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.FloatVar
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.MemScope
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
import platform.posix.memcpy
import platform.posix.stat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.math.abs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private const val DRIFT_WATCHDOG_MS = 1_000L
private const val IDLE_BUS_WAIT_MS = 1_000L
private const val DRIFT_RESYNC_THRESHOLD_MS = 150L
private const val BUFFER_PUBLISH_DELTA_MS = 2_000L

private data class GstPositionAnchor(
    val positionMs: Long = 0L,
    val mark: TimeMark = TimeSource.Monotonic.markNow(),
    val playing: Boolean = false,
    val speed: Double = 1.0,
) {
    fun predictedPositionMs(): Long {
        if (!playing) return positionMs
        val elapsedMs = mark.elapsedNow().inWholeNanoseconds / 1_000_000.0
        return (positionMs + elapsedMs * speed).toLong().coerceAtLeast(0L)
    }
}

private class NativeHeaderArrays(
    val names: CPointer<CPointerVar<ByteVar>>?,
    val values: CPointer<CPointerVar<ByteVar>>?,
    val count: Int,
)

internal class GStreamerKMPlayerBackend(
    private val handle: CPointer<kmplayer_gst_player>,
    hls: Boolean,
    private val videoAllowed: Boolean,
) : KMPlayerBackend {
    private val mutableState = MutableStateFlow(KMPlayerState())
    private val mutableEvents = MutableSharedFlow<KMPlayerEvent>(extraBufferCapacity = 16)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val playbackClock = KMGstPlaybackClock(handle, mutableState)
    private val closedFlag = AtomicBoolean(false)
    private val closed: Boolean
        get() = closedFlag.load()
    private var analyzer: KMPcmSpectrumAnalyzer? = null
    private var pcmBridgeRef: StableRef<NativeGstPcmBridge>? = null
    @Volatile private var activeRawBridges: List<NativeGstRawBridge> = emptyList()
    @Volatile private var currentAudioUri: String? = null
    @Volatile private var currentAudioMimeType: String? = null
    @Volatile private var currentKnownByteLength: Long? = null
    @Volatile private var positionAnchor: GstPositionAnchor = GstPositionAnchor()

    override fun livePosition(): Duration {
        if (closed) return mutableState.value.position
        val liveMs = kmplayer_gst_player_position_ms(handle)
        return if (liveMs >= 0L) liveMs.milliseconds else mutableState.value.position
    }

    override fun createAudioAnalyzer(config: KMAudioAnalyzerConfig): KMResult<KMAudioAnalyzer> {
        if (closed) return failure("released", "KMPlayer has been released")
        if (analyzer != null) return failure("audio-analyzer-active", "Close the existing analyzer first")
        lateinit var created: KMPcmSpectrumAnalyzer
        var bridgeRef: StableRef<NativeGstPcmBridge>? = null
        created = KMPcmSpectrumAnalyzer(config, frameClock = playbackClock) {
            kmplayer_gst_player_set_pcm_callback(handle, null, null)
            bridgeRef?.dispose()
            if (pcmBridgeRef == bridgeRef) pcmBridgeRef = null
            if (analyzer === created) analyzer = null
        }
        val bridge = NativeGstPcmBridge(created, playbackClock)
        val ref = StableRef.create(bridge)
        bridgeRef = ref
        if (kmplayer_gst_player_set_pcm_callback(handle, staticCFunction(::gstPcmCallback), ref.asCPointer()) == 0) {
            ref.dispose()
            created.close()
            return failure("audio-analysis-unavailable", "Unable to attach GStreamer PCM tap")
        }
        analyzer = created
        pcmBridgeRef = ref
        playbackClock.notifyChanged()
        return KMResult.Success(created)
    }

    override val state: StateFlow<KMPlayerState> = mutableState.asStateFlow()
    override val events: SharedFlow<KMPlayerEvent> = mutableEvents.asSharedFlow()
    override val capabilities: KMPlayerCapabilities = KMPlayerCapabilities(
        backend = KMBackendKind.GStreamer,
        video = videoAllowed,
        hls = hls,
        dash = true,
        nativeVideoSurface = videoAllowed,
    )

    internal val pipelineHandle: ULong
        get() = if (closed) 0uL else kmplayer_gst_player_pipeline(handle)

    internal fun renderBgra(
        pixels: COpaquePointer,
        width: Int,
        height: Int,
        stride: Int,
        scale: KMVideoScale,
    ): Boolean {
        if (closed) return false
        return kmplayer_gst_player_render_bgra(
            handle,
            pixels,
            width,
            height,
            stride,
            scale.ordinal,
        ) != 0
    }

    private val pollingJob: Job = scope.launch {
        var lastWatchdog = TimeSource.Monotonic.markNow()
        while (isActive && !closed) {
            val state = mutableState.value
            val active = state.isPlaying || state.isBuffering || state.mediaStatus == KMMediaStatus.Opening
            val waitMs = if (active) {
                (DRIFT_WATCHDOG_MS - lastWatchdog.elapsedNow().inWholeMilliseconds).coerceAtLeast(0L)
            } else {
                IDLE_BUS_WAIT_MS
            }
            pollEvents(waitMs.toUInt())
            if (!isActive || closed) break
            val latest = mutableState.value
            val stillActive = latest.isPlaying || latest.isBuffering || latest.mediaStatus == KMMediaStatus.Opening
            if (stillActive && lastWatchdog.elapsedNow().inWholeMilliseconds >= DRIFT_WATCHDOG_MS) {
                checkDriftAndMetadata()
                lastWatchdog = TimeSource.Monotonic.markNow()
            } else if (!stillActive) {
                lastWatchdog = TimeSource.Monotonic.markNow()
            }
        }
    }

    override suspend fun load(source: KMMediaSource, playWhenReady: Boolean): KMResult<Unit> = memScoped {
        if (closed) return@memScoped failure("released", "KMPlayer has been released")
        clearSpectrum()
        abortActiveRawBridges()
        val readyFlag = if (playWhenReady) 1 else 0
        val ok = when {
            source.isMerged -> {
                val audioSrc = requireNotNull(source.mergedAudio)
                val videoSrc = requireNotNull(source.mergedVideo)
                val audioBridge = audioSrc.rawStream?.let(::NativeGstRawBridge)
                val videoBridge = videoSrc.rawStream?.let(::NativeGstRawBridge)
                val audioRawRef = audioBridge?.let { StableRef.create(it) }
                val videoRawRef = videoBridge?.let { StableRef.create(it) }
                val audioRawStruct = audioRawRef?.let { ref ->
                    alloc<kmplayer_gst_raw_callbacks>().also { cb ->
                        fillGstRawCallbacks(cb, requireNotNull(audioSrc.rawStream), ref)
                    }
                }
                val videoRawStruct = videoRawRef?.let { ref ->
                    alloc<kmplayer_gst_raw_callbacks>().also { cb ->
                        fillGstRawCallbacks(cb, requireNotNull(videoSrc.rawStream), ref)
                    }
                }
                val audioHeaders = allocHeaders(audioSrc.headers)
                val videoHeaders = allocHeaders(videoSrc.headers)
                val loaded = kmplayer_gst_player_load_merged(
                    handle,
                    if (audioRawStruct == null) audioSrc.uri.cstr.getPointer(this) else null,
                    audioHeaders.names,
                    audioHeaders.values,
                    audioHeaders.count,
                    audioRawStruct?.ptr,
                    if (videoRawStruct == null) videoSrc.uri.cstr.getPointer(this) else null,
                    videoHeaders.names,
                    videoHeaders.values,
                    videoHeaders.count,
                    videoRawStruct?.ptr,
                    readyFlag,
                )
                if (loaded == 0) {
                    audioRawRef?.let { runCatching { it.get().close() }; it.dispose() }
                    videoRawRef?.let { runCatching { it.get().close() }; it.dispose() }
                } else {
                    activeRawBridges = listOfNotNull(audioBridge, videoBridge)
                }
                loaded
            }
            source.isRaw -> {
                val stream = requireNotNull(source.rawStream)
                val bridge = NativeGstRawBridge(stream)
                val ref = StableRef.create(bridge)
                val cb = alloc<kmplayer_gst_raw_callbacks>()
                fillGstRawCallbacks(cb, stream, ref)
                val loaded = kmplayer_gst_player_load_raw(handle, cb.ptr, readyFlag)
                if (loaded == 0) {
                    runCatching { ref.get().close() }
                    ref.dispose()
                } else {
                    activeRawBridges = listOf(bridge)
                }
                loaded
            }
            source.headers.isEmpty() -> {
                kmplayer_gst_player_load(handle, source.uri.cstr.getPointer(this), readyFlag)
            }
            else -> {
                val allocated = allocHeaders(source.headers)
                kmplayer_gst_player_load_with_headers(
                    handle,
                    source.uri.cstr.getPointer(this),
                    allocated.names,
                    allocated.values,
                    allocated.count,
                    readyFlag,
                )
            }
        }
        if (ok == 0) return@memScoped failure("gstreamer-load", "GStreamer rejected the media source")
        val audioSource = if (source.isMerged) source.mergedAudio else source
        currentAudioUri = audioSource?.uri ?: source.uri
        currentAudioMimeType = (audioSource?.mimeType ?: source.mimeType)?.takeUnless(::isManifestMimeType)
        currentKnownByteLength = audioSource?.rawStream?.contentLength?.takeIf { it > 0L }
            ?: resolveLinuxFileSize(currentAudioUri)
        val previous = mutableState.value
        val nextState = KMPlayerState(
            mediaStatus = KMMediaStatus.Opening,
            playWhenReady = playWhenReady,
            isBuffering = true,
            volume = previous.volume,
            muted = previous.muted,
            uri = source.uri,
        )
        mutableState.value = nextState
        recordAnchor(nextState)
        playbackClock.notifyChanged()
        KMResult.Success(Unit)
    }

    private fun MemScope.allocHeaders(
        headers: Map<String, String>,
    ): NativeHeaderArrays {
        if (headers.isEmpty()) return NativeHeaderArrays(null, null, 0)
        val entries = headers.entries.toList()
        val names = allocArray<CPointerVar<ByteVar>>(entries.size)
        val values = allocArray<CPointerVar<ByteVar>>(entries.size)
        entries.forEachIndexed { index, entry ->
            names[index] = entry.key.cstr.getPointer(this)
            values[index] = entry.value.cstr.getPointer(this)
        }
        return NativeHeaderArrays(names, values, entries.size)
    }

    override fun play(): KMResult<Unit> = nativeAction("gstreamer-play") {
        kmplayer_gst_player_play(handle)
    }.also { result ->
        if (result is KMResult.Success) {
            val livePos = kmplayer_gst_player_position_ms(handle)
            updateStateAndAnchor {
                it.copy(
                    playWhenReady = true,
                    position = if (livePos >= 0L) livePos.milliseconds else it.position,
                )
            }
            playbackClock.notifyChanged()
        }
    }

    override fun pause(): KMResult<Unit> = nativeAction("gstreamer-pause") {
        kmplayer_gst_player_pause(handle)
    }.also { result ->
        if (result is KMResult.Success) {
            val livePos = kmplayer_gst_player_position_ms(handle)
            updateStateAndAnchor {
                it.copy(
                    playWhenReady = false,
                    position = if (livePos >= 0L) livePos.milliseconds else it.position,
                )
            }
            playbackClock.notifyChanged()
        }
    }

    override fun stop(): KMResult<Unit> = nativeAction("gstreamer-stop") {
        clearSpectrum()
        kmplayer_gst_player_stop(handle)
    }.also { result ->
        if (result is KMResult.Success) {
            currentAudioUri = null
            currentAudioMimeType = null
            currentKnownByteLength = null
            updateStateAndAnchor {
                it.copy(
                    mediaStatus = KMMediaStatus.Idle,
                    playWhenReady = false,
                    isBuffering = false,
                    position = Duration.ZERO,
                    audioInfo = null,
                )
            }
            playbackClock.notifyChanged()
        }
    }

    override fun seekTo(position: Duration): KMResult<Unit> = nativeAction("gstreamer-seek") {
        clearSpectrum()
        val target = position.coerceAtLeast(Duration.ZERO)
        val previous = mutableState.value
        // A flushing seek discards the current buffer. The bus may only report
        // the next buffering percentage after the new data starts arriving.
        updateStateAndAnchor { it.copy(isBuffering = true, position = target) }
        val accepted = kmplayer_gst_player_seek_ms(handle, target.inWholeMilliseconds)
        if (accepted == 0) {
            updateStateAndAnchor {
                it.copy(isBuffering = previous.isBuffering, position = previous.position)
            }
        }
        accepted
    }

    override fun setVolume(volume: Double): KMResult<Unit> {
        if (!volume.isFinite() || volume !in 0.0..KM_PLAYER_MAX_VOLUME)
            return failure("invalid-volume", "volume must be between 0 and ${KM_PLAYER_MAX_VOLUME.toInt()}")
        return nativeAction("gstreamer-volume") {
            kmplayer_gst_player_set_volume(handle, volume / 100.0)
        }.also { result ->
            if (result is KMResult.Success) mutableState.update { it.copy(volume = volume) }
        }
    }

    override fun setMuted(muted: Boolean): KMResult<Unit> = nativeAction("gstreamer-mute") {
        kmplayer_gst_player_set_muted(handle, if (muted) 1 else 0)
    }.also { result ->
        if (result is KMResult.Success) mutableState.update { it.copy(muted = muted) }
    }

    override fun setSpeed(speed: Double): KMResult<Unit> {
        if (!speed.isFinite() || speed <= 0.0) return failure("invalid-speed", "speed must be a positive finite value")
        return nativeAction("gstreamer-speed") {
            clearSpectrum()
            kmplayer_gst_player_set_speed(handle, speed)
        }.also { result ->
            if (result is KMResult.Success) {
                val livePos = kmplayer_gst_player_position_ms(handle)
                updateStateAndAnchor {
                    it.copy(
                        speed = speed,
                        position = if (livePos >= 0L) livePos.milliseconds else it.position,
                    )
                }
                playbackClock.notifyChanged()
            }
        }
    }

    override fun setVideoEnabled(enabled: Boolean): KMResult<Unit> {
        if (enabled && !videoAllowed) return failure("video-disabled", "Video is disabled for this player.")
        return nativeAction("gstreamer-video-mode") {
            kmplayer_gst_player_set_video_enabled(handle, if (enabled) 1 else 0)
        }
    }

    override fun close() {
        if (!closedFlag.compareAndSet(expectedValue = false, newValue = true)) return
        val activeAnalyzer = analyzer
        analyzer = null
        playbackClock.close()
        activeAnalyzer?.close()
        kmplayer_gst_player_set_pcm_callback(handle, null, null)
        kmplayer_gst_player_wake_poll(handle)
        abortActiveRawBridges()
        pollingJob.cancel()
        mutableState.update {
            it.copy(mediaStatus = KMMediaStatus.Released, playWhenReady = false, isBuffering = false)
        }
        // Defer native handle destruction onto an independent IO coroutine so close() never blocks
        // or deadlocks a caller's dispatcher while waiting for the polling/analyzer tasks to exit.
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                activeAnalyzer?.awaitClosed()
                pollingJob.join()
                scope.cancel()
            } finally {
                kmplayer_gst_player_destroy(handle)
            }
        }
    }

    private fun abortActiveRawBridges() {
        val bridges = activeRawBridges
        activeRawBridges = emptyList()
        bridges.forEach(NativeGstRawBridge::abort)
    }

    private fun nativeAction(code: String, block: () -> Int): KMResult<Unit> {
        if (closed) return failure("released", "KMPlayer has been released")
        return if (block() != 0) KMResult.Success(Unit) else failure(code, "GStreamer operation failed")
    }

    private fun recordAnchor(state: KMPlayerState) {
        positionAnchor = GstPositionAnchor(
            positionMs = state.position.inWholeMilliseconds.coerceAtLeast(0L),
            mark = TimeSource.Monotonic.markNow(),
            playing = state.isPlaying,
            speed = state.speed,
        )
    }

    private fun updateStateAndAnchor(transform: (KMPlayerState) -> KMPlayerState): KMPlayerState {
        val updated = mutableState.updateAndGet(transform)
        recordAnchor(updated)
        return updated
    }

    private fun refreshAnchorSnapshot() {
        val position = kmplayer_gst_player_position_ms(handle)
        val duration = kmplayer_gst_player_duration_ms(handle)
        val buffered = kmplayer_gst_player_buffered_end_ms(handle)
        val seekable = kmplayer_gst_player_is_seekable(handle) != 0
        val resolvedDuration = duration.takeIf { it >= 0L }
        val audioInfo = queryAudioInfo(resolvedDuration)
        updateStateAndAnchor {
            it.copy(
                position = if (position >= 0L) position.milliseconds else it.position,
                bufferedPosition = buffered.takeIf { value -> value >= 0L }?.milliseconds ?: it.bufferedPosition,
                duration = resolvedDuration?.milliseconds ?: it.duration,
                seekable = seekable,
                isLive = duration < 0L && it.mediaStatus == KMMediaStatus.Ready,
                audioInfo = audioInfo ?: it.audioInfo,
            )
        }
    }

    private fun checkDriftAndMetadata() {
        val position = kmplayer_gst_player_position_ms(handle)
        val duration = kmplayer_gst_player_duration_ms(handle)
        val buffered = kmplayer_gst_player_buffered_end_ms(handle)
        val seekable = kmplayer_gst_player_is_seekable(handle) != 0
        val resolvedDuration = duration.takeIf { it >= 0L }
        val audioInfo = queryAudioInfo(resolvedDuration)

        val current = mutableState.value
        val predictedMs = positionAnchor.predictedPositionMs()
        val posDrifted = position >= 0L && abs(position - predictedMs) > DRIFT_RESYNC_THRESHOLD_MS
        val nextDuration = resolvedDuration?.milliseconds ?: current.duration
        val nextBuffered = buffered.takeIf { it >= 0L }?.milliseconds ?: current.bufferedPosition
        val nextIsLive = duration < 0L && current.mediaStatus == KMMediaStatus.Ready
        val nextAudioInfo = audioInfo ?: current.audioInfo

        val changed = posDrifted ||
            nextDuration != current.duration ||
            seekable != current.seekable ||
            nextIsLive != current.isLive ||
            nextAudioInfo != current.audioInfo ||
            hasMeaningfulBufferChange(current.bufferedPosition, nextBuffered, nextDuration)

        if (!changed) return

        updateStateAndAnchor {
            it.copy(
                position = if (position >= 0L) position.milliseconds else it.position,
                bufferedPosition = nextBuffered,
                duration = nextDuration,
                seekable = seekable,
                isLive = nextIsLive,
                audioInfo = nextAudioInfo,
            )
        }
        if (posDrifted) playbackClock.notifyChanged()
    }

    private fun hasMeaningfulBufferChange(
        previous: Duration?,
        next: Duration?,
        duration: Duration?,
    ): Boolean {
        if (previous == next) return false
        if (previous == null || next == null) return true
        val prevMs = previous.inWholeMilliseconds
        val nextMs = next.inWholeMilliseconds
        if (abs(nextMs - prevMs) >= BUFFER_PUBLISH_DELTA_MS) return true
        val durMs = duration?.inWholeMilliseconds ?: return false
        return durMs > 0L && nextMs >= durMs && prevMs < durMs
    }

    private fun queryAudioInfo(durationMs: Long?): KMAudioStreamInfo? = memScoped {
        val native = alloc<kmplayer_gst_audio_info>()
        val hasNative = kmplayer_gst_player_audio_info(handle, native.ptr) != 0
        val rawCodec = if (hasNative) native.codec.toKString().takeIf(String::isNotBlank) else null
        val mime = currentAudioMimeType
        val codec = normalizeAudioCodecName(mime, rawCodec, currentAudioUri)
        val sampleRate = if (hasNative) native.sample_rate_hz.takeIf { it > 0 } else null
        val channels = if (hasNative) native.channel_count.takeIf { it > 0 } else null
        val lossless = isLosslessAudioCodec(codec, mime)
        val bitDepth = if (hasNative && lossless) native.bit_depth.takeIf { it > 0 } else null
        val exactBitrate = if (hasNative) native.bitrate_bps.takeIf { it > 0 } else null
        val resolvedBitrate = when {
            codec == "WAV" && sampleRate != null && channels != null && bitDepth != null -> {
                KMResolvedBitrate(
                    bitrateBps = (sampleRate.toLong() * channels.toLong() * bitDepth.toLong())
                        .takeIf { it in 8_000L..100_000_000L }?.toInt(),
                    estimated = false,
                )
            }
            exactBitrate != null -> KMResolvedBitrate(exactBitrate, estimated = false)
            else -> KMResolvedBitrate(estimateBitrateFromSizeBps(currentKnownByteLength, durationMs), estimated = true)
        }
        val bitrateBps = resolvedBitrate.bitrateBps
        val estimated = resolvedBitrate.estimated
        if (bitrateBps == null && sampleRate == null && bitDepth == null && codec == null && mime == null) {
            return@memScoped null
        }
        KMAudioStreamInfo(
            bitrateBps = bitrateBps,
            bitrateEstimated = bitrateBps != null && estimated,
            sampleRateHz = sampleRate,
            bitDepth = bitDepth,
            channelCount = channels,
            codec = codec,
            mimeType = mime,
        )
    }

    private fun resolveLinuxFileSize(uri: String?): Long? {
        if (uri.isNullOrBlank()) return null
        val path = when {
            uri.startsWith("file://", ignoreCase = true) -> decodeFileUriPath(uri.removePrefix("file://"))
            uri.startsWith("/") -> uri
            else -> return null
        }
        if (path.isBlank()) return null
        return memScoped {
            val st = alloc<stat>()
            if (stat(path, st.ptr) == 0 && st.st_size > 0L) st.st_size else null
        }
    }

    private fun decodeFileUriPath(rawPath: String): String {
        val clean = rawPath.substringBefore('?').substringBefore('#')
        if ('%' !in clean) return clean
        val bytes = ByteArray(clean.length)
        var outIndex = 0
        var i = 0
        while (i < clean.length) {
            val c = clean[i]
            if (c == '%' && i + 2 < clean.length) {
                val hi = clean[i + 1].digitToIntOrNull(16)
                val lo = clean[i + 2].digitToIntOrNull(16)
                if (hi != null && lo != null) {
                    bytes[outIndex++] = ((hi shl 4) or lo).toByte()
                    i += 3
                    continue
                }
            }
            val encoded = c.toString().encodeToByteArray()
            for (b in encoded) {
                if (outIndex < bytes.size) bytes[outIndex++] = b
            }
            i++
        }
        return bytes.decodeToString(0, outIndex)
    }

    private fun clearSpectrum() {
        playbackClock.onDiscontinuity()
        analyzer?.reset()
    }

    private fun pollEvents(timeoutMs: UInt) {
        repeat(16) { index ->
            if (closed) return
            val message = ByteArray(2048)
            val event = memScoped {
                val value = alloc<IntVar>()
                message.usePinned { pinned ->
                    val eventCode = kmplayer_gst_player_poll_event(
                        handle,
                        pinned.addressOf(0),
                        message.size.toULong(),
                        value.ptr,
                        if (index == 0) timeoutMs else 0u,
                    )
                    eventCode to value.value
                }
            }
            if (event.first == KMPLAYER_GST_EVENT_NONE.toInt()) return

            when (event.first) {
                KMPLAYER_GST_EVENT_READY.toInt() -> {
                    val position = kmplayer_gst_player_position_ms(handle)
                    val duration = kmplayer_gst_player_duration_ms(handle)
                    val buffered = kmplayer_gst_player_buffered_end_ms(handle)
                    val seekable = kmplayer_gst_player_is_seekable(handle) != 0
                    val resolvedDuration = duration.takeIf { it >= 0L }
                    val audioInfo = queryAudioInfo(resolvedDuration)
                    updateStateAndAnchor {
                        it.copy(
                            mediaStatus = KMMediaStatus.Ready,
                            isBuffering = false,
                            error = null,
                            position = position.coerceAtLeast(0L).milliseconds,
                            bufferedPosition = buffered.takeIf { value -> value >= 0L }?.milliseconds,
                            duration = resolvedDuration?.milliseconds,
                            seekable = seekable,
                            isLive = duration < 0L,
                            audioInfo = audioInfo ?: it.audioInfo,
                        )
                    }
                    playbackClock.notifyChanged()
                    mutableEvents.tryEmit(KMPlayerEvent.MediaLoaded)
                }
                KMPLAYER_GST_EVENT_ENDED.toInt() -> {
                    val position = kmplayer_gst_player_position_ms(handle)
                    val duration = kmplayer_gst_player_duration_ms(handle)
                    updateStateAndAnchor {
                        val endPosMs = duration.takeIf { d -> d >= 0L }
                            ?: position.takeIf { p -> p >= 0L }
                            ?: it.position.inWholeMilliseconds
                        it.copy(
                            mediaStatus = KMMediaStatus.Ended,
                            playWhenReady = false,
                            isBuffering = false,
                            position = endPosMs.milliseconds,
                        )
                    }
                    playbackClock.notifyChanged()
                    mutableEvents.tryEmit(KMPlayerEvent.MediaEnded)
                }
                KMPLAYER_GST_EVENT_ERROR.toInt() -> handleErrorEvent(message)
                KMPLAYER_GST_EVENT_BUFFERING.toInt() -> {
                    val position = kmplayer_gst_player_position_ms(handle)
                    val buffered = kmplayer_gst_player_buffered_end_ms(handle)
                    updateStateAndAnchor {
                        it.copy(
                            isBuffering = event.second < 100,
                            position = if (position >= 0L) position.milliseconds else it.position,
                            bufferedPosition = buffered.takeIf { value -> value >= 0L }?.milliseconds ?: it.bufferedPosition,
                        )
                    }
                    playbackClock.notifyChanged()
                }
                KMPLAYER_GST_EVENT_DURATION_CHANGED.toInt(),
                KMPLAYER_GST_EVENT_CLOCK_LOST.toInt(),
                KMPLAYER_GST_EVENT_STATE_CHANGED.toInt(),
                -> {
                    refreshAnchorSnapshot()
                    playbackClock.notifyChanged()
                }
                KMPLAYER_GST_EVENT_TITLE.toInt() -> {
                    val title = message.usePinned { it.addressOf(0).toKString() }
                    val audioInfo = queryAudioInfo(mutableState.value.duration?.inWholeMilliseconds)
                    mutableState.update {
                        it.copy(
                            title = title.takeIf(String::isNotBlank),
                            audioInfo = audioInfo ?: it.audioInfo,
                        )
                    }
                }
                KMPLAYER_GST_EVENT_AUDIO_INFO.toInt() -> {
                    val audioInfo = queryAudioInfo(mutableState.value.duration?.inWholeMilliseconds)
                    if (audioInfo != null) {
                        mutableState.update { it.copy(audioInfo = audioInfo) }
                    }
                }
            }
        }
    }

    private fun handleErrorEvent(message: ByteArray) {
        val text = message.usePinned { it.addressOf(0).toKString() }
        val error = KMPlayerError("gstreamer", text.ifBlank { "GStreamer playback failed" })
        if (mutableState.value.mediaStatus == KMMediaStatus.Error) return
        updateStateAndAnchor {
            it.copy(
                mediaStatus = KMMediaStatus.Error,
                isBuffering = false,
                playWhenReady = false,
                error = error,
            )
        }
        playbackClock.notifyChanged()
        mutableEvents.tryEmit(KMPlayerEvent.PlaybackError(error))
    }

    private fun failure(code: String, message: String): KMResult.Failure =
        KMResult.Failure(KMPlayerError(code, message))
}

private class KMGstPlaybackClock(
    private val handle: CPointer<kmplayer_gst_player>,
    private val stateFlow: StateFlow<KMPlayerState>,
) : KMPcmFrameClock {
    private val wakeSignal = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var clockGeneration = 0
    @Volatile private var closed = false

    fun currentGeneration(): Int = clockGeneration

    fun notifyChanged() {
        wakeSignal.trySend(Unit)
    }

    fun onDiscontinuity() {
        clockGeneration++
        wakeSignal.trySend(Unit)
    }

    fun close() {
        closed = true
        wakeSignal.close()
    }

    override fun currentState(): KMPcmClockState {
        if (closed) {
            return KMPcmClockState(clockGeneration, positionUs = null, playing = false, speed = 1f)
        }
        val snapshot = stateFlow.value
        val runningTimeUs = kmplayer_gst_player_running_time_us(handle).takeIf { it >= 0L }
        return KMPcmClockState(
            clockGeneration = clockGeneration,
            positionUs = runningTimeUs,
            playing = snapshot.isPlaying,
            speed = snapshot.speed.toFloat().takeIf { it.isFinite() && it > 0.05f } ?: 1f,
        )
    }

    override suspend fun awaitChange() {
        wakeSignal.receiveCatching()
    }
}

private class NativeGstPcmBridge(
    private val analyzer: KMPcmSpectrumAnalyzer,
    private val clock: KMGstPlaybackClock,
) {
    private var lastRunningTimeUs = Long.MIN_VALUE

    fun onSamples(
        monoSamples: CPointer<FloatVar>,
        frameCount: Int,
        sampleRateHz: Int,
        runningTimeUs: Long,
    ) {
        if (frameCount <= 0 || sampleRateHz <= 0) return
        val ptsUs = if (runningTimeUs >= 0L) runningTimeUs else Long.MIN_VALUE
        if (ptsUs != Long.MIN_VALUE && lastRunningTimeUs != Long.MIN_VALUE && ptsUs + 50_000L < lastRunningTimeUs) {
            clock.onDiscontinuity()
            analyzer.reset()
        }
        if (ptsUs != Long.MIN_VALUE) {
            lastRunningTimeUs = ptsUs
        }
        val copy = FloatArray(frameCount)
        copy.usePinned { pinned ->
            memcpy(pinned.addressOf(0), monoSamples, (frameCount * Float.SIZE_BYTES).convert())
        }
        analyzer.offerOwned(
            samples = copy,
            sampleRateHz = sampleRateHz,
            startPtsUs = ptsUs,
            clockGeneration = clock.currentGeneration(),
        )
    }
}

private fun gstPcmCallback(
    userData: COpaquePointer?,
    monoSamples: CPointer<FloatVar>?,
    frameCount: Int,
    sampleRateHz: Int,
    runningTimeUs: Long,
) {
    if (userData == null || monoSamples == null || frameCount <= 0 || sampleRateHz <= 0) return
    userData.asStableRef<NativeGstPcmBridge>().get().onSamples(
        monoSamples = monoSamples,
        frameCount = frameCount,
        sampleRateHz = sampleRateHz,
        runningTimeUs = runningTimeUs,
    )
}

internal class NativeGstRawBridge(
    private val stream: KMByteStream,
) {
    private var reader: KMByteReader? = null
    private var buffered: ByteArray? = null
    private var bufferedOffset: Int = 0
    private var currentOffset: Long = 0L
    @Volatile private var aborted: Boolean = false
    @Volatile private var inFlightJob: Job? = null

    fun abort() {
        aborted = true
        inFlightJob?.cancel()
    }

    private fun <T> runInterruptibleIo(block: suspend () -> T): T = runBlocking {
        val currentJob = coroutineContext[Job]
        inFlightJob = currentJob
        try {
            if (aborted) throw IllegalStateException("Raw stream bridge aborted")
            block()
        } finally {
            if (inFlightJob === currentJob) inFlightJob = null
        }
    }

    fun readInto(dst: CPointer<UByteVar>, maxBytes: Int): Int {
        if (maxBytes <= 0 || aborted) return 0
        return try {
            var chunk = buffered
            while (chunk == null || bufferedOffset >= chunk.size) {
                if (aborted) return 0
                val active = reader ?: runInterruptibleIo { stream.open(offset = currentOffset, length = null) }.also { reader = it }
                val next = runInterruptibleIo { active.read(maxBytes.coerceIn(4096, 64 * 1024)) } ?: return 0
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
            currentOffset += toCopy.toLong()
            if (bufferedOffset >= chunk.size) {
                buffered = null
                bufferedOffset = 0
            }
            toCopy
        } catch (_: Throwable) {
            if (aborted) 0 else -1
        }
    }

    fun seekTo(offset: Long): Int {
        if (aborted || !stream.seekable || offset < 0L) return 0
        val total = stream.contentLength
        if (total != null && offset > total) return 0
        return try {
            val old = reader
            reader = null
            buffered = null
            bufferedOffset = 0
            if (old != null) runInterruptibleIo { runCatching { old.close() } }
            reader = runInterruptibleIo { stream.open(offset = offset, length = null) }
            currentOffset = offset
            1
        } catch (_: Throwable) {
            0
        }
    }

    fun close() {
        aborted = true
        inFlightJob?.cancel()
        val old = reader
        reader = null
        buffered = null
        bufferedOffset = 0
        if (old != null) runBlocking { runCatching { old.close() } }
    }
}

private fun fillGstRawCallbacks(
    cb: kmplayer_gst_raw_callbacks,
    stream: KMByteStream,
    ref: StableRef<NativeGstRawBridge>,
) {
    cb.content_length = stream.contentLength ?: -1L
    cb.seekable = if (stream.seekable) 1 else 0
    cb.read = staticCFunction(::gstRawReadCallback)
    cb.seek = staticCFunction(::gstRawSeekCallback)
    cb.destroy = staticCFunction(::gstRawDestroyCallback)
    cb.user_data = ref.asCPointer()
}

private fun gstRawReadCallback(userData: COpaquePointer?, buffer: CPointer<UByteVar>?, maxBytes: Int): Int {
    if (userData == null || buffer == null || maxBytes <= 0) return -1
    return userData.asStableRef<NativeGstRawBridge>().get().readInto(buffer, maxBytes)
}

private fun gstRawSeekCallback(userData: COpaquePointer?, offset: Long): Int {
    if (userData == null) return 0
    return userData.asStableRef<NativeGstRawBridge>().get().seekTo(offset)
}

private fun gstRawDestroyCallback(userData: COpaquePointer?) {
    if (userData == null) return
    val ref = userData.asStableRef<NativeGstRawBridge>()
    runCatching { ref.get().close() }
    ref.dispose()
}

internal actual fun createPlatformKMPlayerBackend(config: KMPlayerConfig): KMResult<KMPlayerBackend> {
    val errorBuffer = ByteArray(2048)
    val initialized = errorBuffer.usePinned { pinned ->
        kmplayer_gst_init(pinned.addressOf(0), errorBuffer.size.toULong())
    }
    if (initialized == 0) {
        val message = errorBuffer.usePinned { it.addressOf(0).toKString() }
        return KMResult.Failure(KMPlayerError("gstreamer-init", message.ifBlank { "Unable to initialize GStreamer" }))
    }

    val hls = kmplayer_gst_has_hls() != 0
    if (config.requireHls && !hls) {
        return KMResult.Failure(
            KMPlayerError(
                "hls-unavailable",
                "GStreamer is installed, but HLS requires playbin, hlsdemux/hlsdemux2, and an HTTP source plugin.",
            ),
        )
    }

    errorBuffer.fill(0)
    val handle = errorBuffer.usePinned { pinned ->
        kmplayer_gst_player_create(
            if (config.audioOnly == false) 0 else 1,
            pinned.addressOf(0),
            errorBuffer.size.toULong(),
        )
    } ?: run {
        val message = errorBuffer.usePinned { it.addressOf(0).toKString() }
        return KMResult.Failure(KMPlayerError("gstreamer-create", message.ifBlank { "Unable to create GStreamer playbin" }))
    }

    return KMResult.Success(GStreamerKMPlayerBackend(handle, hls, config.audioOnly != true))
}
