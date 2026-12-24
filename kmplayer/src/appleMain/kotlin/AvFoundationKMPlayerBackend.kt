@file:OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class)

package dev.brahmkshatriya.kmplayer.internal

import dev.brahmkshatriya.kmplayer.KMAudioAnalyzer
import dev.brahmkshatriya.kmplayer.KMAudioAnalyzerConfig
import dev.brahmkshatriya.kmplayer.KMBackendKind
import dev.brahmkshatriya.kmplayer.KMByteReader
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
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.interpretCPointer
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.objcPtr
import kotlinx.cinterop.ptr
import kotlinx.cinterop.useContents
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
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
import kotlinx.coroutines.withContext
import platform.AVFoundation.*
import platform.CoreMedia.CMTimeGetSeconds
import platform.CoreMedia.CMTimeMakeWithSeconds
import platform.CoreMedia.CMTimeRangeContainsTime
import platform.CoreMedia.CMTimeRangeGetEnd
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSLocalizedDescriptionKey
import platform.Foundation.NSLock
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSURL
import platform.Foundation.NSValue
import platform.Foundation.dataWithBytes
import platform.Foundation.dataWithContentsOfURL
import platform.darwin.NSObject
import platform.darwin.dispatch_queue_create
import platform.darwin.dispatch_queue_t
import platform.darwin.dispatch_sync
import platform.posix.memcpy
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

private const val RAW_READ_CHUNK_BYTES = 64 * 1024
private const val MAX_OGG_OPUS_REMUX_BYTES = 128 * 1024 * 1024
private const val MERGED_DRIFT_THRESHOLD_SECONDS = 0.20

internal class AvFoundationKMPlayerBackend internal constructor(
    internal val player: AVPlayer = AVPlayer(),
    private val videoAllowed: Boolean,
    initialVideoEnabled: Boolean,
) : KMPlayerBackend {
    private val mutableState = MutableStateFlow(KMPlayerState())
    private val mutableEvents = MutableSharedFlow<KMPlayerEvent>(extraBufferCapacity = 16)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val tapLock = NSLock()
    private var audioPlayer: AVPlayer? = null
    @Volatile private var currentAudioItem: AVPlayerItem? = null
    @Volatile private var currentVideoItem: AVPlayerItem? = null
    @Volatile private var currentSeekable: Boolean = true
    private var preferredAudioOutputDeviceId: String? = null
    private val rawDelegates = mutableListOf<KMRawResourceLoaderDelegate>()
    private var timeObserverOwner: AVPlayer? = null
    private var timeObserverToken: Any? = null
    private var endObserver: Any? = null
    private var failedObserver: Any? = null
    private var stalledObserver: Any? = null
    private var videoFailedObserver: Any? = null
    private var videoStalledObserver: Any? = null
    @Volatile private var requestedVolume = 100.0
    @Volatile private var muted = false
    private var speed = 1.0
    private val closedFlag = AtomicBoolean(false)
    private val closed: Boolean
        get() = closedFlag.load()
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
        rawByteStream = true,
        mergedSources = true,
    )
    private var videoEnabled: Boolean = initialVideoEnabled

    private fun masterPlayer(): AVPlayer = audioPlayer ?: player

    override fun createAudioAnalyzer(config: KMAudioAnalyzerConfig): KMResult<KMAudioAnalyzer> {
        if (closed) return failure("released", "KMPlayer has been released")
        if (analyzer != null) return failure("audio-analyzer-active", "Close the existing analyzer before creating another.")
        val tap = audioTap
            ?: return failure("audio-analysis-unavailable", "AVFoundation could not allocate an audio sample tap")
        val created = KMPcmSpectrumAnalyzer(config) {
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
        val pollDelayMs = (1000L / config.updateRateHz).coerceIn(4L, 16L)
        audioCaptureJob = scope.launch {
            val samples = FloatArray(8192)
            while (isActive && !closed && analyzer === created) {
                captureAudio(created, samples)
                delay(pollDelayMs.milliseconds)
            }
        }
        return KMResult.Success(created)
    }

    override suspend fun load(source: KMMediaSource, playWhenReady: Boolean): KMResult<Unit> {
        if (closed) return failure("released", "KMPlayer has been released")

        val newDelegates = mutableListOf<KMRawResourceLoaderDelegate>()
        val audioItem: AVPlayerItem
        val videoItem: AVPlayerItem
        val merged: Boolean
        if (source.isMerged) {
            val audioSource = source.mergedAudio!!
            val videoSource = source.mergedVideo!!
            audioItem = when (val built = buildPlayerItem(audioSource, newDelegates)) {
                is KMResult.Success -> built.value
                is KMResult.Failure -> {
                    newDelegates.forEach(KMRawResourceLoaderDelegate::cancelAll)
                    return built
                }
            }
            videoItem = when (val built = buildPlayerItem(videoSource, newDelegates)) {
                is KMResult.Success -> built.value
                is KMResult.Failure -> {
                    newDelegates.forEach(KMRawResourceLoaderDelegate::cancelAll)
                    return built
                }
            }
            merged = true
        } else {
            val singleItem = when (val built = buildPlayerItem(source, newDelegates)) {
                is KMResult.Success -> built.value
                is KMResult.Failure -> {
                    newDelegates.forEach(KMRawResourceLoaderDelegate::cancelAll)
                    return built
                }
            }
            audioItem = singleItem
            videoItem = singleItem
            merged = false
        }

        analyzer?.reset()
        attachJob?.cancel()
        cleanupObservers()
        detachAudioTap(currentAudioItem)
        clearRawDelegates()
        audioPlayer?.pause()
        audioPlayer?.replaceCurrentItemWithPlayerItem(null)
        audioPlayer = null

        rawDelegates.addAll(newDelegates)
        currentSeekable = computeSeekable(source)

        val master: AVPlayer
        if (merged) {
            val companionAudio = AVPlayer()
            applyPlatformAudioOutputDevice(companionAudio, preferredAudioOutputDeviceId)
            companionAudio.replaceCurrentItemWithPlayerItem(audioItem)
            audioPlayer = companionAudio
            currentAudioItem = audioItem
            currentVideoItem = videoItem
            player.volume = 0f
            player.replaceCurrentItemWithPlayerItem(videoItem)
            master = companionAudio
        } else {
            applyPlatformAudioOutputDevice(player, preferredAudioOutputDeviceId)
            currentAudioItem = audioItem
            currentVideoItem = videoItem
            player.replaceCurrentItemWithPlayerItem(audioItem)
            master = player
        }

        applyVideoMode(videoItem, muteAudioTracks = merged)
        applyVolume()
        attachAudioTapIfNeeded()
        setupObservers(master, audioItem, videoItem)
        scheduleAttachIfNeeded()

        mutableState.value = KMPlayerState(
            mediaStatus = KMMediaStatus.Ready,
            playWhenReady = playWhenReady,
            isBuffering = playWhenReady,
            uri = source.uri,
            title = titleFor(source),
            volume = requestedVolume,
            muted = muted,
            speed = speed,
            seekable = currentSeekable,
        )
        mutableEvents.tryEmit(KMPlayerEvent.MediaLoaded)

        if (playWhenReady) {
            master.playImmediatelyAtRate(speed.toFloat())
            if (merged) {
                if (videoEnabled) {
                    player.playImmediatelyAtRate(speed.toFloat())
                } else {
                    player.pause()
                }
            }
        } else {
            master.pause()
            if (merged) player.pause()
        }
        return KMResult.Success(Unit)
    }

    override fun play(): KMResult<Unit> = action {
        attachAudioTapIfNeeded()
        scheduleAttachIfNeeded()
        val master = masterPlayer()
        master.playImmediatelyAtRate(speed.toFloat())
        if (audioPlayer != null) {
            if (videoEnabled) {
                player.seekToTime(master.currentTime())
                player.playImmediatelyAtRate(speed.toFloat())
            } else {
                player.pause()
            }
        }
        mutableState.update { it.copy(playWhenReady = true) }
    }

    override fun pause(): KMResult<Unit> = action {
        audioPlayer?.pause()
        player.pause()
        mutableState.update { it.copy(playWhenReady = false, isBuffering = false) }
    }

    override fun stop(): KMResult<Unit> = action {
        analyzer?.reset()
        tapLock.doLocked { audioTap?.let(::kmplayer_av_audio_tap_reset) }
        val zero = CMTimeMakeWithSeconds(0.0, 600)
        audioPlayer?.pause()
        audioPlayer?.seekToTime(zero)
        player.pause()
        player.seekToTime(zero)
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
        val target = CMTimeMakeWithSeconds(position.inWholeMilliseconds.coerceAtLeast(0L) / 1000.0, 600)
        audioPlayer?.seekToTime(target)
        player.seekToTime(target)
    }

    override fun setVolume(volume: Double): KMResult<Unit> {
        if (!volume.isFinite() || volume !in 0.0..KM_PLAYER_MAX_VOLUME) {
            return failure("invalid-volume", "volume must be between 0 and ${KM_PLAYER_MAX_VOLUME.toInt()}")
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
            if (mutableState.value.playWhenReady) {
                masterPlayer().rate = speed.toFloat()
                if (audioPlayer != null && videoEnabled) {
                    player.rate = speed.toFloat()
                }
            }
            mutableState.update { it.copy(speed = speed) }
        }
    }

    override fun setAudioOutputDevice(deviceId: String?): KMResult<Unit> {
        if (!supportsPlatformAudioOutputDevice()) {
            return super.setAudioOutputDevice(deviceId)
        }
        return action {
            preferredAudioOutputDeviceId = deviceId
            applyPlatformAudioOutputDevice(masterPlayer(), deviceId)
            applyPlatformAudioOutputDevice(player, deviceId)
        }
    }

    override fun setVideoEnabled(enabled: Boolean): KMResult<Unit> {
        if (enabled && !videoAllowed) return failure("video-disabled", "Video is disabled for this player.")
        videoEnabled = enabled
        val merged = audioPlayer != null
        currentVideoItem?.let { applyVideoMode(it, muteAudioTracks = merged) }
        if (merged) {
            val master = audioPlayer
            if (enabled && mutableState.value.playWhenReady && master != null) {
                player.seekToTime(master.currentTime())
                player.playImmediatelyAtRate(speed.toFloat())
            } else if (!enabled) {
                player.pause()
            }
        }
        if (!enabled) mutableState.update { it.copy(videoWidth = null, videoHeight = null) }
        return KMResult.Success(Unit)
    }

    private fun buildPlayerItem(
        source: KMMediaSource,
        delegates: MutableList<KMRawResourceLoaderDelegate>,
    ): KMResult<AVPlayerItem> {
        val rawStream = source.rawStream
        if (rawStream != null) {
            val delegate = KMRawResourceLoaderDelegate(rawStream, source.mimeType, scope)
            val customUrl = delegate.customUrl
                ?: return failure("invalid-uri", "AVFoundation could not create a raw resource URL")
            val asset = AVURLAsset.URLAssetWithURL(customUrl, null)
            asset.resourceLoader.setDelegate(delegate, delegate.queue)
            delegates.add(delegate)
            return KMResult.Success(AVPlayerItem(asset))
        }
        val url = NSURL.URLWithString(source.uri)
            ?: return failure("invalid-uri", "AVFoundation could not parse the media URI")
        if (url.fileURL && OggOpusToMp4Remuxer.shouldAttemptRemux(source.uri, source.mimeType)) {
            val remuxed = readLocalOggOpusAsMp4(url)
            if (remuxed != null) {
                val delegate = KMRawResourceLoaderDelegate(InMemoryKMByteStream(remuxed), "audio/mp4", scope)
                val customUrl = delegate.customUrl
                    ?: return failure("invalid-uri", "AVFoundation could not create a remuxed Opus URL")
                val asset = AVURLAsset.URLAssetWithURL(customUrl, null)
                asset.resourceLoader.setDelegate(delegate, delegate.queue)
                delegates.add(delegate)
                return KMResult.Success(AVPlayerItem(asset))
            }
        }
        val options: Map<Any?, *>? =
            if (source.headers.isEmpty()) {
                null
            } else {
                mapOf("AVURLAssetHTTPHeaderFieldsKey" to source.headers.toMap())
            }
        val asset = AVURLAsset.URLAssetWithURL(url, options)
        return KMResult.Success(AVPlayerItem(asset))
    }

    private fun readLocalOggOpusAsMp4(url: NSURL): ByteArray? {
        val data = NSData.dataWithContentsOfURL(url) ?: return null
        val size = data.length.toInt()
        if (size <= 0 || size > MAX_OGG_OPUS_REMUX_BYTES) return null
        val ptr = data.bytes ?: return null
        val raw = ByteArray(size)
        raw.usePinned { pinned ->
            memcpy(pinned.addressOf(0), ptr, data.length)
        }
        return OggOpusToMp4Remuxer.remuxOrNull(raw)
    }

    private fun clearRawDelegates() {
        rawDelegates.forEach(KMRawResourceLoaderDelegate::cancelAll)
        rawDelegates.clear()
    }

    private fun computeSeekable(source: KMMediaSource): Boolean = when {
        source.isMerged -> computeSeekable(source.mergedAudio!!) && computeSeekable(source.mergedVideo!!)
        source.rawStream != null -> source.rawStream.seekable
        else -> true
    }

    private fun titleFor(source: KMMediaSource): String? =
        NSURL.URLWithString(source.uri)?.lastPathComponent?.takeIf(String::isNotBlank)

    private fun needsAudioTap(): Boolean = analyzer != null || (!muted && requestedVolume > 100.0)

    private fun applyVolume() {
        val clamped = (requestedVolume / 100.0).coerceAtMost(1.0)
        val master = masterPlayer()
        master.volume = if (muted) 0f else clamped.toFloat()
        if (master !== player) {
            player.volume = 0f
        }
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
            val item = currentAudioItem ?: return@doLocked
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
        val item = currentAudioItem ?: return
        if (closed || audioTapAttached || !needsAudioTap()) return
        if (attachJob?.isActive == true) return
        attachJob = scope.launch {
            while (isActive && !closed && currentAudioItem == item && !audioTapAttached && needsAudioTap()) {
                if (item.status == AVPlayerItemStatusFailed) break
                attachAudioTapIfNeeded()
                if (audioTapAttached) break
                delay(20.milliseconds)
            }
        }
    }

    private fun captureAudio(target: KMPcmSpectrumAnalyzer, buffer: FloatArray) {
        val playbackSeconds = CMTimeGetSeconds(masterPlayer().currentTime())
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

    private fun applyVideoMode(item: AVPlayerItem, muteAudioTracks: Boolean) {
        item.tracks.forEach { rawTrack ->
            val track = rawTrack as? AVPlayerItemTrack ?: return@forEach
            val mediaType = track.assetTrack?.mediaType
            if (mediaType == AVMediaTypeVideo) {
                track.enabled = videoEnabled
            } else if (muteAudioTracks && mediaType == AVMediaTypeAudio) {
                track.enabled = false
            }
        }
    }

    override fun close() {
        if (!closedFlag.compareAndSet(expectedValue = false, newValue = true)) return
        audioPlayer?.pause()
        player.pause()
        clearRawDelegates()
        val activeAnalyzer = analyzer
        analyzer = null
        activeAnalyzer?.close()
        val pendingAttach = attachJob
        val pendingCapture = audioCaptureJob
        attachJob = null
        audioCaptureJob = null
        pendingAttach?.cancel()
        pendingCapture?.cancel()
        cleanupObservers()
        val item = currentAudioItem
        currentAudioItem = null
        currentVideoItem = null
        audioPlayer?.replaceCurrentItemWithPlayerItem(null)
        audioPlayer = null
        player.replaceCurrentItemWithPlayerItem(null)
        mutableState.update {
            it.copy(mediaStatus = KMMediaStatus.Released, playWhenReady = false, isBuffering = false)
        }
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            try {
                activeAnalyzer?.awaitClosed()
                pendingAttach?.join()
                pendingCapture?.join()
                scope.cancel()
            } finally {
                tapLock.doLocked {
                    audioTapAttached = false
                    audioTap?.let { tap ->
                        kmplayer_av_audio_tap_detach(tap, item?.let { interpretCPointer<COpaque>(it.objcPtr()) })
                        kmplayer_av_audio_tap_destroy(tap)
                    }
                    audioTap = null
                }
            }
        }
    }

    private fun setupObservers(master: AVPlayer, audioItem: AVPlayerItem, videoItem: AVPlayerItem) {
        val merged = master !== player
        timeObserverOwner = master
        timeObserverToken = master.addPeriodicTimeObserverForInterval(
            interval = CMTimeMakeWithSeconds(0.25, 600),
            queue = null,
        ) { _ ->
            if (closed) return@addPeriodicTimeObserverForInterval
            if (audioItem.status == AVPlayerItemStatusReadyToPlay) {
                applyVideoMode(videoItem, muteAudioTracks = merged)
                attachAudioTapIfNeeded()
                if (merged && videoEnabled && mutableState.value.playWhenReady) {
                    val audioSec = CMTimeGetSeconds(master.currentTime())
                    val videoSec = CMTimeGetSeconds(player.currentTime())
                    if (audioSec.isFinite() && videoSec.isFinite() && abs(videoSec - audioSec) > MERGED_DRIFT_THRESHOLD_SECONDS) {
                        player.seekToTime(master.currentTime())
                    }
                    if (player.rate == 0f && videoItem.status == AVPlayerItemStatusReadyToPlay) {
                        player.playImmediatelyAtRate(speed.toFloat())
                    }
                }
                updateTiming(audioItem, videoItem)
                val masterBuffering = master.timeControlStatus == AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate
                val videoBuffering = merged && videoEnabled &&
                    player.timeControlStatus == AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate
                mutableState.update {
                    it.copy(
                        mediaStatus = KMMediaStatus.Ready,
                        isBuffering = masterBuffering || videoBuffering,
                        seekable = currentSeekable,
                        error = null,
                    )
                }
            }
        }

        endObserver = NSNotificationCenter.defaultCenter.addObserverForName(
            name = AVPlayerItemDidPlayToEndTimeNotification,
            `object` = audioItem,
            queue = NSOperationQueue.mainQueue,
        ) { _ ->
            if (closed) return@addObserverForName
            if (merged) player.pause()
            mutableState.update {
                it.copy(mediaStatus = KMMediaStatus.Ended, playWhenReady = false, isBuffering = false)
            }
            mutableEvents.tryEmit(KMPlayerEvent.MediaEnded)
        }

        failedObserver = NSNotificationCenter.defaultCenter.addObserverForName(
            name = AVPlayerItemFailedToPlayToEndTimeNotification,
            `object` = audioItem,
            queue = NSOperationQueue.mainQueue,
        ) { _ ->
            if (closed) return@addObserverForName
            val error = KMPlayerError("avfoundation", "AVFoundation playback failed")
            mutableState.update { it.copy(mediaStatus = KMMediaStatus.Error, isBuffering = false, error = error) }
            mutableEvents.tryEmit(KMPlayerEvent.PlaybackError(error))
        }

        stalledObserver = NSNotificationCenter.defaultCenter.addObserverForName(
            name = AVPlayerItemPlaybackStalledNotification,
            `object` = audioItem,
            queue = NSOperationQueue.mainQueue,
        ) { _ ->
            if (closed) return@addObserverForName
            mutableState.update { it.copy(isBuffering = true) }
        }

        if (merged) {
            videoFailedObserver = NSNotificationCenter.defaultCenter.addObserverForName(
                name = AVPlayerItemFailedToPlayToEndTimeNotification,
                `object` = videoItem,
                queue = NSOperationQueue.mainQueue,
            ) { _ ->
                if (closed) return@addObserverForName
                val error = KMPlayerError("avfoundation", "AVFoundation merged video playback failed")
                mutableState.update { it.copy(mediaStatus = KMMediaStatus.Error, isBuffering = false, error = error) }
                mutableEvents.tryEmit(KMPlayerEvent.PlaybackError(error))
            }

            videoStalledObserver = NSNotificationCenter.defaultCenter.addObserverForName(
                name = AVPlayerItemPlaybackStalledNotification,
                `object` = videoItem,
                queue = NSOperationQueue.mainQueue,
            ) { _ ->
                if (closed) return@addObserverForName
                if (videoEnabled) mutableState.update { it.copy(isBuffering = true) }
            }
        }
    }

    private fun updateTiming(audioItem: AVPlayerItem, videoItem: AVPlayerItem) {
        val positionSeconds = CMTimeGetSeconds(audioItem.currentTime())
        val durationSeconds = CMTimeGetSeconds(audioItem.duration)
        val position = positionSeconds.takeIf { it.isFinite() && it >= 0.0 }
        val duration = durationSeconds.takeIf { it.isFinite() && it > 0.0 }
        val bufferedEnd = audioItem.loadedTimeRanges.firstNotNullOfOrNull { range ->
            val timeRange = (range as? NSValue)?.CMTimeRangeValue ?: return@firstNotNullOfOrNull null
            if (!CMTimeRangeContainsTime(timeRange, audioItem.currentTime())) null
            else CMTimeGetSeconds(CMTimeRangeGetEnd(timeRange)).takeIf(Double::isFinite)
        }
        var width: Int? = null
        var height: Int? = null
        if (videoEnabled) {
            videoItem.presentationSize.useContents {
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
                isLive = duration == null && audioItem.status == AVPlayerItemStatusReadyToPlay,
            )
        }
    }

    private fun cleanupObservers() {
        val owner = timeObserverOwner
        timeObserverToken?.let { token -> owner?.removeTimeObserver(token) }
        timeObserverToken = null
        timeObserverOwner = null

        endObserver?.let(NSNotificationCenter.defaultCenter::removeObserver)
        endObserver = null
        failedObserver?.let(NSNotificationCenter.defaultCenter::removeObserver)
        failedObserver = null
        stalledObserver?.let(NSNotificationCenter.defaultCenter::removeObserver)
        stalledObserver = null
        videoFailedObserver?.let(NSNotificationCenter.defaultCenter::removeObserver)
        videoFailedObserver = null
        videoStalledObserver?.let(NSNotificationCenter.defaultCenter::removeObserver)
        videoStalledObserver = null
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

private class KMRawResourceLoaderDelegate(
    private val stream: KMByteStream,
    private val mimeType: String?,
    private val scope: CoroutineScope,
) : NSObject(), AVAssetResourceLoaderDelegateProtocol {
    val queue: dispatch_queue_t = dispatch_queue_create("dev.brahmkshatriya.kmplayer.raw", null)
    private val lock = NSLock()
    private val activeRequests = mutableMapOf<AVAssetResourceLoadingRequest, Job>()
    @Volatile private var cancelled = false

    val customUrl: NSURL?
        get() = NSURL.URLWithString("kmplayer-raw://stream/media${mimeExtension(mimeType)}")

    @ObjCSignatureOverride
    override fun resourceLoader(
        resourceLoader: AVAssetResourceLoader,
        shouldWaitForLoadingOfRequestedResource: AVAssetResourceLoadingRequest,
    ): Boolean {
        if (cancelled) return false
        shouldWaitForLoadingOfRequestedResource.contentInformationRequest?.let { info ->
            info.contentType = mimeToUti(mimeType)
            stream.contentLength?.let { info.contentLength = it }
            info.byteRangeAccessSupported = stream.seekable && stream.contentLength != null
        }
        val dataRequest = shouldWaitForLoadingOfRequestedResource.dataRequest
        if (dataRequest == null) {
            shouldWaitForLoadingOfRequestedResource.finishLoading()
            return true
        }
        val requestedOffset = dataRequest.requestedOffset.coerceAtLeast(0L)
        val requestedLength = if (dataRequest.requestsAllDataToEndOfResource) {
            null
        } else {
            dataRequest.requestedLength.coerceAtLeast(0L)
        }
        if (requestedLength == 0L) {
            shouldWaitForLoadingOfRequestedResource.finishLoading()
            return true
        }
        return startLoadingJob(
            loadingRequest = shouldWaitForLoadingOfRequestedResource,
            dataRequest = dataRequest,
            requestedOffset = requestedOffset,
            requestedLength = requestedLength,
        )
    }

    private fun startLoadingJob(
        loadingRequest: AVAssetResourceLoadingRequest,
        dataRequest: AVAssetResourceLoadingDataRequest,
        requestedOffset: Long,
        requestedLength: Long?,
    ): Boolean {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            streamRequestedRange(loadingRequest, dataRequest, requestedOffset, requestedLength)
        }
        val started = lock.doLocked {
            if (cancelled) {
                false
            } else {
                activeRequests[loadingRequest] = job
                true
            }
        }
        if (started) {
            job.start()
        } else {
            job.cancel()
        }
        return started
    }

    private suspend fun streamRequestedRange(
        loadingRequest: AVAssetResourceLoadingRequest,
        dataRequest: AVAssetResourceLoadingDataRequest,
        requestedOffset: Long,
        requestedLength: Long?,
    ) {
        var reader: KMByteReader? = null
        try {
            reader = stream.open(offset = requestedOffset, length = requestedLength)
            var remaining = requestedLength
            while (coroutineContext.isActive && !cancelled) {
                val toRead = if (remaining == null) {
                    RAW_READ_CHUNK_BYTES
                } else {
                    minOf(remaining, RAW_READ_CHUNK_BYTES.toLong()).toInt()
                }
                if (toRead <= 0) break
                val chunk = reader.read(toRead) ?: break
                if (chunk.isEmpty()) continue
                if (!deliverChunk(loadingRequest, dataRequest, chunk)) break
                if (remaining != null) {
                    remaining -= chunk.size.toLong()
                    if (remaining <= 0L) break
                }
            }
            dispatch_sync(queue) {
                if (!cancelled && !loadingRequest.cancelled) {
                    loadingRequest.finishLoading()
                }
            }
        } catch (_: CancellationException) {
            // Request was cancelled by AVFoundation or reload/close.
        } catch (error: Throwable) {
            failLoadingRequest(loadingRequest, error)
        } finally {
            withContext(NonCancellable) {
                try {
                    reader?.close()
                } catch (_: Throwable) {
                }
            }
            lock.doLocked {
                activeRequests.remove(loadingRequest)
            }
        }
    }

    private fun deliverChunk(
        loadingRequest: AVAssetResourceLoadingRequest,
        dataRequest: AVAssetResourceLoadingDataRequest,
        chunk: ByteArray,
    ): Boolean {
        var requestCancelled = false
        dispatch_sync(queue) {
            if (cancelled || loadingRequest.cancelled) {
                requestCancelled = true
            } else {
                val data = chunk.usePinned { pinned ->
                    NSData.dataWithBytes(pinned.addressOf(0), chunk.size.toULong())
                }
                dataRequest.respondWithData(data)
            }
        }
        return !requestCancelled
    }

    private fun failLoadingRequest(loadingRequest: AVAssetResourceLoadingRequest, error: Throwable) {
        dispatch_sync(queue) {
            if (!cancelled && !loadingRequest.cancelled) {
                val nsError = NSError.errorWithDomain(
                    domain = "dev.brahmkshatriya.kmplayer.raw",
                    code = -1L,
                    userInfo = mapOf(
                        NSLocalizedDescriptionKey to (error.message ?: "Raw stream read failed"),
                    ),
                )
                loadingRequest.finishLoadingWithError(nsError)
            }
        }
    }

    @ObjCSignatureOverride
    override fun resourceLoader(
        resourceLoader: AVAssetResourceLoader,
        didCancelLoadingRequest: AVAssetResourceLoadingRequest,
    ) {
        val job = lock.doLocked { activeRequests.remove(didCancelLoadingRequest) }
        job?.cancel()
    }

    fun cancelAll() {
        cancelled = true
        val jobs = lock.doLocked {
            val snapshot = activeRequests.values.toList()
            activeRequests.clear()
            snapshot
        }
        jobs.forEach { it.cancel() }
    }
}

private fun mimeToUti(mimeType: String?): String = when (mimeType?.substringBefore(';')?.trim()?.lowercase()) {
    "audio/mpeg", "audio/mp3" -> "public.mp3"
    "audio/mp4", "audio/m4a", "audio/x-m4a", "audio/aac" -> "public.mpeg-4-audio"
    "video/mp4", "application/mp4" -> "public.mpeg-4"
    "video/quicktime" -> "com.apple.quicktime-movie"
    "audio/wav", "audio/x-wav", "audio/wave" -> "com.microsoft.waveform-audio"
    "audio/flac", "audio/x-flac" -> "org.xiph.flac"
    "audio/ogg", "application/ogg" -> "org.xiph.ogg"
    "video/x-msvideo" -> "public.avi"
    else -> "public.data"
}

private fun mimeExtension(mimeType: String?): String = when (mimeType?.substringBefore(';')?.trim()?.lowercase()) {
    "audio/mpeg", "audio/mp3" -> ".mp3"
    "audio/mp4", "audio/m4a", "audio/x-m4a" -> ".m4a"
    "audio/aac" -> ".aac"
    "video/mp4", "application/mp4" -> ".mp4"
    "video/quicktime" -> ".mov"
    "audio/wav", "audio/x-wav", "audio/wave" -> ".wav"
    "audio/flac", "audio/x-flac" -> ".flac"
    "audio/ogg", "application/ogg" -> ".ogg"
    "video/webm" -> ".webm"
    "audio/webm" -> ".weba"
    else -> ".bin"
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
