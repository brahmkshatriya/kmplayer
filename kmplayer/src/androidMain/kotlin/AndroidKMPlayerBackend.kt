package dev.brahmkshatriya.kmplayer.internal

import android.content.Context
import android.media.AudioDeviceInfo
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.AuxEffectInfo
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.Clock
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioOffloadSupport
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import dev.brahmkshatriya.kmplayer.KMAudioAnalyzer
import dev.brahmkshatriya.kmplayer.KMAudioAnalyzerConfig
import dev.brahmkshatriya.kmplayer.KMBackendKind
import dev.brahmkshatriya.kmplayer.KMByteReader
import dev.brahmkshatriya.kmplayer.KMByteStream
import dev.brahmkshatriya.kmplayer.KMMediaSource
import dev.brahmkshatriya.kmplayer.KMMediaStatus
import dev.brahmkshatriya.kmplayer.KMPlayerAndroid
import dev.brahmkshatriya.kmplayer.KMPlayerCapabilities
import dev.brahmkshatriya.kmplayer.KMPlayerConfig
import dev.brahmkshatriya.kmplayer.KMPlayerError
import dev.brahmkshatriya.kmplayer.KMPlayerEvent
import dev.brahmkshatriya.kmplayer.KM_PLAYER_MAX_VOLUME
import dev.brahmkshatriya.kmplayer.KMPlayerState
import dev.brahmkshatriya.kmplayer.KMResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

@OptIn(UnstableApi::class)
internal class AndroidKMPlayerBackend internal constructor(
    private val appContext: Context,
    internal val player: ExoPlayer,
    private val videoAllowed: Boolean,
    initialVideoEnabled: Boolean,
    private val audioOffloadEnabled: Boolean,
    private val audioTap: KMAndroidAudioTap,
    private val gainProcessor: KMAndroidGainAudioProcessor,
    private val playbackClock: KMAndroidPlaybackClock,
    private val onSinkFormatCallbackSetter: (((Int) -> Unit)?) -> Unit,
) : KMPlayerBackend {
    private val handler = Handler(Looper.getMainLooper())
    private val mutableState = MutableStateFlow(KMPlayerState())
    private val mutableEvents = MutableSharedFlow<KMPlayerEvent>(extraBufferCapacity = 16)
    @Volatile private var closed = false
    private var requestedVolume = 100.0
    private var muted = false

    override val state: StateFlow<KMPlayerState> = mutableState.asStateFlow()
    override val events: SharedFlow<KMPlayerEvent> = mutableEvents.asSharedFlow()
    override val capabilities: KMPlayerCapabilities = KMPlayerCapabilities(
        backend = KMBackendKind.Media3,
        video = videoAllowed,
        hls = true,
        dash = true,
        nativeVideoSurface = videoAllowed,
    )
    private var videoEnabled: Boolean = initialVideoEnabled
    private var analyzer: KMPcmSpectrumAnalyzer? = null
    private var lastOffloadDisabled: Boolean? = null
    private val audioStreamTracker = AndroidAudioStreamTracker(
        appContext = appContext,
        player = player,
        onAudioInfoChanged = { info -> mutableState.update { it.copy(audioInfo = info) } },
        onBandwidthChanged = { bps -> mutableState.update { it.copy(estimatedBandwidthBps = bps) } },
    )

    override fun createAudioAnalyzer(config: KMAudioAnalyzerConfig): KMResult<KMAudioAnalyzer> {
        if (closed) return KMResult.Failure(KMPlayerError("released", "KMPlayer has been released"))
        if (analyzer != null) return KMResult.Failure(KMPlayerError("audio-analyzer-active", "Close the existing analyzer before creating another."))
        val created = KMPcmSpectrumAnalyzer(config, frameClock = playbackClock) {
            audioTap.analyzer = null
            analyzer = null
            if (!closed) action { applyAudioOffloadPolicy() }
        }
        analyzer = created
        audioTap.analyzer = created
        action { applyAudioOffloadPolicy() }
        return KMResult.Success(created)
    }

    private val listener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                Player.STATE_BUFFERING -> mutableState.update {
                    it.copy(
                        mediaStatus = if (it.mediaStatus == KMMediaStatus.Idle) KMMediaStatus.Opening else it.mediaStatus,
                        isBuffering = true,
                    )
                }
                Player.STATE_READY -> {
                    mutableState.update {
                        it.copy(
                            mediaStatus = KMMediaStatus.Ready,
                            isBuffering = false,
                            seekable = player.isCurrentMediaItemSeekable,
                            isLive = player.isCurrentMediaItemLive,
                        )
                    }
                    audioStreamTracker.refreshAudioInfo()
                    mutableEvents.tryEmit(KMPlayerEvent.MediaLoaded)
                }
                Player.STATE_ENDED -> {
                    mutableState.update { it.copy(mediaStatus = KMMediaStatus.Ended, isBuffering = false) }
                    mutableEvents.tryEmit(KMPlayerEvent.MediaEnded)
                }
                Player.STATE_IDLE -> if (!closed) {
                    mutableState.update { it.copy(mediaStatus = KMMediaStatus.Idle, isBuffering = false) }
                }
            }
        }

        override fun onIsLoadingChanged(isLoading: Boolean) {
            mutableState.update { it.copy(isBuffering = isLoading && player.playbackState != Player.STATE_READY) }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            mutableState.update { it.copy(playWhenReady = playWhenReady) }
        }

        override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
            mutableState.update { it.copy(title = mediaMetadata.title?.toString()) }
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            mutableState.update {
                it.copy(
                    videoWidth = videoSize.width.takeIf { width -> width > 0 },
                    videoHeight = videoSize.height.takeIf { height -> height > 0 },
                )
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            if (closed) return
            val audioGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
            if (audioGroups.isEmpty()) return
            val hasSupportedAudio = audioGroups.any { it.isSupported }
            val hasSelectedVideo = videoEnabled && tracks.groups.any { it.type == C.TRACK_TYPE_VIDEO && it.isSelected }
            if (!hasSupportedAudio && !hasSelectedVideo) {
                val firstUnsupportedMime = audioGroups.firstOrNull()
                    ?.takeIf { it.length > 0 }
                    ?.getTrackFormat(0)
                    ?.sampleMimeType
                val detail = firstUnsupportedMime ?: "unknown audio codec"
                val kmError = KMPlayerError(
                    code = "unsupported-audio-codec",
                    message = "No Android decoder available for $detail",
                )
                player.stop()
                mutableState.update {
                    it.copy(
                        mediaStatus = KMMediaStatus.Error,
                        playWhenReady = false,
                        isBuffering = false,
                        error = kmError,
                    )
                }
                mutableEvents.tryEmit(KMPlayerEvent.PlaybackError(kmError))
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val kmError = KMPlayerError(
                code = "media3-${error.errorCode}",
                message = formatMedia3ErrorMessage(error),
                cause = error,
            )
            mutableState.update { it.copy(mediaStatus = KMMediaStatus.Error, isBuffering = false, error = kmError) }
            mutableEvents.tryEmit(KMPlayerEvent.PlaybackError(kmError))
        }
    }

    private val progressTicker = object : Runnable {
        override fun run() {
            if (closed) return
            val durationMs = player.duration.takeIf { it != C.TIME_UNSET && it >= 0L }
            val previousDuration = mutableState.value.duration
            mutableState.update {
                it.copy(
                    position = player.currentPosition.coerceAtLeast(0L).milliseconds,
                    bufferedPosition = player.bufferedPosition.coerceAtLeast(0L).milliseconds,
                    duration = durationMs?.milliseconds,
                    seekable = player.isCurrentMediaItemSeekable,
                    isLive = player.isCurrentMediaItemLive,
                )
            }
            if (durationMs != null && durationMs > 0L && previousDuration == null) {
                audioStreamTracker.refreshAudioInfo()
            }
            handler.postDelayed(this, 250L)
        }
    }

    init {
        player.addListener(listener)
        player.addAnalyticsListener(audioStreamTracker)
        onSinkFormatCallbackSetter { encoding ->
            handler.post {
                if (!closed) audioStreamTracker.onSinkPcmEncodingConfigured(encoding)
            }
        }
        applyVideoMode(videoEnabled)
        handler.post(progressTicker)
    }

    override suspend fun load(source: KMMediaSource, playWhenReady: Boolean): KMResult<Unit> {
        if (closed) return KMResult.Failure(KMPlayerError("released", "KMPlayer has been released"))
        return withContext(Dispatchers.Main.immediate) {
            action {
                analyzer?.reset()
                audioStreamTracker.onSourceLoaded(source)
                if (!source.isRaw && !source.isMerged && source.headers.isEmpty()) {
                    player.setMediaItem(buildMediaItem(source))
                } else {
                    player.setMediaSource(buildMediaSource(source))
                }
                player.playWhenReady = playWhenReady
                mutableState.update {
                    it.copy(
                        mediaStatus = KMMediaStatus.Opening,
                        playWhenReady = playWhenReady,
                        position = Duration.ZERO,
                        duration = null,
                        seekable = false,
                        bufferedPosition = null,
                        uri = source.uri,
                        audioInfo = null,
                        error = null,
                    )
                }
                player.prepare()
            }
        }
    }

    private fun buildMediaItem(source: KMMediaSource): MediaItem {
        val itemBuilder = MediaItem.Builder().setUri(source.uri)
        val mime = source.mimeType ?: when {
            source.isHls -> MimeTypes.APPLICATION_M3U8
            source.isDash -> MimeTypes.APPLICATION_MPD
            else -> null
        }
        mime?.let(itemBuilder::setMimeType)
        return itemBuilder.build()
    }

    private fun buildMediaSource(source: KMMediaSource): MediaSource {
        if (source.isMerged) {
            val videoSource = buildMediaSource(requireNotNull(source.mergedVideo))
            val audioSource = buildMediaSource(requireNotNull(source.mergedAudio))
            return MergingMediaSource(
                /* adjustPeriodTimeOffsets = */ true,
                /* clipDurations = */ true,
                videoSource,
                audioSource,
            )
        }
        val mediaItem = buildMediaItem(source)
        val extractorsFactory = createKMExtractorsFactory()
        val rawStream = source.rawStream
        if (rawStream != null) {
            val factory = DataSource.Factory { KMRawByteStreamDataSource(rawStream) }
            return DefaultMediaSourceFactory(factory, extractorsFactory).createMediaSource(mediaItem)
        }
        val headers = source.headers.toMap()
        if (headers.isEmpty()) {
            return DefaultMediaSourceFactory(appContext, extractorsFactory).createMediaSource(mediaItem)
        }
        val userAgent = headers.entries
            .firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
            ?.value
        val requestHeaders = headers.filterKeys { !it.equals("User-Agent", ignoreCase = true) }
        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .apply {
                if (userAgent != null) setUserAgent(userAgent)
                if (requestHeaders.isNotEmpty()) setDefaultRequestProperties(requestHeaders)
            }
        val dataSourceFactory = DefaultDataSource.Factory(appContext, httpFactory)
        return DefaultMediaSourceFactory(dataSourceFactory, extractorsFactory).createMediaSource(mediaItem)
    }

    override fun play(): KMResult<Unit> = action {
        player.play()
        mutableState.update { it.copy(playWhenReady = true) }
    }

    override fun pause(): KMResult<Unit> = action {
        player.pause()
        mutableState.update { it.copy(playWhenReady = false) }
    }

    override fun stop(): KMResult<Unit> = action {
        analyzer?.reset()
        audioStreamTracker.onStopped()
        player.stop()
        mutableState.update {
            it.copy(
                mediaStatus = KMMediaStatus.Idle,
                playWhenReady = false,
                audioInfo = null,
            )
        }
    }

    override fun seekTo(position: Duration): KMResult<Unit> = action {
        analyzer?.reset()
        player.seekTo(position.inWholeMilliseconds.coerceAtLeast(0L))
    }

    override fun setVolume(volume: Double): KMResult<Unit> {
        if (!volume.isFinite() || volume !in 0.0..KM_PLAYER_MAX_VOLUME) {
            return KMResult.Failure(KMPlayerError("invalid-volume", "volume must be between 0 and ${KM_PLAYER_MAX_VOLUME.toInt()}"))
        }
        return action {
            requestedVolume = volume
            applyVolume()
            mutableState.update { it.copy(volume = requestedVolume) }
        }
    }

    override fun setMuted(muted: Boolean): KMResult<Unit> {
        return action {
            this.muted = muted
            applyVolume()
            mutableState.update { it.copy(muted = muted) }
        }
    }

    private fun applyVolume() {
        val boost = !muted && requestedVolume > 100.0
        gainProcessor.gain = if (boost) (requestedVolume / 100.0).toFloat() else 1f
        player.volume = if (muted) 0f else (requestedVolume / 100.0).coerceAtMost(1.0).toFloat()
        applyAudioOffloadPolicy()
    }

    override fun setSpeed(speed: Double): KMResult<Unit> {
        if (!speed.isFinite() || speed <= 0.0) {
            return KMResult.Failure(KMPlayerError("invalid-speed", "speed must be a positive finite value"))
        }
        return action {
            player.setPlaybackSpeed(speed.toFloat())
            mutableState.update { it.copy(speed = speed) }
        }
    }

    override fun setVideoEnabled(enabled: Boolean): KMResult<Unit> {
        if (enabled && !videoAllowed) {
            return KMResult.Failure(KMPlayerError("video-disabled", "Video is disabled for this player."))
        }
        return action {
            videoEnabled = enabled
            applyVideoMode(enabled)
        }
    }

    private fun applyAudioOffloadPolicy() {
        val disableOffload = shouldDisableAndroidAudioOffload(
            audioOffloadEnabled = audioOffloadEnabled,
            videoEnabled = videoEnabled,
            hasAnalyzer = analyzer != null,
            volumeBoosted = !muted && requestedVolume > 100.0,
        )
        if (lastOffloadDisabled == disableOffload) return
        applyVideoMode(videoEnabled)
    }

    private fun applyVideoMode(enabled: Boolean) {
        val disableOffload = shouldDisableAndroidAudioOffload(
            audioOffloadEnabled = audioOffloadEnabled,
            videoEnabled = enabled,
            hasAnalyzer = analyzer != null,
            volumeBoosted = !muted && requestedVolume > 100.0,
        )
        lastOffloadDisabled = disableOffload
        val offloadPreferences = TrackSelectionParameters.AudioOffloadPreferences.Builder()
            .setAudioOffloadMode(
                if (disableOffload) {
                    TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED
                } else {
                    TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED
                },
            )
            .build()
        player.trackSelectionParameters = player.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, !enabled)
            .setAudioOffloadPreferences(offloadPreferences)
            .build()
        if (!enabled) player.clearVideoSurface()
    }

    override fun close() {
        if (closed) return
        closed = true
        onSinkFormatCallbackSetter(null)
        analyzer?.close()
        handler.removeCallbacks(progressTicker)
        if (Looper.myLooper() == Looper.getMainLooper()) {
            player.removeListener(listener)
            player.removeAnalyticsListener(audioStreamTracker)
            player.release()
        } else {
            handler.post {
                player.removeListener(listener)
                player.removeAnalyticsListener(audioStreamTracker)
                player.release()
            }
        }
        mutableState.update { it.copy(mediaStatus = KMMediaStatus.Released) }
    }

    private fun action(block: () -> Unit): KMResult<Unit> {
        if (closed) return KMResult.Failure(KMPlayerError("released", "KMPlayer has been released"))
        return try {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                block()
                KMResult.Success(Unit)
            } else {
                val posted = handler.post {
                    if (closed) return@post
                    try {
                        block()
                    } catch (error: Throwable) {
                        val kmError = KMPlayerError("media3", error.message ?: "Media3 operation failed", error)
                        mutableState.update { it.copy(mediaStatus = KMMediaStatus.Error, isBuffering = false, error = kmError) }
                        mutableEvents.tryEmit(KMPlayerEvent.PlaybackError(kmError))
                    }
                }
                if (posted) KMResult.Success(Unit)
                else KMResult.Failure(KMPlayerError("media3", "Main looper is unavailable for Media3 operation"))
            }
        } catch (error: Throwable) {
            KMResult.Failure(KMPlayerError("media3", error.message ?: "Media3 operation failed", error))
        }
    }
}

/** Media3 [DataSource] backed by a caller-supplied [KMByteStream]. */
@OptIn(UnstableApi::class)
internal class KMRawByteStreamDataSource(
    private val stream: KMByteStream,
) : BaseDataSource(/* isNetwork = */ false) {
    private var openedUri: Uri? = null
    private var reader: KMByteReader? = null
    private var buffered: ByteArray? = null
    private var bufferedOffset: Int = 0
    private var bytesRemaining: Long = C.LENGTH_UNSET.toLong()
    private var opened: Boolean = false

    override fun open(dataSpec: DataSpec): Long {
        openedUri = dataSpec.uri
        transferInitializing(dataSpec)
        val offset = dataSpec.position
        if (offset > 0L && !stream.seekable) {
            throw IOException("KMByteStream is not seekable")
        }
        val requestedLength = dataSpec.length.takeIf { it != C.LENGTH_UNSET.toLong() }
        reader = try {
            runBlocking { stream.open(offset = offset, length = requestedLength) }
        } catch (error: Throwable) {
            throw IOException(error.message ?: "Failed to open KMByteStream", error)
        }
        buffered = null
        bufferedOffset = 0
        val totalLength = stream.contentLength
        bytesRemaining = when {
            requestedLength != null && totalLength != null ->
                minOf(requestedLength, (totalLength - offset).coerceAtLeast(0L))
            requestedLength != null -> requestedLength
            totalLength != null -> (totalLength - offset).coerceAtLeast(0L)
            else -> C.LENGTH_UNSET.toLong()
        }
        opened = true
        transferStarted(dataSpec)
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
        val activeReader = reader ?: return C.RESULT_END_OF_INPUT
        var chunk = buffered
        while (chunk == null || bufferedOffset >= chunk.size) {
            val maxRead = if (bytesRemaining == C.LENGTH_UNSET.toLong()) {
                64 * 1024
            } else {
                minOf(bytesRemaining, 64L * 1024L).toInt().coerceAtLeast(1)
            }
            val next = try {
                runBlocking { activeReader.read(maxRead) }
            } catch (error: Throwable) {
                throw IOException(error.message ?: "Failed reading KMByteStream", error)
            } ?: return C.RESULT_END_OF_INPUT
            if (next.isEmpty()) continue
            chunk = next
            buffered = next
            bufferedOffset = 0
        }
        val available = chunk.size - bufferedOffset
        val limit = if (bytesRemaining == C.LENGTH_UNSET.toLong()) {
            minOf(length, available)
        } else {
            minOf(length.toLong(), available.toLong(), bytesRemaining).toInt()
        }
        if (limit <= 0) return C.RESULT_END_OF_INPUT
        System.arraycopy(chunk, bufferedOffset, buffer, offset, limit)
        bufferedOffset += limit
        if (bufferedOffset >= chunk.size) {
            buffered = null
            bufferedOffset = 0
        }
        if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
            bytesRemaining -= limit.toLong()
        }
        bytesTransferred(limit)
        return limit
    }

    override fun getUri(): Uri? = openedUri

    override fun close() {
        val activeReader = reader
        reader = null
        buffered = null
        bufferedOffset = 0
        bytesRemaining = C.LENGTH_UNSET.toLong()
        try {
            if (activeReader != null) {
                runBlocking { activeReader.close() }
            }
        } catch (error: Throwable) {
            throw IOException(error.message ?: "Failed closing KMByteStream", error)
        } finally {
            openedUri = null
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }
}

private const val MAX_AUDIO_CLOCK_EXTRAPOLATION_NANOS = 2_000_000_000L
private const val AUDIO_DISCONTINUITY_THRESHOLD_US = 200_000L

/** Lock-free audible playback clock fed by Media3's AudioSink and read by the FFT pacer. */
@OptIn(UnstableApi::class)
internal class KMAndroidPlaybackClock : KMPcmFrameClock {
    private data class ClockAnchor(
        val clockGeneration: Int,
        val basePositionUs: Long?,
        val anchorMonoNanos: Long,
        val playing: Boolean,
        val speed: Float,
    )

    @Volatile
    private var anchor = ClockAnchor(
        clockGeneration = 0,
        basePositionUs = null,
        anchorMonoNanos = 0L,
        playing = false,
        speed = 1f,
    )
    private val wakeSignal = Channel<Unit>(Channel.CONFLATED)

    internal val currentGeneration: Int
        get() = anchor.clockGeneration

    override fun currentState(): KMPcmClockState {
        val snapshot = anchor
        return KMPcmClockState(
            clockGeneration = snapshot.clockGeneration,
            positionUs = extrapolate(snapshot, System.nanoTime()),
            playing = snapshot.playing,
            speed = snapshot.speed,
        )
    }

    override suspend fun awaitChange() {
        wakeSignal.receive()
    }

    internal fun onPlay() {
        val current = anchor
        if (current.playing) return
        anchor = current.copy(playing = true, anchorMonoNanos = System.nanoTime())
        wakeSignal.trySend(Unit)
    }

    internal fun onPause() {
        val current = anchor
        if (!current.playing) return
        val now = System.nanoTime()
        anchor = current.copy(
            basePositionUs = extrapolate(current, now),
            anchorMonoNanos = now,
            playing = false,
        )
    }

    internal fun onSpeedChanged(speed: Float) {
        val validSpeed = speed.takeIf { it.isFinite() && it > 0.05f } ?: 1f
        val current = anchor
        if (current.speed == validSpeed) return
        val now = System.nanoTime()
        anchor = current.copy(
            basePositionUs = extrapolate(current, now),
            anchorMonoNanos = now,
            speed = validSpeed,
        )
        wakeSignal.trySend(Unit)
    }

    internal fun onPositionReported(positionUs: Long, allowDiscontinuity: Boolean) {
        if (positionUs == AudioSink.CURRENT_POSITION_NOT_SET || positionUs < 0L) return
        val current = anchor
        val now = System.nanoTime()
        val previous = current.basePositionUs
        val nextPosition = if (previous == null || allowDiscontinuity) positionUs else maxOf(previous, positionUs)
        anchor = current.copy(basePositionUs = nextPosition, anchorMonoNanos = now)
        if (previous == null) wakeSignal.trySend(Unit)
    }

    internal fun onFlush(keepPlaying: Boolean) {
        val current = anchor
        anchor = ClockAnchor(
            clockGeneration = current.clockGeneration + 1,
            basePositionUs = null,
            anchorMonoNanos = 0L,
            playing = if (keepPlaying) current.playing else false,
            speed = current.speed,
        )
        wakeSignal.trySend(Unit)
    }

    private fun extrapolate(snapshot: ClockAnchor, nowNanos: Long): Long? {
        val base = snapshot.basePositionUs ?: return null
        if (!snapshot.playing) return base
        val elapsedNanos = (nowNanos - snapshot.anchorMonoNanos).coerceIn(0L, MAX_AUDIO_CLOCK_EXTRAPOLATION_NANOS)
        return base + (elapsedNanos / 1_000.0 * snapshot.speed).toLong()
    }
}

/** Observes AudioSink timestamps and playout state to pace TeeAudioProcessor FFT frames. */
@OptIn(UnstableApi::class)
internal class KMTimedAudioSink(
    private val delegate: AudioSink,
    private val tap: KMAndroidAudioTap,
    private val clock: KMAndroidPlaybackClock,
    private val onPcmEncodingConfigured: (Int) -> Unit,
) : AudioSink {
    private var lastInputBuffer: ByteBuffer? = null
    private var allowClockDiscontinuity = false

    override fun setListener(listener: AudioSink.Listener) = delegate.setListener(listener)

    override fun setPlayerId(playerId: PlayerId?) = delegate.setPlayerId(playerId)

    override fun setClock(clock: Clock) = delegate.setClock(clock)

    override fun supportsFormat(format: Format): Boolean = delegate.supportsFormat(format)

    override fun getFormatSupport(format: Format): Int = delegate.getFormatSupport(format)

    override fun getFormatOffloadSupport(format: Format): AudioOffloadSupport =
        delegate.getFormatOffloadSupport(format)

    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
    override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        if (inputFormat.pcmEncoding != Format.NO_VALUE) {
            onPcmEncodingConfigured(inputFormat.pcmEncoding)
        }
        delegate.configure(inputFormat, specifiedBufferSize, outputChannels)
    }

    override fun configure(audioSinkConfig: AudioSink.AudioSinkConfig) {
        val encoding = audioSinkConfig.format.pcmEncoding
        if (encoding != Format.NO_VALUE) {
            onPcmEncodingConfigured(encoding)
        }
        delegate.configure(audioSinkConfig)
    }

    override fun play() {
        delegate.play()
        clock.onPlay()
    }

    override fun pause() {
        delegate.pause()
        clock.onPause()
    }

    override fun flush() {
        lastInputBuffer = null
        allowClockDiscontinuity = false
        clock.onFlush(keepPlaying = true)
        tap.onSinkReset(clock.currentGeneration)
        delegate.flush()
    }

    override fun reset() {
        lastInputBuffer = null
        allowClockDiscontinuity = false
        clock.onFlush(keepPlaying = false)
        tap.onSinkReset(clock.currentGeneration)
        delegate.reset()
    }

    override fun release() {
        lastInputBuffer = null
        allowClockDiscontinuity = false
        clock.onFlush(keepPlaying = false)
        tap.onSinkReset(clock.currentGeneration)
        delegate.release()
    }

    override fun handleDiscontinuity() {
        tap.onDiscontinuity()
        allowClockDiscontinuity = true
        delegate.handleDiscontinuity()
    }

    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
        delegate.setPlaybackParameters(playbackParameters)
        clock.onSpeedChanged(playbackParameters.speed)
    }

    override fun getPlaybackParameters(): PlaybackParameters = delegate.getPlaybackParameters()

    override fun setSkipSilenceEnabled(skipSilenceEnabled: Boolean) =
        delegate.setSkipSilenceEnabled(skipSilenceEnabled)

    override fun getSkipSilenceEnabled(): Boolean = delegate.getSkipSilenceEnabled()

    override fun setAudioAttributes(audioAttributes: AudioAttributes) =
        delegate.setAudioAttributes(audioAttributes)

    override fun getAudioAttributes(): AudioAttributes? = delegate.getAudioAttributes()

    override fun getAudioCapabilities(): AudioCapabilities? = delegate.getAudioCapabilities()

    override fun setAudioSessionId(audioSessionId: Int) = delegate.setAudioSessionId(audioSessionId)

    override fun setAuxEffectInfo(auxEffectInfo: AuxEffectInfo) = delegate.setAuxEffectInfo(auxEffectInfo)

    override fun setPreferredDevice(audioDeviceInfo: AudioDeviceInfo?) =
        delegate.setPreferredDevice(audioDeviceInfo)

    override fun setVirtualDeviceId(virtualDeviceId: Int) = delegate.setVirtualDeviceId(virtualDeviceId)

    override fun setOutputStreamOffsetUs(outputStreamOffsetUs: Long) =
        delegate.setOutputStreamOffsetUs(outputStreamOffsetUs)

    override fun getAudioTrackBufferSizeUs(): Long = delegate.getAudioTrackBufferSizeUs()

    override fun enableTunnelingV21() = delegate.enableTunnelingV21()

    override fun disableTunneling() = delegate.disableTunneling()

    override fun setOffloadMode(offloadMode: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            delegate.setOffloadMode(offloadMode)
        }
    }

    override fun setOffloadDelayPadding(delayInFrames: Int, paddingInFrames: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            delegate.setOffloadDelayPadding(delayInFrames, paddingInFrames)
        }
    }

    override fun setAudioOutputProvider(audioOutputProvider: AudioOutputProvider) =
        delegate.setAudioOutputProvider(audioOutputProvider)

    override fun setVolume(volume: Float) = delegate.setVolume(volume)

    override fun playToEndOfStream() = delegate.playToEndOfStream()

    override fun isEnded(): Boolean = delegate.isEnded()

    override fun hasPendingData(): Boolean = delegate.hasPendingData()

    override fun handleBuffer(
        buffer: ByteBuffer,
        presentationTimeUs: Long,
        encodedAccessUnitCount: Int,
    ): Boolean {
        val isFresh = buffer !== lastInputBuffer
        tap.onIncomingBuffer(presentationTimeUs, isFresh, clock.currentGeneration)
        val handled = delegate.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        lastInputBuffer = if (handled) null else buffer
        return handled
    }

    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        val positionUs = delegate.getCurrentPositionUs(sourceEnded)
        if (positionUs != AudioSink.CURRENT_POSITION_NOT_SET) {
            clock.onPositionReported(positionUs, allowClockDiscontinuity)
            allowClockDiscontinuity = false
        }
        return positionUs
    }
}

/** A PCM tee only copies samples while analysis is requested, while keeping stream timing exact. */
@OptIn(UnstableApi::class)
internal class KMAndroidAudioTap(
    private val clock: KMAndroidPlaybackClock? = null,
) : TeeAudioProcessor.AudioBufferSink {
    @Volatile var analyzer: KMPcmSpectrumAnalyzer? = null
    private var rate = 0
    private var channels = 0
    private var encoding = 0
    private var clockGeneration = 0
    private var firstBufferPtsUs = C.TIME_UNSET
    private var basePtsUs = C.TIME_UNSET
    private var incomingPtsUs = C.TIME_UNSET
    private var incomingIsFresh = false
    private var discontinuityPending = false
    private var streamFrames = 0L

    internal fun onSinkReset(newClockGeneration: Int) {
        clockGeneration = newClockGeneration
        firstBufferPtsUs = C.TIME_UNSET
        basePtsUs = C.TIME_UNSET
        incomingPtsUs = C.TIME_UNSET
        incomingIsFresh = false
        discontinuityPending = false
        streamFrames = 0L
    }

    internal fun onDiscontinuity() {
        discontinuityPending = true
    }

    internal fun onIncomingBuffer(presentationTimeUs: Long, isFresh: Boolean, generation: Int) {
        clockGeneration = generation
        incomingPtsUs = presentationTimeUs
        incomingIsFresh = isFresh
        if (firstBufferPtsUs == C.TIME_UNSET && presentationTimeUs != C.TIME_UNSET) {
            firstBufferPtsUs = presentationTimeUs.coerceAtLeast(0L)
        }
    }

    override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) {
        rate = sampleRateHz
        channels = channelCount
        this.encoding = encoding
        basePtsUs = C.TIME_UNSET
        firstBufferPtsUs = incomingPtsUs.takeIf { it != C.TIME_UNSET }?.coerceAtLeast(0L) ?: C.TIME_UNSET
        streamFrames = 0L
        discontinuityPending = false
        analyzer?.reset()
    }

    override fun handleBuffer(buffer: ByteBuffer) {
        val channelCount = channels
        val bytesPerSample = bytesPerSampleFor(encoding)
        if (bytesPerSample <= 0 || rate <= 0 || channelCount <= 0) return
        val source = buffer.duplicate().order(ByteOrder.nativeOrder())
        val frames = source.remaining() / (channelCount * bytesPerSample)
        if (frames == 0) return

        val chunkStartPtsUs = resolveChunkPtsUs()
        streamFrames += frames

        val active = analyzer ?: return
        val samples = decodeMonoSamples(source, frames, channelCount, encoding)
        active.offerOwned(
            samples = samples,
            sampleRateHz = rate,
            startPtsUs = chunkStartPtsUs,
            clockGeneration = clockGeneration,
        )
    }

    private fun resolveChunkPtsUs(): Long {
        if (clock == null) return Long.MIN_VALUE
        val incomingClamped = incomingPtsUs.takeIf { it != C.TIME_UNSET }?.coerceAtLeast(0L)
        if (basePtsUs == C.TIME_UNSET) {
            basePtsUs = firstBufferPtsUs.takeIf { it != C.TIME_UNSET } ?: incomingClamped ?: return Long.MIN_VALUE
            streamFrames = 0L
            discontinuityPending = false
            incomingIsFresh = false
            return basePtsUs
        }
        if (discontinuityPending && incomingClamped != null) {
            basePtsUs = incomingClamped
            streamFrames = 0L
            discontinuityPending = false
            incomingIsFresh = false
            return basePtsUs
        }
        val expectedPtsUs = basePtsUs + (streamFrames * 1_000_000L) / rate
        if (incomingIsFresh && incomingClamped != null) {
            incomingIsFresh = false
            if (abs(incomingClamped - expectedPtsUs) > AUDIO_DISCONTINUITY_THRESHOLD_US) {
                basePtsUs = incomingClamped
                streamFrames = 0L
                return basePtsUs
            }
        }
        return expectedPtsUs
    }

    private fun bytesPerSampleFor(pcmEncoding: Int): Int = when (pcmEncoding) {
        C.ENCODING_PCM_16BIT -> 2
        C.ENCODING_PCM_24BIT -> 3
        C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 4
        else -> 0
    }

    private fun decodeMonoSamples(
        source: ByteBuffer,
        frames: Int,
        channelCount: Int,
        pcmEncoding: Int,
    ): FloatArray {
        val samples = FloatArray(frames)
        val littleEndian = source.order() == ByteOrder.LITTLE_ENDIAN
        for (i in 0 until frames) {
            var mono = 0f
            repeat(channelCount) {
                mono += readNormalizedSample(source, pcmEncoding, littleEndian)
            }
            samples[i] = mono / channelCount
        }
        return samples
    }

    private fun readNormalizedSample(
        source: ByteBuffer,
        pcmEncoding: Int,
        littleEndian: Boolean,
    ): Float = when (pcmEncoding) {
        C.ENCODING_PCM_16BIT -> source.short / 32_768f
        C.ENCODING_PCM_FLOAT -> source.float
        C.ENCODING_PCM_32BIT -> (source.int / 2_147_483_648.0).toFloat()
        C.ENCODING_PCM_24BIT -> {
            val b0 = source.get()
            val b1 = source.get()
            val b2 = source.get()
            val raw = if (littleEndian) {
                (b0.toInt() and 0xff) or ((b1.toInt() and 0xff) shl 8) or (b2.toInt() shl 16)
            } else {
                (b0.toInt() shl 16) or ((b1.toInt() and 0xff) shl 8) or (b2.toInt() and 0xff)
            }
            raw / 8_388_608f
        }
        else -> 0f
    }
}

/** Applies linear PCM software gain above 100% with clipping after the analysis tap. */
@OptIn(UnstableApi::class)
internal class KMAndroidGainAudioProcessor : BaseAudioProcessor() {
    @Volatile var gain: Float = 1f

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat =
        when (inputAudioFormat.encoding) {
            C.ENCODING_PCM_16BIT,
            C.ENCODING_PCM_24BIT,
            C.ENCODING_PCM_32BIT,
            C.ENCODING_PCM_FLOAT -> inputAudioFormat
            else -> AudioProcessor.AudioFormat.NOT_SET
        }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return
        val currentGain = gain
        val output = replaceOutputBuffer(remaining)
        if (currentGain <= 1f) {
            output.put(inputBuffer)
            output.flip()
            return
        }

        val order = ByteOrder.nativeOrder()
        val source = inputBuffer.duplicate().order(order)
        when (inputAudioFormat.encoding) {
            C.ENCODING_PCM_16BIT -> {
                val count = remaining / 2
                repeat(count) {
                    val scaled = (source.short * currentGain).roundToInt()
                    output.putShort(scaled.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
                }
                repeat(remaining % 2) { output.put(source.get()) }
            }
            C.ENCODING_PCM_FLOAT -> {
                val count = remaining / 4
                repeat(count) {
                    val value = source.float
                    val scaled = if (value.isFinite()) (value * currentGain).coerceIn(-1f, 1f) else 0f
                    output.putFloat(scaled)
                }
                repeat(remaining % 4) { output.put(source.get()) }
            }
            C.ENCODING_PCM_24BIT -> {
                val count = remaining / 3
                val dgain = currentGain.toDouble()
                val littleEndian = order == ByteOrder.LITTLE_ENDIAN
                repeat(count) {
                    val b0 = source.get()
                    val b1 = source.get()
                    val b2 = source.get()
                    val raw = if (littleEndian) {
                        (b0.toInt() and 0xff) or ((b1.toInt() and 0xff) shl 8) or (b2.toInt() shl 16)
                    } else {
                        (b0.toInt() shl 16) or ((b1.toInt() and 0xff) shl 8) or (b2.toInt() and 0xff)
                    }
                    val clamped = (raw.toDouble() * dgain).roundToLong().coerceIn(-8_388_608L, 8_388_607L).toInt()
                    if (littleEndian) {
                        output.put((clamped and 0xff).toByte())
                        output.put(((clamped ushr 8) and 0xff).toByte())
                        output.put(((clamped ushr 16) and 0xff).toByte())
                    } else {
                        output.put(((clamped ushr 16) and 0xff).toByte())
                        output.put(((clamped ushr 8) and 0xff).toByte())
                        output.put((clamped and 0xff).toByte())
                    }
                }
                repeat(remaining % 3) { output.put(source.get()) }
            }
            C.ENCODING_PCM_32BIT -> {
                val count = remaining / 4
                val dgain = currentGain.toDouble()
                repeat(count) {
                    val value = source.int
                    val scaled = (value.toDouble() * dgain)
                        .coerceIn(Int.MIN_VALUE.toDouble(), Int.MAX_VALUE.toDouble())
                        .roundToLong()
                        .coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())
                        .toInt()
                    output.putInt(scaled)
                }
                repeat(remaining % 4) { output.put(source.get()) }
            }
            else -> output.put(source)
        }
        inputBuffer.position(inputBuffer.limit())
        output.flip()
    }
}

@OptIn(UnstableApi::class)
internal class KMAnalysisRenderersFactory(
    context: Context,
    private val tap: KMAndroidAudioTap,
    private val gainProcessor: KMAndroidGainAudioProcessor,
    private val playbackClock: KMAndroidPlaybackClock,
) : DefaultRenderersFactory(context) {
    @Volatile
    var onPcmEncodingConfigured: ((Int) -> Unit)? = null

    override fun buildAudioRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        audioSink: AudioSink,
        eventHandler: Handler,
        eventListener: AudioRendererEventListener,
        out: ArrayList<Renderer>,
    ) {
        super.buildAudioRenderers(
            context,
            extensionRendererMode,
            mediaCodecSelector,
            enableDecoderFallback,
            audioSink,
            eventHandler,
            eventListener,
            out,
        )
        out.add(KMAlacAudioRenderer(eventHandler, eventListener, audioSink))
    }

    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean,
    ): AudioSink {
        val sink = DefaultAudioSink.Builder(context)
            .setEnableFloatOutput(enableFloatOutput)
            .setEnableAudioOutputPlaybackParameters(enableAudioTrackPlaybackParams)
            .setAudioProcessors(arrayOf(TeeAudioProcessor(tap), gainProcessor))
            .build()
        return KMTimedAudioSink(sink, tap, playbackClock) { encoding ->
            onPcmEncodingConfigured?.invoke(encoding)
        }
    }
}

@OptIn(UnstableApi::class)
internal actual fun createPlatformKMPlayerBackend(config: KMPlayerConfig): KMResult<KMPlayerBackend> {
    val context = KMPlayerAndroid.applicationContext
        ?: return KMResult.Failure(
            KMPlayerError(
                code = "android-context-unavailable",
                message = "Android context is not initialized. Keep KMPlayerInitProvider enabled or call KMPlayerAndroid.initialize(context).",
            ),
        )

    return try {
        val playbackClock = KMAndroidPlaybackClock()
        val audioTap = KMAndroidAudioTap(playbackClock)
        val gainProcessor = KMAndroidGainAudioProcessor()
        val renderersFactory = KMAnalysisRenderersFactory(context, audioTap, gainProcessor, playbackClock)
        val mainLooper = Looper.getMainLooper()
        val buildOnMain = {
            var builtPlayer: ExoPlayer? = null
            try {
                val mediaSourceFactory = DefaultMediaSourceFactory(context, createKMExtractorsFactory())
                val playerBuilder = ExoPlayer.Builder(context, renderersFactory)
                    .setMediaSourceFactory(mediaSourceFactory)
                    .setLooper(mainLooper)
                if (config.audioOffload) {
                    // Compressed audio offload HALs (notably Samsung Exynos) can freeze or rewind
                    // AudioTrack.getPlaybackHeadPosition() while DSP audio continues normally,
                    // which trips Media3's 10s StuckPlayingDetector with ERROR_CODE_TIMEOUT.
                    playerBuilder.setStuckPlayingDetectionTimeoutMs(Int.MAX_VALUE)
                }
                builtPlayer = playerBuilder.build()
                AndroidKMPlayerBackend(
                    appContext = context.applicationContext,
                    player = builtPlayer,
                    videoAllowed = config.audioOnly != true,
                    initialVideoEnabled = config.audioOnly == false,
                    audioOffloadEnabled = config.audioOffload,
                    audioTap = audioTap,
                    gainProcessor = gainProcessor,
                    playbackClock = playbackClock,
                    onSinkFormatCallbackSetter = { callback -> renderersFactory.onPcmEncodingConfigured = callback },
                )
            } catch (error: Throwable) {
                runCatching { builtPlayer?.release() }
                throw error
            }
        }
        val backend = if (Looper.myLooper() == mainLooper) {
            buildOnMain()
        } else {
            var created: AndroidKMPlayerBackend? = null
            var failure: Throwable? = null
            val latch = CountDownLatch(1)
            if (!Handler(mainLooper).post {
                try {
                    created = buildOnMain()
                } catch (error: Throwable) {
                    failure = error
                } finally {
                    latch.countDown()
                }
            }) {
                throw IllegalStateException("Main looper is unavailable to initialize Media3 player")
            }
            latch.await()
            failure?.let { throw it }
            checkNotNull(created)
        }
        KMResult.Success(backend)
    } catch (error: Throwable) {
        KMResult.Failure(KMPlayerError("media3-init", error.message ?: "Unable to create Media3 player", error))
    }
}

@OptIn(UnstableApi::class)
internal fun createKMExtractorsFactory(): ExtractorsFactory {
    val delegate = DefaultExtractorsFactory()
    return object : ExtractorsFactory {
        override fun createExtractors(): Array<Extractor> = delegate.createExtractors() + KMAiffExtractor()

        override fun createExtractors(
            uri: Uri,
            responseHeaders: Map<String, List<String>>,
        ): Array<Extractor> = delegate.createExtractors(uri, responseHeaders) + KMAiffExtractor()
    }
}

private const val MAX_MEDIA3_CAUSE_DEPTH = 6
private val MEDIA3_WHITESPACE_REGEX = Regex("\\s+")

internal fun shouldDisableAndroidAudioOffload(
    audioOffloadEnabled: Boolean,
    videoEnabled: Boolean,
    hasAnalyzer: Boolean,
    volumeBoosted: Boolean,
): Boolean = !audioOffloadEnabled || videoEnabled || hasAnalyzer || volumeBoosted

internal fun formatMedia3ErrorMessage(error: PlaybackException): String =
    formatMedia3ErrorMessage(
        message = error.message,
        errorCodeName = runCatching { error.errorCodeName }.getOrNull(),
        cause = error.cause,
    )

internal fun formatMedia3ErrorMessage(
    message: String?,
    errorCodeName: String?,
    cause: Throwable?,
): String {
    val base = message?.trim().orEmpty().ifEmpty { "Media3 playback failed" }
    val codeName = errorCodeName?.trim().orEmpty()
    val causeSummary = extractMedia3CauseSummary(cause, base)
    return buildString {
        append(base)
        if (causeSummary != null) {
            append(": ")
            append(causeSummary)
        }
        if (codeName.isNotEmpty() && !contains(codeName, ignoreCase = true)) {
            append(" (")
            append(codeName)
            append(')')
        }
    }
}

private fun extractMedia3CauseSummary(root: Throwable?, alreadyShown: String): String? {
    var current = root
    var depth = 0
    val visited = mutableListOf<Throwable>()
    val parts = mutableListOf<String>()
    while (current != null && depth < MAX_MEDIA3_CAUSE_DEPTH) {
        if (visited.any { it === current }) break
        visited += current
        val name = current::class.simpleName?.takeIf(String::isNotBlank)
        val msg = current.message?.trim()?.replace(MEDIA3_WHITESPACE_REGEX, " ").orEmpty()
        val label = when {
            name != null && msg.isNotEmpty() -> "$name: $msg"
            msg.isNotEmpty() -> msg
            name != null -> name
            else -> ""
        }
        if (label.isNotEmpty() && !alreadyShown.contains(label, ignoreCase = true) && parts.none { it.equals(label, ignoreCase = true) }) {
            parts += label
        }
        current = current.cause
        depth++
    }
    return parts.take(2).joinToString(" <- ").takeIf(String::isNotEmpty)
}
