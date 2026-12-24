package dev.brahmkshatriya.kmplayer.internal

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AlacDecoderTest {

    @Test
    fun decodesRealAlacFileBitIdenticalToFfmpeg() {
        val sampleFile = File("/home/shivam/.gemini/antigravity/brain/de620dc3-4d59-49d5-8455-d1d29cdce07d/scratch/stereo_love.m4a")
        if (!sampleFile.isFile || !hasFfmpeg()) return
        verifyMp4AlacAgainstFfmpeg(sampleFile, expectedBitDepth = 16, expectedChannels = 2, expectedSampleRate = 44_100)
    }

    @Test
    fun decodesGeneratedMonoStereo16And24BitAlacBitIdenticalToFfmpeg() {
        if (!hasFfmpeg()) return
        val tempDir = Files.createTempDirectory("alac-test").toFile()
        try {
            // 1. 16-bit mono 44.1 kHz
            val mono16 = File(tempDir, "mono16.m4a")
            runFfmpeg(
                "-y", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100:duration=1.5",
                "-c:a", "alac", mono16.absolutePath,
            )
            verifyMp4AlacAgainstFfmpeg(mono16, expectedBitDepth = 16, expectedChannels = 1, expectedSampleRate = 44_100)

            // 2. 16-bit stereo 48 kHz complex mixed signal + silence (tests zero-run zmode + stereo unmixing!)
            val stereo16 = File(tempDir, "stereo16.m4a")
            runFfmpeg(
                "-y",
                "-f", "lavfi", "-i", "anoisesrc=d=0.5:c=pink:r=48000:a=0.3",
                "-f", "lavfi", "-i", "anullsrc=r=48000:cl=stereo:d=0.3",
                "-f", "lavfi", "-i", "aevalsrc=0.4*sin(2*PI*330*t)+0.2*cos(2*PI*1200*t)|0.3*sin(2*PI*550*t):s=48000:d=0.7",
                "-filter_complex", "[0:a]aformat=channel_layouts=stereo[a0];[a0][1:a][2:a]concat=n=3:v=0:a=1[out]",
                "-map", "[out]", "-c:a", "alac", stereo16.absolutePath,
            )
            verifyMp4AlacAgainstFfmpeg(stereo16, expectedBitDepth = 16, expectedChannels = 2, expectedSampleRate = 48_000)

            // 3. 24-bit stereo 96 kHz (tests extraBits = 8 shift buffer + high sample rate!)
            val stereo24 = File(tempDir, "stereo24.m4a")
            runFfmpeg(
                "-y",
                "-f", "lavfi", "-i", "aevalsrc=0.6*sin(2*PI*880*t)+0.15*sin(2*PI*3520*t)|0.5*cos(2*PI*660*t):s=96000:d=0.6",
                "-c:a", "alac", "-sample_fmt", "s32p", stereo24.absolutePath,
            )
            verifyMp4AlacAgainstFfmpeg(stereo24, expectedBitDepth = 24, expectedChannels = 2, expectedSampleRate = 96_000)

            // 4. Uncompressed / high-entropy frames at both 16-bit and 24-bit
            val noise16 = File(tempDir, "noise16.m4a")
            runFfmpeg(
                "-y",
                "-f", "lavfi", "-i", "anoisesrc=d=0.4:c=white:r=44100:a=0.95",
                "-ac", "2", "-c:a", "alac", "-sample_fmt", "s16p", noise16.absolutePath,
            )
            verifyMp4AlacAgainstFfmpeg(noise16, expectedBitDepth = 16, expectedChannels = 2, expectedSampleRate = 44_100)

            val noise24 = File(tempDir, "noise24.m4a")
            runFfmpeg(
                "-y",
                "-f", "lavfi", "-i", "anoisesrc=d=0.4:c=white:r=44100:a=0.95",
                "-ac", "2", "-c:a", "alac", "-sample_fmt", "s32p", noise24.absolutePath,
            )
            verifyMp4AlacAgainstFfmpeg(noise24, expectedBitDepth = 24, expectedChannels = 2, expectedSampleRate = 44_100)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun parsesAlacSpecificConfigAndDecodesSyntheticVerbatimFrameWithoutFfmpeg() {
        // 36-byte full alac atom: frameLength=4, bitDepth=16, pb=40, mb=10, kb=14, channels=2, sampleRate=44100
        val cookie = byteArrayOf(
            0x00, 0x00, 0x00, 0x24,
            'a'.code.toByte(), 'l'.code.toByte(), 'a'.code.toByte(), 'c'.code.toByte(),
            0x00, 0x00, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x04, // frameLength = 4
            0x00, // compatibleVersion
            0x10, // bitDepth = 16
            0x28, 0x0A, 0x0E, // pb, mb, kb
            0x02, // numChannels = 2
            0x00, 0xFF.toByte(), // maxRun
            0x00, 0x00, 0x10, 0x00, // maxFrameBytes
            0x00, 0x00, 0x00, 0x00, // avgBitRate
            0x00, 0x00, 0xAC.toByte(), 0x44, // sampleRate = 44100
        )
        val config = assertNotNull(AlacConfig.parse(cookie))
        assertEquals(4, config.frameLength)
        assertEquals(16, config.bitDepth)
        assertEquals(2, config.numChannels)
        assertEquals(44_100, config.sampleRate)

        // Build a verbatim CPE packet (tag=1, instance=0, unused=0, hasSize=0, extraBytes=0, isNotCompressed=1)
        // followed by 4 stereo 16-bit samples and ID_END (7):
        val expectedSamples = shortArrayOf(1000, -1000, 20000, -20000, 0, 32767, -32768, 42)
        val bitWriter = ByteArrayOutputStream()
        var acc = 0
        var accBits = 0
        fun putBits(value: Int, count: Int) {
            for (i in count - 1 downTo 0) {
                acc = (acc shl 1) or ((value ushr i) and 1)
                accBits++
                if (accBits == 8) {
                    bitWriter.write(acc)
                    acc = 0
                    accBits = 0
                }
            }
        }
        putBits(1, 3) // ID_CPE
        putBits(0, 4) // instance
        putBits(0, 12) // unused
        putBits(0, 1) // hasSize = 0 (uses frameLength = 4)
        putBits(0, 2) // extraBytes = 0
        putBits(1, 1) // isNotCompressed = 1
        for (sample in expectedSamples) {
            putBits(sample.toInt() and 0xFFFF, 16)
        }
        putBits(7, 3) // ID_END
        if (accBits > 0) putBits(0, 8 - accBits)

        val packet = bitWriter.toByteArray()
        val decoder = AlacFrameDecoder(config)
        val outBuf = ByteBuffer.allocate(decoder.maxOutputFrameBytes())
        val written = decoder.decodeFrame(packet, 0, packet.size, outBuf)
        assertEquals(expectedSamples.size * 2, written)
        outBuf.flip()
        val actual = ShortArray(expectedSamples.size) { outBuf.short }
        assertContentEquals(expectedSamples, actual)
    }

    private fun verifyMp4AlacAgainstFfmpeg(
        m4aFile: File,
        expectedBitDepth: Int,
        expectedChannels: Int,
        expectedSampleRate: Int,
    ) {
        val parsed = extractMp4AlacSamples(m4aFile.readBytes())
        val config = assertNotNull(AlacConfig.parse(parsed.cookie), "Failed to parse ALAC cookie for ${m4aFile.name}")
        assertEquals(expectedBitDepth, config.bitDepth, "bitDepth mismatch for ${m4aFile.name}")
        assertEquals(expectedChannels, config.numChannels, "channels mismatch for ${m4aFile.name}")
        assertEquals(expectedSampleRate, config.sampleRate, "sampleRate mismatch for ${m4aFile.name}")

        val decoder = AlacFrameDecoder(config)
        val outBuf = ByteBuffer.allocate(decoder.maxOutputFrameBytes())
        val actualPcm = ByteArrayOutputStream()
        for ((index, sample) in parsed.samples.withIndex()) {
            outBuf.clear()
            val written = decoder.decodeFrame(sample, 0, sample.size, outBuf)
            assertTrue(written > 0, "Frame $index failed to decode in ${m4aFile.name} (written=$written)")
            actualPcm.write(outBuf.array(), 0, written)
        }

        val ffmpegFmt = when (expectedBitDepth) {
            16 -> "s16le"
            24 -> "s24le"
            32 -> "s32le"
            else -> error("Unsupported depth $expectedBitDepth")
        }
        val expectedPcm = runFfmpegStdout(
            "-v", "error", "-i", m4aFile.absolutePath, "-f", ffmpegFmt, "-acodec", "pcm_$ffmpegFmt", "pipe:1",
        )
        val actualBytes = actualPcm.toByteArray()
        assertEquals(expectedPcm.size, actualBytes.size, "PCM byte length mismatch for ${m4aFile.name}")
        assertContentEquals(expectedPcm, actualBytes, "PCM bytes differ from ffmpeg for ${m4aFile.name}")
    }

    private class Mp4AlacData(val cookie: ByteArray, val samples: List<ByteArray>)

    private class Mp4ParseState {
        var cookie: ByteArray? = null
        val sampleSizes = mutableListOf<Int>()
        val chunkOffsets = mutableListOf<Long>()
        val stsc = mutableListOf<Triple<Int, Int, Int>>()
    }

    private fun extractMp4AlacSamples(data: ByteArray): Mp4AlacData {
        val state = Mp4ParseState()
        walkMp4Boxes(data, 0, data.size, state)
        val samples = mutableListOf<ByteArray>()
        var sampleIdx = 0
        for (chunkIdx in state.chunkOffsets.indices) {
            val chunkNum = chunkIdx + 1
            var spc = 1
            for (entry in state.stsc) {
                if (entry.first <= chunkNum) spc = entry.second else break
            }
            var off = state.chunkOffsets[chunkIdx].toInt()
            repeat(spc) {
                if (sampleIdx < state.sampleSizes.size) {
                    val len = state.sampleSizes[sampleIdx++]
                    samples += data.copyOfRange(off, off + len)
                    off += len
                }
            }
        }
        return Mp4AlacData(requireNotNull(state.cookie) { "No alac box found in MP4" }, samples)
    }

    private fun walkMp4Boxes(data: ByteArray, start: Int, end: Int, state: Mp4ParseState) {
        var pos = start
        while (pos + 8 <= end) {
            val rawSize = readU32(data, pos)
            val type = String(data, pos + 4, 4, Charsets.US_ASCII)
            val header = if (rawSize == 1L) 16 else 8
            val size = when (rawSize) {
                0L -> (end - pos).toLong()
                1L -> readU64(data, pos + 8)
                else -> rawSize
            }.toInt()
            if (size < header || pos + size > end) break
            val body = pos + header
            val boxEnd = pos + size
            handleMp4TestBox(data, type, body, boxEnd, state)
            pos = boxEnd
        }
    }

    private fun handleMp4TestBox(data: ByteArray, type: String, body: Int, boxEnd: Int, state: Mp4ParseState) {
        when (type) {
            "moov", "trak", "mdia", "minf", "stbl" -> walkMp4Boxes(data, body, boxEnd, state)
            "stsd" -> parseTestStsd(data, body, boxEnd, state)
            "stsz" -> parseTestStsz(data, body, state)
            "stco" -> {
                val count = readU32(data, body + 4).toInt()
                for (i in 0 until count) state.chunkOffsets += readU32(data, body + 8 + i * 4)
            }
            "co64" -> {
                val count = readU32(data, body + 4).toInt()
                for (i in 0 until count) state.chunkOffsets += readU64(data, body + 8 + i * 8)
            }
            "stsc" -> {
                val count = readU32(data, body + 4).toInt()
                for (i in 0 until count) {
                    val off = body + 8 + i * 12
                    state.stsc += Triple(readU32(data, off).toInt(), readU32(data, off + 4).toInt(), readU32(data, off + 8).toInt())
                }
            }
        }
    }

    private fun parseTestStsd(data: ByteArray, body: Int, boxEnd: Int, state: Mp4ParseState) {
        if (body + 44 <= boxEnd && String(data, body + 12, 4, Charsets.US_ASCII) == "alac") {
            val innerSize = readU32(data, body + 44).toInt()
            state.cookie = data.copyOfRange(body + 44, body + 44 + innerSize)
        }
    }

    private fun parseTestStsz(data: ByteArray, body: Int, state: Mp4ParseState) {
        val defaultSize = readU32(data, body + 4).toInt()
        val count = readU32(data, body + 8).toInt()
        if (defaultSize != 0) {
            repeat(count) { state.sampleSizes += defaultSize }
            return
        }
        for (i in 0 until count) {
            state.sampleSizes += readU32(data, body + 12 + i * 4).toInt()
        }
    }

    private fun readU32(b: ByteArray, o: Int): Long =
        ((b[o].toLong() and 0xFF) shl 24) or
            ((b[o + 1].toLong() and 0xFF) shl 16) or
            ((b[o + 2].toLong() and 0xFF) shl 8) or
            (b[o + 3].toLong() and 0xFF)

    private fun readU64(b: ByteArray, o: Int): Long =
        (readU32(b, o) shl 32) or readU32(b, o + 4)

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
