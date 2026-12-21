@file:OptIn(ExperimentalForeignApi::class)

package dev.brahmkshatriya.kmplayer

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.buffer
import okio.use
import platform.posix.getenv
import platform.posix.getpid
import platform.posix.system
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class LinuxGStreamerHeadersIntegrationTest {
    @Test
    fun nativeGStreamerSendsCustomHeadersAndClearsOnHeaderlessLoad(): Unit = runBlocking {
        val root = "/tmp/kmplayer-gst-headers-${getpid()}".toPath()
        val serverScript = root / "server.py"
        val portFile = root / "port.txt"
        val logFile = root / "headers.tsv"
        val pidFile = root / "pid.txt"

        FileSystem.SYSTEM.createDirectories(root)
        writeUtf8(
            serverScript.toString(),
            """
            import struct
            from http.server import BaseHTTPRequestHandler, HTTPServer

            sample_rate = 44100
            num_samples = sample_rate // 2
            data_size = num_samples * 2
            wav_header = struct.pack(
                '<4sI4s4sIHHIIHH4sI',
                b'RIFF', 36 + data_size, b'WAVE',
                b'fmt ', 16, 1, 1, sample_rate, sample_rate * 2, 2, 16,
                b'data', data_size,
            )
            wav_bytes = wav_header + (b'\x00' * data_size)

            class Handler(BaseHTTPRequestHandler):
                def do_GET(self):
                    auth = self.headers.get('Authorization', '')
                    x_test = self.headers.get('X-KMPlayer-Test', '')
                    ua = self.headers.get('User-Agent', '')
                    cookie = self.headers.get('Cookie', '')
                    with open(${pyQuote(logFile.toString())}, 'a', encoding='utf-8') as f:
                        f.write(f'{self.path}\t{auth}\t{x_test}\t{ua}\t{cookie}\n')
                    self.send_response(200)
                    self.send_header('Content-Type', 'audio/wav')
                    self.send_header('Content-Length', str(len(wav_bytes)))
                    self.end_headers()
                    self.wfile.write(wav_bytes)

                def log_message(self, *args):
                    pass

            server = HTTPServer(('127.0.0.1', 0), Handler)
            with open(${pyQuote(portFile.toString())}, 'w', encoding='utf-8') as pf:
                pf.write(str(server.server_address[1]))
            server.serve_forever()
            """.trimIndent(),
        )

        val python = findPython3()
        check(
            system(
                "(${shellQuote(python)} ${shellQuote(serverScript.toString())} >/dev/null 2>&1 & echo $! >${shellQuote(pidFile.toString())})",
            ) == 0,
        ) { "Could not start local Python WAV server" }

        val playerResult = KMPlayer.create(
            KMPlayerConfig(requireHls = false, audioOnly = true, cache = null),
        )
        assertIs<KMResult.Success<KMPlayer>>(playerResult)
        val player = playerResult.value

        try {
            val port = withTimeout(5.seconds) {
                while (!FileSystem.SYSTEM.exists(portFile)) delay(20.milliseconds)
                readUtf8(portFile.toString()).trim().toInt()
            }
            val baseUrl = "http://127.0.0.1:$port"
            val withHeadersUrl = "$baseUrl/with-headers.wav"
            val customHeaders = mapOf(
                "Authorization" to "Bearer native-tok",
                "X-KMPlayer-Test" to "gst-c-ok",
                "User-Agent" to "KMPlayerNativeTest/1.0",
                "Cookie" to "sid=gst42; theme=dark",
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

            val lines = readUtf8(logFile.toString()).lineSequence().filter(String::isNotBlank).toList()
            val withRow = lines.first { it.startsWith("/with-headers.wav\t") }.split('\t')
            assertEquals("Bearer native-tok", withRow[1])
            assertEquals("gst-c-ok", withRow[2])
            assertEquals("KMPlayerNativeTest/1.0", withRow[3])
            assertEquals("sid=gst42; theme=dark", withRow[4])

            val noRow = lines.first { it.startsWith("/no-headers.wav\t") }.split('\t')
            assertEquals("", noRow[1])
            assertEquals("", noRow[2])
            assertFalse(noRow[3].contains("KMPlayerNativeTest/1.0"))
            assertEquals("", noRow[4])
        } finally {
            player.close()
            system("kill $(cat ${shellQuote(pidFile.toString())}) 2>/dev/null || true")
            system("rm -rf -- ${shellQuote(root.toString())}")
        }
    }

    private fun findPython3(): String {
        val path = getenv("PATH")?.toKString().orEmpty()
        for (dir in path.split(':')) {
            if (dir.isBlank()) continue
            val candidate = "$dir/python3"
            if (FileSystem.SYSTEM.exists(candidate.toPath())) return candidate
        }
        return "python3"
    }

    private fun writeUtf8(path: String, text: String) {
        FileSystem.SYSTEM.sink(path.toPath()).buffer().use { it.writeUtf8(text) }
    }

    private fun readUtf8(path: String): String =
        FileSystem.SYSTEM.source(path.toPath()).buffer().use { it.readUtf8() }

    private fun shellQuote(value: String): String = "'${value.replace("'", "'\\''")}'"

    private fun pyQuote(value: String): String =
        "\"${value.replace("\\", "\\\\").replace("\"", "\\\"")}\""
}
