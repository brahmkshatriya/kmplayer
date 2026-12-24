package dev.brahmkshatriya.kmplayer.internal

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(UnstableApi::class)
class KMAiffExtractorTest {

    @Test
    fun decodesSyntheticBigEndian16BitAiffAndSeeksAccurately() {
        val pcmBE = byteArrayOf(
            0x01, 0x02, 0x03, 0x04, // frame 0: L, R
            0x05, 0x06, 0x07, 0x08, // frame 1: L, R
            0x7F, 0xFF.toByte(), 0x80.toByte(), 0x00, // frame 2: L, R
            0x00, 0x10, 0xFF.toByte(), 0xF0.toByte(), // frame 3: L, R
        )
        val aiff = buildSyntheticAiff(
            channels = 2,
            sampleFrames = 4,
            bitDepth = 16,
            sampleRateExt80 = byteArrayOf(0x40, 0x0E, 0xAC.toByte(), 0x44, 0, 0, 0, 0, 0, 0), // 44100 Hz
            pcmBytes = pcmBE,
        )

        val extractor = KMAiffExtractor()
        val sniffInput = ByteArrayExtractorInput(aiff)
        assertTrue(extractor.sniff(sniffInput))
        assertFalse(extractor.sniff(ByteArrayExtractorInput("RIFF1234WAVE".toByteArray())))

        val out = RecordingExtractorOutput()
        extractor.init(out)
        val readInput = ByteArrayExtractorInput(aiff)
        val holder = PositionHolder()
        var steps = 0
        while (steps++ < 16) {
            val res = extractor.read(readInput, holder)
            if (res == Extractor.RESULT_SEEK) {
                readInput.seek(holder.position)
            } else if (res == Extractor.RESULT_END_OF_INPUT) {
                break
            }
        }

        val format = assertNotNull(out.track.lastFormat)
        assertEquals(MimeTypes.AUDIO_RAW, format.sampleMimeType)
        assertEquals(2, format.channelCount)
        assertEquals(44_100, format.sampleRate)
        assertEquals(C.ENCODING_PCM_16BIT_BIG_ENDIAN, format.pcmEncoding)
        assertContentEquals(pcmBE, out.track.writtenBytes())

        val seekMap = assertNotNull(out.lastSeekMap)
        assertTrue(seekMap.isSeekable)
        val midPoint = seekMap.getSeekPoints(45L).first // ~2 frames at 44100 Hz
        extractor.seek(midPoint.position, midPoint.timeUs)
        out.track.clear()
        readInput.seek(midPoint.position)
        while (extractor.read(readInput, holder) != Extractor.RESULT_END_OF_INPUT) {
            // drain
        }
        assertTrue(out.track.writtenBytes().isNotEmpty())
    }

    @Test
    fun extractsRealFfmpeg16BitAnd24BitAiffIdentically() {
        if (!hasFfmpeg()) return
        val tempDir = Files.createTempDirectory("aiff-test").toFile()
        try {
            val aiff16 = File(tempDir, "test16.aiff")
            runFfmpeg(
                "-y", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100:duration=0.2",
                "-ac", "2", "-c:a", "pcm_s16be", aiff16.absolutePath,
            )
            verifyAiffAgainstFfmpeg(aiff16, "s16be", C.ENCODING_PCM_16BIT_BIG_ENDIAN, 44_100, 2)

            val aiff24 = File(tempDir, "test24.aiff")
            runFfmpeg(
                "-y", "-f", "lavfi", "-i", "sine=frequency=880:sample_rate=96000:duration=0.1",
                "-ac", "2", "-c:a", "pcm_s24be", aiff24.absolutePath,
            )
            verifyAiffAgainstFfmpeg(aiff24, "s24be", C.ENCODING_PCM_24BIT_BIG_ENDIAN, 96_000, 2)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun verifyAiffAgainstFfmpeg(
        file: File,
        pcmFmt: String,
        expectedEncoding: Int,
        expectedRate: Int,
        expectedChannels: Int,
    ) {
        val bytes = file.readBytes()
        val extractor = KMAiffExtractor()
        assertTrue(extractor.sniff(ByteArrayExtractorInput(bytes)))
        val out = RecordingExtractorOutput()
        extractor.init(out)
        val input = ByteArrayExtractorInput(bytes)
        val holder = PositionHolder()
        while (true) {
            val res = extractor.read(input, holder)
            if (res == Extractor.RESULT_SEEK) {
                input.seek(holder.position)
            } else if (res == Extractor.RESULT_END_OF_INPUT) {
                break
            }
        }
        val fmt = assertNotNull(out.track.lastFormat)
        assertEquals(expectedEncoding, fmt.pcmEncoding)
        assertEquals(expectedRate, fmt.sampleRate)
        assertEquals(expectedChannels, fmt.channelCount)

        val expected = runFfmpegStdout("-v", "error", "-i", file.absolutePath, "-f", pcmFmt, "-acodec", "pcm_$pcmFmt", "pipe:1")
        assertContentEquals(expected, out.track.writtenBytes())
    }

    private fun buildSyntheticAiff(
        channels: Int,
        sampleFrames: Int,
        bitDepth: Int,
        sampleRateExt80: ByteArray,
        pcmBytes: ByteArray,
    ): ByteArray {
        val comm = ByteArray(18)
        comm[0] = ((channels ushr 8) and 0xFF).toByte()
        comm[1] = (channels and 0xFF).toByte()
        comm[2] = ((sampleFrames ushr 24) and 0xFF).toByte()
        comm[3] = ((sampleFrames ushr 16) and 0xFF).toByte()
        comm[4] = ((sampleFrames ushr 8) and 0xFF).toByte()
        comm[5] = (sampleFrames and 0xFF).toByte()
        comm[6] = ((bitDepth ushr 8) and 0xFF).toByte()
        comm[7] = (bitDepth and 0xFF).toByte()
        sampleRateExt80.copyInto(comm, 8)

        val ssnd = ByteArray(8 + pcmBytes.size)
        pcmBytes.copyInto(ssnd, 8)

        val body = ByteArrayOutputStream().apply {
            write("AIFF".toByteArray())
            write("COMM".toByteArray())
            writeU32BE(comm.size)
            write(comm)
            write("SSND".toByteArray())
            writeU32BE(ssnd.size)
            write(ssnd)
        }.toByteArray()

        return ByteArrayOutputStream().apply {
            write("FORM".toByteArray())
            writeU32BE(body.size)
            write(body)
        }.toByteArray()
    }

    private fun ByteArrayOutputStream.writeU32BE(v: Int) {
        write((v ushr 24) and 0xFF)
        write((v ushr 16) and 0xFF)
        write((v ushr 8) and 0xFF)
        write(v and 0xFF)
    }

    private class RecordingExtractorOutput : ExtractorOutput {
        val track = RecordingTrackOutput()
        var lastSeekMap: SeekMap? = null

        override fun track(id: Int, type: Int): TrackOutput = track
        override fun endTracks() = Unit
        override fun seekMap(seekMap: SeekMap) {
            lastSeekMap = seekMap
        }
    }

    private class RecordingTrackOutput : TrackOutput {
        var lastFormat: Format? = null
        private val bytes = ByteArrayOutputStream()

        fun writtenBytes(): ByteArray = bytes.toByteArray()
        fun clear() = bytes.reset()

        override fun format(format: Format) {
            lastFormat = format
        }

        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
            val buf = ByteArray(length)
            val n = input.read(buf, 0, length)
            if (n > 0) bytes.write(buf, 0, n)
            return n
        }

        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            bytes.write(data.data, data.position, length)
            data.skipBytes(length)
        }

        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) = Unit
    }

    private class ByteArrayExtractorInput(private val data: ByteArray) : ExtractorInput {
        private var pos = 0
        private var peekPos = 0

        fun seek(newPos: Long) {
            pos = newPos.toInt().coerceIn(0, data.size)
            peekPos = pos
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (pos >= data.size) return C.RESULT_END_OF_INPUT
            val n = minOf(length, data.size - pos)
            data.copyInto(buffer, offset, pos, pos + n)
            pos += n
            peekPos = pos
            return n
        }

        override fun readFully(target: ByteArray, offset: Int, length: Int, allowEndOfInput: Boolean): Boolean {
            if (pos + length > data.size) {
                if (allowEndOfInput) return false
                throw EOFException()
            }
            data.copyInto(target, offset, pos, pos + length)
            pos += length
            peekPos = pos
            return true
        }

        override fun readFully(target: ByteArray, offset: Int, length: Int) {
            readFully(target, offset, length, allowEndOfInput = false)
        }

        override fun skip(length: Int): Int {
            if (pos >= data.size) return C.RESULT_END_OF_INPUT
            val n = minOf(length, data.size - pos)
            pos += n
            peekPos = pos
            return n
        }

        override fun skipFully(length: Int, allowEndOfInput: Boolean): Boolean {
            if (pos + length > data.size) {
                if (allowEndOfInput) return false
                throw EOFException()
            }
            pos += length
            peekPos = pos
            return true
        }

        override fun skipFully(length: Int) {
            skipFully(length, allowEndOfInput = false)
        }

        override fun peek(target: ByteArray, offset: Int, length: Int): Int {
            if (peekPos >= data.size) return C.RESULT_END_OF_INPUT
            val n = minOf(length, data.size - peekPos)
            data.copyInto(target, offset, peekPos, peekPos + n)
            peekPos += n
            return n
        }

        override fun peekFully(target: ByteArray, offset: Int, length: Int, allowEndOfInput: Boolean): Boolean {
            if (peekPos + length > data.size) {
                if (allowEndOfInput) return false
                throw EOFException()
            }
            data.copyInto(target, offset, peekPos, peekPos + length)
            peekPos += length
            return true
        }

        override fun peekFully(target: ByteArray, offset: Int, length: Int) {
            peekFully(target, offset, length, allowEndOfInput = false)
        }

        override fun advancePeekPosition(length: Int, allowEndOfInput: Boolean): Boolean {
            if (peekPos + length > data.size) {
                if (allowEndOfInput) return false
                throw EOFException()
            }
            peekPos += length
            return true
        }

        override fun advancePeekPosition(length: Int) {
            advancePeekPosition(length, allowEndOfInput = false)
        }

        override fun resetPeekPosition() {
            peekPos = pos
        }

        override fun getPeekPosition(): Long = peekPos.toLong()
        override fun getPosition(): Long = pos.toLong()
        override fun getLength(): Long = data.size.toLong()

        override fun <E : Throwable> setRetryPosition(position: Long, e: E) {
            seek(position)
            throw e
        }
    }

    private fun hasFfmpeg(): Boolean = try {
        ProcessBuilder("ffmpeg", "-version").start().waitFor() == 0
    } catch (_: Throwable) {
        false
    }

    private fun runFfmpeg(vararg args: String) {
        val proc = ProcessBuilder(listOf("ffmpeg") + args).redirectErrorStream(true).start()
        val out = proc.inputStream.bufferedReader().readText()
        assertEquals(0, proc.waitFor(), "ffmpeg failed:\n$out")
    }

    private fun runFfmpegStdout(vararg args: String): ByteArray {
        val proc = ProcessBuilder(listOf("ffmpeg") + args).start()
        val stdout = proc.inputStream.readBytes()
        val stderr = proc.errorStream.bufferedReader().readText()
        assertEquals(0, proc.waitFor(), "ffmpeg decode failed:\n$stderr")
        return stdout
    }
}
