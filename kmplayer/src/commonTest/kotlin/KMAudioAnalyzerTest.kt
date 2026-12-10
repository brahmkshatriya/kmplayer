package dev.brahmkshatriya.kmplayer

import dev.brahmkshatriya.kmplayer.internal.KMGstreamerSpectrumAnalyzer
import dev.brahmkshatriya.kmplayer.internal.KMPcmSpectrumAnalyzer
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class KMAudioAnalyzerTest {
    @Test
    fun playerCapabilitiesExposeMaxVolume() {
        assertEquals(1000.0, KMPlayer.MaxVolume)
        assertEquals(1000.0, KMPlayerCapabilities(backend = KMBackendKind.Media3, hls = true).maxVolume)
    }

    @Test
    fun configRequiresPowerOfTwoAndValidRate() {
        assertTrue(KMAudioAnalyzerConfig().isValid())
        assertFalse(KMAudioAnalyzerConfig(fftSize = 500).isValid())
        assertFalse(KMAudioAnalyzerConfig(updateRateHz = 0).isValid())
        assertFalse(KMAudioAnalyzerConfig(smoothing = 1f).isValid())
    }

    @Test
    fun gstreamerSpectrumUsesFullScaleSinusoidUnitsAndPublishesPeak() {
        val analyzer = KMGstreamerSpectrumAnalyzer(
            KMAudioAnalyzerConfig(fftSize = 1024, smoothing = 0f),
        ) {}
        try {
            // GStreamer's Hamming-windowed reading for a bin-centered sine with peak 0.8.
            val bins = FloatArray(512) { -120f }
            bins[4] = -13.31f
            analyzer.publish(48_000, bins, peak = 0.8f)

            val frame = checkNotNull(analyzer.frames.value)
            assertEquals(-1.94f, frame.magnitudesDb[4], absoluteTolerance = 0.03f)
            assertEquals(-120f, frame.magnitudesDb[8], absoluteTolerance = 0.001f)
            assertEquals(0.8f, frame.peak)
        } finally {
            analyzer.close()
        }
    }

    @Test
    fun fftFindsToneAtExpectedFrequency() = runTest {
        val analyzer = KMPcmSpectrumAnalyzer(
            KMAudioAnalyzerConfig(fftSize = 1024, updateRateHz = 30, smoothing = 0f, includeWaveform = true),
        ) {}
        try {
            val samples = FloatArray(2048) { i ->
                (0.8 * sin(2 * PI * 128.0 * i / 8192.0)).toFloat()
            }
            analyzer.offer(samples, 8192)
            val frame = withContext(Dispatchers.Default) {
                withTimeout(4.seconds) { analyzer.frames.filterNotNull().first() }
            }
            assertEquals(8f, frame.frequencyResolutionHz)
            assertTrue(frame.magnitudesDb[16] > -5f)
            assertTrue(frame.magnitudesDb[16] > frame.magnitudesDb[40] + 40f)
            assertTrue(frame.bandEnergy(120f..136f) > 0.2f)
            assertTrue(frame.bandEnergy(2000f..3000f) < 0.05f)
            assertEquals(1024, frame.waveform?.size)
        } finally {
            analyzer.close()
        }
    }

    @Test
    fun pcmAnalyzerMatchesGStreamerWindowAndAveragesInDecibels() = runTest {
        val config = KMAudioAnalyzerConfig(fftSize = 256, updateRateHz = 16, smoothing = 0f, includeWaveform = true)
        val analyzer = KMPcmSpectrumAnalyzer(config, matchGStreamer = true) {}
        try {
            // GStreamer transforms two 254-sample windows in this 512-sample interval.
            val samples = FloatArray(512) { index ->
                val gain = if (index < 254) 0.8 else 0.2
                (gain * sin(2.0 * PI * 4 * index / 254)).toFloat()
            }
            analyzer.offer(samples, 8192)
            val frame = withContext(Dispatchers.Default) {
                withTimeout(4.seconds) { analyzer.frames.filterNotNull().first() }
            }
            assertEquals(-7.99f, frame.magnitudesDb[4], absoluteTolerance = 0.02f)
            assertEquals(-15.34f, frame.magnitudesDb[5], absoluteTolerance = 0.02f)
            assertTrue(frame.magnitudesDb[22] < -100f)
            assertEquals(0.8f, checkNotNull(frame.peak), absoluteTolerance = 0.001f)
            assertEquals(config.fftSize, frame.waveform?.size)
        } finally {
            analyzer.close()
        }
    }
}
