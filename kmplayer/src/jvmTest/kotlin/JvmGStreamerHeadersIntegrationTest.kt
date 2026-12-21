package dev.brahmkshatriya.kmplayer

import com.sun.net.httpserver.HttpServer
import dev.brahmkshatriya.kmplayer.internal.DiskKMMediaCache
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okio.FileSystem
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class JvmGStreamerHeadersIntegrationTest {
    @Test
    fun sendsCustomHeadersAndClearsOnSubsequentHeaderlessLoad(): Unit = runBlocking {
        val os = System.getProperty("os.name").lowercase()
        if (!os.contains("linux")) return@runBlocking

        val captured = CopyOnWriteArrayList<RecordedRequest>()
        val wavBytes = createSilentWavBytes()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val headers = exchange.requestHeaders.entries.associate { (key, value) ->
                key.lowercase() to value.joinToString(", ")
            }
            captured += RecordedRequest(exchange.requestURI.path, headers)
            exchange.responseHeaders.add("Content-Type", "audio/wav")
            exchange.sendResponseHeaders(200, wavBytes.size.toLong())
            exchange.responseBody.use { it.write(wavBytes) }
        }
        server.start()

        val playerResult = KMPlayer.create(
            KMPlayerConfig(requireHls = false, audioOnly = true, cache = null),
        )
        assertIs<KMResult.Success<KMPlayer>>(
            playerResult,
            "KMPlayer.create failed: ${(playerResult as? KMResult.Failure)?.error}",
        )
        val player = playerResult.value

        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            val withHeadersUrl = "$baseUrl/with-headers.wav"
            val customHeaders = mapOf(
                "Authorization" to "Bearer jvm-secret-token",
                "X-KMPlayer-Test" to "gst-jvm-ok",
                "User-Agent" to "KMPlayerJvmTest/1.0",
                "Cookie" to "session=jvm42; mode=audio",
            )
            assertIs<KMResult.Success<Unit>>(
                player.load(withHeadersUrl, playWhenReady = false, headers = customHeaders),
            )
            val firstState = withTimeout(10.seconds) {
                player.state.first {
                    it.uri == withHeadersUrl && (
                        it.mediaStatus == KMMediaStatus.Ready ||
                            it.mediaStatus == KMMediaStatus.Ended ||
                            it.mediaStatus == KMMediaStatus.Error
                    )
                }
            }
            assertNull(firstState.error, "Playback failed with error: ${firstState.error}")
            assertTrue(firstState.mediaStatus == KMMediaStatus.Ready || firstState.mediaStatus == KMMediaStatus.Ended)

            val noHeadersUrl = "$baseUrl/no-headers.wav"
            assertIs<KMResult.Success<Unit>>(
                player.load(noHeadersUrl, playWhenReady = false),
            )
            val secondState = withTimeout(10.seconds) {
                player.state.first {
                    it.uri == noHeadersUrl && (
                        it.mediaStatus == KMMediaStatus.Ready ||
                            it.mediaStatus == KMMediaStatus.Ended ||
                            it.mediaStatus == KMMediaStatus.Error
                    )
                }
            }
            assertNull(secondState.error, "Playback failed with error: ${secondState.error}")

            val firstRequest = captured.firstOrNull { it.path == "/with-headers.wav" }
            assertNotNull(firstRequest)
            assertEquals("Bearer jvm-secret-token", firstRequest.headers["authorization"])
            assertEquals("gst-jvm-ok", firstRequest.headers["x-kmplayer-test"])
            assertEquals("KMPlayerJvmTest/1.0", firstRequest.headers["user-agent"])
            assertEquals("session=jvm42; mode=audio", firstRequest.headers["cookie"])

            val secondRequest = captured.firstOrNull { it.path == "/no-headers.wav" }
            assertNotNull(secondRequest)
            assertNull(secondRequest.headers["authorization"])
            assertNull(secondRequest.headers["x-kmplayer-test"])
            assertNull(secondRequest.headers["cookie"])
        } finally {
            player.close()
            server.stop(0)
        }
    }

    @Test
    fun diskCacheForwardsHeadersAndIsolatesCacheEntries(): Unit = runBlocking {
        val wavA = createSilentWavBytes(durationMs = 200)
        val wavB = createSilentWavBytes(durationMs = 400)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/media.wav") { exchange ->
            val auth = exchange.requestHeaders.getFirst("Authorization")
            val payload = when (auth) {
                "Bearer token-a" -> wavA
                "Bearer token-b" -> wavB
                else -> {
                    exchange.sendResponseHeaders(403, -1)
                    exchange.close()
                    return@createContext
                }
            }
            exchange.responseHeaders.add("Content-Type", "audio/wav")
            exchange.sendResponseHeaders(200, payload.size.toLong())
            exchange.responseBody.use { it.write(payload) }
        }
        server.start()

        val tempDir = Files.createTempDirectory("kmplayer-cache-headers-test")
        val cache = DiskKMMediaCache(tempDir.toString(), FileSystem.SYSTEM, KMCacheConfig())
        try {
            val url = "http://127.0.0.1:${server.address.port}/media.wav"
            val headersA = mapOf("Authorization" to "Bearer token-a")
            val headersB = mapOf("Authorization" to "Bearer token-b")

            assertNull(cache.cachedUri(url, headersA))
            cache.store(url, headersA)
            val cachedA = withTimeout(5.seconds) {
                var found: String? = null
                while (found == null) {
                    found = cache.cachedUri(url, headersA)
                    if (found == null) delay(20.milliseconds)
                }
                found
            }

            assertNull(cache.cachedUri(url, headersB))
            assertNull(cache.cachedUri(url, emptyMap()))

            cache.store(url, headersB)
            val cachedB = withTimeout(5.seconds) {
                var found: String? = null
                while (found == null) {
                    found = cache.cachedUri(url, headersB)
                    if (found == null) delay(20.milliseconds)
                }
                found
            }
            assertTrue(cachedA != cachedB)
        } finally {
            cache.close()
            server.stop(0)
            tempDir.toFile().deleteRecursively()
        }
    }

    private data class RecordedRequest(
        val path: String,
        val headers: Map<String, String>,
    )

    private fun createSilentWavBytes(sampleRate: Int = 44100, durationMs: Int = 500): ByteArray {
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
}
