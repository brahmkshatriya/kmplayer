package dev.brahmkshatriya.kmplayer.internal

import com.sun.jna.Memory
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import dev.brahmkshatriya.kmplayer.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.File
import java.net.URI
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** All native calls, including creation, rendering and disposal, share one owner thread. */
internal class JvmNativeKMPlayerBackend private constructor(
    private val config: KMPlayerConfig,
    private val bridge: JvmNativePlayerBridge,
    private val kind: KMBackendKind,
) : JvmKMPlayerBackend {
    @Volatile private var ownerThread: Thread? = null
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "KMPlayer-$kind").apply { isDaemon = true; ownerThread = this }
    }
    private val dispatcher = executor.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val closed = AtomicBoolean(false)
    private var handle: Pointer? = null
    private var audioHandle: Pointer? = null
    private val rawServers = mutableListOf<JvmRawStreamServer>()
    private val mutableState = MutableStateFlow(KMPlayerState())
    private val mutableEvents = MutableSharedFlow<KMPlayerEvent>(extraBufferCapacity = 16)
    private val mutableFrames = MutableStateFlow<KMVideoFrame?>(null)
    override val state: StateFlow<KMPlayerState> = mutableState.asStateFlow()
    override val events: SharedFlow<KMPlayerEvent> = mutableEvents.asSharedFlow()
    override val videoFrames: StateFlow<KMVideoFrame?> = mutableFrames.asStateFlow()
    override lateinit var capabilities: KMPlayerCapabilities
        private set
    private var videoEnabled = config.audioOnly == false
    private var analyzer: KMPcmSpectrumAnalyzer? = null
    private var analyzerPollNanos: Long = 16_000_000L
    private var frameMemory: Memory? = null
    private var frameWidth = 0
    private var frameHeight = 0
    private var sourceLoaded = false
    private var videoSourceLoaded = false
    private var audioBuffering = false
    private var videoBuffering = false
    private var currentResolvedUri: String? = null
    private var currentHeaders: Map<String, String> = emptyMap()
    private var currentVideoUri: String? = null
    private var currentVideoHeaders: Map<String, String> = emptyMap()
    private var pendingRestore: Duration? = null
    private var pendingSeek: Pair<Long, Long>? = null
    private var nextProgressNanos = 0L
    private var nextAudioNanos = 0L
    private var nextSyncNanos = 0L
    private val errorBytes = ByteArray(2048)
    private val errorSize = JvmSizeT(errorBytes.size.toLong())
    private val pcm = FloatArray(8192)
    private val sampleRate = IntByReference()

    private val isMergedMode: Boolean get() = audioHandle != null
    private val masterHandle: Pointer? get() = audioHandle ?: handle

    internal val nativeHandle: Long?
        get() = if (closed.get()) null else runCatching {
            execute { handle?.takeUnless { closed.get() }?.let(bridge::player_native_handle)?.let(Pointer::nativeValue) }
        }.getOrNull()

    private fun initialize(): KMResult<Unit> = action {
        val created = newHandle(audioOnly = !videoEnabled) ?: return@action failure("native-player-create", nativeError())
        handle = created
        val hls = bridge.player_has_hls(created) != 0
        if (config.requireHls && !hls) return@action failure(
            "hls-unavailable",
            "This $kind installation does not report HLS playback support. Windows N editions may require the Media Feature Pack.",
        )
        capabilities = KMPlayerCapabilities(
            kind,
            video = config.audioOnly != true,
            hls = hls,
            nativeVideoSurface = config.audioOnly != true,
        )
        scope.launch {
            while (isActive && !closed.get()) {
                try {
                    tickPollingLoop()
                } catch (error: Exception) {
                    reportError("native-playback", error.message ?: "Native playback failed")
                }
                val videoActive = videoEnabled && (if (isMergedMode) videoSourceLoaded else sourceLoaded)
                delay(if (videoActive) 16.milliseconds else if (analyzer != null) 25.milliseconds else 100.milliseconds)
            }
        }
        KMResult.Success(Unit)
    }

    private fun tickPollingLoop() {
        val now = System.nanoTime()
        val mergedAudio = audioHandle
        if (mergedAudio != null) {
            tickMergedLoop(mergedAudio, now)
        } else {
            handle?.let { tickSingleLoop(it, now) }
        }
    }

    private fun tickMergedLoop(mergedAudio: Pointer, now: Long) {
        val video = handle
        if (now >= nextProgressNanos) {
            pollMergedAudioEvents(mergedAudio)
            if (video != null && videoEnabled) pollMergedVideoEvents(video, mergedAudio)
            refreshMergedProgress(mergedAudio, video)
            if (video != null && videoEnabled && sourceLoaded && videoSourceLoaded &&
                mutableState.value.playWhenReady && now >= nextSyncNanos
            ) {
                syncMergedVideo(mergedAudio, video)
                nextSyncNanos = now + 500_000_000L
            }
            nextProgressNanos = now + 100_000_000L
        }
        if (analyzer != null && now >= nextAudioNanos) {
            captureAudio(mergedAudio)
            nextAudioNanos = now + analyzerPollNanos
        }
        if (videoEnabled && video != null && videoSourceLoaded) captureVideo(video)
    }

    private fun tickSingleLoop(player: Pointer, now: Long) {
        if (now >= nextProgressNanos) {
            pollEvents(player)
            refreshProgress(player)
            nextProgressNanos = now + 100_000_000L
        }
        if (analyzer != null && now >= nextAudioNanos) {
            captureAudio(player)
            nextAudioNanos = now + analyzerPollNanos
        }
        if (videoEnabled && sourceLoaded) captureVideo(player)
    }

    private fun newHandle(audioOnly: Boolean): Pointer? {
        errorBytes.fill(0)
        return bridge.player_create(if (audioOnly) 1 else 0, errorBytes, errorSize)
    }

    private fun resolveSource(
        source: KMMediaSource,
        createdServers: MutableList<JvmRawStreamServer>,
    ): KMResult<Pair<String, Map<String, String>>> {
        val raw = source.rawStream
        if (raw != null) {
            return try {
                val server = JvmRawStreamServer(raw, source.mimeType)
                createdServers += server
                KMResult.Success(server.url to emptyMap())
            } catch (error: Exception) {
                failure("native-raw-server", "Could not start local raw stream server: ${error.message}")
            }
        }
        val uri = runCatching {
            URI(source.uri).let { if (it.scheme == null) File(source.uri).toURI().toString() else it.toString() }
        }.getOrElse { return failure("invalid-uri", "Invalid media URI: ${it.message}") }
        return KMResult.Success(uri to source.headers.toMap())
    }

    override suspend fun load(source: KMMediaSource, playWhenReady: Boolean): KMResult<Unit> {
        if (closed.get()) return released()
        return withContext(dispatcher) { loadSource(source, playWhenReady) }
    }

    private fun loadSource(source: KMMediaSource, playWhenReady: Boolean): KMResult<Unit> = action {
        val newServers = mutableListOf<JvmRawStreamServer>()
        val previous = mutableState.value

        if (source.isMerged) {
            val audioResolved = when (val res = resolveSource(requireNotNull(source.mergedAudio), newServers)) {
                is KMResult.Success -> res.value
                is KMResult.Failure -> {
                    newServers.forEach(JvmRawStreamServer::close)
                    return@action res
                }
            }
            val videoResolved = when (val res = resolveSource(requireNotNull(source.mergedVideo), newServers)) {
                is KMResult.Success -> res.value
                is KMResult.Failure -> {
                    newServers.forEach(JvmRawStreamServer::close)
                    return@action res
                }
            }
            val nextAudio = newHandle(audioOnly = true)
            if (nextAudio == null) {
                newServers.forEach(JvmRawStreamServer::close)
                return@action failure("native-player-create", nativeError())
            }
            val configured = configure(nextAudio, previous)
            if (configured is KMResult.Failure || loadBridge(nextAudio, audioResolved.first, audioResolved.second) == 0) {
                bridge.player_destroy(nextAudio)
                newServers.forEach(JvmRawStreamServer::close)
                return@action (configured as? KMResult.Failure) ?: failure("native-load", "$kind rejected the merged audio source")
            }

            val nextVideo = newHandle(audioOnly = !videoEnabled)
            if (nextVideo == null) {
                bridge.player_destroy(nextAudio)
                newServers.forEach(JvmRawStreamServer::close)
                return@action failure("native-player-create", nativeError())
            }
            bridge.player_set_muted(nextVideo, 1)
            bridge.player_set_volume(nextVideo, 0.0)
            if (videoEnabled && loadBridge(nextVideo, videoResolved.first, videoResolved.second) == 0) {
                bridge.player_destroy(nextVideo)
                bridge.player_destroy(nextAudio)
                newServers.forEach(JvmRawStreamServer::close)
                return@action failure("native-load", "$kind rejected the merged video source")
            }

            val oldHandle = handle
            val oldAudio = audioHandle
            handle = nextVideo
            audioHandle = nextAudio
            oldHandle?.let(bridge::player_destroy)
            oldAudio?.let(bridge::player_destroy)
            replaceRawServers(newServers)

            currentResolvedUri = audioResolved.first
            currentHeaders = audioResolved.second
            currentVideoUri = videoResolved.first
            currentVideoHeaders = videoResolved.second
            analyzer?.reset()
            sourceLoaded = false
            videoSourceLoaded = !videoEnabled
            audioBuffering = true
            videoBuffering = videoEnabled
            pendingRestore = null
            pendingSeek = null
            mutableFrames.value = null
            mutableState.value = KMPlayerState(
                mediaStatus = KMMediaStatus.Opening,
                uri = source.uri,
                playWhenReady = playWhenReady,
                isBuffering = true,
                volume = previous.volume,
                muted = previous.muted,
                speed = previous.speed,
            )
            nextProgressNanos = 0
            nextSyncNanos = 0
            return@action KMResult.Success(Unit)
        }

        val resolved = when (val res = resolveSource(source, newServers)) {
            is KMResult.Success -> res.value
            is KMResult.Failure -> {
                newServers.forEach(JvmRawStreamServer::close)
                return@action res
            }
        }
        // A fresh engine gives every source its own callback queue. Late completion/error
        // notifications from the old source cannot be attributed to the new source.
        val next = newHandle(audioOnly = !videoEnabled)
        if (next == null) {
            newServers.forEach(JvmRawStreamServer::close)
            return@action failure("native-player-create", nativeError())
        }
        val configured = configure(next, previous)
        if (configured is KMResult.Failure || loadBridge(next, resolved.first, resolved.second) == 0) {
            bridge.player_destroy(next)
            newServers.forEach(JvmRawStreamServer::close)
            return@action (configured as? KMResult.Failure) ?: failure("native-load", "$kind rejected the media source")
        }
        val old = handle
        val oldAudio = audioHandle
        handle = next
        audioHandle = null
        old?.let(bridge::player_destroy)
        oldAudio?.let(bridge::player_destroy)
        replaceRawServers(newServers)

        currentResolvedUri = resolved.first
        currentHeaders = resolved.second
        currentVideoUri = null
        currentVideoHeaders = emptyMap()
        analyzer?.reset()
        sourceLoaded = false
        videoSourceLoaded = false
        audioBuffering = true
        videoBuffering = false
        pendingRestore = null
        pendingSeek = null
        mutableFrames.value = null
        mutableState.value = KMPlayerState(
            mediaStatus = KMMediaStatus.Opening,
            uri = source.uri,
            playWhenReady = playWhenReady,
            isBuffering = true,
            volume = previous.volume,
            muted = previous.muted,
            speed = previous.speed,
        )
        nextProgressNanos = 0
        KMResult.Success(Unit)
    }

    private fun replaceRawServers(next: List<JvmRawStreamServer>) {
        rawServers.forEach(JvmRawStreamServer::close)
        rawServers.clear()
        rawServers.addAll(next)
    }

    private fun configure(player: Pointer, state: KMPlayerState): KMResult<Unit> {
        if (bridge.player_set_volume(player, state.volume / 100.0) == 0 ||
            bridge.player_set_muted(player, if (state.muted) 1 else 0) == 0
        ) {
            return failure("native-settings", "$kind rejected the volume or mute setting")
        }
        if (analyzer != null && bridge.player_set_audio_analysis(player, 1) == 0) {
            return failure("audio-analysis-unavailable", "Could not restore the native audio sample tap")
        }
        return KMResult.Success(Unit)
    }

    override fun play(): KMResult<Unit> = action {
        val player = masterHandle ?: return@action released()
        val state = mutableState.value
        if (state.uri == null) return@action failure("no-source", "Load a media source before playing")
        if (state.mediaStatus == KMMediaStatus.Ended) {
            if (bridge.player_seek_ms(player, 0) == 0) return@action failure("native-seek", "$kind rejected the seek")
            if (isMergedMode && videoEnabled && videoSourceLoaded) handle?.let { bridge.player_seek_ms(it, 0) }
        }
        if (state.mediaStatus == KMMediaStatus.Opening) {
            mutableState.update { it.copy(playWhenReady = true) }
            return@action KMResult.Success(Unit)
        }
        val result = result(bridge.player_play(player), "play")
        if (result is KMResult.Success) {
            if (isMergedMode && videoEnabled && videoSourceLoaded) {
                handle?.let { video ->
                    bridge.player_seek_ms(video, bridge.player_position_ms(player).coerceAtLeast(0L))
                    bridge.player_play(video)
                }
            }
            mutableState.update { it.copy(playWhenReady = true, mediaStatus = KMMediaStatus.Ready, isBuffering = false) }
        }
        result
    }

    override fun pause(): KMResult<Unit> = action {
        val player = masterHandle ?: return@action released()
        val result = result(bridge.player_pause(player), "pause")
        if (result is KMResult.Success) {
            if (isMergedMode) handle?.let(bridge::player_pause)
            mutableState.update { it.copy(playWhenReady = false, isBuffering = false) }
        }
        result
    }

    override fun stop(): KMResult<Unit> = action {
        val player = masterHandle ?: return@action released()
        val result = result(if (sourceLoaded) bridge.player_stop(player) else bridge.player_pause(player), "stop")
        if (result is KMResult.Success) {
            if (isMergedMode) {
                handle?.let { if (videoSourceLoaded) bridge.player_stop(it) else bridge.player_pause(it) }
            }
            analyzer?.reset()
            pendingSeek = null
            pendingRestore = if (sourceLoaded) null else Duration.ZERO
            mutableFrames.value = null
            mutableState.update {
                it.copy(
                    mediaStatus = KMMediaStatus.Idle,
                    position = Duration.ZERO,
                    playWhenReady = false,
                    isBuffering = false,
                )
            }
        }
        result
    }

    override fun seekTo(position: Duration): KMResult<Unit> = action {
        if (mutableState.value.uri == null) return@action failure("no-source", "Load a media source before seeking")
        val target = position.coerceAtLeast(Duration.ZERO).inWholeMilliseconds
        if (!sourceLoaded) {
            pendingRestore = target.milliseconds
            mutableState.update { it.copy(position = target.milliseconds) }
            return@action KMResult.Success(Unit)
        }
        seek(target)
    }

    private fun seek(target: Long): KMResult<Unit> {
        val player = masterHandle ?: return released()
        val result = result(bridge.player_seek_ms(player, target), "seek")
        if (result is KMResult.Success) {
            if (isMergedMode && videoEnabled && videoSourceLoaded) {
                handle?.let { bridge.player_seek_ms(it, target) }
            }
            analyzer?.reset()
            pendingSeek = target to System.nanoTime()
            mutableState.update {
                val nextStatus = if (it.mediaStatus == KMMediaStatus.Ended) KMMediaStatus.Ready else it.mediaStatus
                it.copy(mediaStatus = nextStatus, position = target.milliseconds)
            }
        }
        return result
    }

    override fun setVolume(volume: Double): KMResult<Unit> = action {
        if (!volume.isFinite() || volume !in 0.0..KM_PLAYER_MAX_VOLUME) {
            return@action failure("invalid-volume", "volume must be between 0 and ${KM_PLAYER_MAX_VOLUME.toInt()}")
        }
        val player = masterHandle ?: return@action released()
        val result = result(bridge.player_set_volume(player, volume / 100.0), "volume")
        if (result is KMResult.Success) mutableState.update { it.copy(volume = volume) }
        result
    }

    override fun setMuted(muted: Boolean): KMResult<Unit> = action {
        val player = masterHandle ?: return@action released()
        val result = result(bridge.player_set_muted(player, if (muted) 1 else 0), "mute")
        if (result is KMResult.Success) mutableState.update { it.copy(muted = muted) }
        result
    }

    override fun setSpeed(speed: Double): KMResult<Unit> = action {
        if (!speed.isFinite() || speed <= 0) return@action failure("invalid-speed", "speed must be a positive finite value")
        val player = masterHandle ?: return@action released()
        val result = if (sourceLoaded) result(bridge.player_set_speed(player, speed), "speed") else KMResult.Success(Unit)
        if (result is KMResult.Success) {
            if (isMergedMode && videoEnabled && videoSourceLoaded) {
                handle?.let { bridge.player_set_speed(it, speed) }
            }
            mutableState.update { it.copy(speed = speed) }
        }
        result
    }

    override fun setVideoEnabled(enabled: Boolean): KMResult<Unit> = action {
        if (enabled && config.audioOnly == true) return@action failure("video-disabled", "Video is disabled for this player")
        if (enabled == videoEnabled) return@action KMResult.Success(Unit)

        if (isMergedMode) {
            videoEnabled = enabled
            val nextVideo = newHandle(audioOnly = !enabled)
            if (nextVideo == null) {
                videoEnabled = !enabled
                return@action failure("native-video-mode", nativeError())
            }
            bridge.player_set_muted(nextVideo, 1)
            bridge.player_set_volume(nextVideo, 0.0)
            val videoUri = currentVideoUri
            if (enabled && videoUri != null && loadBridge(nextVideo, videoUri, currentVideoHeaders) == 0) {
                bridge.player_destroy(nextVideo)
                videoEnabled = !enabled
                return@action failure("native-video-mode", "Could not restore merged video stream")
            }
            val oldVideo = handle
            handle = nextVideo
            oldVideo?.let(bridge::player_destroy)
            videoSourceLoaded = !enabled
            videoBuffering = enabled && videoUri != null
            if (!enabled) {
                mutableFrames.value = null
                mutableState.update { it.copy(videoWidth = null, videoHeight = null, isBuffering = audioBuffering) }
            }
            nextProgressNanos = 0
            nextSyncNanos = 0
            return@action KMResult.Success(Unit)
        }

        if (bridge is JvmAvPlayerBridge) {
            val result = result(bridge.player_set_video_enabled(handle!!, if (enabled) 1 else 0), "video-mode")
            if (result is KMResult.Success) {
                videoEnabled = enabled
                if (!enabled) {
                    mutableFrames.value = null
                    mutableState.update { it.copy(videoWidth = null, videoHeight = null) }
                }
                nextProgressNanos = 0
            }
            return@action result
        }
        val snapshot = mutableState.value
        videoEnabled = enabled
        val next = newHandle(audioOnly = !enabled)
        if (next == null) {
            videoEnabled = !enabled
            return@action failure("native-video-mode", nativeError())
        }
        val settings = configure(next, snapshot)
        val uri = currentResolvedUri
        if (settings is KMResult.Failure || (uri != null && loadBridge(next, uri, currentHeaders) == 0)) {
            bridge.player_destroy(next)
            videoEnabled = !enabled
            return@action (settings as? KMResult.Failure)
                ?: failure("native-video-mode", "Could not restore the source after changing video mode")
        }
        val old = handle
        handle = next
        old?.let(bridge::player_destroy)
        analyzer?.reset()
        pendingRestore = if (uri != null && snapshot.seekable) snapshot.position else null
        if (uri != null) mutableState.update { it.copy(isBuffering = true, videoWidth = null, videoHeight = null) }
        if (!enabled) mutableFrames.value = null
        nextProgressNanos = 0
        KMResult.Success(Unit)
    }

    override fun createAudioAnalyzer(config: KMAudioAnalyzerConfig): KMResult<KMAudioAnalyzer> = action {
        if (analyzer != null) return@action failure("audio-analyzer-active", "Close the existing analyzer first")
        val player = masterHandle ?: return@action released()
        if (bridge.player_set_audio_analysis(player, 1) == 0) {
            return@action failure("audio-analysis-unavailable", "Decoded audio analysis is unavailable on this $kind player")
        }
        val created = KMPcmSpectrumAnalyzer(config) {
            disableAudioAnalysis()
        }
        analyzerPollNanos = (1_000_000_000L / config.updateRateHz).coerceIn(4_000_000L, 16_000_000L)
        analyzer = created
        KMResult.Success(created)
    }

    private fun disableAudioAnalysis() {
        if (closed.get()) return
        try {
            execute {
                if (!closed.get()) {
                    masterHandle?.let { bridge.player_set_audio_analysis(it, 0) }
                    analyzer = null
                }
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun pollMergedAudioEvents(audio: Pointer) {
        repeat(16) {
            errorBytes.fill(0)
            when (bridge.player_poll_event(audio, errorBytes, errorSize)) {
                0 -> return
                1 -> handleMergedAudioReady(audio)
                2 -> {
                    if (mutableState.value.mediaStatus in setOf(KMMediaStatus.Idle, KMMediaStatus.Error, KMMediaStatus.Ended)) return@repeat
                    handle?.let(bridge::player_pause)
                    refreshMergedProgress(audio, handle)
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
                3 -> reportError("native-playback", nativeError())
                4 -> {
                    if (mutableState.value.mediaStatus in setOf(KMMediaStatus.Idle, KMMediaStatus.Error, KMMediaStatus.Ended)) return@repeat
                    audioBuffering = true
                    handle?.let(bridge::player_pause)
                    mutableState.update { it.copy(isBuffering = true) }
                }
                5 -> {
                    if (mutableState.value.mediaStatus in setOf(KMMediaStatus.Idle, KMMediaStatus.Error, KMMediaStatus.Ended)) return@repeat
                    audioBuffering = false
                    if (mutableState.value.playWhenReady && videoEnabled && videoSourceLoaded) {
                        handle?.let(bridge::player_play)
                    }
                    refreshMergedProgress(audio, handle, isBuffering = videoEnabled && videoBuffering)
                }
            }
        }
    }

    private fun handleMergedAudioReady(audio: Pointer) {
        val saved = mutableState.value
        val firstLoad = !sourceLoaded
        sourceLoaded = true
        audioBuffering = false
        if (bridge.player_set_speed(audio, saved.speed) == 0) {
            reportError("native-speed", "$kind rejected the playback rate")
            return
        }
        val restore = pendingRestore
        if (restore != null) {
            val seek = seek(restore.inWholeMilliseconds)
            pendingRestore = null
            if (seek is KMResult.Failure) {
                reportError(seek.error.code, seek.error.message)
                return
            }
        }
        if (saved.mediaStatus in setOf(KMMediaStatus.Idle, KMMediaStatus.Error, KMMediaStatus.Ended)) return
        if (saved.playWhenReady) {
            if (bridge.player_play(audio) == 0) reportError("native-play", "$kind could not start playback")
            if (videoEnabled && videoSourceLoaded) {
                handle?.let { video ->
                    bridge.player_seek_ms(video, bridge.player_position_ms(audio).coerceAtLeast(0L))
                    bridge.player_play(video)
                }
            }
        }
        if (mutableState.value.mediaStatus != KMMediaStatus.Error) {
            refreshMergedProgress(
                audio = audio,
                video = handle,
                mediaStatus = KMMediaStatus.Ready,
                isBuffering = videoEnabled && videoBuffering,
                clearError = true,
            )
            if (firstLoad) mutableEvents.tryEmit(KMPlayerEvent.MediaLoaded)
        }
    }

    private fun pollMergedVideoEvents(video: Pointer, audio: Pointer) {
        repeat(16) {
            errorBytes.fill(0)
            when (bridge.player_poll_event(video, errorBytes, errorSize)) {
                0 -> return
                1 -> {
                    videoSourceLoaded = true
                    videoBuffering = false
                    bridge.player_set_muted(video, 1)
                    bridge.player_set_volume(video, 0.0)
                    bridge.player_set_speed(video, mutableState.value.speed)
                    val targetMs = if (sourceLoaded) bridge.player_position_ms(audio).coerceAtLeast(0L) else 0L
                    if (targetMs > 0L) bridge.player_seek_ms(video, targetMs)
                    if (mutableState.value.playWhenReady && sourceLoaded && !audioBuffering) {
                        bridge.player_play(video)
                    } else {
                        bridge.player_pause(video)
                    }
                    mutableState.update { it.copy(isBuffering = audioBuffering) }
                }
                2 -> {
                    videoBuffering = false
                }
                3 -> reportError("native-playback", nativeError())
                4 -> {
                    videoBuffering = true
                    mutableState.update { it.copy(isBuffering = true) }
                }
                5 -> {
                    videoBuffering = false
                    mutableState.update { it.copy(isBuffering = audioBuffering) }
                }
            }
        }
    }

    private fun syncMergedVideo(audio: Pointer, video: Pointer) {
        val audioPos = bridge.player_position_ms(audio)
        val videoPos = bridge.player_position_ms(video)
        if (audioPos >= 0L && videoPos >= 0L && abs(videoPos - audioPos) > 200L) {
            val videoDur = bridge.player_duration_ms(video)
            val clamped = if (videoDur > 0L) audioPos.coerceIn(0L, videoDur) else audioPos
            bridge.player_seek_ms(video, clamped)
        }
    }

    private fun refreshMergedProgress(
        audio: Pointer,
        video: Pointer?,
        mediaStatus: KMMediaStatus? = null,
        isBuffering: Boolean? = null,
        clearError: Boolean = false,
    ) {
        if (mediaStatus == null && mutableState.value.mediaStatus !in setOf(KMMediaStatus.Ready, KMMediaStatus.Opening)) return
        val position = bridge.player_position_ms(audio).coerceAtLeast(0)
        val pending = pendingSeek
        val seeking = pending != null && abs(position - pending.first) > 500 && System.nanoTime() - pending.second < 5_000_000_000L
        if (!seeking) pendingSeek = null
        val audioDur = bridge.player_duration_ms(audio).takeIf { it > 0 }
        val videoDur = video?.takeIf { videoEnabled && videoSourceLoaded }?.let { bridge.player_duration_ms(it).takeIf { d -> d > 0 } }
        val duration = listOfNotNull(audioDur, videoDur).maxOrNull()
        mutableState.update {
            it.copy(
                mediaStatus = mediaStatus ?: it.mediaStatus,
                isBuffering = isBuffering ?: it.isBuffering,
                error = if (clearError) null else it.error,
                position = if (seeking || pendingRestore != null) it.position else position.milliseconds,
                duration = duration?.milliseconds,
                bufferedPosition = bridge.player_buffered_end_ms(audio).takeIf { value -> value >= 0 }?.milliseconds,
                seekable = bridge.player_is_seekable(audio) != 0,
                isLive = sourceLoaded && bridge.player_is_live(audio) != 0,
                videoWidth = if (videoEnabled && video != null) bridge.player_video_width(video).takeIf { value -> value > 0 } else null,
                videoHeight = if (videoEnabled && video != null) bridge.player_video_height(video).takeIf { value -> value > 0 } else null,
            )
        }
    }

    private fun pollEvents(player: Pointer) {
        repeat(16) {
            errorBytes.fill(0)
            when (bridge.player_poll_event(player, errorBytes, errorSize)) {
                0 -> return
                1 -> handleSingleReady(player)
                2 -> {
                    if (mutableState.value.mediaStatus in setOf(KMMediaStatus.Idle, KMMediaStatus.Error, KMMediaStatus.Ended)) return@repeat
                    refreshProgress(player)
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
                3 -> reportError("native-playback", nativeError())
                4 -> {
                    if (mutableState.value.mediaStatus !in setOf(KMMediaStatus.Idle, KMMediaStatus.Error, KMMediaStatus.Ended)) {
                        mutableState.update { it.copy(isBuffering = true) }
                    }
                }
                5 -> {
                    if (mutableState.value.mediaStatus !in setOf(KMMediaStatus.Idle, KMMediaStatus.Error, KMMediaStatus.Ended)) {
                        refreshProgress(player, isBuffering = false)
                    }
                }
            }
        }
    }

    private fun handleSingleReady(player: Pointer) {
        val saved = mutableState.value
        val firstLoad = !sourceLoaded
        sourceLoaded = true
        if (bridge.player_set_speed(player, saved.speed) == 0) {
            reportError("native-speed", "$kind rejected the playback rate")
            return
        }
        val restore = pendingRestore
        if (restore != null) {
            val seek = seek(restore.inWholeMilliseconds)
            pendingRestore = null
            if (seek is KMResult.Failure) {
                reportError(seek.error.code, seek.error.message)
                return
            }
        }
        if (saved.mediaStatus in setOf(KMMediaStatus.Idle, KMMediaStatus.Error, KMMediaStatus.Ended)) return
        if (saved.playWhenReady && bridge.player_play(player) == 0) reportError("native-play", "$kind could not start playback")
        if (mutableState.value.mediaStatus != KMMediaStatus.Error) {
            refreshProgress(
                player = player,
                mediaStatus = KMMediaStatus.Ready,
                isBuffering = false,
                clearError = true,
            )
            if (firstLoad) mutableEvents.tryEmit(KMPlayerEvent.MediaLoaded)
        }
    }

    private fun refreshProgress(
        player: Pointer,
        mediaStatus: KMMediaStatus? = null,
        isBuffering: Boolean? = null,
        clearError: Boolean = false,
    ) {
        if (mediaStatus == null && mutableState.value.mediaStatus !in setOf(KMMediaStatus.Ready, KMMediaStatus.Opening)) return
        val position = bridge.player_position_ms(player).coerceAtLeast(0)
        val pending = pendingSeek
        val seeking = pending != null && abs(position - pending.first) > 500 && System.nanoTime() - pending.second < 5_000_000_000L
        if (!seeking) pendingSeek = null
        mutableState.update {
            it.copy(
                mediaStatus = mediaStatus ?: it.mediaStatus,
                isBuffering = isBuffering ?: it.isBuffering,
                error = if (clearError) null else it.error,
                position = if (seeking || pendingRestore != null) it.position else position.milliseconds,
                duration = bridge.player_duration_ms(player).takeIf { value -> value > 0 }?.milliseconds,
                bufferedPosition = bridge.player_buffered_end_ms(player).takeIf { value -> value >= 0 }?.milliseconds,
                seekable = bridge.player_is_seekable(player) != 0,
                isLive = sourceLoaded && bridge.player_is_live(player) != 0,
                videoWidth = if (videoEnabled) bridge.player_video_width(player).takeIf { value -> value > 0 } else null,
                videoHeight = if (videoEnabled) bridge.player_video_height(player).takeIf { value -> value > 0 } else null,
            )
        }
    }

    private fun captureAudio(player: Pointer) {
        val active = analyzer ?: return
        val count = bridge.player_copy_audio_samples(player, pcm, pcm.size, sampleRate)
        if (count in 1..pcm.size && sampleRate.value > 0) active.offerOwned(pcm.copyOf(count), sampleRate.value)
    }

    private fun captureVideo(player: Pointer) {
        val width = mutableState.value.videoWidth ?: return
        val height = mutableState.value.videoHeight ?: return
        val bytes = width.toLong() * height * 4
        if (width <= 0 || height <= 0 || bytes > 256L * 1024 * 1024) return
        if (frameWidth != width || frameHeight != height) {
            frameMemory?.close()
            frameMemory = Memory(bytes)
            frameWidth = width
            frameHeight = height
        }
        val memory = frameMemory ?: return
        if (bridge.player_copy_video_frame(player, memory, width, height, width * 4) != 0) {
            mutableFrames.value = KMVideoFrame(width, height, memory.getByteArray(0, bytes.toInt()))
        }
    }

    private fun reportError(code: String, message: String) {
        if (mutableState.value.mediaStatus == KMMediaStatus.Error) return
        val error = KMPlayerError(code, message)
        mutableState.update { it.copy(mediaStatus = KMMediaStatus.Error, playWhenReady = false, isBuffering = false, error = error) }
        mutableEvents.tryEmit(KMPlayerEvent.PlaybackError(error))
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        scope.cancel()
        dispatcher.use {
            execute {
                analyzer?.close(); analyzer = null
                audioHandle?.let(bridge::player_destroy); audioHandle = null
                handle?.let(bridge::player_destroy); handle = null
                replaceRawServers(emptyList())
                frameMemory?.close(); frameMemory = null
                mutableFrames.value = null
                mutableState.update { it.copy(mediaStatus = KMMediaStatus.Released, playWhenReady = false, isBuffering = false) }
            }
        }
    }

    private fun <T> execute(block: () -> T): T {
        if (Thread.currentThread() === ownerThread) return block()
        try {
            return executor.submit(Callable(block)).get()
        } catch (error: ExecutionException) {
            throw error.cause ?: error
        }
    }

    private fun <T> action(block: () -> KMResult<T>): KMResult<T> {
        if (closed.get()) return released()
        return try {
            execute { if (closed.get()) released() else block() }
        } catch (error: RejectedExecutionException) {
            released()
        } catch (error: Exception) {
            failure("native-player", error.message ?: "$kind operation failed")
        }
    }

    private fun loadBridge(player: Pointer, uri: String, headers: Map<String, String>): Int {
        if (headers.isEmpty()) return bridge.player_load(player, uri, 0)
        val entries = headers.entries.toList()
        val names = entries.map { it.key }.toTypedArray()
        val values = entries.map { it.value }.toTypedArray()
        return bridge.player_load_with_headers(player, uri, names, values, entries.size, 0)
    }

    private fun nativeError(): String =
        errorBytes.takeWhile { it != 0.toByte() }.toByteArray().toString(Charsets.UTF_8).ifBlank { "$kind operation failed" }

    private fun result(value: Int, operation: String): KMResult<Unit> =
        if (value != 0) KMResult.Success(Unit) else failure("native-$operation", "$kind rejected $operation")

    companion object {
        internal fun create(config: KMPlayerConfig, kind: KMBackendKind): KMResult<KMPlayerBackend> {
            var backend: JvmNativeKMPlayerBackend? = null
            return try {
                val bridge = JvmNativePlayerLibraries.load(kind)
                backend = JvmNativeKMPlayerBackend(config, bridge, kind)
                when (val initialized = backend.initialize()) {
                    is KMResult.Success -> KMResult.Success(backend)
                    is KMResult.Failure -> {
                        backend.close()
                        initialized
                    }
                }
            } catch (error: LinkageError) {
                backend?.close()
                failure("native-library-unavailable", "Could not load the $kind bridge: ${error.message}")
            } catch (error: Exception) {
                backend?.close()
                failure("native-player-create", error.message ?: "Could not create $kind player")
            }
        }
    }
}

private fun failure(code: String, message: String): KMResult.Failure = KMResult.Failure(KMPlayerError(code, message))
private fun released(): KMResult.Failure = failure("released", "KMPlayer has been released")
