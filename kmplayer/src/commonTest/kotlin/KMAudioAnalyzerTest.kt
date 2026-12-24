package dev.brahmkshatriya.kmplayer

import dev.brahmkshatriya.kmplayer.internal.KMGstreamerSpectrumAnalyzer
import dev.brahmkshatriya.kmplayer.internal.KMPcmClockState
import dev.brahmkshatriya.kmplayer.internal.KMPcmFrameClock
import dev.brahmkshatriya.kmplayer.internal.KMPcmSpectrumAnalyzer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.Volatile
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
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
    fun pcmAnalyzerUsesHannWindowFullScaleSinusoidUnitsAndWindowPeak() = runTest {
        val config = KMAudioAnalyzerConfig(fftSize = 256, updateRateHz = 32, smoothing = 0f, includeWaveform = true)
        val analyzer = KMPcmSpectrumAnalyzer(config) {}
        try {
            val samples = FloatArray(512) { index ->
                (0.8 * sin(2.0 * PI * 4 * index / 256)).toFloat()
            }
            analyzer.offer(samples, 8192)
            val frame = withContext(Dispatchers.Default) {
                withTimeout(4.seconds) { analyzer.frames.filterNotNull().first() }
            }
            assertEquals(-1.94f, frame.magnitudesDb[4], absoluteTolerance = 0.1f)
            assertTrue(frame.magnitudesDb[4] > frame.magnitudesDb[22] + 60f)
            assertEquals(0.8f, checkNotNull(frame.peak), absoluteTolerance = 0.01f)
            assertEquals(config.fftSize, frame.waveform?.size)
        } finally {
            analyzer.close()
        }
    }

    @Test
    fun pacedAnalyzerReleasesBurstFramesAtPlaybackClockTimestamps() = runTest {
        class TestFrameClock : KMPcmFrameClock {
            @Volatile
            private var state = KMPcmClockState(
                clockGeneration = 1,
                positionUs = null,
                playing = false,
                speed = 1f,
            )
            private val wake = Channel<Unit>(Channel.CONFLATED)

            override fun currentState(): KMPcmClockState = state

            override suspend fun awaitChange() {
                wake.receive()
            }

            fun update(newState: KMPcmClockState) {
                state = newState
                wake.trySend(Unit)
            }
        }

        val clock = TestFrameClock()
        val analyzer = KMPcmSpectrumAnalyzer(
            KMAudioAnalyzerConfig(fftSize = 256, updateRateHz = 10, smoothing = 0f),
            frameClock = clock,
        ) {}
        try {
            // Burst 0.4s of 8 kHz audio: quiet first 0.2s, loud sine second 0.2s.
            val samples = FloatArray(3200) { i ->
                val amp = if (i < 1600) 0.1 else 0.85
                (amp * sin(2.0 * PI * 8.0 * i / 256.0)).toFloat()
            }
            analyzer.offer(samples, sampleRateHz = 8000, startPtsUs = 0L, clockGeneration = 1)

            // Clock is paused/unset: frames must stay queued, not burst out immediately.
            withContext(Dispatchers.Default) { delay(60) }
            assertNull(analyzer.frames.value)

            // Playhead at 100 ms should release the quiet early segment, not the loud tail.
            clock.update(KMPcmClockState(clockGeneration = 1, positionUs = 100_000L, playing = true, speed = 1f))
            val earlyFrame = withContext(Dispatchers.Default) {
                withTimeout(4.seconds) { analyzer.frames.filterNotNull().first() }
            }
            assertTrue(checkNotNull(earlyFrame.peak) < 0.25f, "Expected quiet early peak, got ${earlyFrame.peak}")

            // Advancing playhead into the loud second half releases the loud frame.
            clock.update(KMPcmClockState(clockGeneration = 1, positionUs = 350_000L, playing = true, speed = 1f))
            val lateFrame = withContext(Dispatchers.Default) {
                withTimeout(4.seconds) {
                    analyzer.frames.filterNotNull().first { (it.peak ?: 0f) > 0.6f }
                }
            }
            assertTrue(checkNotNull(lateFrame.peak) > 0.6f, "Expected loud late peak, got ${lateFrame.peak}")
        } finally {
            analyzer.close()
        }
    }
}
