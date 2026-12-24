package dev.brahmkshatriya.kmplayer.internal

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class OggOpusRemuxFfmpegTest {

    @Test
    fun remuxedOpusMp4DecodesBitIdenticalToOriginalOggOpus() {
        if (!hasFfmpeg()) return
        val tempDir = Files.createTempDirectory("opus-remux-test").toFile()
        try {
            for (channels in listOf(1, 2)) {
                val oggFile = File(tempDir, "sample_${channels}ch.opus")
                runCmd(
                    "ffmpeg", "-y", "-f", "lavfi",
                    "-i", "sine=frequency=440:sample_rate=48000:duration=0.5",
                    "-ac", channels.toString(), "-c:a", "libopus", "-b:a", "96k",
                    oggFile.absolutePath,
                )
                val mp4Bytes = assertNotNull(
                    OggOpusToMp4Remuxer.remuxOrNull(oggFile.readBytes()),
                    "Remux failed for $channels-ch Opus",
                )
                val mp4File = File(tempDir, "remuxed_${channels}ch.mp4")
                mp4File.writeBytes(mp4Bytes)
                val refMp4File = File(tempDir, "ref_${channels}ch.mp4")
                runCmd("ffmpeg", "-y", "-i", oggFile.absolutePath, "-c:a", "copy", refMp4File.absolutePath)

                val probeOut = runCmdStdout(
                    "ffprobe", "-v", "error", "-show_streams", mp4File.absolutePath,
                ).decodeToString()
                assertTrue("codec_name=opus" in probeOut, probeOut)
                assertTrue("channels=$channels" in probeOut, probeOut)
                assertTrue("sample_rate=48000" in probeOut, probeOut)

                val origPcm = runCmdStdout(
                    "ffmpeg", "-v", "error", "-i", oggFile.absolutePath, "-f", "s16le", "-acodec", "pcm_s16le", "pipe:1",
                )
                val refMp4Pcm = runCmdStdout(
                    "ffmpeg", "-v", "error", "-i", refMp4File.absolutePath, "-f", "s16le", "-acodec", "pcm_s16le", "pipe:1",
                )
                val remuxPcm = runCmdStdout(
                    "ffmpeg", "-v", "error", "-i", mp4File.absolutePath, "-f", "s16le", "-acodec", "pcm_s16le", "pipe:1",
                )
                assertContentEquals(refMp4Pcm, remuxPcm, "Remuxed MP4 PCM differs from ffmpeg -c:a copy ($channels-ch)")
                assertTrue(remuxPcm.size >= origPcm.size)
                assertContentEquals(origPcm, remuxPcm.copyOf(origPcm.size), "Playable PCM prefix differs ($channels-ch)")
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun hasFfmpeg(): Boolean = try {
        ProcessBuilder("ffmpeg", "-version").start().waitFor() == 0 &&
            ProcessBuilder("ffprobe", "-version").start().waitFor() == 0
    } catch (_: Throwable) {
        false
    }

    private fun runCmd(vararg args: String) {
        val proc = ProcessBuilder(*args).redirectErrorStream(true).start()
        val out = proc.inputStream.bufferedReader().readText()
        assertEquals(0, proc.waitFor(), "${args.joinToString(" ")} failed:\n$out")
    }

    private fun runCmdStdout(vararg args: String): ByteArray {
        val proc = ProcessBuilder(*args).start()
        val stdout = proc.inputStream.readBytes()
        val stderr = proc.errorStream.bufferedReader().readText()
        assertEquals(0, proc.waitFor(), "${args.joinToString(" ")} failed:\n$stderr")
        return stdout
    }
}
