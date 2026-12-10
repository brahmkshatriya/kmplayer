@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.brahmkshatriya.kmplayer.internal

import cnames.structs.kmplayer_gst_player
import dev.brahmkshatriya.kmplayer.KMPlayerMaxVolume
import dev.brahmkshatriya.kmplayer.KMBackendKind
import dev.brahmkshatriya.kmplayer.KMAudioAnalyzer
import dev.brahmkshatriya.kmplayer.KMAudioAnalyzerConfig
import dev.brahmkshatriya.kmplayer.KMMediaSource
import dev.brahmkshatriya.kmplayer.KMMediaStatus
import dev.brahmkshatriya.kmplayer.KMPlayerCapabilities
import dev.brahmkshatriya.kmplayer.KMPlayerConfig
import dev.brahmkshatriya.kmplayer.KMPlayerError
import dev.brahmkshatriya.kmplayer.KMPlayerEvent
import dev.brahmkshatriya.kmplayer.KMPlayerState
import dev.brahmkshatriya.kmplayer.KMResult
import dev.brahmkshatriya.kmplayer.KMVideoScale
import dev.brahmkshatriya.kmplayer.gstreamer.KMPLAYER_GST_EVENT_BUFFERING
import dev.brahmkshatriya.kmplayer.gstreamer.KMPLAYER_GST_EVENT_ENDED
import dev.brahmkshatriya.kmplayer.gstreamer.KMPLAYER_GST_EVENT_ERROR
import dev.brahmkshatriya.kmplayer.gstreamer.KMPLAYER_GST_EVENT_NONE
import dev.brahmkshatriya.kmplayer.gstreamer.KMPLAYER_GST_EVENT_READY
import dev.brahmkshatriya.kmplayer.gstreamer.KMPLAYER_GST_EVENT_TITLE
import dev.brahmkshatriya.kmplayer.gstreamer.KMPLAYER_GST_EVENT_SPECTRUM
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_player_set_spectrum
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_player_copy_spectrum
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_has_hls
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_init
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_player_create
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_player_destroy
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_player_duration_ms
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_player_buffered_end_ms
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_player_is_seekable
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_player_load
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
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.FloatVar
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.set
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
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
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

private const val ProgressRefreshMs = 100L

internal class GStreamerKMPlayerBackend(
    private val handle: CPointer<kmplayer_gst_player>,
    hls: Boolean,
    private val videoAllowed: Boolean,
) : KMPlayerBackend {
    private val mutableState = MutableStateFlow(KMPlayerState())
    private val mutableEvents = MutableSharedFlow<KMPlayerEvent>(extraBufferCapacity = 16)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var closed = false
    private var analyzer: KMGstreamerSpectrumAnalyzer? = null
    private val spectrumGeneration = MutableStateFlow(0)
    private class PendingSpectrum(
        val runningTimeUs: Long, val sampleRate: Int, val bands: FloatArray, val peak: Float?,
    )
    // Only the bus worker accesses queued frames. Controls invalidate them by generation.
    private val pendingSpectrum = ArrayDeque<PendingSpectrum>()

    override fun createAudioAnalyzer(config: KMAudioAnalyzerConfig): KMResult<KMAudioAnalyzer> {
        if (closed) return failure("released", "KMPlayer has been released")
        if (analyzer != null) return failure("audio-analyzer-active", "Close the existing analyzer first")
        if (config.includeWaveform) return failure("audio-analysis-unavailable", "The GStreamer spectrum filter does not expose waveform samples")
        if (kmplayer_gst_player_set_spectrum(handle, config.fftSize / 2, config.updateRateHz) == 0) {
            return failure("audio-analysis-unavailable", "GStreamer's spectrum plugin is not installed")
        }
        val created = KMGstreamerSpectrumAnalyzer(config) {
            kmplayer_gst_player_set_spectrum(handle, 0, 0)
            analyzer = null
            spectrumGeneration.update { it + 1 }
        }
        analyzer = created
        return KMResult.Success(created)
    }

    override val state: StateFlow<KMPlayerState> = mutableState.asStateFlow()
    override val events: SharedFlow<KMPlayerEvent> = mutableEvents.asSharedFlow()
    override val capabilities: KMPlayerCapabilities = KMPlayerCapabilities(
        backend = KMBackendKind.GStreamer,
        video = videoAllowed,
        hls = hls,
        nativeVideoSurface = videoAllowed,
    )

    internal val pipelineHandle: ULong
        get() = kmplayer_gst_player_pipeline(handle)

    internal fun renderBgra(
        pixels: COpaquePointer,
        width: Int,
        height: Int,
        stride: Int,
        scale: KMVideoScale,
    ): Boolean = kmplayer_gst_player_render_bgra(
        handle,
        pixels,
        width,
        height,
        stride,
        scale.ordinal,
    ) != 0

    private val pollingJob: Job = scope.launch {
        var lastProgress = TimeSource.Monotonic.markNow()
        var generation = spectrumGeneration.value
        while (isActive && !closed) {
            val currentGeneration = spectrumGeneration.value
            if (currentGeneration != generation) {
                pendingSpectrum.clear()
                generation = currentGeneration
            }
            // Wait on the bus so spectrum messages can wake the worker immediately.
            val progressWaitMs = (ProgressRefreshMs - lastProgress.elapsedNow().inWholeMilliseconds).coerceAtLeast(0L)
            pollEvents(minOf(progressWaitMs, publishDueSpectrum(generation)).toUInt(), generation)
            if (lastProgress.elapsedNow().inWholeMilliseconds >= ProgressRefreshMs) {
                refreshProgress()
                lastProgress = TimeSource.Monotonic.markNow()
            }
        }
    }

    override suspend fun load(source: KMMediaSource, playWhenReady: Boolean): KMResult<Unit> = memScoped {
        if (closed) return@memScoped failure("released", "KMPlayer has been released")
        clearSpectrum()
        val readyFlag = if (playWhenReady) 1 else 0
        val ok = if (source.headers.isEmpty()) {
            kmplayer_gst_player_load(handle, source.uri.cstr.getPointer(this), readyFlag)
        } else {
            val entries = source.headers.entries.toList()
            val names = allocArray<CPointerVar<ByteVar>>(entries.size)
            val values = allocArray<CPointerVar<ByteVar>>(entries.size)
            entries.forEachIndexed { index, (name, value) ->
                names[index] = name.cstr.getPointer(this)
                values[index] = value.cstr.getPointer(this)
            }
            kmplayer_gst_player_load_with_headers(
                handle,
                source.uri.cstr.getPointer(this),
                names,
                values,
                entries.size,
                readyFlag,
            )
        }
        if (ok == 0) return@memScoped failure("gstreamer-load", "GStreamer rejected the media source")
        val previous = mutableState.value
        mutableState.value = KMPlayerState(
            mediaStatus = KMMediaStatus.Opening,
            playWhenReady = playWhenReady,
            isBuffering = true,
            volume = previous.volume,
            muted = previous.muted,
            uri = source.uri,
        )
        KMResult.Success(Unit)
    }

    override fun play(): KMResult<Unit> = nativeAction("gstreamer-play") {
        kmplayer_gst_player_play(handle)
    }.also { result ->
        if (result is KMResult.Success) mutableState.update { it.copy(playWhenReady = true) }
    }

    override fun pause(): KMResult<Unit> = nativeAction("gstreamer-pause") {
        kmplayer_gst_player_pause(handle)
    }.also { result ->
        if (result is KMResult.Success) mutableState.update { it.copy(playWhenReady = false) }
    }

    override fun stop(): KMResult<Unit> = nativeAction("gstreamer-stop") {
        clearSpectrum()
        kmplayer_gst_player_stop(handle)
    }.also { result ->
        if (result is KMResult.Success) {
            mutableState.update { it.copy(mediaStatus = KMMediaStatus.Idle, playWhenReady = false, isBuffering = false) }
        }
    }

    override fun seekTo(position: Duration): KMResult<Unit> = nativeAction("gstreamer-seek") {
        clearSpectrum()
        val wasBuffering = mutableState.value.isBuffering
        // A flushing seek discards the current buffer. The bus may only report
        // the next buffering percentage after the new data starts arriving.
        mutableState.update { it.copy(isBuffering = true) }
        val accepted = kmplayer_gst_player_seek_ms(handle, position.inWholeMilliseconds.coerceAtLeast(0L))
        if (accepted == 0) mutableState.update { it.copy(isBuffering = wasBuffering) }
        accepted
    }

    override fun setVolume(volume: Double): KMResult<Unit> {
        if (!volume.isFinite() || volume !in 0.0..KMPlayerMaxVolume)
            return failure("invalid-volume", "volume must be between 0 and ${KMPlayerMaxVolume.toInt()}")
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
            if (result is KMResult.Success) mutableState.update { it.copy(speed = speed) }
        }
    }

    override fun setVideoEnabled(enabled: Boolean): KMResult<Unit> {
        if (enabled && !videoAllowed) return failure("video-disabled", "Video is disabled for this player.")
        return nativeAction("gstreamer-video-mode") {
            kmplayer_gst_player_set_video_enabled(handle, if (enabled) 1 else 0)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        analyzer?.close()
        runBlocking { pollingJob.cancelAndJoin() }
        scope.cancel()
        kmplayer_gst_player_destroy(handle)
        mutableState.update { it.copy(mediaStatus = KMMediaStatus.Released, playWhenReady = false, isBuffering = false) }
    }

    private fun nativeAction(code: String, block: () -> Int): KMResult<Unit> {
        if (closed) return failure("released", "KMPlayer has been released")
        return if (block() != 0) KMResult.Success(Unit) else failure(code, "GStreamer operation failed")
    }

    private fun refreshProgress() {
        val position = kmplayer_gst_player_position_ms(handle)
        val duration = kmplayer_gst_player_duration_ms(handle)
        val buffered = kmplayer_gst_player_buffered_end_ms(handle)
        val seekable = kmplayer_gst_player_is_seekable(handle) != 0
        mutableState.update {
            it.copy(
                position = position.coerceAtLeast(0L).milliseconds,
                bufferedPosition = buffered.takeIf { value -> value >= 0L }?.milliseconds,
                duration = duration.takeIf { value -> value >= 0L }?.milliseconds,
                seekable = seekable,
                isLive = duration < 0L && it.mediaStatus == KMMediaStatus.Ready,
            )
        }
    }

    private fun clearSpectrum() {
        spectrumGeneration.update { it + 1 }
        analyzer?.clear()
    }

    private fun publishDueSpectrum(generation: Int): Long {
        if (pendingSpectrum.isEmpty() || !mutableState.value.isPlaying) return Long.MAX_VALUE
        val runningTimeUs = kmplayer_gst_player_running_time_us(handle)
        if (runningTimeUs < 0) return Long.MAX_VALUE
        var due: PendingSpectrum? = null
        while (pendingSpectrum.firstOrNull()?.let { it.runningTimeUs <= runningTimeUs } == true) {
            due = pendingSpectrum.removeFirst()
        }
        if (due != null && generation == spectrumGeneration.value) {
            analyzer?.publish(due.sampleRate, due.bands, due.peak)
        }
        val next = pendingSpectrum.firstOrNull() ?: return Long.MAX_VALUE
        // Round up for the bus's millisecond timeout, avoiding a busy loop near a sample.
        return (next.runningTimeUs - runningTimeUs + 999L) / 1_000L
    }

    private fun pollEvents(timeoutMs: UInt, generation: Int) {
        repeat(16) { index ->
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
                KMPLAYER_GST_EVENT_SPECTRUM.toInt() -> {
                    val active = analyzer ?: return@repeat
                    if (generation != spectrumGeneration.value) return@repeat
                    val bins = FloatArray(active.bandCount)
                    val sample = memScoped {
                        val sampleRate = alloc<IntVar>()
                        val runningTimeUs = alloc<LongVar>()
                        val peak = alloc<FloatVar>()
                        val count = bins.usePinned { pinned ->
                            kmplayer_gst_player_copy_spectrum(
                                handle, pinned.addressOf(0), bins.size, sampleRate.ptr, runningTimeUs.ptr, peak.ptr,
                            )
                        }
                        if (count == bins.size) {
                            PendingSpectrum(runningTimeUs.value, sampleRate.value, bins, peak.value.takeIf(Float::isFinite))
                        } else null
                    }
                    if (sample == null || generation != spectrumGeneration.value) return@repeat
                    if (sample.runningTimeUs < 0) active.publish(sample.sampleRate, sample.bands, sample.peak)
                    else {
                        // A flushing seek can reset the pipeline clock; discard earlier samples.
                        if (pendingSpectrum.lastOrNull()?.let { it.runningTimeUs > sample.runningTimeUs } == true)
                            pendingSpectrum.clear()
                        pendingSpectrum.addLast(sample)
                    }
                }
                KMPLAYER_GST_EVENT_READY.toInt() -> {
                    val position = kmplayer_gst_player_position_ms(handle)
                    val duration = kmplayer_gst_player_duration_ms(handle)
                    val buffered = kmplayer_gst_player_buffered_end_ms(handle)
                    val seekable = kmplayer_gst_player_is_seekable(handle) != 0
                    mutableState.update {
                        it.copy(
                            mediaStatus = KMMediaStatus.Ready,
                            isBuffering = false,
                            error = null,
                            position = position.coerceAtLeast(0L).milliseconds,
                            bufferedPosition = buffered.takeIf { value -> value >= 0L }?.milliseconds,
                            duration = duration.takeIf { value -> value >= 0L }?.milliseconds,
                            seekable = seekable,
                            isLive = duration < 0L,
                        )
                    }
                    mutableEvents.tryEmit(KMPlayerEvent.MediaLoaded)
                }
                KMPLAYER_GST_EVENT_ENDED.toInt() -> {
                    mutableState.update { it.copy(mediaStatus = KMMediaStatus.Ended, playWhenReady = false, isBuffering = false) }
                    mutableEvents.tryEmit(KMPlayerEvent.MediaEnded)
                }
                KMPLAYER_GST_EVENT_ERROR.toInt() -> {
                    val text = message.usePinned { it.addressOf(0).toKString() }
                    val error = KMPlayerError("gstreamer", text.ifBlank { "GStreamer playback failed" })
                    if (mutableState.value.mediaStatus != KMMediaStatus.Error) {
                        mutableState.update {
                            it.copy(
                                mediaStatus = KMMediaStatus.Error,
                                isBuffering = false,
                                playWhenReady = false,
                                error = error,
                            )
                        }
                        mutableEvents.tryEmit(KMPlayerEvent.PlaybackError(error))
                    }
                }
                KMPLAYER_GST_EVENT_BUFFERING.toInt() -> {
                    mutableState.update { it.copy(isBuffering = event.second < 100) }
                }
                KMPLAYER_GST_EVENT_TITLE.toInt() -> {
                    val title = message.usePinned { it.addressOf(0).toKString() }
                    mutableState.update { it.copy(title = title.takeIf(String::isNotBlank)) }
                }
            }
        }
    }

    private fun failure(code: String, message: String): KMResult.Failure =
        KMResult.Failure(KMPlayerError(code, message))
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
