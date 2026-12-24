package dev.brahmkshatriya.kmplayer.internal

import dev.brahmkshatriya.kmplayer.KMByteReader
import dev.brahmkshatriya.kmplayer.KMByteStream

/**
 * Pure-Kotlin RFC 7845 Ogg Opus -> ISO-BMFF MP4 (`Opus` + `dOps`) remuxer.
 *
 * Apple's AVFoundation (`AVPlayer`) decodes Opus natively inside MP4/M4A containers (iOS 17+ /
 * macOS 14+) but rejects Ogg containers (`.ogg` / `.opus`). Remuxing copies the untouched Opus
 * frames into a standard `ftyp` + `moov` + `mdat` container with exact `dOps` config, `elst`
 * pre-skip edit list, and RFC 6716 per-packet 48 kHz durations.
 */
internal object OggOpusToMp4Remuxer {
    private const val OPUS_CLOCK_RATE = 48_000
    private const val MIN_OGG_PAGE_HEADER = 27
    private const val DEFAULT_PRE_SKIP = 312

    fun shouldAttemptRemux(uri: String, mimeType: String?): Boolean {
        val mime = mimeType?.lowercase().orEmpty()
        if ("opus" in mime || mime == "audio/ogg" || mime == "application/ogg") return true
        val ext = uri.substringBefore('?').substringBefore('#').substringAfterLast('.').lowercase()
        return ext == "opus" || ext == "ogg" || ext == "oga"
    }

    fun looksLikeOggOpus(header: ByteArray): Boolean {
        if (header.size < MIN_OGG_PAGE_HEADER) return false
        if (!matchesAscii(header, 0, "OggS")) return false
        val segCount = header[26].toInt() and 0xFF
        val payloadStart = MIN_OGG_PAGE_HEADER + segCount
        if (payloadStart + 8 > header.size) return false
        return matchesAscii(header, payloadStart, "OpusHead")
    }

    /**
     * Remuxes an Ogg Opus byte stream into an ISO-BMFF MP4 byte array.
     * Returns `null` if [oggBytes] is not a valid single-stream Ogg Opus file.
     */
    fun remuxOrNull(oggBytes: ByteArray): ByteArray? {
        if (!looksLikeOggOpus(oggBytes)) return null
        val parsed = extractOggOpusPackets(oggBytes) ?: return null
        if (parsed.audioPackets.isEmpty()) return null
        return buildOpusMp4(parsed)
    }

    private class OpusHead(
        val version: Int,
        val channels: Int,
        val preSkip: Int,
        val inputSampleRate: Long,
        val outputGainQ78: Int,
        val mappingFamily: Int,
        val mappingTail: ByteArray,
    )

    private class ParsedOggOpus(
        val head: OpusHead,
        val audioPackets: List<ByteArray>,
        val packetDurations: IntArray,
        val totalDuration48k: Long,
    )

    private fun extractOggOpusPackets(data: ByteArray): ParsedOggOpus? {
        var pos = 0
        var head: OpusHead? = null
        var seenTags = false
        var lastGranule = 0L
        val packets = mutableListOf<ByteArray>()
        val packetAccum = ByteArrayBuilder()

        while (pos + MIN_OGG_PAGE_HEADER <= data.size) {
            if (!matchesAscii(data, pos, "OggS")) break
            val granule = readI64LE(data, pos + 6)
            val segCount = data[pos + 26].toInt() and 0xFF
            val segTableStart = pos + MIN_OGG_PAGE_HEADER
            val payloadStart = segTableStart + segCount
            if (payloadStart > data.size) break

            var segPayloadPos = payloadStart
            for (s in 0 until segCount) {
                val lace = data[segTableStart + s].toInt() and 0xFF
                if (segPayloadPos + lace > data.size) return null
                packetAccum.append(data, segPayloadPos, lace)
                segPayloadPos += lace
                if (lace < 255) {
                    val pkt = packetAccum.toByteArrayAndReset()
                    if (head == null) {
                        head = parseOpusHead(pkt) ?: return null
                    } else if (!seenTags) {
                        if (!matchesAscii(pkt, 0, "OpusTags")) return null
                        seenTags = true
                    } else if (pkt.isNotEmpty()) {
                        packets += pkt
                    }
                }
            }
            if (granule > 0L) lastGranule = granule
            pos = segPayloadPos
        }

        val validHead = head ?: return null
        if (packets.isEmpty()) return null

        val durations = IntArray(packets.size)
        var summedDuration = 0L
        for (i in packets.indices) {
            val dur = opusPacketDuration48k(packets[i])
            if (dur <= 0) return null
            durations[i] = dur
            summedDuration += dur.toLong()
        }

        // Trim the final packet duration if the Ogg EOS granule indicates end-trimming (RFC 7845).
        val effectiveTotal = if (lastGranule > 0L && lastGranule < summedDuration) {
            val trim = summedDuration - lastGranule
            val lastIdx = durations.lastIndex
            if (trim in 1L until durations[lastIdx].toLong()) {
                durations[lastIdx] = (durations[lastIdx] - trim.toInt()).coerceAtLeast(1)
            }
            lastGranule
        } else {
            summedDuration
        }

        return ParsedOggOpus(
            head = validHead,
            audioPackets = packets,
            packetDurations = durations,
            totalDuration48k = effectiveTotal,
        )
    }

    private fun parseOpusHead(pkt: ByteArray): OpusHead? {
        if (pkt.size < 19 || !matchesAscii(pkt, 0, "OpusHead")) return null
        val version = pkt[8].toInt() and 0xFF
        val channels = pkt[9].toInt() and 0xFF
        if (channels !in 1..255) return null
        val preSkip = readU16LE(pkt, 10)
        val inputRate = readU32LE(pkt, 12)
        val outputGain = readU16LE(pkt, 16)
        val mappingFamily = pkt[18].toInt() and 0xFF
        val tail = if (mappingFamily != 0 && pkt.size > 19) pkt.copyOfRange(19, pkt.size) else ByteArray(0)
        return OpusHead(
            version = version,
            channels = channels,
            preSkip = preSkip,
            inputSampleRate = inputRate,
            outputGainQ78 = outputGain,
            mappingFamily = mappingFamily,
            mappingTail = tail,
        )
    }

    /**
     * Computes exact 48 kHz sample count of an Opus packet from its RFC 6716 Section 3.1 TOC byte.
     */
    internal fun opusPacketDuration48k(packet: ByteArray): Int {
        if (packet.isEmpty()) return 0
        val toc = packet[0].toInt() and 0xFF
        val config = toc ushr 3
        val frameSamples = when {
            config < 12 -> when (config and 3) {
                0 -> 480 // 10 ms
                1 -> 960 // 20 ms
                2 -> 1920 // 40 ms
                else -> 2880 // 60 ms
            }
            config < 16 -> if ((config and 1) == 0) 480 else 960
            else -> when (config and 3) {
                0 -> 120 // 2.5 ms
                1 -> 240 // 5 ms
                2 -> 480 // 10 ms
                else -> 960 // 20 ms
            }
        }
        val frameCount = when (toc and 3) {
            0 -> 1
            1, 2 -> 2
            else -> {
                if (packet.size < 2) return 0
                packet[1].toInt() and 0x3F
            }
        }
        return frameSamples * frameCount
    }

    private fun buildOpusMp4(parsed: ParsedOggOpus): ByteArray {
        val ftyp = mp4Box(
            "ftyp",
            ByteArrayBuilder().apply {
                appendAscii("isom")
                appendU32BE(0x200)
                appendAscii("isom")
                appendAscii("iso2")
                appendAscii("mp41")
            }.toByteArray(),
        )

        val totalMediaSamples = parsed.packetDurations.fold(0L) { acc, d -> acc + d.toLong() }
        val preSkip = parsed.head.preSkip.coerceAtLeast(0).toLong()
        val playableSamples = (parsed.totalDuration48k - preSkip).coerceAtLeast(1L)

        // Build moov twice: first with placeholder stco=0 to know exact moov size, then patch stco.
        val placeholderMoov = buildMoovBox(parsed, totalMediaSamples, preSkip, playableSamples, mdatDataOffset = 0L)
        val mdatDataOffset = ftyp.size.toLong() + placeholderMoov.size.toLong() + 8L
        val finalMoov = buildMoovBox(parsed, totalMediaSamples, preSkip, playableSamples, mdatDataOffset)

        val mdatPayloadSize = parsed.audioPackets.sumOf { it.size.toLong() }
        val totalBytes = ftyp.size + finalMoov.size + 8 + mdatPayloadSize.toInt()
        val out = ByteArrayBuilder(totalBytes)
        out.append(ftyp, 0, ftyp.size)
        out.append(finalMoov, 0, finalMoov.size)
        out.appendU32BE((mdatPayloadSize + 8L).toInt())
        out.appendAscii("mdat")
        for (pkt in parsed.audioPackets) {
            out.append(pkt, 0, pkt.size)
        }
        return out.toByteArray()
    }

    private fun buildMoovBox(
        parsed: ParsedOggOpus,
        totalMediaSamples: Long,
        preSkip: Long,
        playableSamples: Long,
        mdatDataOffset: Long,
    ): ByteArray {
        val mvhd = buildMvhdBox(playableSamples)
        val tkhd = buildTkhdBox(playableSamples)
        val edts = buildEdtsBox(preSkip, playableSamples)
        val mdia = buildMdiaBox(parsed, totalMediaSamples, mdatDataOffset)
        val trak = mp4Box("trak", concat(tkhd, edts, mdia))
        return mp4Box("moov", concat(mvhd, trak))
    }

    private fun buildMvhdBox(playableSamples: Long): ByteArray {
        val b = ByteArrayBuilder(100)
        b.appendU32BE(0) // version 0 + flags
        b.appendU32BE(0) // creation
        b.appendU32BE(0) // modification
        b.appendU32BE(OPUS_CLOCK_RATE) // timescale
        b.appendU32BE(playableSamples.coerceAtMost(0xFFFFFFFFL).toInt())
        b.appendU32BE(0x00010000) // rate 1.0
        b.appendU16BE(0x0100) // volume 1.0
        b.appendZeros(10)
        // Identity matrix
        b.appendU32BE(0x00010000); b.appendU32BE(0); b.appendU32BE(0)
        b.appendU32BE(0); b.appendU32BE(0x00010000); b.appendU32BE(0)
        b.appendU32BE(0); b.appendU32BE(0); b.appendU32BE(0x40000000)
        b.appendZeros(24) // pre_defined
        b.appendU32BE(2) // next_track_ID
        return mp4Box("mvhd", b.toByteArray())
    }

    private fun buildTkhdBox(playableSamples: Long): ByteArray {
        val b = ByteArrayBuilder(84)
        b.appendU32BE(0x00000003) // version 0, flags: track_enabled | track_in_movie
        b.appendU32BE(0) // creation
        b.appendU32BE(0) // modification
        b.appendU32BE(1) // track_ID
        b.appendU32BE(0) // reserved
        b.appendU32BE(playableSamples.coerceAtMost(0xFFFFFFFFL).toInt())
        b.appendZeros(8) // reserved
        b.appendU16BE(0) // layer
        b.appendU16BE(0) // alternate_group
        b.appendU16BE(0x0100) // audio volume 1.0
        b.appendU16BE(0) // reserved
        b.appendU32BE(0x00010000); b.appendU32BE(0); b.appendU32BE(0)
        b.appendU32BE(0); b.appendU32BE(0x00010000); b.appendU32BE(0)
        b.appendU32BE(0); b.appendU32BE(0); b.appendU32BE(0x40000000)
        b.appendU32BE(0) // width
        b.appendU32BE(0) // height
        return mp4Box("tkhd", b.toByteArray())
    }

    private fun buildEdtsBox(preSkip: Long, playableSamples: Long): ByteArray {
        val elst = ByteArrayBuilder(24)
        elst.appendU32BE(0) // version 0 + flags
        elst.appendU32BE(1) // entry_count
        elst.appendU32BE(playableSamples.coerceAtMost(0xFFFFFFFFL).toInt()) // segment_duration
        elst.appendU32BE(preSkip.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()) // media_time
        elst.appendU16BE(1) // media_rate_integer
        elst.appendU16BE(0) // media_rate_fraction
        return mp4Box("edts", mp4Box("elst", elst.toByteArray()))
    }

    private fun buildMdiaBox(
        parsed: ParsedOggOpus,
        totalMediaSamples: Long,
        mdatDataOffset: Long,
    ): ByteArray {
        val mdhd = ByteArrayBuilder(24).apply {
            appendU32BE(0) // version 0 + flags
            appendU32BE(0)
            appendU32BE(0)
            appendU32BE(OPUS_CLOCK_RATE)
            appendU32BE(totalMediaSamples.coerceAtMost(0xFFFFFFFFL).toInt())
            appendU16BE(0x55C4) // "und"
            appendU16BE(0)
        }.toByteArray()

        val hdlr = ByteArrayBuilder(37).apply {
            appendU32BE(0)
            appendU32BE(0)
            appendAscii("soun")
            appendZeros(12)
            appendAscii("SoundHandler")
            appendByte(0)
        }.toByteArray()

        val smhd = ByteArray(8)
        val urlBox = mp4Box("url ", byteArrayOf(0, 0, 0, 1))
        val dref = mp4Box(
            "dref",
            ByteArrayBuilder(8 + urlBox.size).apply {
                appendU32BE(0)
                appendU32BE(1)
                append(urlBox, 0, urlBox.size)
            }.toByteArray(),
        )
        val dinf = mp4Box("dinf", dref)
        val stbl = buildStblBox(parsed, mdatDataOffset)
        val minf = mp4Box("minf", concat(mp4Box("smhd", smhd), dinf, stbl))
        return mp4Box("mdia", concat(mp4Box("mdhd", mdhd), mp4Box("hdlr", hdlr), minf))
    }

    private fun buildStblBox(parsed: ParsedOggOpus, mdatDataOffset: Long): ByteArray {
        val head = parsed.head
        val dOps = ByteArrayBuilder(11 + head.mappingTail.size).apply {
            appendByte(0) // Version = 0 per Opus-in-ISO-BMFF spec
            appendByte(head.channels)
            appendU16BE(head.preSkip.takeIf { it > 0 } ?: DEFAULT_PRE_SKIP)
            appendU32BE(head.inputSampleRate.toInt())
            appendU16BE(head.outputGainQ78)
            appendByte(head.mappingFamily)
            if (head.mappingTail.isNotEmpty()) append(head.mappingTail, 0, head.mappingTail.size)
        }.toByteArray()
        val dOpsBox = mp4Box("dOps", dOps)

        val opusEntry = ByteArrayBuilder(28 + dOpsBox.size).apply {
            appendZeros(6)
            appendU16BE(1) // data_reference_index
            appendZeros(8)
            appendU16BE(head.channels)
            appendU16BE(16) // sampleSize
            appendU16BE(0)
            appendU16BE(0)
            appendU32BE(OPUS_CLOCK_RATE shl 16) // 48000 in 16.16 fixed point
            append(dOpsBox, 0, dOpsBox.size)
        }.toByteArray()
        val stsd = mp4Box(
            "stsd",
            ByteArrayBuilder(8 + 8 + opusEntry.size).apply {
                appendU32BE(0)
                appendU32BE(1)
                val entryBox = mp4Box("Opus", opusEntry)
                append(entryBox, 0, entryBox.size)
            }.toByteArray(),
        )

        // Run-length encode stts entries.
        val sttsRuns = mutableListOf<Pair<Int, Int>>()
        for (dur in parsed.packetDurations) {
            val last = sttsRuns.lastOrNull()
            if (last != null && last.second == dur) {
                sttsRuns[sttsRuns.lastIndex] = (last.first + 1) to dur
            } else {
                sttsRuns += 1 to dur
            }
        }
        val stts = mp4Box(
            "stts",
            ByteArrayBuilder(8 + sttsRuns.size * 8).apply {
                appendU32BE(0)
                appendU32BE(sttsRuns.size)
                for ((count, delta) in sttsRuns) {
                    appendU32BE(count)
                    appendU32BE(delta)
                }
            }.toByteArray(),
        )

        val stsc = mp4Box(
            "stsc",
            ByteArrayBuilder(20).apply {
                appendU32BE(0)
                appendU32BE(1) // 1 entry: all samples in single chunk 1
                appendU32BE(1) // first_chunk
                appendU32BE(parsed.audioPackets.size) // samples_per_chunk
                appendU32BE(1) // sample_description_index
            }.toByteArray(),
        )

        val stsz = mp4Box(
            "stsz",
            ByteArrayBuilder(12 + parsed.audioPackets.size * 4).apply {
                appendU32BE(0)
                appendU32BE(0) // variable sample size
                appendU32BE(parsed.audioPackets.size)
                for (pkt in parsed.audioPackets) {
                    appendU32BE(pkt.size)
                }
            }.toByteArray(),
        )

        val stco = mp4Box(
            "stco",
            ByteArrayBuilder(12).apply {
                appendU32BE(0)
                appendU32BE(1)
                appendU32BE(mdatDataOffset.toInt())
            }.toByteArray(),
        )

        // Pre-roll sample group (roll, distance = -4 packets / ~80ms) per Opus-in-ISO-BMFF spec.
        val sgpd = mp4Box(
            "sgpd",
            ByteArrayBuilder(18).apply {
                appendU32BE(0x01000000) // version 1
                appendAscii("roll")
                appendU32BE(2) // default_length
                appendU32BE(1) // entry_count
                appendU16BE((-4).toShort().toInt() and 0xFFFF)
            }.toByteArray(),
        )
        val sbgp = mp4Box(
            "sbgp",
            ByteArrayBuilder(20).apply {
                appendU32BE(0)
                appendAscii("roll")
                appendU32BE(1)
                appendU32BE(parsed.audioPackets.size)
                appendU32BE(1)
            }.toByteArray(),
        )

        return mp4Box("stbl", concat(stsd, stts, stsc, stsz, stco, sgpd, sbgp))
    }

    private fun mp4Box(type: String, content: ByteArray): ByteArray {
        val out = ByteArray(8 + content.size)
        val total = out.size
        out[0] = ((total ushr 24) and 0xFF).toByte()
        out[1] = ((total ushr 16) and 0xFF).toByte()
        out[2] = ((total ushr 8) and 0xFF).toByte()
        out[3] = (total and 0xFF).toByte()
        for (i in 0 until 4) out[4 + i] = type[i].code.toByte()
        content.copyInto(out, 8)
        return out
    }

    private fun concat(vararg chunks: ByteArray): ByteArray {
        val total = chunks.sumOf { it.size }
        val out = ByteArray(total)
        var pos = 0
        for (chunk in chunks) {
            chunk.copyInto(out, pos)
            pos += chunk.size
        }
        return out
    }

    private fun matchesAscii(buf: ByteArray, offset: Int, expected: String): Boolean {
        if (offset < 0 || offset + expected.length > buf.size) return false
        for (i in expected.indices) {
            if (buf[offset + i].toInt() != expected[i].code) return false
        }
        return true
    }

    private fun readU16LE(buf: ByteArray, off: Int): Int =
        (buf[off].toInt() and 0xFF) or ((buf[off + 1].toInt() and 0xFF) shl 8)

    private fun readU32LE(buf: ByteArray, off: Int): Long =
        (buf[off].toLong() and 0xFF) or
            ((buf[off + 1].toLong() and 0xFF) shl 8) or
            ((buf[off + 2].toLong() and 0xFF) shl 16) or
            ((buf[off + 3].toLong() and 0xFF) shl 24)

    private fun readI64LE(buf: ByteArray, off: Int): Long =
        readU32LE(buf, off) or (readU32LE(buf, off + 4) shl 32)
}

private class ByteArrayBuilder(initialCapacity: Int = 256) {
    private var buf = ByteArray(initialCapacity.coerceAtLeast(16))
    private var size = 0

    fun append(src: ByteArray, offset: Int, length: Int) {
        if (length <= 0) return
        ensureCapacity(size + length)
        src.copyInto(buf, size, offset, offset + length)
        size += length
    }

    fun appendByte(v: Int) {
        ensureCapacity(size + 1)
        buf[size++] = (v and 0xFF).toByte()
    }

    fun appendU16BE(v: Int) {
        ensureCapacity(size + 2)
        buf[size++] = ((v ushr 8) and 0xFF).toByte()
        buf[size++] = (v and 0xFF).toByte()
    }

    fun appendU32BE(v: Int) {
        ensureCapacity(size + 4)
        buf[size++] = ((v ushr 24) and 0xFF).toByte()
        buf[size++] = ((v ushr 16) and 0xFF).toByte()
        buf[size++] = ((v ushr 8) and 0xFF).toByte()
        buf[size++] = (v and 0xFF).toByte()
    }

    fun appendAscii(s: String) {
        ensureCapacity(size + s.length)
        for (ch in s) buf[size++] = ch.code.toByte()
    }

    fun appendZeros(count: Int) {
        if (count <= 0) return
        ensureCapacity(size + count)
        buf.fill(0, size, size + count)
        size += count
    }

    fun toByteArray(): ByteArray = buf.copyOf(size)

    fun toByteArrayAndReset(): ByteArray {
        val result = buf.copyOf(size)
        size = 0
        return result
    }

    private fun ensureCapacity(required: Int) {
        if (required <= buf.size) return
        var next = buf.size * 2
        while (next < required) next *= 2
        buf = buf.copyOf(next)
    }
}

internal class InMemoryKMByteStream(
    private val bytes: ByteArray,
) : KMByteStream {
    override val contentLength: Long = bytes.size.toLong()
    override val seekable: Boolean = true

    override suspend fun open(offset: Long, length: Long?): KMByteReader {
        val start = offset.coerceIn(0L, bytes.size.toLong()).toInt()
        val end = if (length == null) {
            bytes.size
        } else {
            (start.toLong() + length.coerceAtLeast(0L)).coerceAtMost(bytes.size.toLong()).toInt()
        }
        return object : KMByteReader {
            private var pos = start

            override suspend fun read(maxBytes: Int): ByteArray? {
                if (pos >= end || maxBytes <= 0) return null
                val count = minOf(maxBytes, end - pos)
                val slice = bytes.copyOfRange(pos, pos + count)
                pos += count
                return slice
            }

            override suspend fun close() = Unit
        }
    }
}
