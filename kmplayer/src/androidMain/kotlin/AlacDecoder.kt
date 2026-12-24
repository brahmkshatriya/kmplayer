package dev.brahmkshatriya.kmplayer.internal

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal data class AlacConfig(
    val frameLength: Int,
    val compatibleVersion: Int,
    val bitDepth: Int,
    val pb: Int,
    val mb: Int,
    val kb: Int,
    val numChannels: Int,
    val maxRun: Int,
    val maxFrameBytes: Int,
    val avgBitRate: Int,
    val sampleRate: Int,
) {
    companion object {
        fun parse(cookie: ByteArray): AlacConfig? {
            val offset = when {
                cookie.size >= 36 &&
                    cookie[4] == 'a'.code.toByte() &&
                    cookie[5] == 'l'.code.toByte() &&
                    cookie[6] == 'a'.code.toByte() &&
                    cookie[7] == 'c'.code.toByte() -> 12
                cookie.size >= 28 &&
                    cookie[0] == 0.toByte() &&
                    cookie[1] == 0.toByte() &&
                    cookie[2] == 0.toByte() &&
                    cookie[3] == 0.toByte() -> 4
                cookie.size >= 24 -> 0
                else -> return null
            }
            if (offset + 24 > cookie.size) return null
            val frameLength = readU32BE(cookie, offset)
            val compatibleVersion = cookie[offset + 4].toInt() and 0xFF
            val bitDepth = cookie[offset + 5].toInt() and 0xFF
            val pb = cookie[offset + 6].toInt() and 0xFF
            val mb = cookie[offset + 7].toInt() and 0xFF
            val kb = cookie[offset + 8].toInt() and 0xFF
            val numChannels = cookie[offset + 9].toInt() and 0xFF
            val maxRun = readU16BE(cookie, offset + 10)
            val maxFrameBytes = readU32BE(cookie, offset + 12)
            val avgBitRate = readU32BE(cookie, offset + 16)
            val sampleRate = readU32BE(cookie, offset + 20)
            if (compatibleVersion != 0 || frameLength <= 0 || frameLength > MAX_FRAME_LENGTH) return null
            if (bitDepth != 16 && bitDepth != 20 && bitDepth != 24 && bitDepth != 32) return null
            if (numChannels !in 1..8 || sampleRate <= 0) return null
            return AlacConfig(
                frameLength = frameLength,
                compatibleVersion = compatibleVersion,
                bitDepth = bitDepth,
                pb = pb,
                mb = mb,
                kb = kb,
                numChannels = numChannels,
                maxRun = maxRun.coerceAtLeast(1),
                maxFrameBytes = maxFrameBytes,
                avgBitRate = avgBitRate,
                sampleRate = sampleRate,
            )
        }

        private const val MAX_FRAME_LENGTH = 65_536

        private fun readU16BE(buf: ByteArray, offset: Int): Int =
            ((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)

        private fun readU32BE(buf: ByteArray, offset: Int): Int =
            ((buf[offset].toInt() and 0xFF) shl 24) or
                ((buf[offset + 1].toInt() and 0xFF) shl 16) or
                ((buf[offset + 2].toInt() and 0xFF) shl 8) or
                (buf[offset + 3].toInt() and 0xFF)
    }
}

/**
 * Pure-Kotlin Apple Lossless Audio Codec (ALAC) frame decoder supporting 1–8 channels and
 * 16/20/24/32-bit lossless PCM output.
 */
internal class AlacFrameDecoder(
    val config: AlacConfig,
    private val force16BitOutput: Boolean = false,
) {
    private val maxSamples = config.frameLength
    private val channels = Array(config.numChannels) { IntArray(maxSamples) }
    private val residuals0 = IntArray(maxSamples)
    private val residuals1 = IntArray(maxSamples)
    private val shift0 = IntArray(maxSamples)
    private val shift1 = IntArray(maxSamples)
    private val coefs0 = IntArray(MAX_LPC_ORDER)
    private val coefs1 = IntArray(MAX_LPC_ORDER)

    val outputBytesPerSample: Int = if (force16BitOutput) {
        2
    } else {
        when (config.bitDepth) {
            16 -> 2
            20, 24 -> 3
            32 -> 4
            else -> 2
        }
    }

    fun maxOutputFrameBytes(): Int = maxSamples * config.numChannels * outputBytesPerSample

    /**
     * Decodes a single ALAC access unit into interleaved little-endian PCM bytes written into [out].
     * Returns the number of PCM bytes written.
     */
    fun decodeFrame(packet: ByteArray, packetOffset: Int, packetLength: Int, out: ByteBuffer): Int {
        if (packetLength <= 0) return 0
        val bits = AlacBitReader(packet, packetOffset, packetLength)
        var channelIndex = 0
        var numSamples = -1

        while (bits.remainingBits() >= 3) {
            val tag = bits.readBits(3)
            if (tag == ID_END) break
            when (tag) {
                ID_SCE, ID_LFE -> {
                    val decoded = decodeElement(bits, channelIndex, isStereo = false)
                    if (decoded < 0) return -1
                    if (numSamples < 0) numSamples = decoded
                    channelIndex += 1
                }
                ID_CPE -> {
                    val decoded = decodeElement(bits, channelIndex, isStereo = true)
                    if (decoded < 0) return -1
                    if (numSamples < 0) numSamples = decoded
                    channelIndex += 2
                }
                ID_DSE -> skipDataStreamElement(bits)
                ID_FIL -> skipFillElement(bits)
                ID_CCE, ID_PCE -> return -1
                else -> return -1
            }
        }

        if (numSamples <= 0 || channelIndex != config.numChannels) return 0
        return writeInterleavedPcm(numSamples, out)
    }

    private fun decodeElement(
        bits: AlacBitReader,
        channelStart: Int,
        isStereo: Boolean,
    ): Int {
        val chCount = if (isStereo) 2 else 1
        if (channelStart + chCount > config.numChannels) return -1

        bits.readBits(4) // elementInstanceTag
        val unused = bits.readBits(12)
        if (unused != 0) return -1
        val hasSize = bits.readBit()
        val extraBytes = bits.readBits(2)
        val isNotCompressed = bits.readBit()
        val numSamples = if (hasSize != 0) bits.readBits(32) else config.frameLength
        if (numSamples <= 0 || numSamples > maxSamples) return -1

        val extraBits = extraBytes * 8
        if (extraBits >= config.bitDepth) return -1

        if (isNotCompressed != 0) {
            decodeVerbatim(bits, channelStart, chCount, numSamples)
            return numSamples
        }

        val mixBits = bits.readBits(8)
        val mixRes = bits.readBits(8)

        val mode0 = bits.readBits(4)
        val denShift0 = bits.readBits(4)
        val pbFactor0 = bits.readBits(3)
        val numCoefs0 = bits.readBits(5)
        for (j in 0 until numCoefs0) coefs0[j] = bits.readBits(16).toShort().toInt()

        var mode1 = 0
        var denShift1 = 0
        var pbFactor1 = 0
        var numCoefs1 = 0
        if (isStereo) {
            mode1 = bits.readBits(4)
            denShift1 = bits.readBits(4)
            pbFactor1 = bits.readBits(3)
            numCoefs1 = bits.readBits(5)
            for (j in 0 until numCoefs1) coefs1[j] = bits.readBits(16).toShort().toInt()
        }

        if (extraBits > 0) {
            readExtraShiftBits(bits, numSamples, extraBits, isStereo)
        }

        val chanBits = (config.bitDepth - extraBits + if (isStereo) 1 else 0).coerceAtMost(32)
        val pb0 = (config.pb * pbFactor0) / 4
        decodeAdaptiveGolomb(bits, residuals0, numSamples, chanBits, config.mb, pb0, config.kb, config.maxRun)
        val dst0 = channels[channelStart]
        applyPredictor(residuals0, dst0, numSamples, coefs0, numCoefs0, mode0, denShift0, chanBits)

        if (!isStereo) {
            if (extraBits > 0) mergeExtraBits(dst0, shift0, numSamples, extraBits)
            return numSamples
        }

        val pb1 = (config.pb * pbFactor1) / 4
        decodeAdaptiveGolomb(bits, residuals1, numSamples, chanBits, config.mb, pb1, config.kb, config.maxRun)
        val dst1 = channels[channelStart + 1]
        applyPredictor(residuals1, dst1, numSamples, coefs1, numCoefs1, mode1, denShift1, chanBits)
        unmixStereo(dst0, dst1, numSamples, mixBits, mixRes, extraBits)
        return numSamples
    }

    private fun decodeVerbatim(
        bits: AlacBitReader,
        channelStart: Int,
        chCount: Int,
        numSamples: Int,
    ) {
        val bitDepth = config.bitDepth
        val ch0 = channels[channelStart]
        if (chCount == 1) {
            for (i in 0 until numSamples) {
                ch0[i] = signExtend32(bits.readBits(bitDepth), bitDepth)
            }
            return
        }
        val ch1 = channels[channelStart + 1]
        for (i in 0 until numSamples) {
            ch0[i] = signExtend32(bits.readBits(bitDepth), bitDepth)
            ch1[i] = signExtend32(bits.readBits(bitDepth), bitDepth)
        }
    }

    private fun readExtraShiftBits(
        bits: AlacBitReader,
        numSamples: Int,
        extraBits: Int,
        isStereo: Boolean,
    ) {
        if (!isStereo) {
            for (i in 0 until numSamples) {
                shift0[i] = bits.readBits(extraBits)
            }
            return
        }
        for (i in 0 until numSamples) {
            shift0[i] = bits.readBits(extraBits)
            shift1[i] = bits.readBits(extraBits)
        }
    }

    private fun mergeExtraBits(dst: IntArray, shift: IntArray, numSamples: Int, extraBits: Int) {
        for (i in 0 until numSamples) {
            dst[i] = (dst[i] shl extraBits) or shift[i]
        }
    }

    private fun unmixStereo(
        ch0: IntArray,
        ch1: IntArray,
        numSamples: Int,
        mixBits: Int,
        mixRes: Int,
        extraBits: Int,
    ) {
        if (mixRes != 0) {
            for (i in 0 until numSamples) {
                val u = ch0[i]
                val v = ch1[i]
                val right = u - ((v * mixRes) shr mixBits)
                val left = v + right
                if (extraBits > 0) {
                    ch0[i] = (left shl extraBits) or shift0[i]
                    ch1[i] = (right shl extraBits) or shift1[i]
                } else {
                    ch0[i] = left
                    ch1[i] = right
                }
            }
        } else if (extraBits > 0) {
            for (i in 0 until numSamples) {
                ch0[i] = (ch0[i] shl extraBits) or shift0[i]
                ch1[i] = (ch1[i] shl extraBits) or shift1[i]
            }
        }
    }

    private fun writeInterleavedPcm(numSamples: Int, out: ByteBuffer): Int {
        val chCount = config.numChannels
        val order = CHANNEL_LAYOUTS[chCount]
        val startPos = out.position()
        out.order(ByteOrder.LITTLE_ENDIAN)
        if (force16BitOutput && config.bitDepth != 16) {
            val downShift = (config.bitDepth - 16).coerceAtLeast(0)
            for (i in 0 until numSamples) {
                for (c in 0 until chCount) {
                    out.putShort((channels[order[c]][i] shr downShift).toShort())
                }
            }
            return out.position() - startPos
        }
        when (config.bitDepth) {
            16 -> {
                for (i in 0 until numSamples) {
                    for (c in 0 until chCount) {
                        out.putShort(channels[order[c]][i].toShort())
                    }
                }
            }
            20 -> {
                for (i in 0 until numSamples) {
                    for (c in 0 until chCount) {
                        val s24 = channels[order[c]][i] shl 4
                        out.put((s24 and 0xFF).toByte())
                        out.put(((s24 ushr 8) and 0xFF).toByte())
                        out.put(((s24 ushr 16) and 0xFF).toByte())
                    }
                }
            }
            24 -> {
                for (i in 0 until numSamples) {
                    for (c in 0 until chCount) {
                        val s24 = channels[order[c]][i]
                        out.put((s24 and 0xFF).toByte())
                        out.put(((s24 ushr 8) and 0xFF).toByte())
                        out.put(((s24 ushr 16) and 0xFF).toByte())
                    }
                }
            }
            32 -> {
                for (i in 0 until numSamples) {
                    for (c in 0 until chCount) {
                        out.putInt(channels[order[c]][i])
                    }
                }
            }
        }
        return out.position() - startPos
    }

    private fun skipDataStreamElement(bits: AlacBitReader) {
        bits.readBits(4) // elementInstanceTag
        val alignFlag = bits.readBit()
        var count = bits.readBits(8)
        if (count == 255) count += bits.readBits(8)
        if (alignFlag != 0) bits.alignToByte()
        bits.skipBits(count * 8)
    }

    private fun skipFillElement(bits: AlacBitReader) {
        var count = bits.readBits(4)
        if (count == 15) count += bits.readBits(8) - 1
        bits.skipBits(count * 8)
    }

    companion object {
        private const val ID_SCE = 0
        private const val ID_CPE = 1
        private const val ID_CCE = 2
        private const val ID_LFE = 3
        private const val ID_DSE = 4
        private const val ID_PCE = 5
        private const val ID_FIL = 6
        private const val ID_END = 7
        private const val MAX_LPC_ORDER = 32

        // Maps standard Android/WAV output channel index -> ALAC bitstream element channel index.
        private val CHANNEL_LAYOUTS: Array<IntArray> = arrayOf(
            intArrayOf(),
            intArrayOf(0),
            intArrayOf(0, 1),
            intArrayOf(1, 2, 0),
            intArrayOf(1, 2, 0, 3),
            intArrayOf(1, 2, 0, 3, 4),
            intArrayOf(1, 2, 0, 5, 3, 4),
            intArrayOf(1, 2, 0, 6, 5, 3, 4),
            intArrayOf(1, 2, 0, 7, 5, 6, 3, 4),
        )
    }
}

private const val AG_QBSHIFT = 9
private const val AG_QB = 1 shl AG_QBSHIFT
private const val AG_MMULSHIFT = 2
private const val AG_MDNSHIFT = 9
private const val AG_MAX_PREFIX = 9
private const val AG_N_MAX_MEAN_CLAMP = 0xFFFFL
private const val AG_N_MEAN_CLAMP_VAL = 0xFFFFL
private const val AG_ZERO_BIT_OFFSET = 24
private const val AG_ZERO_MOFF = 16

internal fun decodeAdaptiveGolomb(
    bits: AlacBitReader,
    out: IntArray,
    numSamples: Int,
    bitSize: Int,
    mb0: Int,
    pb0: Int,
    kb0: Int,
    maxRun: Int,
) {
    var mb = mb0.toLong() and 0xFFFFFFFFL
    val pb = pb0.toLong() and 0xFFFFFFFFL
    var zmode = 0
    var idx = 0

    while (idx < numSamples) {
        val mShift = (mb ushr AG_QBSHIFT).toInt()
        val k = minOf(lg3a(mShift), kb0)
        val nUnsigned = (decodeGolombValue(bits, k, bitSize).toLong() and 0xFFFFFFFFL) + zmode.toLong()
        zmode = 0

        val absVal = ((nUnsigned + 1L) ushr 1).toInt()
        val signedVal = if ((nUnsigned and 1L) != 0L) -absVal else absVal
        out[idx++] = signedVal

        mb = pb * nUnsigned + mb - ((pb * mb) ushr AG_MDNSHIFT)
        if (nUnsigned > AG_N_MAX_MEAN_CLAMP) {
            mb = AG_N_MEAN_CLAMP_VAL
        }

        if ((mb shl AG_MMULSHIFT) < AG_QB.toLong() && idx < numSamples) {
            zmode = 1
            val mbInt = mb.toInt()
            val kZero = (mbInt.countLeadingZeroBits() - AG_ZERO_BIT_OFFSET + ((mbInt + AG_ZERO_MOFF) ushr 6))
                .coerceIn(0, kb0)
            val run = decodeGolombValue(bits, kZero, 16)
            val actualRun = minOf(run, numSamples - idx)
            for (r in 0 until actualRun) {
                out[idx++] = 0
            }
            if (run >= 0xFFFF) {
                zmode = 0
            }
            mb = 0L
        }
    }
    // Suppress unused maxRun warning while preserving config signature.
    if (maxRun < 0) return
}

private fun lg3a(x: Int): Int = 31 - (x + 3).countLeadingZeroBits()

private fun decodeGolombValue(bits: AlacBitReader, k: Int, maxBits: Int): Int {
    var prefix = 0
    while (prefix < AG_MAX_PREFIX && bits.readBit() == 1) {
        prefix++
    }
    if (prefix >= AG_MAX_PREFIX) {
        return bits.readBits(maxBits)
    }
    if (k <= 1) return prefix
    val m = (1 shl k) - 1
    val extra = bits.peekBits(k)
    return if (extra > 1) {
        bits.skipBits(k)
        prefix * m + extra - 1
    } else {
        bits.skipBits(k - 1)
        prefix * m
    }
}

internal fun applyPredictor(
    input: IntArray,
    output: IntArray,
    numSamples: Int,
    coefs: IntArray,
    numActive: Int,
    mode: Int,
    denShift: Int,
    chanBits: Int,
) {
    if (mode == 15) {
        unpredictBlock(input, output, numSamples, coefs, numActive, denShift, chanBits)
        unpredictOrder31(output, output, numSamples, chanBits)
        return
    }
    if (numActive == 31) {
        unpredictOrder31(input, output, numSamples, chanBits)
        return
    }
    unpredictBlock(input, output, numSamples, coefs, numActive, denShift, chanBits)
}

private fun unpredictOrder31(input: IntArray, output: IntArray, numSamples: Int, chanBits: Int) {
    if (numSamples <= 0) return
    var prev = input[0]
    output[0] = prev
    for (i in 1 until numSamples) {
        prev = signExtend32(prev + input[i], chanBits)
        output[i] = prev
    }
}

private fun unpredictBlock(
    input: IntArray,
    output: IntArray,
    numSamples: Int,
    coefs: IntArray,
    numActive: Int,
    denShift: Int,
    chanBits: Int,
) {
    if (numSamples <= 0) return
    if (numActive == 0) {
        if (input !== output) input.copyInto(output, 0, 0, numSamples)
        return
    }

    output[0] = input[0]
    val warmupEnd = minOf(numActive + 1, numSamples)
    for (i in 1 until warmupEnd) {
        output[i] = signExtend32(output[i - 1] + input[i], chanBits)
    }
    if (numSamples <= warmupEnd) return

    val denHalf = 1 shl (denShift - 1)
    for (i in warmupEnd until numSamples) {
        val top = output[i - numActive - 1]
        var sum = denHalf
        for (j in 0 until numActive) {
            sum += (output[i - 1 - j] - top) * coefs[j]
        }
        val residual = input[i]
        val predicted = signExtend32(top + residual + (sum shr denShift), chanBits)
        output[i] = predicted
        if (residual != 0) {
            adaptCoefficients(output, i, top, coefs, numActive, denShift, residual)
        }
    }
}

private fun adaptCoefficients(
    output: IntArray,
    index: Int,
    top: Int,
    coefs: IntArray,
    numActive: Int,
    denShift: Int,
    residual: Int,
) {
    var del = residual
    if (del > 0) {
        var j = numActive - 1
        while (j >= 0 && del > 0) {
            val diff = top - output[index - 1 - j]
            val sgn = signOf(diff)
            coefs[j] = (coefs[j] - sgn).toShort().toInt()
            del -= ((diff * sgn) shr denShift) * (numActive - j)
            j--
        }
    } else {
        var j = numActive - 1
        while (j >= 0 && del < 0) {
            val diff = top - output[index - 1 - j]
            val sgn = -signOf(diff)
            coefs[j] = (coefs[j] - sgn).toShort().toInt()
            del -= ((diff * sgn) shr denShift) * (numActive - j)
            j--
        }
    }
}

private fun signOf(v: Int): Int = when {
    v > 0 -> 1
    v < 0 -> -1
    else -> 0
}

internal fun signExtend32(value: Int, bits: Int): Int {
    val shift = 32 - bits
    return (value shl shift) shr shift
}

internal class AlacBitReader(
    private val data: ByteArray,
    private val startOffset: Int,
    length: Int,
) {
    private var bitPos: Int = 0
    private val totalBits: Int = length * 8

    fun remainingBits(): Int = (totalBits - bitPos).coerceAtLeast(0)

    fun readBit(): Int {
        if (bitPos >= totalBits) {
            bitPos++
            return 0
        }
        val byteIndex = startOffset + (bitPos ushr 3)
        val shift = 7 - (bitPos and 7)
        bitPos++
        return (data[byteIndex].toInt() ushr shift) and 1
    }

    fun peekBits(count: Int): Int {
        if (count <= 0) return 0
        var result = 0
        var pos = bitPos
        var rem = count
        while (rem > 0) {
            if (pos >= totalBits) {
                return result shl rem
            }
            val byteIndex = startOffset + (pos ushr 3)
            val bitOffset = pos and 7
            val avail = minOf(8 - bitOffset, rem)
            val mask = (1 shl avail) - 1
            val shift = 8 - bitOffset - avail
            val bits = (data[byteIndex].toInt() ushr shift) and mask
            result = (result shl avail) or bits
            pos += avail
            rem -= avail
        }
        return result
    }

    fun readBits(count: Int): Int {
        if (count <= 0) return 0
        val value = peekBits(count)
        bitPos += count
        return value
    }

    fun skipBits(count: Int) {
        if (count > 0) bitPos += count
    }

    fun alignToByte() {
        val rem = bitPos and 7
        if (rem != 0) bitPos += 8 - rem
    }
}
