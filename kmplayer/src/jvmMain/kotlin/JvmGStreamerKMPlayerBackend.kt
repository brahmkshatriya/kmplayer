package dev.brahmkshatriya.kmplayer.internal

import dev.brahmkshatriya.kmplayer.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import org.freedesktop.gstreamer.*
import org.freedesktop.gstreamer.elements.AppSink
import org.freedesktop.gstreamer.elements.AppSrc
import org.freedesktop.gstreamer.elements.PlayBin
import org.freedesktop.gstreamer.elements.PlayFlags
import org.freedesktop.gstreamer.elements.URIDecodeBin
import org.freedesktop.gstreamer.event.SeekFlags
import org.freedesktop.gstreamer.event.SeekType
import org.freedesktop.gstreamer.message.*
import org.freedesktop.gstreamer.query.SeekingQuery
import org.freedesktop.gstreamer.lowlevel.GstAPI.GErrorStruct
import org.freedesktop.gstreamer.lowlevel.GObjectAPI.GOBJECT_API
import org.freedesktop.gstreamer.lowlevel.GstMessageAPI.GSTMESSAGE_API
import org.freedesktop.gstreamer.lowlevel.GstStructureAPI.GSTSTRUCTURE_API
import org.freedesktop.gstreamer.lowlevel.GType
import org.freedesktop.gstreamer.lowlevel.GlibAPI.GLIB_API
import com.sun.jna.StringArray
import com.sun.jna.ptr.PointerByReference
import java.io.File
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** Native calls are serialized; streaming callbacks only copy data and enqueue events. */
internal class JvmGStreamerKMPlayerBackend(
    internal val pipeline: PlayBin,
    private val sink: AppSink,
    private val spectrum: Element?,
    hls: Boolean,
    private val videoAllowed: Boolean,
) : JvmKMPlayerBackend {
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutableState = MutableStateFlow(KMPlayerState())
    private val mutableEvents = MutableSharedFlow<KMPlayerEvent>(extraBufferCapacity = 16)
    private val mutableFrames = MutableStateFlow<KMVideoFrame?>(null)
    override val videoFrames: StateFlow<KMVideoFrame?> = mutableFrames.asStateFlow()
    override val state: StateFlow<KMPlayerState> = mutableState.asStateFlow()
    override val events: SharedFlow<KMPlayerEvent> = mutableEvents.asSharedFlow()
    override val capabilities: KMPlayerCapabilities = KMPlayerCapabilities(
        backend = KMBackendKind.GStreamer, hls = hls, dash = true, video = videoAllowed,
        nativeVideoSurface = videoAllowed,
    )
    @Volatile private var closed = false
    @Volatile private var acceptingEvents = false
    @Volatile private var generation = 0L
    @Volatile private var videoEnabled = false
    @Volatile private var currentHeaders: Map<String, String> = emptyMap()
    @Volatile private var currentRawStream: KMByteStream? = null
    private var analyzer: KMGstreamerSpectrumAnalyzer? = null
    private var seekPending = false
    private val missingPlugins = LinkedHashSet<String>()
    private data class PendingBusEvent(
        val epoch: Long,
        val event: () -> Unit,
    )

    private val pendingEvents = Channel<PendingBusEvent>(Channel.UNLIMITED)
    private val bus = pipeline.bus
    private val samples = AppSink.NEW_SAMPLE { receiveFrame(it, false) }
    private val preroll = AppSink.NEW_PREROLL { receiveFrame(it, true) }
    private val sourceSetup = PlayBin.SOURCE_SETUP { _, source ->
        val raw = currentRawStream
        if (raw != null && source is AppSrc) {
            attachRawAppSrc(source, raw)
        } else {
            applyHttpHeaders(source, currentHeaders)
        }
    }
    private val deepElementAdded = Bin.DEEP_ELEMENT_ADDED { _, _, element ->
        if (currentRawStream == null) applyHttpHeaders(element, currentHeaders)
    }

    private var activeRawHolders = mutableListOf<RawAppSrcHolder>()
    private var mergedSession: MergedGStreamerSession? = null
    private var analyzerConfig: KMAudioAnalyzerConfig? = null

    private val activePipeline: Pipeline get() = mergedSession?.pipeline ?: pipeline
    private val activeSpectrum: Element? get() = mergedSession?.spectrum ?: spectrum

    init {
        sink.connect(samples)
        sink.connect(preroll)
        pipeline.connect(sourceSetup)
        pipeline.connect(deepElementAdded)
        attachBusHandler(bus, pipeline)
        scope.launch {
            for (pending in pendingEvents) {
                val (epoch, event) = pending
                synchronized(lock) {
                    if (!closed && acceptingEvents && epoch == generation) event()
                }
            }
        }
        scope.launch {
            while (isActive) {
                synchronized(lock) {
                    if (!closed && acceptingEvents) refreshProgress()
                }
                delay(100.milliseconds)
            }
        }
    }

    private fun attachBusHandler(targetBus: Bus, ownerPipeline: Pipeline) {
        // Capture the generation on the posting thread, before another source can be loaded.
        // Never change pipeline state here: this can be a GStreamer streaming thread.
        targetBus.setSyncHandler { message ->
            try {
                if (acceptingEvents && !closed) {
                    val epoch = generation
                    decodeMessage(message, ownerPipeline)?.let { pendingEvents.trySend(PendingBusEvent(epoch, it)) }
                }
            } finally {
                message.dispose()
            }
            BusSyncReply.DROP
        }
    }

    private fun decodeMessage(message: Message, ownerPipeline: Pipeline): (() -> Unit)? = when (message.type) {
        MessageType.ERROR -> {
            // Free the raw pointer: the bindings' GErrorStruct overload triggers
            // JNA's automatic structure read after g_error_free has freed it.
            val nativeError = PointerByReference()
            val nativeDebug = PointerByReference()
            GSTMESSAGE_API.gst_message_parse_error(message, nativeError, nativeDebug)
            val baseText = nativeError.value?.let { pointer ->
                try { GErrorStruct(pointer).getMessage() } finally { GLIB_API.g_error_free(pointer) }
            } ?: "GStreamer playback failed"
            val debugText = nativeDebug.value?.let { pointer ->
                try { pointer.getString(0) } finally { GLIB_API.g_free(pointer) }
            }
            val text = formatGStreamerErrorMessage(baseText, debugText)
            val error = KMPlayerError("gstreamer", text)
            ({
                if (mutableState.value.mediaStatus != KMMediaStatus.Error) {
                    mutableState.update {
                        it.copy(mediaStatus = KMMediaStatus.Error, isBuffering = false, playWhenReady = false, error = error)
                    }
                    mutableEvents.tryEmit(KMPlayerEvent.PlaybackError(error))
                }
            })
        }
        MessageType.EOS -> {
            {
                refreshProgress()
                mutableState.update { it.copy(mediaStatus = KMMediaStatus.Ended, playWhenReady = false, isBuffering = false) }
                mutableEvents.tryEmit(KMPlayerEvent.MediaEnded)
            }
        }
        MessageType.ASYNC_DONE -> ({ seekPending = false; ready() })
        MessageType.STATE_CHANGED -> {
            val changed = message as StateChangedMessage
            if (changed.source == ownerPipeline && changed.newState in setOf(State.PAUSED, State.PLAYING)) ({ ready() }) else null
        }
        MessageType.BUFFERING -> {
            val percent = (message as BufferingMessage).percent
            {
                val buffering = percent < 100
                mutableState.update { it.copy(isBuffering = buffering) }
                if (mutableState.value.playWhenReady && !mutableState.value.isLive) {
                    activePipeline.state = if (buffering) State.PAUSED else State.PLAYING
                }
            }
        }
        MessageType.TAG -> {
            val title = (message as TagMessage).tagList.use { tags ->
                if (tags.getValueCount("title") > 0) tags.getString("title", 0) else null
            }
            if (title == null) null else ({ mutableState.update { it.copy(title = title) } })
        }
        MessageType.ELEMENT -> {
            val structure = message.structure
            when (structure?.name) {
                "missing-plugin" -> {
                    recordMissingPlugin(structure)
                    null
                }
                "spectrum" -> {
                    val magnitudes = structure.getValues(Float::class.javaObjectType, "magnitude").toFloatArray()
                    val rate = activeSpectrum?.getStaticPad("sink")?.use { pad ->
                        pad.currentCaps?.use { it.getStructure(0).getInteger("rate") }
                    } ?: 0
                    { analyzer?.publish(rate, magnitudes) }
                }
                else -> null
            }
        }
        else -> null
    }

    private fun clearMissingPlugins() {
        synchronized(missingPlugins) { missingPlugins.clear() }
    }

    private fun recordMissingPlugin(structure: Structure) {
        val type = runCatching { structure.getString("type") }.getOrNull()?.takeIf { it.isNotBlank() } ?: "plugin"
        val name = runCatching { structure.getString("name") }.getOrNull()?.takeIf { it.isNotBlank() }
        val detail = formatMissingPluginDetail(structure)
        val entry = when {
            name != null && detail != null && !name.equals(detail, ignoreCase = true) -> "$type: $name ($detail)"
            name != null -> "$type: $name"
            detail != null -> "$type: $detail"
            else -> type
        }
        synchronized(missingPlugins) { missingPlugins += entry }
    }

    private fun formatMissingPluginDetail(structure: Structure): String? {
        val detailStr = runCatching { structure.getString("detail") }.getOrNull()?.takeIf { it.isNotBlank() }
        if (detailStr != null) return detailStr
        val rawValue = runCatching { structure.getValue("detail") }.getOrNull() ?: return null
        val caps = rawValue as? Caps ?: return rawValue.toString().takeIf { it.isNotBlank() }
        return runCatching {
            if (caps.isEmpty) return@runCatching null
            val cs = caps.getStructure(0)
            val mediaType = cs.name.takeIf { it.isNotBlank() } ?: return@runCatching caps.toString()
            val extras = buildList {
                if (cs.hasIntField("mpegversion")) add("mpegversion=${cs.getInteger("mpegversion")}")
                if (cs.hasIntField("layer")) add("layer=${cs.getInteger("layer")}")
            }
            if (extras.isEmpty()) mediaType else "$mediaType, ${extras.joinToString(", ")}"
        }.getOrElse { caps.toString().takeIf { s -> s.isNotBlank() } }
    }

    private fun formatGStreamerErrorMessage(base: String, debug: String?): String {
        val missing = synchronized(missingPlugins) { missingPlugins.toList() }
        if (missing.isNotEmpty()) {
            return "$base (missing: ${missing.joinToString("; ")})"
        }
        if (base.contains("missing", ignoreCase = true) && !debug.isNullOrBlank()) {
            val hint = debug.substringAfter(": ", debug).trim()
            if (hint.isNotEmpty()) return "$base ($hint)"
        }
        return base
    }

    private fun ready() {
        if (mutableState.value.mediaStatus == KMMediaStatus.Opening) {
            mutableState.update { it.copy(mediaStatus = KMMediaStatus.Ready, isBuffering = false, error = null) }
            mutableEvents.tryEmit(KMPlayerEvent.MediaLoaded)
        }
        refreshProgress()
    }

    override suspend fun load(source: KMMediaSource, playWhenReady: Boolean): KMResult<Unit> = action("gstreamer-load") {
        val previous = mutableState.value

        if (source.isMerged) {
            val audioSrc = requireNotNull(source.mergedAudio)
            val videoSrc = requireNotNull(source.mergedVideo)
            val session = buildMergedSession(audioSrc, videoSrc, previous)
                ?: return@action failure("gstreamer-merged", "Unable to build GStreamer merged audio+video pipeline")

            acceptingEvents = false
            generation++
            teardownMergedSession()
            pipeline.stop()
            closeRawHolders()
            lastReadyStatus = KMMediaStatus.Idle
            seekPending = false
            clearMissingPlugins()
            mutableFrames.value = null
            analyzer?.clear()

            mergedSession = session
            currentRawStream = null
            currentHeaders = emptyMap()
            acceptingEvents = true
            val stateResult = checkState(session.pipeline.setState(if (playWhenReady) State.PLAYING else State.PAUSED))
            if (stateResult is KMResult.Success) {
                mutableState.value = KMPlayerState(
                    mediaStatus = KMMediaStatus.Opening,
                    uri = source.uri,
                    playWhenReady = playWhenReady,
                    isBuffering = true,
                    volume = previous.volume,
                    muted = previous.muted,
                    speed = previous.speed,
                )
            } else if (stateResult is KMResult.Failure) {
                acceptingEvents = false
                generation++
                teardownMergedSession()
                mutableState.value = KMPlayerState(
                    mediaStatus = KMMediaStatus.Error,
                    uri = source.uri,
                    playWhenReady = false,
                    isBuffering = false,
                    volume = previous.volume,
                    muted = previous.muted,
                    speed = previous.speed,
                    error = stateResult.error,
                )
                mutableEvents.tryEmit(KMPlayerEvent.PlaybackError(stateResult.error))
            }
            return@action stateResult
        }

        val uri = if (source.isRaw) {
            null
        } else {
            runCatching { URI(source.uri).let { if (it.scheme == null) File(source.uri).toURI() else it } }
                .getOrElse { return@action failure("invalid-uri", "Invalid media URI: ${it.message}") }
        }

        acceptingEvents = false
        generation++
        teardownMergedSession()
        pipeline.stop()
        closeRawHolders()
        lastReadyStatus = KMMediaStatus.Idle
        seekPending = false
        clearMissingPlugins()
        mutableFrames.value = null
        analyzer?.clear()

        currentRawStream = source.rawStream
        currentHeaders = source.headers.toMap()
        if (source.isRaw) {
            pipeline.set("uri", "appsrc://")
        } else {
            pipeline.setURI(requireNotNull(uri))
        }
        acceptingEvents = true
        val stateResult = checkState(pipeline.setState(if (playWhenReady) State.PLAYING else State.PAUSED))
        if (stateResult is KMResult.Success) {
            mutableState.value = KMPlayerState(
                mediaStatus = KMMediaStatus.Opening,
                uri = source.uri,
                playWhenReady = playWhenReady,
                isBuffering = true,
                volume = previous.volume,
                muted = previous.muted,
                speed = previous.speed,
            )
        } else if (stateResult is KMResult.Failure) {
            acceptingEvents = false
            generation++
            pipeline.stop()
            closeRawHolders()
            mutableState.value = KMPlayerState(
                mediaStatus = KMMediaStatus.Error,
                uri = source.uri,
                playWhenReady = false,
                isBuffering = false,
                volume = previous.volume,
                muted = previous.muted,
                speed = previous.speed,
                error = stateResult.error,
            )
            mutableEvents.tryEmit(KMPlayerEvent.PlaybackError(stateResult.error))
        }
        stateResult
    }

    private fun buildMergedSession(
        audioSrc: KMMediaSource,
        videoSrc: KMMediaSource,
        previousState: KMPlayerState,
    ): MergedGStreamerSession? {
        val audioUri = if (audioSrc.isRaw) "appsrc://" else resolveGStreamerUriString(audioSrc.uri) ?: return null
        val videoUri = if (videoSrc.isRaw) "appsrc://" else resolveGStreamerUriString(videoSrc.uri) ?: return null

        val merged = Pipeline("kmplayer-merged")
        val mergedBus = merged.bus
        val retainedListeners = mutableListOf<Any>()
        val holders = mutableListOf<RawAppSrcHolder>()

        val audioDecode = URIDecodeBin("kmplayer-merged-audio-decode")
        val audioQueue = ElementFactory.make("queue", "kmplayer-merged-audio-queue") ?: return null
        val audioConvert = ElementFactory.make("audioconvert", "kmplayer-merged-audioconvert") ?: return null
        val audioResample = ElementFactory.make("audioresample", "kmplayer-merged-audioresample") ?: return null
        val mergedVolume = ElementFactory.make("volume", "kmplayer-merged-volume") ?: return null
        val audioSink = ElementFactory.make("autoaudiosink", "kmplayer-merged-audiosink") ?: return null
        val mergedSpectrum = if (ElementFactory.find("spectrum")?.use { true } == true) {
            ElementFactory.make("spectrum", "kmplayer-merged-spectrum")?.apply {
                set("threshold", -120)
                val activeConfig = analyzerConfig
                if (analyzer != null && activeConfig != null) {
                    set("bands", activeConfig.fftSize / 2)
                    set("interval", 1_000_000_000L / activeConfig.updateRateHz)
                    set("post-messages", true)
                } else {
                    set("post-messages", false)
                }
            }
        } else {
            null
        }

        mergedVolume.set("volume", previousState.volume / 100.0)
        mergedVolume.set("mute", previousState.muted)

        val audioChain = listOfNotNull(audioQueue, audioConvert, audioResample, mergedSpectrum, mergedVolume, audioSink)
        merged.add(audioDecode)
        audioChain.forEach(merged::add)
        for (i in 0 until audioChain.lastIndex) {
            if (!audioChain[i].link(audioChain[i + 1])) {
                merged.dispose()
                return null
            }
        }

        val audioPadListener = createPadLinkListener("audio/", audioQueue)
        val audioSourceSetup = URIDecodeBin.SOURCE_SETUP { _, src ->
            if (audioSrc.rawStream != null && src is AppSrc) {
                holders += attachRawAppSrc(src, audioSrc.rawStream)
            } else {
                applyHttpHeaders(src, audioSrc.headers)
            }
        }
        val audioDeep = Bin.DEEP_ELEMENT_ADDED { _, _, element ->
            if (audioSrc.rawStream == null) applyHttpHeaders(element, audioSrc.headers)
        }
        retainedListeners.addAll(listOf(audioPadListener, audioSourceSetup, audioDeep))
        audioDecode.connect(audioPadListener)
        audioDecode.connect(audioSourceSetup)
        audioDecode.connect(audioDeep)
        audioDecode.set("uri", audioUri)

        val mergedVideoSink = if (videoAllowed) {
            attachMergedVideoBranch(merged, videoSrc, videoUri, retainedListeners, holders)
        } else {
            null
        }

        attachBusHandler(mergedBus, merged)
        return MergedGStreamerSession(
            pipeline = merged,
            bus = mergedBus,
            volumeElement = mergedVolume,
            spectrum = mergedSpectrum,
            videoSink = mergedVideoSink,
            retainedListeners = retainedListeners,
            rawHolders = holders,
        )
    }

    private fun createPadLinkListener(prefix: String, targetQueue: Element): Element.PAD_ADDED =
        Element.PAD_ADDED { _, pad ->
            val caps = pad.currentCaps ?: pad.queryCaps(null)
            val name = caps?.use { if (it.size() > 0) it.getStructure(0).name else null }
            if (name == null || !name.startsWith(prefix)) return@PAD_ADDED
            val targetPad = targetQueue.getStaticPad("sink")
            if (targetPad != null && !targetPad.isLinked) {
                pad.link(targetPad)
            }
        }

    private fun attachMergedVideoBranch(
        merged: Pipeline,
        videoSrc: KMMediaSource,
        videoUri: String,
        retainedListeners: MutableList<Any>,
        holders: MutableList<RawAppSrcHolder>,
    ): AppSink? {
        val videoDecode = URIDecodeBin("kmplayer-merged-video-decode")
        val videoQueue = ElementFactory.make("queue", "kmplayer-merged-video-queue") ?: return null
        val videoConvert = ElementFactory.make("videoconvert", "kmplayer-merged-videoconvert") ?: return null
        val vSink = AppSink("kmplayer-merged-video").apply {
            Caps.fromString("video/x-raw,format=BGRA,pixel-aspect-ratio=1/1").use { caps = it }
            set("emit-signals", true)
            set("sync", true)
            set("max-buffers", 2)
            set("drop", true)
            set("enable-last-sample", false)
        }
        merged.addMany(videoDecode, videoQueue, videoConvert, vSink)
        if (!videoQueue.link(videoConvert) || !videoConvert.link(vSink)) return vSink
        vSink.connect(samples)
        vSink.connect(preroll)
        val videoPadListener = createPadLinkListener("video/", videoQueue)
        val videoSourceSetup = URIDecodeBin.SOURCE_SETUP { _, src ->
            if (videoSrc.rawStream != null && src is AppSrc) {
                holders += attachRawAppSrc(src, videoSrc.rawStream)
            } else {
                applyHttpHeaders(src, videoSrc.headers)
            }
        }
        val videoDeep = Bin.DEEP_ELEMENT_ADDED { _, _, element ->
            if (videoSrc.rawStream == null) applyHttpHeaders(element, videoSrc.headers)
        }
        retainedListeners.addAll(listOf(videoPadListener, videoSourceSetup, videoDeep))
        videoDecode.connect(videoPadListener)
        videoDecode.connect(videoSourceSetup)
        videoDecode.connect(videoDeep)
        videoDecode.set("uri", videoUri)
        return vSink
    }

    private fun resolveGStreamerUriString(rawUri: String): String? =
        runCatching { URI(rawUri).let { if (it.scheme == null) File(rawUri).toURI().toString() else it.toString() } }
            .getOrNull()

    private fun teardownMergedSession() {
        val existing = mergedSession ?: return
        mergedSession = null
        existing.pipeline.stop()
        existing.bus.clearSyncHandler()
        existing.videoSink?.let {
            runCatching { it.disconnect(samples) }
            runCatching { it.disconnect(preroll) }
        }
        existing.rawHolders.forEach(RawAppSrcHolder::close)
        existing.bus.dispose()
        existing.pipeline.dispose()
    }

    private fun attachRawAppSrc(appSrc: AppSrc, stream: KMByteStream): RawAppSrcHolder {
        val holder = RawAppSrcHolder(appSrc, stream)
        synchronized(activeRawHolders) {
            activeRawHolders += holder
        }
        return holder
    }

    private fun closeRawHolders() {
        val list = synchronized(activeRawHolders) {
            val copy = activeRawHolders.toList()
            activeRawHolders.clear()
            copy
        }
        list.forEach(RawAppSrcHolder::close)
    }

    private fun applyHttpHeaders(element: Element, headers: Map<String, String>) {
        val propertyNames = runCatching { element.listPropertyNames() }.getOrElse { return }
        val userAgent = headers.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value
        val cookie = headers.entries
            .filter { it.key.equals("Cookie", ignoreCase = true) }
            .joinToString("; ") { it.value }
            .ifEmpty { null }
        val hasCookiesProp = "cookies" in propertyNames
        if (hasCookiesProp) {
            if (cookie != null) {
                val cookieArray = StringArray(arrayOf(cookie), "UTF-8")
                GOBJECT_API.g_object_set(element, "cookies", cookieArray, null)
            } else {
                GOBJECT_API.g_object_set(element, "cookies", null, null)
            }
        }
        if ("user-agent" in propertyNames && userAgent != null) {
            element.set("user-agent", userAgent)
        }
        if ("extra-headers" in propertyNames) {
            val extra = headers.filterKeys {
                !it.equals("User-Agent", ignoreCase = true) && (!hasCookiesProp || !it.equals("Cookie", ignoreCase = true))
            }
            if (extra.isEmpty()) {
                GOBJECT_API.g_object_set(element, "extra-headers", null, null)
            } else {
                Structure("headers").use { structure ->
                    extra.forEach { (key, value) ->
                        GSTSTRUCTURE_API.gst_structure_set(structure, key, GType.STRING, value, null)
                    }
                    GOBJECT_API.g_object_set(element, "extra-headers", structure, null)
                }
            }
        }
    }

    override fun play(): KMResult<Unit> = action("gstreamer-play") {
        val current = mutableState.value
        if (current.uri == null) return@action failure("no-source", "Load a media source before playing")
        if (current.mediaStatus == KMMediaStatus.Ended) {
            val seek = seek(Duration.ZERO)
            if (seek is KMResult.Failure) return@action seek
            mutableState.update { it.copy(mediaStatus = KMMediaStatus.Ready) }
        } else if (current.mediaStatus in setOf(KMMediaStatus.Idle, KMMediaStatus.Error)) {
            generation++
            acceptingEvents = true
            lastReadyStatus = KMMediaStatus.Idle
            mutableState.update { it.copy(mediaStatus = KMMediaStatus.Opening, error = null) }
        }
        val result = checkState(activePipeline.play())
        if (result is KMResult.Success) mutableState.update { it.copy(playWhenReady = true) }
        result
    }

    override fun pause(): KMResult<Unit> = action("gstreamer-pause") {
        val result = checkState(activePipeline.pause())
        if (result is KMResult.Success) mutableState.update { it.copy(playWhenReady = false, isBuffering = false) }
        result
    }

    override fun stop(): KMResult<Unit> = action("gstreamer-stop") {
        acceptingEvents = false
        generation++
        val result = checkState(activePipeline.stop())
        clearMissingPlugins()
        analyzer?.clear()
        mutableFrames.value = null
        mutableState.update {
            it.copy(mediaStatus = KMMediaStatus.Idle, position = Duration.ZERO, playWhenReady = false, isBuffering = false)
        }
        result
    }

    override fun seekTo(position: Duration): KMResult<Unit> = action("gstreamer-seek") { seek(position) }

    private fun seek(position: Duration, speed: Double = mutableState.value.speed): KMResult<Unit> {
        val target = position.coerceAtLeast(Duration.ZERO)
        if (!activePipeline.seek(
                speed, Format.TIME, setOf(SeekFlags.FLUSH, SeekFlags.ACCURATE), SeekType.SET,
                target.inWholeNanoseconds, SeekType.NONE, -1L,
            )
        ) return failure("gstreamer-seek", "GStreamer rejected the seek or playback rate")
        seekPending = true
        analyzer?.clear()
        mutableState.update { it.copy(position = target, speed = speed) }
        return KMResult.Success(Unit)
    }

    override fun setVolume(volume: Double): KMResult<Unit> = action("gstreamer-volume") {
        if (!volume.isFinite() || volume !in 0.0..KM_PLAYER_MAX_VOLUME)
            return@action failure("invalid-volume", "volume must be between 0 and ${KM_PLAYER_MAX_VOLUME.toInt()}")
        mergedSession?.volumeElement?.set("volume", volume / 100.0) ?: run {
            pipeline.volume = volume / 100.0
        }
        mutableState.update { it.copy(volume = volume) }
        KMResult.Success(Unit)
    }

    override fun setMuted(muted: Boolean): KMResult<Unit> = action("gstreamer-mute") {
        (mergedSession?.volumeElement ?: pipeline).set("mute", muted)
        mutableState.update { it.copy(muted = muted) }
        KMResult.Success(Unit)
    }

    override fun setSpeed(speed: Double): KMResult<Unit> = action("gstreamer-speed") {
        if (!speed.isFinite() || speed <= 0) return@action failure("invalid-speed", "speed must be a positive finite value")
        if (mutableState.value.mediaStatus in setOf(KMMediaStatus.Idle, KMMediaStatus.Opening)) {
            mutableState.update { it.copy(speed = speed) }
            KMResult.Success(Unit)
        } else seek(activePipeline.queryPosition(TimeUnit.MILLISECONDS).coerceAtLeast(0).milliseconds, speed)
    }

    override fun setVideoEnabled(enabled: Boolean): KMResult<Unit> = action("gstreamer-video-mode") {
        if (enabled && !videoAllowed) return@action failure("video-disabled", "Video is disabled for this player")
        if (mergedSession == null) {
            val flags = pipeline.flags.toMutableSet()
            // A video-only source still needs a sink when its surface is detached.
            // Removing its only selected stream causes a not-linked pipeline error.
            val videoOnly = acceptingEvents && (pipeline.get("n-audio") as? Number)?.toInt() == 0 &&
                ((pipeline.get("n-video") as? Number)?.toInt() ?: 0) > 0
            if (enabled || videoOnly) flags.add(PlayFlags.VIDEO) else flags.remove(PlayFlags.VIDEO)
            flags.remove(PlayFlags.TEXT)
            pipeline.flags = flags
        }
        videoEnabled = enabled
        if (!enabled) mutableFrames.value = null
        KMResult.Success(Unit)
    }

    override fun createAudioAnalyzer(config: KMAudioAnalyzerConfig): KMResult<KMAudioAnalyzer> = synchronized(lock) {
        if (closed) return failure("released", "KMPlayer has been released")
        val filter = activeSpectrum ?: return failure("audio-analysis-unavailable", "GStreamer's spectrum plugin is not installed")
        if (analyzer != null) return failure("audio-analyzer-active", "Close the existing analyzer first")
        if (config.includeWaveform) return failure("audio-analysis-unavailable", "GStreamer's spectrum filter does not expose waveform samples")
        filter.set("bands", config.fftSize / 2)
        filter.set("interval", 1_000_000_000L / config.updateRateHz)
        val created = KMGstreamerSpectrumAnalyzer(config) {
            synchronized(lock) {
                if (!closed) {
                    spectrum?.set("post-messages", false)
                    mergedSession?.spectrum?.set("post-messages", false)
                }
                analyzer = null
                analyzerConfig = null
            }
        }
        analyzer = created
        analyzerConfig = config
        filter.set("post-messages", true)
        KMResult.Success(created)
    }

    private fun receiveFrame(sink: AppSink, preroll: Boolean): FlowReturn {
        val epoch = generation
        val sample = (if (preroll) sink.pullPreroll() else sink.pullSample()) ?: return FlowReturn.OK
        sample.use {
            if (closed || !acceptingEvents || !videoEnabled) return FlowReturn.OK
            val structure = sample.caps.getStructure(0)
            val width = structure.getInteger("width")
            val height = structure.getInteger("height")
            val buffer = sample.buffer ?: return FlowReturn.OK
            buffer.use {
                val bytes = buffer.map(false) ?: return FlowReturn.OK
                try {
                    val size = width.toLong() * height * 4
                    if (size <= 0 || size > Int.MAX_VALUE || bytes.remaining() < size) return FlowReturn.OK
                    val frame = KMVideoFrame(width, height, ByteArray(size.toInt()).also(bytes::get))
                    if (!closed && acceptingEvents && videoEnabled && epoch == generation) mutableFrames.value = frame
                } finally { buffer.unmap() }
            }
        }
        return FlowReturn.OK
    }

    private fun refreshProgress() {
        val current = mutableState.value
        if (current.mediaStatus !in setOf(KMMediaStatus.Ready, KMMediaStatus.Opening)) return
        val target = activePipeline
        val position = target.queryPosition(TimeUnit.MILLISECONDS)
        val duration = target.queryDuration(TimeUnit.MILLISECONDS)
        val seekable = SeekingQuery(Format.TIME).use { target.query(it) && it.isSeekable }
        val frame = if (videoEnabled) mutableFrames.value else null
        mutableState.update {
            it.copy(
                position = if (seekPending) it.position else position.coerceAtLeast(0).milliseconds,
                duration = duration.takeIf { value -> value > 0 }?.milliseconds,
                seekable = seekable,
                videoWidth = frame?.width,
                videoHeight = frame?.height,
                isLive = duration < 0 && current.mediaStatus == KMMediaStatus.Ready,
            )
        }
        if (current.mediaStatus == KMMediaStatus.Ready && current.speed != 1.0 && current.mediaStatus != lastReadyStatus) {
            seek(position.coerceAtLeast(0).milliseconds)
        }
        lastReadyStatus = current.mediaStatus
    }
    private var lastReadyStatus = KMMediaStatus.Idle

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            acceptingEvents = false
            generation++
            scope.cancel()
            pendingEvents.close()
            analyzer?.close()
            teardownMergedSession()
            pipeline.stop()
            closeRawHolders()
            bus.clearSyncHandler()
            pipeline.disconnect(sourceSetup)
            pipeline.disconnect(deepElementAdded)
            sink.disconnect(samples)
            sink.disconnect(preroll)
            bus.dispose()
            pipeline.dispose()
            sink.dispose()
            spectrum?.dispose()
            mutableFrames.value = null
            mutableState.update { it.copy(mediaStatus = KMMediaStatus.Released, playWhenReady = false, isBuffering = false) }
        }
    }

    private inline fun action(code: String, block: () -> KMResult<Unit>): KMResult<Unit> = synchronized(lock) {
        if (closed) return failure("released", "KMPlayer has been released")
        try { block() } catch (error: Exception) { failure(code, error.message ?: "GStreamer operation failed") }
    }

    private fun checkState(result: StateChangeReturn): KMResult<Unit> =
        if (result == StateChangeReturn.FAILURE) failure("gstreamer-state", "GStreamer rejected the state change") else KMResult.Success(Unit)

    private class MergedGStreamerSession(
        val pipeline: Pipeline,
        val bus: Bus,
        val volumeElement: Element,
        val spectrum: Element?,
        val videoSink: AppSink?,
        @Suppress("unused") val retainedListeners: List<Any>,
        val rawHolders: List<RawAppSrcHolder>,
    )
}

private class RawAppSrcHolder(
    private val appSrc: AppSrc,
    stream: KMByteStream,
) : AutoCloseable {
    private val ioLock = Any()
    @Volatile private var closed = false
    private var reader: KMByteReader? = null
    private var currentOffset: Long = 0L

    private val needData = AppSrc.NEED_DATA { src, requestedSize ->
        synchronized(ioLock) {
            if (closed) return@NEED_DATA
            try {
                val active = reader ?: runBlocking { stream.open(offset = currentOffset, length = null) }.also { reader = it }
                val readSize = if (requestedSize > 0) requestedSize.coerceIn(4096, 64 * 1024) else 32 * 1024
                val chunk = runBlocking { active.read(readSize) }
                if (chunk == null) {
                    src.endOfStream()
                } else if (chunk.isNotEmpty()) {
                    val buf = Buffer(chunk.size)
                    val mapped = buf.map(true)
                    if (mapped != null) {
                        mapped.put(chunk)
                        buf.unmap()
                    }
                    buf.offset = currentOffset
                    currentOffset += chunk.size.toLong()
                    buf.offsetEnd = currentOffset
                    src.pushBuffer(buf)
                }
            } catch (_: Throwable) {
                runCatching { src.endOfStream() }
            }
        }
    }

    private val seekData = AppSrc.SEEK_DATA { _, offset ->
        synchronized(ioLock) {
            if (closed || !stream.seekable || offset < 0L) return@SEEK_DATA false
            val total = stream.contentLength
            if (total != null && offset > total) return@SEEK_DATA false
            try {
                val old = reader
                reader = null
                if (old != null) runBlocking { runCatching { old.close() } }
                reader = runBlocking { stream.open(offset = offset, length = null) }
                currentOffset = offset
                true
            } catch (_: Throwable) {
                false
            }
        }
    }

    init {
        appSrc.set("format", Format.BYTES)
        appSrc.size = stream.contentLength ?: -1L
        appSrc.streamType = when {
            stream.seekable && stream.contentLength != null -> AppSrc.StreamType.RANDOM_ACCESS
            stream.seekable -> AppSrc.StreamType.SEEKABLE
            else -> AppSrc.StreamType.STREAM
        }
        appSrc.connect(needData)
        if (stream.seekable) appSrc.connect(seekData)
    }

    override fun close() {
        synchronized(ioLock) {
            if (closed) return
            closed = true
            runCatching { appSrc.disconnect(needData) }
            runCatching { appSrc.disconnect(seekData) }
            val old = reader
            reader = null
            if (old != null) runBlocking { runCatching { old.close() } }
        }
    }
}

private val gstInitLock = Any()
private var gstInitialized = false

internal fun createGStreamerKMPlayerBackend(config: KMPlayerConfig): KMResult<KMPlayerBackend> {
    var pipeline: PlayBin? = null
    var sink: AppSink? = null
    var spectrum: Element? = null
    fun cleanup() {
        runCatching { pipeline?.stop() }
        runCatching { pipeline?.dispose() }
        runCatching { sink?.dispose() }
        runCatching { spectrum?.dispose() }
    }
    try {
        synchronized(gstInitLock) {
            if (!gstInitialized) {
                Gst.init(Version.of(1, 10), "KMPlayer")
                gstInitialized = true
            }
        }
        fun available(name: String): Boolean = ElementFactory.find(name)?.use { true } ?: false
        val hls = (available("hlsdemux2") || available("hlsdemux")) &&
            (available("souphttpsrc") || available("curlhttpsrc"))
        if (config.requireHls && !hls) return failure("hls-unavailable", "Install GStreamer HLS and HTTP source plugins, or set requireHls = false")
        pipeline = PlayBin("kmplayer")
        sink = AppSink("kmplayer-video").apply {
            Caps.fromString("video/x-raw,format=BGRA,pixel-aspect-ratio=1/1").use { caps = it }
            set("emit-signals", true)
            set("sync", true)
            set("max-buffers", 2)
            set("drop", true)
            set("enable-last-sample", false)
        }
        pipeline.setVideoSink(sink)
        if (available("spectrum")) {
            spectrum = ElementFactory.make("spectrum", "kmplayer-spectrum").apply {
                set("post-messages", false)
                set("threshold", -120)
            }
            pipeline.set("audio-filter", spectrum)
        }
        val backend = JvmGStreamerKMPlayerBackend(pipeline, sink, spectrum, hls, config.audioOnly != true)
        backend.setVideoEnabled(config.audioOnly == false)
        return KMResult.Success(backend)
    } catch (error: LinkageError) {
        cleanup()
        return failure("gstreamer-unavailable", "Install GStreamer and make its native libraries available to the JVM: ${error.message}")
    } catch (error: Exception) {
        cleanup()
        return failure("gstreamer-init", error.message ?: "Unable to initialize GStreamer")
    }
}

private fun failure(code: String, message: String): KMResult.Failure = KMResult.Failure(KMPlayerError(code, message))
