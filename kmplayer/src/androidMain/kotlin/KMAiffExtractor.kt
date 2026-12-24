package dev.brahmkshatriya.kmplayer.internal

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.ParserException
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.TrackOutput
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Pure-Kotlin Media3 [Extractor] for AIFF and uncompressed AIFC (`NONE`, `twos`, `sowt`, `fl32`,
 * `raw `) audio files.
 */
@OptIn(UnstableApi::class)
internal class KMAiffExtractor : Extractor {
    private var output: ExtractorOutput? = null
    private var trackOutput: TrackOutput? = null
    private var headerParsed = false

    private var channels = 0
    private var sampleRate = 0
    private var sampleFrames = 0L
    private var bytesPerSample = 0
    private var blockAlign = 0
    private var pcmEncoding = Format.NO_VALUE
    private var swapFloatEndian = false
    private var convertUnsigned8 = false

    private var dataStartOffset = -1L
    private var dataEndOffset = -1L
    private var currentDataOffset = 0L
    private var scratchBuffer = ByteArray(READ_CHUNK_BYTES)
    private val parsableScratch = ParsableByteArray()

    override fun sniff(input: ExtractorInput): Boolean {
        val header = ByteArray(12)
        if (!input.peekFully(header, 0, 12, /* allowEndOfInput = */ true)) return false
        return matchesFourCc(header, 0, "FORM") &&
            (matchesFourCc(header, 8, "AIFF") || matchesFourCc(header, 8, "AIFC"))
    }

    override fun init(output: ExtractorOutput) {
        this.output = output
        this.trackOutput = output.track(0, C.TRACK_TYPE_AUDIO)
    }

    override fun seek(position: Long, timeUs: Long) {
        if (!headerParsed || blockAlign <= 0 || dataStartOffset < 0L) return
        val byteOffset = if (position == 0L) {
            0L
        } else {
            val raw = (position - dataStartOffset).coerceIn(0L, dataEndOffset - dataStartOffset)
            (raw / blockAlign) * blockAlign
        }
        currentDataOffset = byteOffset
    }

    override fun release() = Unit

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        if (!headerParsed) {
            val status = parseHeaders(input, seekPosition)
            if (status != Extractor.RESULT_CONTINUE) return status
        }
        return readAudioData(input, seekPosition)
    }

    private fun parseHeaders(input: ExtractorInput, seekPosition: PositionHolder): Int {
        val formHeader = ByteArray(12)
        if (!input.readFully(formHeader, 0, 12, /* allowEndOfInput = */ true)) {
            return Extractor.RESULT_END_OF_INPUT
        }
        val isAifc = matchesFourCc(formHeader, 8, "AIFC")
        if (!matchesFourCc(formHeader, 0, "FORM") || (!isAifc && !matchesFourCc(formHeader, 8, "AIFF"))) {
            throw ParserException.createForMalformedContainer("Not a valid AIFF/AIFC container", null)
        }

        val formEnd = computeFormEnd(formHeader, input.length)
        var comm: AiffComm? = null
        var ssndDataStart = -1L
        var ssndDataSize = -1L

        val chunkHeader = ByteArray(8)
        while (input.position + 8L <= formEnd) {
            if (!input.readFully(chunkHeader, 0, 8, /* allowEndOfInput = */ true)) break
            val chunkId = asciiFourCc(chunkHeader, 0)
            val chunkSize = readU32BE(chunkHeader, 4)
            val chunkStart = input.position
            val paddedSize = chunkSize + (chunkSize and 1L)

            when (chunkId) {
                "COMM" -> {
                    val toRead = chunkSize.coerceAtMost(64L).toInt()
                    val commBytes = ByteArray(toRead)
                    input.readFully(commBytes, 0, toRead)
                    comm = parseCommChunk(commBytes, isAifc)
                    val remaining = paddedSize - toRead
                    if (remaining > 0L) input.skipFully(remaining.toInt())
                }
                "SSND" -> {
                    if (chunkSize < 8L) {
                        throw ParserException.createForMalformedContainer("Truncated AIFF SSND chunk", null)
                    }
                    val ssndHead = ByteArray(8)
                    input.readFully(ssndHead, 0, 8)
                    val soundOffset = readU32BE(ssndHead, 0)
                    ssndDataStart = chunkStart + 8L + soundOffset
                    ssndDataSize = (chunkSize - 8L - soundOffset).coerceAtLeast(0L)
                    if (comm != null) break
                    val remaining = paddedSize - 8L
                    if (remaining > 0L) skipLong(input, remaining)
                }
                else -> {
                    if (chunkStart + paddedSize > formEnd) break
                    skipLong(input, paddedSize)
                }
            }
        }

        val parsedComm = comm
            ?: throw ParserException.createForMalformedContainer("Missing AIFF COMM chunk", null)
        if (ssndDataStart < 0L) {
            throw ParserException.createForMalformedContainer("Missing AIFF SSND chunk", null)
        }

        applyCommAndEmitTrack(parsedComm, ssndDataStart, ssndDataSize, input.length)
        if (input.position != dataStartOffset) {
            seekPosition.position = dataStartOffset
            return Extractor.RESULT_SEEK
        }
        return Extractor.RESULT_CONTINUE
    }

    private fun applyCommAndEmitTrack(
        comm: AiffComm,
        ssndStart: Long,
        ssndSize: Long,
        inputLength: Long,
    ) {
        channels = comm.channels
        sampleRate = comm.sampleRate
        bytesPerSample = comm.bytesPerSample
        blockAlign = channels * bytesPerSample
        pcmEncoding = comm.pcmEncoding
        swapFloatEndian = comm.swapFloatEndian
        convertUnsigned8 = comm.convertUnsigned8

        val totalFrames = if (comm.sampleFrames > 0L) {
            comm.sampleFrames
        } else {
            ssndSize / blockAlign.toLong()
        }
        sampleFrames = totalFrames
        val frameDataBytes = totalFrames * blockAlign.toLong()
        val boundedSize = when {
            frameDataBytes > 0L && ssndSize > 0L -> minOf(frameDataBytes, ssndSize)
            ssndSize > 0L -> ssndSize
            else -> frameDataBytes
        }
        dataStartOffset = ssndStart
        val maxEnd = if (inputLength != C.LENGTH_UNSET.toLong()) inputLength else Long.MAX_VALUE
        dataEndOffset = minOf(ssndStart + boundedSize, maxEnd)
        currentDataOffset = 0L

        val bitrate = (sampleRate.toLong() * channels.toLong() * (bytesPerSample * 8L))
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
        val format = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_RAW)
            .setAverageBitrate(bitrate)
            .setPeakBitrate(bitrate)
            .setMaxInputSize(READ_CHUNK_BYTES)
            .setChannelCount(channels)
            .setSampleRate(sampleRate)
            .setPcmEncoding(pcmEncoding)
            .build()

        val track = checkNotNull(trackOutput)
        val out = checkNotNull(output)
        track.format(format)
        out.endTracks()
        out.seekMap(AiffSeekMap(dataStartOffset, dataEndOffset - dataStartOffset, sampleRate, blockAlign))
        headerParsed = true
    }

    private fun readAudioData(input: ExtractorInput, seekPosition: PositionHolder): Int {
        val targetPos = dataStartOffset + currentDataOffset
        if (targetPos >= dataEndOffset) return Extractor.RESULT_END_OF_INPUT
        if (input.position != targetPos) {
            seekPosition.position = targetPos
            return Extractor.RESULT_SEEK
        }

        val remaining = dataEndOffset - targetPos
        val maxAlignedChunk = ((READ_CHUNK_BYTES / blockAlign).coerceAtLeast(1) * blockAlign).toLong()
        val toRead = minOf(remaining, maxAlignedChunk).toInt()
        val alignedToRead = (toRead / blockAlign) * blockAlign
        if (alignedToRead <= 0) return Extractor.RESULT_END_OF_INPUT

        if (scratchBuffer.size < alignedToRead) {
            scratchBuffer = ByteArray(alignedToRead)
        }
        val bytesRead = input.read(scratchBuffer, 0, alignedToRead)
        if (bytesRead == C.RESULT_END_OF_INPUT) return Extractor.RESULT_END_OF_INPUT
        val validBytes = (bytesRead / blockAlign) * blockAlign
        if (validBytes <= 0) return Extractor.RESULT_CONTINUE

        if (swapFloatEndian) {
            swapFloat32InPlace(scratchBuffer, validBytes)
        } else if (convertUnsigned8) {
            signed8ToUnsigned8InPlace(scratchBuffer, validBytes)
        }

        val frameIndex = currentDataOffset / blockAlign.toLong()
        val timeUs = (frameIndex * 1_000_000L) / sampleRate.toLong()
        val track = checkNotNull(trackOutput)
        parsableScratch.reset(scratchBuffer, validBytes)
        track.sampleData(parsableScratch, validBytes)
        track.sampleMetadata(timeUs, C.BUFFER_FLAG_KEY_FRAME, validBytes, 0, null)
        currentDataOffset += validBytes.toLong()
        return Extractor.RESULT_CONTINUE
    }

    private fun computeFormEnd(formHeader: ByteArray, inputLength: Long): Long {
        val formSize = readU32BE(formHeader, 4)
        val declaredEnd = 8L + formSize
        return if (inputLength != C.LENGTH_UNSET.toLong()) minOf(declaredEnd, inputLength) else declaredEnd
    }

    private fun skipLong(input: ExtractorInput, bytes: Long) {
        var remaining = bytes
        while (remaining > 0L) {
            val step = minOf(remaining, Int.MAX_VALUE.toLong()).toInt()
            input.skipFully(step)
            remaining -= step.toLong()
        }
    }

    companion object {
        private const val READ_CHUNK_BYTES = 32 * 1024
    }
}

internal class AiffComm(
    val channels: Int,
    val sampleFrames: Long,
    val sampleRate: Int,
    val bytesPerSample: Int,
    val pcmEncoding: Int,
    val swapFloatEndian: Boolean,
    val convertUnsigned8: Boolean,
)

@OptIn(UnstableApi::class)
private class AiffSeekMap(
    private val dataStart: Long,
    private val dataLength: Long,
    private val sampleRate: Int,
    private val blockAlign: Int,
) : SeekMap {
    private val totalFrames = if (blockAlign > 0) dataLength / blockAlign.toLong() else 0L
    private val durationUs = if (sampleRate > 0) (totalFrames * 1_000_000L) / sampleRate.toLong() else C.TIME_UNSET

    override fun isSeekable(): Boolean = durationUs != C.TIME_UNSET && dataLength > 0L

    override fun getDurationUs(): Long = durationUs

    override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
        if (!isSeekable()) return SeekMap.SeekPoints(SeekPoint(0L, dataStart))
        val clampedUs = timeUs.coerceIn(0L, durationUs)
        val frame = ((clampedUs * sampleRate.toLong()) / 1_000_000L).coerceIn(0L, totalFrames)
        val actualUs = (frame * 1_000_000L) / sampleRate.toLong()
        val bytePos = dataStart + frame * blockAlign.toLong()
        return SeekMap.SeekPoints(SeekPoint(actualUs, bytePos))
    }
}

@OptIn(UnstableApi::class)
internal fun parseCommChunk(buf: ByteArray, isAifc: Boolean): AiffComm {
    if (buf.size < 18) {
        throw ParserException.createForMalformedContainer("AIFF COMM chunk too short (${buf.size})", null)
    }
    val channels = ((buf[0].toInt() and 0xFF) shl 8) or (buf[1].toInt() and 0xFF)
    val sampleFrames = readU32BE(buf, 2)
    val bitDepth = ((buf[6].toInt() and 0xFF) shl 8) or (buf[7].toInt() and 0xFF)
    val sampleRate = decodeExtended80(buf, 8).roundToInt()
    if (channels !in 1..16 || sampleRate <= 0) {
        throw ParserException.createForMalformedContainer("Invalid AIFF parameters: ch=$channels sr=$sampleRate", null)
    }

    val compType = if (isAifc && buf.size >= 22) asciiFourCc(buf, 18) else "NONE"
    val bytesPerSample = ((bitDepth + 7) / 8).coerceIn(1, 4)

    return when (compType) {
        "NONE", "twos" -> {
            val encoding = when (bytesPerSample) {
                1 -> C.ENCODING_PCM_8BIT
                2 -> C.ENCODING_PCM_16BIT_BIG_ENDIAN
                3 -> C.ENCODING_PCM_24BIT_BIG_ENDIAN
                4 -> C.ENCODING_PCM_32BIT_BIG_ENDIAN
                else -> throw ParserException.createForUnsupportedContainerFeature("Unsupported AIFF bit depth: $bitDepth")
            }
            // AIFF 8-bit is signed; Media3 PCM_8BIT is unsigned.
            AiffComm(channels, sampleFrames, sampleRate, bytesPerSample, encoding, swapFloatEndian = false, convertUnsigned8 = bytesPerSample == 1)
        }
        "sowt" -> {
            val encoding = when (bytesPerSample) {
                1 -> C.ENCODING_PCM_8BIT
                2 -> C.ENCODING_PCM_16BIT
                3 -> C.ENCODING_PCM_24BIT
                4 -> C.ENCODING_PCM_32BIT
                else -> throw ParserException.createForUnsupportedContainerFeature("Unsupported AIFC sowt bit depth: $bitDepth")
            }
            AiffComm(channels, sampleFrames, sampleRate, bytesPerSample, encoding, swapFloatEndian = false, convertUnsigned8 = bytesPerSample == 1)
        }
        "raw " -> {
            if (bytesPerSample != 1) {
                throw ParserException.createForUnsupportedContainerFeature("Unsupported AIFC raw bit depth: $bitDepth")
            }
            AiffComm(channels, sampleFrames, sampleRate, 1, C.ENCODING_PCM_8BIT, swapFloatEndian = false, convertUnsigned8 = false)
        }
        "fl32", "FL32" -> {
            AiffComm(channels, sampleFrames, sampleRate, 4, C.ENCODING_PCM_FLOAT, swapFloatEndian = true, convertUnsigned8 = false)
        }
        else -> throw ParserException.createForUnsupportedContainerFeature("Unsupported AIFC compression: $compType")
    }
}

internal fun decodeExtended80(buf: ByteArray, offset: Int): Double {
    val expRaw = ((buf[offset].toInt() and 0x7F) shl 8) or (buf[offset + 1].toInt() and 0xFF)
    val sign = if ((buf[offset].toInt() and 0x80) != 0) -1.0 else 1.0
    val hiMant = readU32BE(buf, offset + 2)
    val loMant = readU32BE(buf, offset + 6)
    if (expRaw == 0 && hiMant == 0L && loMant == 0L) return 0.0
    if (expRaw == 0x7FFF) return Double.NaN
    val exp = expRaw - 16383
    val mantissa = hiMant.toDouble() * 2.0.pow(-31) + loMant.toDouble() * 2.0.pow(-63)
    return sign * mantissa * 2.0.pow(exp)
}

internal fun swapFloat32InPlace(buf: ByteArray, length: Int) {
    var i = 0
    while (i + 3 < length) {
        val b0 = buf[i]
        val b1 = buf[i + 1]
        buf[i] = buf[i + 3]
        buf[i + 1] = buf[i + 2]
        buf[i + 2] = b1
        buf[i + 3] = b0
        i += 4
    }
}

internal fun signed8ToUnsigned8InPlace(buf: ByteArray, length: Int) {
    for (i in 0 until length) {
        buf[i] = ((buf[i].toInt() + 128) and 0xFF).toByte()
    }
}

internal fun matchesFourCc(buf: ByteArray, offset: Int, fourCc: String): Boolean =
    buf[offset].toInt() == fourCc[0].code &&
        buf[offset + 1].toInt() == fourCc[1].code &&
        buf[offset + 2].toInt() == fourCc[2].code &&
        buf[offset + 3].toInt() == fourCc[3].code

internal fun asciiFourCc(buf: ByteArray, offset: Int): String =
    String(buf, offset, 4, Charsets.US_ASCII)

internal fun readU32BE(buf: ByteArray, offset: Int): Long =
    ((buf[offset].toLong() and 0xFF) shl 24) or
        ((buf[offset + 1].toLong() and 0xFF) shl 16) or
        ((buf[offset + 2].toLong() and 0xFF) shl 8) or
        (buf[offset + 3].toLong() and 0xFF)
