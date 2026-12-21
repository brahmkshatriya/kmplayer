@file:OptIn(ExperimentalForeignApi::class)

package dev.brahmkshatriya.kmplayer.internal

import cnames.structs.kmplayer_gst_player
import dev.brahmkshatriya.kmplayer.KM_PLAYER_MAX_VOLUME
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
import dev.brahmkshatriya.kmplayer.gstreamer.kmplayer_gst_raw_callbacks
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.FloatVar
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.LongVar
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

private const val PROGRESS_REFRESH_MS = 100L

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
            val progressWaitMs = (PROGRESS_REFRESH_MS - lastProgress.elapsedNow().inWholeMilliseconds).coerceAtLeast(0L)
            pollEvents(minOf(progressWaitMs, publishDueSpectrum(generation)).toUInt(), generation)
            if (lastProgress.elapsedNow().inWholeMilliseconds >= PROGRESS_REFRESH_MS) {
                refreshProgress()
                lastProgress = TimeSource.Monotonic.markNow()
            }
        }
    }

    override suspend fun load(source: KMMediaSource, playWhenReady: Boolean): KMResult<Unit> = memScoped {
        if (closed) return@memScoped failure("released", "KMPlayer has been released")
        clearSpectrum()
        val readyFlag = if (playWhenReady) 1 else 0
        val ok = when {
            source.isMerged -> {
                val audioSrc = requireNotNull(source.mergedAudio)
                val videoSrc = requireNotNull(source.mergedVideo)
                val audioRawRef = audioSrc.rawStream?.let { StableRef.create(NativeGstRawBridge(it)) }
                val videoRawRef = videoSrc.rawStream?.let { StableRef.create(NativeGstRawBridge(it)) }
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
                }
                loaded
            }
            source.isRaw -> {
                val stream = requireNotNull(source.rawStream)
                val ref = StableRef.create(NativeGstRawBridge(stream))
                val cb = alloc<kmplayer_gst_raw_callbacks>()
                fillGstRawCallbacks(cb, stream, ref)
                val loaded = kmplayer_gst_player_load_raw(handle, cb.ptr, readyFlag)
                if (loaded == 0) {
                    runCatching { ref.get().close() }
                    ref.dispose()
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
                KMPLAYER_GST_EVENT_SPECTRUM.toInt() -> handleSpectrumEvent(generation)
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
                KMPLAYER_GST_EVENT_ERROR.toInt() -> handleErrorEvent(message)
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

    private fun handleErrorEvent(message: ByteArray) {
        val text = message.usePinned { it.addressOf(0).toKString() }
        val error = KMPlayerError("gstreamer", text.ifBlank { "GStreamer playback failed" })
        if (mutableState.value.mediaStatus == KMMediaStatus.Error) return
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

    private fun handleSpectrumEvent(generation: Int) {
        val active = analyzer ?: return
        if (generation != spectrumGeneration.value) return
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
        if (sample == null || generation != spectrumGeneration.value) return
        if (sample.runningTimeUs < 0) {
            active.publish(sample.sampleRate, sample.bands, sample.peak)
            return
        }
        // A flushing seek can reset the pipeline clock; discard earlier samples.
        if (pendingSpectrum.lastOrNull()?.let { it.runningTimeUs > sample.runningTimeUs } == true) {
            pendingSpectrum.clear()
        }
        pendingSpectrum.addLast(sample)
    }

    private fun failure(code: String, message: String): KMResult.Failure =
        KMResult.Failure(KMPlayerError(code, message))
}

internal class NativeGstRawBridge(
    private val stream: KMByteStream,
) {
    private var reader: KMByteReader? = null
    private var buffered: ByteArray? = null
    private var bufferedOffset: Int = 0
    private var currentOffset: Long = 0L

    fun readInto(dst: CPointer<UByteVar>, maxBytes: Int): Int {
        if (maxBytes <= 0) return 0
        return try {
            var chunk = buffered
            while (chunk == null || bufferedOffset >= chunk.size) {
                val active = reader ?: runBlocking { stream.open(offset = currentOffset, length = null) }.also { reader = it }
                val next = runBlocking { active.read(maxBytes.coerceIn(4096, 64 * 1024)) } ?: return 0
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
            -1
        }
    }

    fun seekTo(offset: Long): Int {
        if (!stream.seekable || offset < 0L) return 0
        val total = stream.contentLength
        if (total != null && offset > total) return 0
        return try {
            val old = reader
            reader = null
            buffered = null
            bufferedOffset = 0
            if (old != null) runBlocking { runCatching { old.close() } }
            reader = runBlocking { stream.open(offset = offset, length = null) }
            currentOffset = offset
            1
        } catch (_: Throwable) {
            0
        }
    }

    fun close() {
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
