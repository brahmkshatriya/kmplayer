package dev.brahmkshatriya.kmplayer

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class LinuxRawAndMergedIntegrationTest {
    @Test
    fun nativeGStreamerPlaysRawByteStreamAndSupportsSeeking(): Unit = runBlocking {
        val wavBytes = createSilentWavBytes(durationMs = 1000)
        val openedOffsets = mutableListOf<Long>()
        val rawStream = InMemoryByteStream(wavBytes, openedOffsets)

        val playerResult = KMPlayer.create(
            KMPlayerConfig(requireHls = false, audioOnly = true, cache = null),
        )
        assertIs<KMResult.Success<KMPlayer>>(playerResult)
        val player = playerResult.value

        try {
            assertTrue(player.capabilities.rawByteStream)
            assertTrue(player.capabilities.mergedSources)

            assertIs<KMResult.Success<Unit>>(
                player.load(rawStream, mimeType = "audio/wav", playWhenReady = false),
            )
            val ready = withTimeout(10.seconds) {
                player.state.first {
                    it.mediaStatus == KMMediaStatus.Ready || it.mediaStatus == KMMediaStatus.Error
                }
            }
            assertNull(ready.error, "Native raw load failed: ${ready.error}")
            assertEquals(KMMediaStatus.Ready, ready.mediaStatus)
            val duration = ready.duration
            assertNotNull(duration)
            assertTrue(duration >= 900.milliseconds, "Expected ~1s duration, got $duration")
            assertTrue(openedOffsets.isNotEmpty(), "Expected KMByteStream.open to be called")

            assertIs<KMResult.Success<Unit>>(player.seekTo(500.milliseconds))
            val afterSeek = withTimeout(5.seconds) {
                player.state.first {
                    it.mediaStatus == KMMediaStatus.Error || it.position >= 400.milliseconds
                }
            }
            assertNull(afterSeek.error, "Native raw seek failed: ${afterSeek.error}")
            assertTrue(openedOffsets.any { it > 0L }, "Expected seek to reopen stream at offset > 0, got $openedOffsets")
        } finally {
            player.close()
        }
    }

    @Test
    fun nativeGStreamerPlaysMergedAudioAndVideoStreams(): Unit = runBlocking {
        val audioOffsets = mutableListOf<Long>()
        val videoOffsets = mutableListOf<Long>()
        val audioStream = InMemoryByteStream(createSilentWavBytes(durationMs = 1000), audioOffsets)
        val videoStream = InMemoryByteStream(createY4mVideoBytes(width = 64, height = 48, fps = 10, frameCount = 10), videoOffsets)

        val playerResult = KMPlayer.create(
            KMPlayerConfig(requireHls = false, audioOnly = false, cache = null),
        )
        assertIs<KMResult.Success<KMPlayer>>(playerResult)
        val player = playerResult.value

        try {
            assertIs<KMResult.Success<Unit>>(
                player.loadMerged(
                    audio = KMMediaSource.raw(audioStream, mimeType = "audio/wav"),
                    video = KMMediaSource.raw(videoStream, mimeType = "video/x-raw-yuv"),
                    playWhenReady = false,
                ),
            )
            val ready = withTimeout(10.seconds) {
                player.state.first {
                    it.mediaStatus == KMMediaStatus.Error || it.mediaStatus == KMMediaStatus.Ready
                }
            }
            assertNull(ready.error, "Native merged playback failed: ${ready.error}")
            assertEquals(KMMediaStatus.Ready, ready.mediaStatus)
            val duration = ready.duration
            assertNotNull(duration)
            assertTrue(duration >= 900.milliseconds, "Expected ~1s merged duration, got $duration")
            assertTrue(audioOffsets.isNotEmpty(), "Expected merged audio stream to be read")
            assertTrue(videoOffsets.isNotEmpty(), "Expected merged video stream to be read")
            assertIs<KMResult.Success<Unit>>(player.setVolume(50.0))
            assertIs<KMResult.Success<Unit>>(player.seekTo(400.milliseconds))
        } finally {
            player.close()
        }
    }

    private class InMemoryByteStream(
        private val data: ByteArray,
        private val openedOffsets: MutableList<Long>? = null,
    ) : KMByteStream {
        override val contentLength: Long = data.size.toLong()
        override val seekable: Boolean = true

        override suspend fun open(offset: Long, length: Long?): KMByteReader {
            openedOffsets?.add(offset)
            val start = offset.coerceIn(0L, data.size.toLong()).toInt()
            val end = if (length == null) {
                data.size
            } else {
                (start.toLong() + length.coerceAtLeast(0L)).coerceAtMost(data.size.toLong()).toInt()
            }
            return object : KMByteReader {
                private var cursor = start
                override suspend fun read(maxBytes: Int): ByteArray? {
                    if (cursor >= end) return null
                    val count = minOf(maxBytes.coerceAtLeast(1), end - cursor)
                    val out = data.copyOfRange(cursor, cursor + count)
                    cursor += count
                    return out
                }

                override suspend fun close() = Unit
            }
        }
    }

    private fun createSilentWavBytes(sampleRate: Int = 44100, durationMs: Int = 1000): ByteArray {
        val numSamples = sampleRate * durationMs / 1000
        val dataSize = numSamples * 2
        val out = ByteArray(44 + dataSize)
        fun putAscii(offset: Int, text: String) {
            text.forEachIndexed { idx, ch -> out[offset + idx] = ch.code.toByte() }
        }
        fun putIntLE(offset: Int, value: Int) {
            out[offset] = (value and 0xff).toByte()
            out[offset + 1] = ((value ushr 8) and 0xff).toByte()
            out[offset + 2] = ((value ushr 16) and 0xff).toByte()
            out[offset + 3] = ((value ushr 24) and 0xff).toByte()
        }
        fun putShortLE(offset: Int, value: Int) {
            out[offset] = (value and 0xff).toByte()
            out[offset + 1] = ((value ushr 8) and 0xff).toByte()
        }
        putAscii(0, "RIFF")
        putIntLE(4, 36 + dataSize)
        putAscii(8, "WAVE")
        putAscii(12, "fmt ")
        putIntLE(16, 16)
        putShortLE(20, 1)
        putShortLE(22, 1)
        putIntLE(24, sampleRate)
        putIntLE(28, sampleRate * 2)
        putShortLE(32, 2)
        putShortLE(34, 16)
        putAscii(36, "data")
        putIntLE(40, dataSize)
        return out
    }

    private fun createY4mVideoBytes(width: Int, height: Int, fps: Int, frameCount: Int): ByteArray {
        val header = "YUV4MPEG2 W$width H$height F$fps:1 Ip A1:1 C420\n".encodeToByteArray()
        val frameTag = "FRAME\n".encodeToByteArray()
        val frameSize = width * height * 3 / 2
        val out = ByteArray(header.size + frameCount * (frameTag.size + frameSize))
        var pos = 0
        header.copyInto(out, pos)
        pos += header.size
        repeat(frameCount) { idx ->
            frameTag.copyInto(out, pos)
            pos += frameTag.size
            out.fill((16 + idx * 10).toByte(), pos, pos + width * height)
            out.fill(128.toByte(), pos + width * height, pos + frameSize)
            pos += frameSize
        }
        return out
    }
}
