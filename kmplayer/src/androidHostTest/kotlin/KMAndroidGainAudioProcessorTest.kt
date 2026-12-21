package dev.brahmkshatriya.kmplayer.internal

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import dev.brahmkshatriya.kmplayer.KMAudioAnalyzerConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class KMAndroidGainAudioProcessorTest {
    private fun configureProcessor(encoding: Int, channelCount: Int = 1): KMAndroidGainAudioProcessor =
        KMAndroidGainAudioProcessor().apply {
            configure(AudioProcessor.AudioFormat(48_000, channelCount, encoding))
            flush(AudioProcessor.StreamMetadata.DEFAULT)
        }

    @Test
    fun passthroughAtUnityGainPreservesPcm16Samples() {
        val processor = configureProcessor(C.ENCODING_PCM_16BIT)
        processor.gain = 1f
        val input = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder()).apply {
            putShort(10_000)
            putShort(-10_000)
            putShort(32_000)
            putShort(-32_000)
            flip()
        }
        processor.queueInput(input)
        val output = processor.output.order(ByteOrder.nativeOrder())
        assertEquals(10_000.toShort(), output.short)
        assertEquals((-10_000).toShort(), output.short)
        assertEquals(32_000.toShort(), output.short)
        assertEquals((-32_000).toShort(), output.short)
    }

    @Test
    fun boostsAndClipsPcm16Pcm24Pcm32AndFloat() {
        val pcm16 = configureProcessor(C.ENCODING_PCM_16BIT).apply { gain = 1.5f }
        pcm16.queueInput(
            ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder()).apply {
                putShort(10_000)
                putShort(-10_000)
                putShort(30_000)
                putShort(-30_000)
                flip()
            },
        )
        val out16 = pcm16.output.order(ByteOrder.nativeOrder())
        assertEquals(15_000.toShort(), out16.short)
        assertEquals((-15_000).toShort(), out16.short)
        assertEquals(Short.MAX_VALUE, out16.short)
        assertEquals(Short.MIN_VALUE, out16.short)

        val pcmFloat = configureProcessor(C.ENCODING_PCM_FLOAT).apply { gain = 1.5f }
        pcmFloat.queueInput(
            ByteBuffer.allocateDirect(16).order(ByteOrder.nativeOrder()).apply {
                putFloat(0.4f)
                putFloat(-0.4f)
                putFloat(0.8f)
                putFloat(-0.8f)
                flip()
            },
        )
        val outFloat = pcmFloat.output.order(ByteOrder.nativeOrder())
        assertEquals(0.6f, outFloat.float, absoluteTolerance = 1e-6f)
        assertEquals(-0.6f, outFloat.float, absoluteTolerance = 1e-6f)
        assertEquals(1f, outFloat.float, absoluteTolerance = 1e-6f)
        assertEquals(-1f, outFloat.float, absoluteTolerance = 1e-6f)

        val pcm32 = configureProcessor(C.ENCODING_PCM_32BIT).apply { gain = 1.5f }
        pcm32.queueInput(
            ByteBuffer.allocateDirect(12).order(ByteOrder.nativeOrder()).apply {
                putInt(1_000_000_000)
                putInt(2_000_000_000)
                putInt(-2_000_000_000)
                flip()
            },
        )
        val out32 = pcm32.output.order(ByteOrder.nativeOrder())
        assertEquals(1_500_000_000, out32.int)
        assertEquals(Int.MAX_VALUE, out32.int)
        assertEquals(Int.MIN_VALUE, out32.int)

        val pcm24 = configureProcessor(C.ENCODING_PCM_24BIT).apply { gain = 1.5f }
        val in24 = ByteBuffer.allocateDirect(6).order(ByteOrder.nativeOrder())
        val v1 = 4_000_000
        val v2 = 7_000_000
        val le = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN
        fun put24(buf: ByteBuffer, v: Int) {
            if (le) {
                buf.put((v and 0xff).toByte())
                buf.put(((v ushr 8) and 0xff).toByte())
                buf.put(((v ushr 16) and 0xff).toByte())
            } else {
                buf.put(((v ushr 16) and 0xff).toByte())
                buf.put(((v ushr 8) and 0xff).toByte())
                buf.put((v and 0xff).toByte())
            }
        }
        fun get24(buf: ByteBuffer): Int {
            val b0 = buf.get()
            val b1 = buf.get()
            val b2 = buf.get()
            return if (le) (b0.toInt() and 0xff) or ((b1.toInt() and 0xff) shl 8) or (b2.toInt() shl 16)
            else (b0.toInt() shl 16) or ((b1.toInt() and 0xff) shl 8) or (b2.toInt() and 0xff)
        }
        put24(in24, v1)
        put24(in24, v2)
        in24.flip()
        pcm24.queueInput(in24)
        val out24 = pcm24.output
        assertEquals(6_000_000, get24(out24))
        assertEquals(8_388_607, get24(out24))

        val pcm16Max = configureProcessor(C.ENCODING_PCM_16BIT).apply { gain = 10f }
        pcm16Max.queueInput(
            ByteBuffer.allocateDirect(6).order(ByteOrder.nativeOrder()).apply {
                putShort(1_000)
                putShort(5_000)
                putShort(-5_000)
                flip()
            },
        )
        val out16Max = pcm16Max.output.order(ByteOrder.nativeOrder())
        assertEquals(10_000.toShort(), out16Max.short)
        assertEquals(Short.MAX_VALUE, out16Max.short)
        assertEquals(Short.MIN_VALUE, out16Max.short)

        val pcmFloatMax = configureProcessor(C.ENCODING_PCM_FLOAT).apply { gain = 10f }
        pcmFloatMax.queueInput(
            ByteBuffer.allocateDirect(12).order(ByteOrder.nativeOrder()).apply {
                putFloat(0.05f)
                putFloat(0.25f)
                putFloat(-0.25f)
                flip()
            },
        )
        val outFloatMax = pcmFloatMax.output.order(ByteOrder.nativeOrder())
        assertEquals(0.5f, outFloatMax.float, absoluteTolerance = 1e-6f)
        assertEquals(1f, outFloatMax.float, absoluteTolerance = 1e-6f)
        assertEquals(-1f, outFloatMax.float, absoluteTolerance = 1e-6f)
    }

    @Test
    fun analysisTapBeforeGainProcessorReceivesUnboostedSignal() = runTest {
        val tap = KMAndroidAudioTap()
        val analyzer = KMPcmSpectrumAnalyzer(
            KMAudioAnalyzerConfig(fftSize = 256, updateRateHz = 30, smoothing = 0f),
        ) {}
        tap.analyzer = analyzer
        val tee = TeeAudioProcessor(tap).apply {
            configure(AudioProcessor.AudioFormat(8_000, 1, C.ENCODING_PCM_16BIT))
            flush(AudioProcessor.StreamMetadata.DEFAULT)
        }
        val gainProcessor = configureProcessor(C.ENCODING_PCM_16BIT).apply { gain = 1.5f }
        analyzer.use {
            val buffer = ByteBuffer.allocateDirect(1024).order(ByteOrder.nativeOrder())
            for (i in 0 until 512) {
                val sample = (0.5 * 32_768.0 * sin(2.0 * PI * 8.0 * i / 256.0)).toInt().toShort()
                buffer.putShort(sample)
            }
            buffer.flip()

            tee.queueInput(buffer)
            val tappedOut = tee.output.order(ByteOrder.nativeOrder())
            gainProcessor.queueInput(tappedOut)
            val boostedOut = gainProcessor.output.order(ByteOrder.nativeOrder())

            var boostedPeak = 0
            while (boostedOut.hasRemaining()) {
                val absSample = abs(boostedOut.short.toInt())
                if (absSample > boostedPeak) boostedPeak = absSample
            }
            assertTrue(boostedPeak > 23_000, "Expected 1.5x boosted PCM peak > 23000, was $boostedPeak")

            val frame = withContext(Dispatchers.Default) {
                withTimeout(4.seconds) { analyzer.frames.filterNotNull().first() }
            }
            assertEquals(0.5f, checkNotNull(frame.peak), absoluteTolerance = 0.02f)
        }
    }
}
