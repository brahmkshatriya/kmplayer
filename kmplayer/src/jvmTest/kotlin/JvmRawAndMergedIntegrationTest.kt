package dev.brahmkshatriya.kmplayer

import dev.brahmkshatriya.kmplayer.internal.JvmRawStreamServer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.HttpURLConnection
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class JvmRawAndMergedIntegrationTest {
    @Test
    fun loopbackRawStreamServerServesFullRangesAndErrors() {
        val payload = ByteArray(1024) { (it % 251).toByte() }
        val stream = InMemoryByteStream(payload)
        val server = JvmRawStreamServer(stream, mimeType = "audio/wav")
        try {
            assertTrue(server.url.endsWith(".wav"))

            val fullConn = (URI(server.url).toURL().openConnection() as HttpURLConnection)
            assertEquals(200, fullConn.responseCode)
            assertEquals("bytes", fullConn.getHeaderField("Accept-Ranges"))
            assertEquals("audio/wav", fullConn.getHeaderField("Content-Type"))
            assertContentEquals(payload, fullConn.inputStream.readAllBytes())
            fullConn.disconnect()

            val rangeConn = (URI(server.url).toURL().openConnection() as HttpURLConnection).apply {
                setRequestProperty("Range", "bytes=100-199")
            }
            assertEquals(206, rangeConn.responseCode)
            assertEquals("bytes 100-199/1024", rangeConn.getHeaderField("Content-Range"))
            assertContentEquals(payload.copyOfRange(100, 200), rangeConn.inputStream.readAllBytes())
            rangeConn.disconnect()

            val headConn = (URI(server.url).toURL().openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
            }
            assertEquals(200, headConn.responseCode)
            assertEquals("1024", headConn.getHeaderField("Content-Length"))
            headConn.disconnect()

            val badRangeConn = (URI(server.url).toURL().openConnection() as HttpURLConnection).apply {
                setRequestProperty("Range", "bytes=5000-6000")
            }
            assertEquals(416, badRangeConn.responseCode)
            badRangeConn.disconnect()

            val uri = URI(server.url)
            val badTokenUrl = "http://${uri.host}:${uri.port}/wrong-token/media.wav"
            val badTokenConn = (URI(badTokenUrl).toURL().openConnection() as HttpURLConnection)
            assertEquals(403, badTokenConn.responseCode)
            badTokenConn.disconnect()
        } finally {
            server.close()
        }
    }

    @Test
    fun gstreamerPlaysRawByteStreamAndSupportsSeeking(): Unit = runBlocking {
        if (!System.getProperty("os.name").lowercase().contains("linux")) return@runBlocking

        val wavBytes = createSilentWavBytes(durationMs = 1000)
        val openedOffsets = CopyOnWriteArrayList<Long>()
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
            assertNull(ready.error, "Raw stream load failed: ${ready.error}")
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
            assertNull(afterSeek.error, "Raw stream seek failed: ${afterSeek.error}")
            assertTrue(openedOffsets.any { it > 0L }, "Expected seek to reopen stream at offset > 0, got $openedOffsets")
        } finally {
            player.close()
        }
    }

    @Test
    fun gstreamerPlaysMergedAudioAndVideoStreams(): Unit = runBlocking {
        if (!System.getProperty("os.name").lowercase().contains("linux")) return@runBlocking

        val audioStream = InMemoryByteStream(createSilentWavBytes(durationMs = 1000))
        val videoStream = InMemoryByteStream(createY4mVideoBytes(width = 64, height = 48, fps = 10, frameCount = 10))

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
                    it.mediaStatus == KMMediaStatus.Error ||
                        (it.mediaStatus == KMMediaStatus.Ready && it.videoWidth != null && it.videoHeight != null)
                }
            }
            assertNull(ready.error, "Merged playback failed: ${ready.error}")
            assertEquals(KMMediaStatus.Ready, ready.mediaStatus)
            assertEquals(64, ready.videoWidth)
            assertEquals(48, ready.videoHeight)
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
        val buffer = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray(Charsets.US_ASCII))
        buffer.putInt(36 + dataSize)
        buffer.put("WAVE".toByteArray(Charsets.US_ASCII))
        buffer.put("fmt ".toByteArray(Charsets.US_ASCII))
        buffer.putInt(16)
        buffer.putShort(1.toShort())
        buffer.putShort(1.toShort())
        buffer.putInt(sampleRate)
        buffer.putInt(sampleRate * 2)
        buffer.putShort(2.toShort())
        buffer.putShort(16.toShort())
        buffer.put("data".toByteArray(Charsets.US_ASCII))
        buffer.putInt(dataSize)
        return buffer.array()
    }

    private fun createY4mVideoBytes(width: Int, height: Int, fps: Int, frameCount: Int): ByteArray {
        val header = "YUV4MPEG2 W$width H$height F$fps:1 Ip A1:1 C420\n".toByteArray(Charsets.US_ASCII)
        val frameTag = "FRAME\n".toByteArray(Charsets.US_ASCII)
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
