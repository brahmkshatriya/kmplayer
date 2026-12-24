package dev.brahmkshatriya.kmplayer.internal

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import dev.brahmkshatriya.kmplayer.KMAudioStreamInfo
import dev.brahmkshatriya.kmplayer.KMMediaSource
import java.io.File
import kotlin.math.roundToLong

private const val MIN_MEASURED_SEGMENT_DURATION_MS = 100L
private const val MAX_MEASURED_SEGMENT_DURATION_MS = 600_000L
private const val MIN_SEGMENT_TOTAL_DURATION_MS = 1_000L
private const val MIN_THROUGHPUT_BYTES = 8_192L
private const val MIN_THROUGHPUT_DURATION_MS = 20L
private const val BANDWIDTH_EWMA_ALPHA = 0.35

@OptIn(UnstableApi::class)
internal class AndroidAudioStreamTracker(
    private val appContext: Context,
    private val player: ExoPlayer,
    private val onAudioInfoChanged: (KMAudioStreamInfo?) -> Unit,
    private val onBandwidthChanged: (Long) -> Unit,
) : AnalyticsListener {
    private var currentUri: String? = null
    private var currentSourceMimeType: String? = null
    private var currentSourceIsRemote: Boolean = false
    private var knownTotalBytes: Long? = null
    private var measuredSegmentBytes: Long = 0L
    private var measuredSegmentDurationMs: Long = 0L
    private var lastSinkPcmEncoding: Int = Format.NO_VALUE
    private var lastAudioFormat: Format? = null
    private var lastSelectedTrackFormat: Format? = null
    private var lastPublishedAudioInfo: KMAudioStreamInfo? = null
    private var smoothedBandwidthBps: Long? = null

    fun onSourceLoaded(source: KMMediaSource) {
        val audioSource = if (source.isMerged) source.mergedAudio else source
        val uri = audioSource?.uri ?: source.uri
        currentUri = uri
        currentSourceMimeType = (audioSource?.mimeType ?: source.mimeType)?.takeUnless(::isManifestMimeType)
        currentSourceIsRemote = isRemoteHttpUri(uri) && audioSource?.rawStream == null
        knownTotalBytes = audioSource?.rawStream?.contentLength?.takeIf { it > 0L }
            ?: resolveLocalFileLength(uri)
        measuredSegmentBytes = 0L
        measuredSegmentDurationMs = 0L
        lastSinkPcmEncoding = Format.NO_VALUE
        lastAudioFormat = null
        lastSelectedTrackFormat = null
        publishAudioInfo(null)
    }

    fun onStopped() {
        currentUri = null
        currentSourceMimeType = null
        currentSourceIsRemote = false
        knownTotalBytes = null
        measuredSegmentBytes = 0L
        measuredSegmentDurationMs = 0L
        lastSinkPcmEncoding = Format.NO_VALUE
        lastAudioFormat = null
        lastSelectedTrackFormat = null
        publishAudioInfo(null)
    }

    fun onSinkPcmEncodingConfigured(pcmEncoding: Int) {
        if (pcmEncoding == Format.NO_VALUE || pcmEncoding == lastSinkPcmEncoding) return
        lastSinkPcmEncoding = pcmEncoding
        refreshAudioInfo()
    }

    fun refreshAudioInfo() {
        val decoderFormat = player.audioFormat ?: lastAudioFormat
        val trackFormat = findSelectedAudioTrackFormat(player.currentTracks) ?: lastSelectedTrackFormat
        if (decoderFormat != null) lastAudioFormat = decoderFormat
        if (trackFormat != null) lastSelectedTrackFormat = trackFormat

        val rawMime = pickNonManifestMime(
            trackFormat?.sampleMimeType,
            decoderFormat?.sampleMimeType,
            currentSourceMimeType,
        )
        val rawCodecs = trackFormat?.codecs ?: decoderFormat?.codecs
        val isAiffSource = currentSourceMimeType.equals("audio/aiff", ignoreCase = true) ||
            currentSourceMimeType.equals("audio/x-aiff", ignoreCase = true) ||
            isAiffUri(currentUri)
        val codec = if (rawMime.equals(MimeTypes.AUDIO_RAW, ignoreCase = true) && isAiffSource) {
            "AIFF"
        } else {
            normalizeAudioCodecName(rawMime, rawCodecs, currentUri)
        }
        val sampleRate = validSampleRateOrNull(decoderFormat?.sampleRate)
            ?: validSampleRateOrNull(trackFormat?.sampleRate)
        val channels = positiveOrNull(decoderFormat?.channelCount)
            ?: positiveOrNull(trackFormat?.channelCount)
        val lossless = isLosslessAudioCodec(codec, rawMime)
        val bitDepth = if (lossless) {
            extractLosslessBitDepth(trackFormat, decoderFormat, lastSinkPcmEncoding)
        } else {
            null
        }
        val durationMs = player.duration.takeIf { it != C.TIME_UNSET && it > 0L }
        val resolvedBitrate = resolveBitrate(
            rawMime = rawMime,
            trackFormat = trackFormat,
            decoderFormat = decoderFormat,
            sampleRate = sampleRate,
            channels = channels,
            bitDepth = bitDepth,
            durationMs = durationMs,
        )
        val bitrateBps = resolvedBitrate.bitrateBps
        val estimated = resolvedBitrate.estimated

        if (bitrateBps == null && sampleRate == null && bitDepth == null && codec == null && rawMime == null) {
            return
        }
        publishAudioInfo(
            KMAudioStreamInfo(
                bitrateBps = bitrateBps,
                bitrateEstimated = estimated,
                sampleRateHz = sampleRate,
                bitDepth = bitDepth,
                channelCount = channels,
                codec = codec,
                mimeType = rawMime,
            ),
        )
    }

    override fun onAudioInputFormatChanged(
        eventTime: AnalyticsListener.EventTime,
        format: Format,
        decoderReuseEvaluation: DecoderReuseEvaluation?,
    ) {
        lastAudioFormat = format
        refreshAudioInfo()
    }

    override fun onTracksChanged(
        eventTime: AnalyticsListener.EventTime,
        tracks: Tracks,
    ) {
        lastSelectedTrackFormat = findSelectedAudioTrackFormat(tracks)
        refreshAudioInfo()
    }

    override fun onLoadCompleted(
        eventTime: AnalyticsListener.EventTime,
        loadEventInfo: LoadEventInfo,
        mediaLoadData: MediaLoadData,
    ) {
        val loadedUri = loadEventInfo.uri.toString()
        if (currentSourceIsRemote && !isLocalFileUri(loadedUri) &&
            loadEventInfo.bytesLoaded >= MIN_THROUGHPUT_BYTES &&
            loadEventInfo.loadDurationMs >= MIN_THROUGHPUT_DURATION_MS
        ) {
            val sampleBps = (loadEventInfo.bytesLoaded * 8_000L) / loadEventInfo.loadDurationMs
            recordBandwidthSample(sampleBps)
        }

        if (mediaLoadData.dataType != C.DATA_TYPE_MEDIA) return
        val isAudioOrUnknown = mediaLoadData.trackType == C.TRACK_TYPE_AUDIO ||
            mediaLoadData.trackType == C.TRACK_TYPE_DEFAULT ||
            mediaLoadData.trackType == C.TRACK_TYPE_UNKNOWN
        if (!isAudioOrUnknown) return

        mediaLoadData.trackFormat?.let { trackFormat ->
            if (MimeTypes.isAudio(trackFormat.sampleMimeType)) {
                lastSelectedTrackFormat = trackFormat
            }
        }

        val startMs = mediaLoadData.mediaStartTimeMs
        val endMs = mediaLoadData.mediaEndTimeMs
        val segDurationMs = if (startMs != C.TIME_UNSET && endMs != C.TIME_UNSET) {
            endMs - startMs
        } else {
            0L
        }
        if (segDurationMs in MIN_MEASURED_SEGMENT_DURATION_MS..MAX_MEASURED_SEGMENT_DURATION_MS &&
            loadEventInfo.bytesLoaded > 0L
        ) {
            measuredSegmentBytes += loadEventInfo.bytesLoaded
            measuredSegmentDurationMs += segDurationMs
            refreshAudioInfo()
            return
        }

        if (knownTotalBytes == null) {
            val totalFromHeaders = parseTotalBytesFromHeaders(loadEventInfo.responseHeaders)
            if (totalFromHeaders != null && totalFromHeaders > 0L) {
                knownTotalBytes = totalFromHeaders
                refreshAudioInfo()
            }
        }
    }

    override fun onBandwidthEstimate(
        eventTime: AnalyticsListener.EventTime,
        totalLoadTimeMs: Int,
        totalBytesLoaded: Long,
        bitrateEstimate: Long,
    ) {
        if (!currentSourceIsRemote || bitrateEstimate <= 0L) return
        recordBandwidthSample(bitrateEstimate)
    }

    private fun recordBandwidthSample(sampleBps: Long) {
        if (sampleBps <= 0L) return
        val previous = smoothedBandwidthBps
        val next = if (previous == null) {
            sampleBps
        } else {
            (previous * (1.0 - BANDWIDTH_EWMA_ALPHA) + sampleBps * BANDWIDTH_EWMA_ALPHA).roundToLong()
        }
        smoothedBandwidthBps = next
        onBandwidthChanged(next)
    }

    private fun publishAudioInfo(info: KMAudioStreamInfo?) {
        if (info == lastPublishedAudioInfo) return
        lastPublishedAudioInfo = info
        onAudioInfoChanged(info)
    }

    private fun resolveBitrate(
        rawMime: String?,
        trackFormat: Format?,
        decoderFormat: Format?,
        sampleRate: Int?,
        channels: Int?,
        bitDepth: Int?,
        durationMs: Long?,
    ): KMResolvedBitrate {
        if (rawMime.equals(MimeTypes.AUDIO_RAW, ignoreCase = true) &&
            sampleRate != null && channels != null && bitDepth != null
        ) {
            val pcmBps = sampleRate.toLong() * channels.toLong() * bitDepth.toLong()
            if (pcmBps in 8_000L..100_000_000L) return KMResolvedBitrate(pcmBps.toInt(), estimated = false)
        }
        val exactBitrate = positiveOrNull(trackFormat?.averageBitrate)
            ?: positiveOrNull(decoderFormat?.averageBitrate)
            ?: positiveOrNull(trackFormat?.bitrate)
            ?: positiveOrNull(decoderFormat?.bitrate)
            ?: positiveOrNull(trackFormat?.peakBitrate)
            ?: positiveOrNull(decoderFormat?.peakBitrate)
        if (exactBitrate != null) return KMResolvedBitrate(exactBitrate, estimated = false)

        if (measuredSegmentBytes > 0L && measuredSegmentDurationMs >= MIN_SEGMENT_TOTAL_DURATION_MS) {
            val measured = estimateBitrateFromSizeBps(measuredSegmentBytes, measuredSegmentDurationMs)
            if (measured != null) return KMResolvedBitrate(measured, estimated = true)
        }
        val fromSize = estimateBitrateFromSizeBps(knownTotalBytes, durationMs)
        if (fromSize != null) return KMResolvedBitrate(fromSize, estimated = true)
        return KMResolvedBitrate(null, estimated = false)
    }

    private fun resolveLocalFileLength(uriString: String): Long? = try {
        when {
            uriString.startsWith("file://", ignoreCase = true) -> {
                val path = Uri.parse(uriString).path
                if (!path.isNullOrBlank()) File(path).takeIf(File::isFile)?.length()?.takeIf { it > 0L } else null
            }
            uriString.startsWith("content://", ignoreCase = true) -> {
                appContext.contentResolver.openAssetFileDescriptor(Uri.parse(uriString), "r")?.use { afd ->
                    afd.length.takeIf { it > 0L }
                }
            }
            else -> null
        }
    } catch (_: Throwable) {
        null
    }
}

@OptIn(UnstableApi::class)
internal fun findSelectedAudioTrackFormat(tracks: Tracks): Format? {
    var fallback: Format? = null
    for (group in tracks.groups) {
        if (group.type != C.TRACK_TYPE_AUDIO) continue
        for (i in 0 until group.length) {
            if (group.isTrackSelected(i)) return group.getTrackFormat(i)
            if (fallback == null) fallback = group.getTrackFormat(i)
        }
    }
    return fallback
}

@OptIn(UnstableApi::class)
internal fun extractLosslessBitDepth(
    trackFormat: Format?,
    decoderFormat: Format?,
    sinkPcmEncoding: Int,
): Int? {
    parseLosslessInitDataBitDepth(trackFormat)?.let { return it }
    parseLosslessInitDataBitDepth(decoderFormat)?.let { return it }
    pcmEncodingToBitDepth(decoderFormat?.pcmEncoding ?: Format.NO_VALUE)?.let { return it }
    pcmEncodingToBitDepth(trackFormat?.pcmEncoding ?: Format.NO_VALUE)?.let { return it }
    return pcmEncodingToBitDepth(sinkPcmEncoding)
}

@OptIn(UnstableApi::class)
private fun parseLosslessInitDataBitDepth(format: Format?): Int? {
    if (format == null || format.initializationData.isEmpty()) return null
    val mime = format.sampleMimeType?.lowercase().orEmpty()
    val data = format.initializationData.firstOrNull() ?: return null
    return when {
        mime == MimeTypes.AUDIO_FLAC || format.codecs?.contains("flac", ignoreCase = true) == true -> {
            parseFlacStreamInfoBitDepth(data)
        }
        mime == MimeTypes.AUDIO_ALAC || format.codecs?.contains("alac", ignoreCase = true) == true -> {
            parseAlacConfigBitDepth(data)
        }
        else -> null
    }
}

private fun parseFlacStreamInfoBitDepth(data: ByteArray): Int? {
    val offset = when {
        data.size >= 42 &&
            data[0] == 'f'.code.toByte() &&
            data[1] == 'L'.code.toByte() &&
            data[2] == 'a'.code.toByte() &&
            data[3] == 'C'.code.toByte() -> 8
        data.size >= 38 && (data[0].toInt() and 0x7F) == 0 -> 4
        data.size >= 34 -> 0
        else -> return null
    }
    if (offset + 14 > data.size) return null
    val b12 = data[offset + 12].toInt() and 0xFF
    val b13 = data[offset + 13].toInt() and 0xFF
    val bits = (((b12 and 0x01) shl 4) or ((b13 and 0xF0) ushr 4)) + 1
    return bits.takeIf { it in 4..32 }
}

private fun parseAlacConfigBitDepth(data: ByteArray): Int? {
    val offset = when {
        data.size >= 36 &&
            data[4] == 'a'.code.toByte() &&
            data[5] == 'l'.code.toByte() &&
            data[6] == 'a'.code.toByte() &&
            data[7] == 'c'.code.toByte() -> 12
        data.size >= 28 -> 4
        data.size >= 24 -> 0
        else -> return null
    }
    if (offset + 6 > data.size) return null
    val bits = data[offset + 5].toInt() and 0xFF
    return bits.takeIf { it == 8 || it == 16 || it == 20 || it == 24 || it == 32 }
}

@OptIn(UnstableApi::class)
private fun pcmEncodingToBitDepth(encoding: Int): Int? = when (encoding) {
    C.ENCODING_PCM_8BIT -> 8
    C.ENCODING_PCM_16BIT, C.ENCODING_PCM_16BIT_BIG_ENDIAN -> 16
    C.ENCODING_PCM_24BIT, C.ENCODING_PCM_24BIT_BIG_ENDIAN -> 24
    C.ENCODING_PCM_32BIT, C.ENCODING_PCM_32BIT_BIG_ENDIAN, C.ENCODING_PCM_FLOAT -> 32
    else -> null
}

internal fun parseTotalBytesFromHeaders(headers: Map<String, List<String>>): Long? {
    for ((key, values) in headers) {
        if (key.equals("Content-Range", ignoreCase = true)) {
            val total = values.firstOrNull()?.substringAfter('/', "")?.trim()?.toLongOrNull()
            if (total != null && total > 0L) return total
        }
    }
    for ((key, values) in headers) {
        if (key.equals("Content-Length", ignoreCase = true)) {
            val length = values.firstOrNull()?.trim()?.toLongOrNull()
            if (length != null && length > 0L) return length
        }
    }
    return null
}

internal fun pickNonManifestMime(vararg candidates: String?): String? =
    candidates.firstOrNull { !it.isNullOrBlank() && !isManifestMimeType(it) }

internal fun positiveOrNull(value: Int?): Int? = value?.takeIf { it > 0 }

internal fun validSampleRateOrNull(value: Int?): Int? = value?.takeIf { it >= 1_000 }

internal fun isRemoteHttpUri(uri: String): Boolean =
    uri.startsWith("http://", ignoreCase = true) || uri.startsWith("https://", ignoreCase = true)

internal fun isLocalFileUri(uri: String?): Boolean =
    uri != null && (
        uri.startsWith("file://", ignoreCase = true) ||
            uri.startsWith("content://", ignoreCase = true)
        )

internal fun isAiffUri(uri: String?): Boolean {
    if (uri.isNullOrBlank()) return false
    val ext = uri.substringBefore('?')
        .substringBefore('#')
        .substringAfterLast('/')
        .substringAfterLast('.', "")
        .lowercase()
    return ext == "aif" || ext == "aiff" || ext == "aifc"
}
