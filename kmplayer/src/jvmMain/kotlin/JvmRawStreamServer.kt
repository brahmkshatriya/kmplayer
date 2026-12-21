package dev.brahmkshatriya.kmplayer.internal

import dev.brahmkshatriya.kmplayer.KMByteStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Ephemeral `127.0.0.1` HTTP/1.1 byte-range server exposing a [KMByteStream] to
 * native JVM backends (`AVFoundation` on macOS and `Media Foundation` on Windows)
 * without requiring native bridge ABI changes.
 */
internal class JvmRawStreamServer(
    private val stream: KMByteStream,
    mimeType: String?,
) : AutoCloseable {
    private val contentType = mimeType?.substringBefore(';')?.trim()?.takeIf(String::isNotEmpty)
        ?: "application/octet-stream"
    private val token = UUID.randomUUID().toString().replace("-", "")
    private val serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    private val closed = AtomicBoolean(false)
    private val activeSockets = Collections.synchronizedSet(mutableSetOf<Socket>())

    internal val url: String =
        "http://127.0.0.1:${serverSocket.localPort}/$token/media${mimeTypeToFileExtension(contentType)}"

    private val acceptThread = Thread(::acceptLoop, "KMPlayer-RawStream-${serverSocket.localPort}").apply {
        isDaemon = true
        start()
    }

    private fun acceptLoop() {
        while (!closed.get()) {
            val socket = try {
                serverSocket.accept()
            } catch (_: Throwable) {
                break
            }
            if (closed.get()) {
                runCatching { socket.close() }
                break
            }
            activeSockets += socket
            Thread({
                try {
                    handleClient(socket)
                } finally {
                    activeSockets.remove(socket)
                    runCatching { socket.close() }
                }
            }, "KMPlayer-RawStream-Client").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.soTimeout = 30_000
        val input = BufferedInputStream(socket.getInputStream())
        val output = socket.getOutputStream()

        val requestLine = readAsciiLine(input) ?: return
        val parts = requestLine.split(' ')
        if (parts.size < 2) {
            writeError(output, 400, "Bad Request")
            return
        }
        val method = parts[0].uppercase()
        val path = parts[1].substringBefore('?')
        var rangeHeader: String? = null
        while (true) {
            val line = readAsciiLine(input) ?: break
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0 && line.substring(0, colon).trim().equals("Range", ignoreCase = true)) {
                rangeHeader = line.substring(colon + 1).trim()
            }
        }

        if (!path.startsWith("/$token/")) {
            writeError(output, 403, "Forbidden")
            return
        }
        if (method != "GET" && method != "HEAD") {
            writeError(output, 405, "Method Not Allowed")
            return
        }

        val totalLength = stream.contentLength
        val acceptRanges = if (stream.seekable) "bytes" else "none"
        var start = 0L
        var end = if (totalLength != null && totalLength > 0L) totalLength - 1L else -1L
        var partial = false

        if (rangeHeader != null && stream.seekable) {
            val parsed = parseByteRange(rangeHeader, totalLength)
            if (parsed == null) {
                val extra = if (totalLength != null) "Content-Range: bytes */$totalLength\r\n" else ""
                writeError(output, 416, "Range Not Satisfiable", extra)
                return
            }
            start = parsed.first
            end = parsed.second
            partial = true
        }

        val lengthToSend: Long? = when {
            partial && end >= start -> end - start + 1L
            !partial && totalLength != null -> totalLength
            else -> null
        }

        val statusLine = if (partial) "HTTP/1.1 206 Partial Content" else "HTTP/1.1 200 OK"
        val headers = buildString {
            append(statusLine).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Accept-Ranges: ").append(acceptRanges).append("\r\n")
            if (partial) {
                val rangeEnd = if (end >= start) end.toString() else ""
                val totalStr = totalLength?.toString() ?: "*"
                if (rangeEnd.isNotEmpty()) {
                    append("Content-Range: bytes ").append(start).append('-').append(rangeEnd)
                        .append('/').append(totalStr).append("\r\n")
                }
            }
            if (lengthToSend != null) {
                append("Content-Length: ").append(lengthToSend).append("\r\n")
            }
            append("Connection: close\r\n\r\n")
        }
        output.write(headers.toByteArray(Charsets.US_ASCII))
        output.flush()
        if (method == "HEAD" || lengthToSend == 0L) return

        runBlocking {
            val reader = stream.open(offset = start, length = lengthToSend)
            try {
                var remaining = lengthToSend
                while (!closed.get()) {
                    val toRead = if (remaining == null) {
                        64 * 1024
                    } else {
                        if (remaining <= 0L) break
                        minOf(remaining, 64L * 1024L).toInt()
                    }
                    val chunk = reader.read(toRead) ?: break
                    if (chunk.isEmpty()) continue
                    val writeLen = if (remaining == null) chunk.size else minOf(chunk.size.toLong(), remaining).toInt()
                    output.write(chunk, 0, writeLen)
                    if (remaining != null) remaining -= writeLen.toLong()
                }
                output.flush()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Client disconnected or stream aborted while seeking/closing.
            } finally {
                runCatching { reader.close() }
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { serverSocket.close() }
        val sockets = synchronized(activeSockets) { activeSockets.toList() }
        sockets.forEach { runCatching { it.close() } }
        activeSockets.clear()
        acceptThread.interrupt()
    }
}

private fun readAsciiLine(input: BufferedInputStream): String? {
    val sb = StringBuilder()
    while (true) {
        val ch = input.read()
        if (ch == -1) return if (sb.isEmpty()) null else sb.toString()
        if (ch == '\n'.code) {
            if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') sb.setLength(sb.length - 1)
            return sb.toString()
        }
        if (sb.length < 8192) sb.append(ch.toChar())
    }
}

private fun writeError(output: OutputStream, status: Int, reason: String, extraHeaders: String = "") {
    val response = "HTTP/1.1 $status $reason\r\n${extraHeaders}Content-Length: 0\r\nConnection: close\r\n\r\n"
    runCatching {
        output.write(response.toByteArray(Charsets.US_ASCII))
        output.flush()
    }
}

private fun parseByteRange(header: String, totalLength: Long?): Pair<Long, Long>? {
    if (!header.startsWith("bytes=", ignoreCase = true)) return null
    val spec = header.substring(6).substringBefore(',').trim()
    val dash = spec.indexOf('-')
    if (dash < 0) return null
    val startText = spec.substring(0, dash).trim()
    val endText = spec.substring(dash + 1).trim()
    if (startText.isEmpty()) {
        val suffix = endText.toLongOrNull() ?: return null
        if (suffix <= 0L || totalLength == null || totalLength <= 0L) return null
        val start = (totalLength - suffix).coerceAtLeast(0L)
        return start to (totalLength - 1L)
    }
    val start = startText.toLongOrNull() ?: return null
    if (start < 0L) return null
    if (totalLength != null && start >= totalLength) return null
    val end = if (endText.isEmpty()) {
        if (totalLength != null) totalLength - 1L else -1L
    } else {
        val parsedEnd = endText.toLongOrNull() ?: return null
        if (parsedEnd < start) return null
        if (totalLength != null) minOf(parsedEnd, totalLength - 1L) else parsedEnd
    }
    return start to end
}

internal fun mimeTypeToFileExtension(mimeType: String?): String =
    when (mimeType?.substringBefore(';')?.trim()?.lowercase()) {
        "audio/mpeg", "audio/mp3" -> ".mp3"
        "audio/mp4", "audio/aac", "audio/x-m4a", "audio/m4a" -> ".m4a"
        "audio/ogg", "audio/opus", "application/ogg" -> ".ogg"
        "audio/flac", "audio/x-flac" -> ".flac"
        "audio/wav", "audio/x-wav", "audio/wave" -> ".wav"
        "audio/webm" -> ".webm"
        "video/mp4" -> ".mp4"
        "video/webm" -> ".webm"
        "video/x-matroska" -> ".mkv"
        "video/quicktime" -> ".mov"
        "video/mp2t" -> ".ts"
        "application/vnd.apple.mpegurl", "application/x-mpegurl" -> ".m3u8"
        else -> ""
    }
