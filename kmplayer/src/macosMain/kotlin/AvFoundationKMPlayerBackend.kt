@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.brahmkshatriya.kmplayer.internal

import dev.brahmkshatriya.kmplayer.KMAudioAnalyzer
import dev.brahmkshatriya.kmplayer.KMAudioAnalyzerConfig
import dev.brahmkshatriya.kmplayer.KMBackendKind
import dev.brahmkshatriya.kmplayer.KMMediaSource
import dev.brahmkshatriya.kmplayer.KMMediaStatus
import dev.brahmkshatriya.kmplayer.KMPlayerCapabilities
import dev.brahmkshatriya.kmplayer.KMPlayerConfig
import dev.brahmkshatriya.kmplayer.KMPlayerError
import dev.brahmkshatriya.kmplayer.KMPlayerEvent
import dev.brahmkshatriya.kmplayer.KMPlayerMaxVolume
import dev.brahmkshatriya.kmplayer.KMPlayerState
import dev.brahmkshatriya.kmplayer.KMResult
import dev.brahmkshatriya.kmplayer.avaudiotap.kmplayer_av_audio_tap_attach
import dev.brahmkshatriya.kmplayer.avaudiotap.kmplayer_av_audio_tap_copy_samples
import dev.brahmkshatriya.kmplayer.avaudiotap.kmplayer_av_audio_tap_create
import dev.brahmkshatriya.kmplayer.avaudiotap.kmplayer_av_audio_tap_destroy
import dev.brahmkshatriya.kmplayer.avaudiotap.kmplayer_av_audio_tap_detach
import dev.brahmkshatriya.kmplayer.avaudiotap.kmplayer_av_audio_tap_reset
import dev.brahmkshatriya.kmplayer.avaudiotap.kmplayer_av_audio_tap_set_enabled
import dev.brahmkshatriya.kmplayer.avaudiotap.kmplayer_av_audio_tap_set_gain
import kotlinx.cinterop.COpaque
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.interpretCPointer
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.objcPtr
import kotlinx.cinterop.ptr
import kotlinx.cinterop.useContents
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
import platform.AVFoundation.*
import platform.AVFoundation.audioOutputDeviceUniqueID
import platform.CoreMedia.CMTimeGetSeconds
import platform.CoreMedia.CMTimeMakeWithSeconds
import platform.CoreMedia.CMTimeRangeContainsTime
import platform.CoreMedia.CMTimeRangeGetEnd
import platform.Foundation.NSLock
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSURL
import platform.Foundation.NSValue
import kotlin.concurrent.Volatile
import kotlin.math.roundToLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

internal class AvFoundationKMPlayerBackend internal constructor(
    internal val player: AVPlayer = AVPlayer(),
    private val videoAllowed: Boolean,
    initialVideoEnabled: Boolean,
) : KMPlayerBackend {
    private val mutableState = MutableStateFlow(KMPlayerState())
    private val mutableEvents = MutableSharedFlow<KMPlayerEvent>(extraBufferCapacity = 16)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val tapLock = NSLock()
    @Volatile private var currentItem: AVPlayerItem? = null
    private var timeObserverToken: Any? = null
    private var endObserver: Any? = null
    private var failedObserver: Any? = null
    private var stalledObserver: Any? = null
    @Volatile private var requestedVolume = 100.0
    @Volatile private var muted = false
    private var speed = 1.0
    @Volatile private var closed = false
    private var audioTap: COpaquePointer? = kmplayer_av_audio_tap_create()
    @Volatile private var audioTapAttached = false
    @Volatile private var analyzer: KMPcmSpectrumAnalyzer? = null
    private var audioCaptureJob: Job? = null
    private var attachJob: Job? = null

    override val state: StateFlow<KMPlayerState> = mutableState.asStateFlow()
    override val events: SharedFlow<KMPlayerEvent> = mutableEvents.asSharedFlow()
    override val capabilities: KMPlayerCapabilities = KMPlayerCapabilities(
        backend = KMBackendKind.AvFoundation,
        video = videoAllowed,
        hls = true,
        nativeVideoSurface = videoAllowed,
    )
    private var videoEnabled: Boolean = initialVideoEnabled

    override fun createAudioAnalyzer(config: KMAudioAnalyzerConfig): KMResult<KMAudioAnalyzer> {
        if (closed) return failure("released", "KMPlayer has been released")
        if (analyzer != null) return failure("audio-analyzer-active", "Close the existing analyzer before creating another.")
        val tap = audioTap
            ?: return failure("audio-analysis-unavailable", "AVFoundation could not allocate an audio sample tap")
        val created = KMPcmSpectrumAnalyzer(config, matchGStreamer = true) {
            audioCaptureJob?.cancel()
            audioCaptureJob = null
            analyzer = null
            if (!closed) {
                tapLock.doLocked {
                    audioTap?.let { kmplayer_av_audio_tap_set_enabled(it, 0) }
                }
            }
        }
        analyzer = created
        tapLock.doLocked {
            kmplayer_av_audio_tap_set_enabled(tap, 1)
        }
        attachAudioTapIfNeeded()
        scheduleAttachIfNeeded()
        audioCaptureJob = scope.launch {
            val samples = FloatArray(8192)
            while (isActive && !closed && analyzer === created) {
                captureAudio(created, samples)
                delay(25.milliseconds)
            }
        }
        return KMResult.Success(created)
    }

    override suspend fun load(source: KMMediaSource, playWhenReady: Boolean): KMResult<Unit> {
        if (closed) return failure("released", "KMPlayer has been released")
        val url = NSURL.URLWithString(source.uri)
            ?: return failure("invalid-uri", "AVFoundation could not parse the media URI")

        analyzer?.reset()
        attachJob?.cancel()
        cleanupObservers()
        detachAudioTap(currentItem)
        val options: Map<Any?, *>? =
            if (source.headers.isEmpty()) {
                null
            } else {
                mapOf<Any?, Any?>("AVURLAssetHTTPHeaderFieldsKey" to source.headers.toMap())
            }
        val asset = AVURLAsset.URLAssetWithURL(url, options)
        val item = AVPlayerItem(asset)
        currentItem = item
        player.replaceCurrentItemWithPlayerItem(item)
        applyVideoMode(item)
        applyVolume()
        attachAudioTapIfNeeded()
        setupObservers(item)
        scheduleAttachIfNeeded()

        mutableState.value = KMPlayerState(
            mediaStatus = KMMediaStatus.Ready,
            playWhenReady = playWhenReady,
            isBuffering = playWhenReady,
            uri = source.uri,
            title = url.lastPathComponent,
            volume = requestedVolume,
            muted = muted,
            speed = speed,
        )
        mutableEvents.tryEmit(KMPlayerEvent.MediaLoaded)

        if (playWhenReady) player.playImmediatelyAtRate(speed.toFloat()) else player.pause()
        return KMResult.Success(Unit)
    }

    override fun play(): KMResult<Unit> = action {
        attachAudioTapIfNeeded()
        scheduleAttachIfNeeded()
        player.playImmediatelyAtRate(speed.toFloat())
        mutableState.update { it.copy(playWhenReady = true) }
    }

    override fun pause(): KMResult<Unit> = action {
        player.pause()
        mutableState.update { it.copy(playWhenReady = false, isBuffering = false) }
    }

    override fun stop(): KMResult<Unit> = action {
        analyzer?.reset()
        tapLock.doLocked { audioTap?.let(::kmplayer_av_audio_tap_reset) }
        player.pause()
        player.seekToTime(CMTimeMakeWithSeconds(0.0, 600))
        mutableState.update {
            it.copy(
                mediaStatus = KMMediaStatus.Idle,
                playWhenReady = false,
                isBuffering = false,
                position = Duration.ZERO,
            )
        }
    }

    override fun seekTo(position: Duration): KMResult<Unit> = action {
        analyzer?.reset()
        tapLock.doLocked { audioTap?.let(::kmplayer_av_audio_tap_reset) }
        player.seekToTime(CMTimeMakeWithSeconds(position.inWholeMilliseconds.coerceAtLeast(0L) / 1000.0, 600))
    }

    override fun setVolume(volume: Double): KMResult<Unit> {
        if (!volume.isFinite() || volume !in 0.0..KMPlayerMaxVolume) {
            return failure("invalid-volume", "volume must be between 0 and ${KMPlayerMaxVolume.toInt()}")
        }
        requestedVolume = volume
        return action {
            applyVolume()
            mutableState.update { it.copy(volume = volume) }
        }
    }

    override fun setMuted(muted: Boolean): KMResult<Unit> {
        this.muted = muted
        return action {
            applyVolume()
            mutableState.update { it.copy(muted = muted) }
        }
    }

    override fun setSpeed(speed: Double): KMResult<Unit> {
        if (!speed.isFinite() || speed <= 0.0) {
            return failure("invalid-speed", "speed must be a positive finite value")
        }
        this.speed = speed
        return action {
            if (mutableState.value.playWhenReady) player.rate = speed.toFloat()
            mutableState.update { it.copy(speed = speed) }
        }
    }

    override fun setAudioOutputDevice(deviceId: String?): KMResult<Unit> = action {
        player.audioOutputDeviceUniqueID = deviceId
    }

    override fun setVideoEnabled(enabled: Boolean): KMResult<Unit> {
        if (enabled && !videoAllowed) return failure("video-disabled", "Video is disabled for this player.")
        videoEnabled = enabled
        currentItem?.let(::applyVideoMode)
        if (!enabled) mutableState.update { it.copy(videoWidth = null, videoHeight = null) }
        return KMResult.Success(Unit)
    }

    private fun needsAudioTap(): Boolean = analyzer != null || (!muted && requestedVolume > 100.0)

    private fun applyVolume() {
        val clamped = (requestedVolume / 100.0).coerceAtMost(1.0)
        player.volume = if (muted) 0f else clamped.toFloat()
        val boost = if (muted || requestedVolume <= 100.0) 1.0f else (requestedVolume / 100.0).toFloat()
        tapLock.doLocked {
            audioTap?.let { kmplayer_av_audio_tap_set_gain(it, boost) }
        }
        if (!muted && requestedVolume > 100.0) {
            attachAudioTapIfNeeded()
            scheduleAttachIfNeeded()
        }
    }

    private fun attachAudioTapIfNeeded() {
        tapLock.doLocked {
            if (closed || audioTapAttached || !needsAudioTap()) return@doLocked
            val tap = audioTap ?: return@doLocked
            val item = currentItem ?: return@doLocked
            if (kmplayer_av_audio_tap_attach(tap, interpretCPointer<COpaque>(item.objcPtr())) != 0) {
                audioTapAttached = true
            }
        }
    }

    private fun detachAudioTap(item: AVPlayerItem?) {
        tapLock.doLocked {
            audioTapAttached = false
            val tap = audioTap ?: return@doLocked
            kmplayer_av_audio_tap_detach(
                tap,
                item?.let { interpretCPointer<COpaque>(it.objcPtr()) },
            )
        }
    }

    private fun scheduleAttachIfNeeded() {
        val item = currentItem ?: return
        if (closed || audioTapAttached || !needsAudioTap()) return
        if (attachJob?.isActive == true) return
        attachJob = scope.launch {
            while (isActive && !closed && currentItem == item && !audioTapAttached && needsAudioTap()) {
                if (item.status == AVPlayerItemStatusFailed) break
                attachAudioTapIfNeeded()
                if (audioTapAttached) break
                delay(20.milliseconds)
            }
        }
    }

    private fun captureAudio(target: KMPcmSpectrumAnalyzer, buffer: FloatArray) {
        val playbackSeconds = CMTimeGetSeconds(player.currentTime())
        val countAndRate = tapLock.doLocked {
            val tap = audioTap ?: return@doLocked 0 to 0
            memScoped {
                val rate = alloc<IntVar>()
                val count = buffer.usePinned { pinned ->
                    kmplayer_av_audio_tap_copy_samples(
                        tap,
                        pinned.addressOf(0),
                        buffer.size,
                        rate.ptr,
                        playbackSeconds,
                    )
                }
                count to rate.value
            }
        }
        if (countAndRate.first in 1..buffer.size && countAndRate.second > 0) {
            target.offerOwned(buffer.copyOf(countAndRate.first), countAndRate.second)
        }
    }

    private fun applyVideoMode(item: AVPlayerItem) {
        item.tracks.forEach { rawTrack ->
            val track = rawTrack as? AVPlayerItemTrack ?: return@forEach
            val assetTrack = track.assetTrack
            if (assetTrack?.mediaType == AVMediaTypeVideo) track.enabled = videoEnabled
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        player.pause()
        analyzer?.close()
        attachJob?.cancel()
        audioCaptureJob?.cancel()
        runBlocking {
            attachJob?.join()
            audioCaptureJob?.join()
        }
        scope.cancel()
        cleanupObservers()
        val item = currentItem
        currentItem = null
        tapLock.doLocked {
            audioTapAttached = false
            audioTap?.let { tap ->
                kmplayer_av_audio_tap_detach(tap, item?.let { interpretCPointer<COpaque>(it.objcPtr()) })
                kmplayer_av_audio_tap_destroy(tap)
            }
            audioTap = null
        }
        player.replaceCurrentItemWithPlayerItem(null)
        mutableState.update {
            it.copy(mediaStatus = KMMediaStatus.Released, playWhenReady = false, isBuffering = false)
        }
    }

    private fun setupObservers(item: AVPlayerItem) {
        timeObserverToken = player.addPeriodicTimeObserverForInterval(
            interval = CMTimeMakeWithSeconds(0.25, 600),
            queue = null,
        ) { _ ->
            if (item.status == AVPlayerItemStatusReadyToPlay) {
                applyVideoMode(item)
                attachAudioTapIfNeeded()
                updateTiming(item)
                mutableState.update {
                    it.copy(
                        mediaStatus = KMMediaStatus.Ready,
                        isBuffering = player.timeControlStatus == AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate,
                        seekable = true,
                        error = null,
                    )
                }
            }
        }

        endObserver = NSNotificationCenter.defaultCenter.addObserverForName(
            name = AVPlayerItemDidPlayToEndTimeNotification,
            `object` = item,
            queue = NSOperationQueue.mainQueue,
        ) { _ ->
            mutableState.update {
                it.copy(mediaStatus = KMMediaStatus.Ended, playWhenReady = false, isBuffering = false)
            }
            mutableEvents.tryEmit(KMPlayerEvent.MediaEnded)
        }

        failedObserver = NSNotificationCenter.defaultCenter.addObserverForName(
            name = AVPlayerItemFailedToPlayToEndTimeNotification,
            `object` = item,
            queue = NSOperationQueue.mainQueue,
        ) { _ ->
            val error = KMPlayerError("avfoundation", "AVFoundation playback failed")
            mutableState.update { it.copy(mediaStatus = KMMediaStatus.Error, isBuffering = false, error = error) }
            mutableEvents.tryEmit(KMPlayerEvent.PlaybackError(error))
        }

        stalledObserver = NSNotificationCenter.defaultCenter.addObserverForName(
            name = AVPlayerItemPlaybackStalledNotification,
            `object` = item,
            queue = NSOperationQueue.mainQueue,
        ) { _ ->
            mutableState.update { it.copy(isBuffering = true) }
        }
    }

    private fun updateTiming(item: AVPlayerItem) {
        val positionSeconds = CMTimeGetSeconds(item.currentTime())
        val durationSeconds = CMTimeGetSeconds(item.duration)
        val position = positionSeconds.takeIf { it.isFinite() && it >= 0.0 }
        val duration = durationSeconds.takeIf { it.isFinite() && it > 0.0 }
        val bufferedEnd = item.loadedTimeRanges.firstNotNullOfOrNull { range ->
            val timeRange = (range as? NSValue)?.CMTimeRangeValue ?: return@firstNotNullOfOrNull null
            if (!CMTimeRangeContainsTime(timeRange, item.currentTime())) null
            else CMTimeGetSeconds(CMTimeRangeGetEnd(timeRange)).takeIf(Double::isFinite)
        }
        var width: Int? = null
        var height: Int? = null
        if (videoEnabled) {
            item.presentationSize.useContents {
                width = this.width.toInt().takeIf { it > 0 }
                height = this.height.toInt().takeIf { it > 0 }
            }
        }
        mutableState.update {
            it.copy(
                position = ((position ?: 0.0) * 1000.0).roundToLong().milliseconds,
                bufferedPosition = bufferedEnd?.let { value -> (value * 1000.0).roundToLong().milliseconds },
                duration = duration?.let { value -> (value * 1000.0).roundToLong().milliseconds },
                videoWidth = width,
                videoHeight = height,
                isLive = duration == null && item.status == AVPlayerItemStatusReadyToPlay,
            )
        }
    }

    private fun cleanupObservers() {
        timeObserverToken?.let(player::removeTimeObserver)
        timeObserverToken = null

        endObserver?.let(NSNotificationCenter.defaultCenter::removeObserver)
        endObserver = null
        failedObserver?.let(NSNotificationCenter.defaultCenter::removeObserver)
        failedObserver = null
        stalledObserver?.let(NSNotificationCenter.defaultCenter::removeObserver)
        stalledObserver = null
    }

    private inline fun action(block: () -> Unit): KMResult<Unit> {
        if (closed) return failure("released", "KMPlayer has been released")
        return try {
            block()
            KMResult.Success(Unit)
        } catch (error: Throwable) {
            KMResult.Failure(KMPlayerError("avfoundation", error.message ?: "AVFoundation operation failed", error))
        }
    }

    private fun failure(code: String, message: String): KMResult.Failure =
        KMResult.Failure(KMPlayerError(code, message))
}

private inline fun <T> NSLock.doLocked(block: () -> T): T {
    lock()
    try {
        return block()
    } finally {
        unlock()
    }
}

internal actual fun createPlatformKMPlayerBackend(config: KMPlayerConfig): KMResult<KMPlayerBackend> =
    KMResult.Success(
        AvFoundationKMPlayerBackend(
            videoAllowed = config.audioOnly != true,
            initialVideoEnabled = config.audioOnly == false,
        ),
    )
