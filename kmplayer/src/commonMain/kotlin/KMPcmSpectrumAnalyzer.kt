package dev.brahmkshatriya.kmplayer.internal

import dev.brahmkshatriya.kmplayer.KMAudioAnalyzer
import dev.brahmkshatriya.kmplayer.KMAudioAnalyzerConfig
import dev.brahmkshatriya.kmplayer.KMAudioFrame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/** Receives small PCM chunks; FFT work runs on a separate, conflated worker. */
internal class KMPcmSpectrumAnalyzer(
    private val config: KMAudioAnalyzerConfig,
    private val matchGStreamer: Boolean = false,
    private val onClose: () -> Unit,
) : KMAudioAnalyzer {
    private val mutableFrames = MutableStateFlow<KMAudioFrame?>(null)
    override val frames: StateFlow<KMAudioFrame?> = mutableFrames
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private data class Chunk(val generation: Int, val sampleRateHz: Int, val samples: FloatArray)
    private val pending = Channel<Chunk>(Channel.CONFLATED)
    @Volatile private var stopped = false
    @Volatile private var generation = 0
    private var observedGeneration = -1
    private var rate = 0
    private val window = FloatArray(config.fftSize)
    // GStreamer includes the Nyquist bin, so N = 2 * (bands - 1).
    private val fftSize = if (matchGStreamer) config.fftSize - 2 else config.fftSize
    private val fft = KMRealFft(fftSize)
    private val weights = DoubleArray(fftSize) { index ->
        if (matchGStreamer) 0.53836 - 0.46164 * cos(2.0 * PI * index / fftSize)
        else 0.5 - 0.5 * cos(2.0 * PI * index / (fftSize - 1))
    }
    private val input = DoubleArray(fftSize)
    private val magnitudes = FloatArray(config.fftSize / 2)
    private val accumulatedDb = FloatArray(magnitudes.size)
    private val intervalNanos = 1_000_000_000L / config.updateRateHz
    private var intervalSamples = 0
    private var intervalRemainder = 0L
    private var intervalError = 0L
    private var intervalFfts = 0
    private var intervalPeak = 0f
    private var nextSample = 0
    private var filled = 0
    private var sinceFrame = 0
    private val previous = FloatArray(magnitudes.size)

    init {
        scope.launch {
            for (chunk in pending) accept(chunk)
        }
    }

    /** Safe to call from an audio callback. Samples are owned by the caller after this returns. */
    internal fun offer(samples: FloatArray, sampleRateHz: Int) {
        if (!stopped && samples.isNotEmpty() && sampleRateHz > 0) {
            pending.trySend(Chunk(generation, sampleRateHz, samples.copyOf()))
        }
    }

    /** Transfers ownership of a newly allocated chunk; avoid a second audio-thread copy. */
    internal fun offerOwned(samples: FloatArray, sampleRateHz: Int) {
        if (!stopped && samples.isNotEmpty() && sampleRateHz > 0) {
            pending.trySend(Chunk(generation, sampleRateHz, samples))
        }
    }

    internal fun reset() {
        if (!stopped) {
            generation++
            mutableFrames.value = null
        }
    }

    private fun accept(chunk: Chunk) {
        if (stopped || chunk.generation != generation) return
        val sampleRate = chunk.sampleRateHz
        if (rate != sampleRate || observedGeneration != chunk.generation) {
            observedGeneration = chunk.generation
            rate = sampleRate
            nextSample = 0
            filled = 0
            sinceFrame = 0
            window.fill(0f)
            accumulatedDb.fill(0f)
            intervalSamples = (intervalNanos * rate / 1_000_000_000L).toInt().coerceAtLeast(1)
            intervalRemainder = intervalNanos * rate % 1_000_000_000L
            intervalError = 0
            intervalFfts = 0
            intervalPeak = 0f
            previous.fill(0f)
            mutableFrames.value = null
        }
        val hop = (sampleRate / config.updateRateHz).coerceAtLeast(1)
        for (value in chunk.samples) {
            if (stopped || chunk.generation != generation) return
            val sample = value.coerceIn(-1f, 1f)
            window[nextSample] = sample
            nextSample = (nextSample + 1) % window.size
            if (filled < window.size) filled++
            sinceFrame++
            val frame = if (matchGStreamer) {
                collectInterval(sample)
            } else if (filled == window.size && sinceFrame >= hop) {
                sinceFrame = 0
                transformWindow()
                makeFrame()
            } else null
            if (frame != null) {
                if (stopped || chunk.generation != generation) return
                mutableFrames.value = frame
            }
        }
    }

    private fun collectInterval(sample: Float): KMAudioFrame? {
        intervalPeak = maxOf(intervalPeak, abs(sample))
        val intervalComplete = sinceFrame == intervalSamples
        // GStreamer averages the dB readings of full FFTs within each interval.
        // A shorter interval uses the latest window even if it overlaps the previous one.
        if (sinceFrame % fftSize == 0 || (intervalComplete && intervalFfts == 0)) {
            transformWindow()
            for (bin in accumulatedDb.indices) {
                accumulatedDb[bin] += amplitudeDb(magnitudes[bin] / fftSize)
            }
            intervalFfts++
        }
        if (!intervalComplete) return null
        val frame = makeFrame()
        sinceFrame = 0
        intervalFfts = 0
        intervalPeak = 0f
        accumulatedDb.fill(0f)
        intervalSamples = (intervalNanos * rate / 1_000_000_000L).toInt().coerceAtLeast(1)
        if (intervalError >= 1_000_000_000L) {
            intervalError -= 1_000_000_000L
            intervalSamples++
        }
        intervalError += intervalRemainder
        return frame
    }

    private fun transformWindow() {
        for (index in input.indices) {
            input[index] = window[(nextSample + window.size - fftSize + index) % window.size] * weights[index]
        }
        fft.magnitudes(input, magnitudes)
    }

    private fun makeFrame(): KMAudioFrame {
        val size = window.size
        var energy = 0.0
        var peak = 0f
        val waveform = if (config.includeWaveform) FloatArray(size) else null
        for (i in 0 until size) {
            val sample = window[(nextSample + i) % size]
            waveform?.set(i, sample)
            energy += sample * sample
            peak = maxOf(peak, abs(sample))
        }
        val magnitudesDb = FloatArray(size / 2)
        for (bin in magnitudesDb.indices) {
            val magnitude = if (matchGStreamer) {
                10f.pow(normalizeGStreamerMagnitudeDb(accumulatedDb[bin] / intervalFfts) / 20f)
            } else magnitudes[bin] * (4f / size)
            val smooth = previous[bin] * config.smoothing + magnitude * (1f - config.smoothing)
            previous[bin] = smooth
            magnitudesDb[bin] = amplitudeDb(smooth).coerceAtMost(0f)
        }
        return KMAudioFrame(rate, size, magnitudesDb, waveform,
            sqrt(energy / size).toFloat().coerceIn(0f, 1f), if (matchGStreamer) intervalPeak else peak)
    }

    private fun amplitudeDb(amplitude: Float): Float = 20f * log10(amplitude.coerceAtLeast(1e-6f))

    override fun close() {
        if (stopped) return
        stopped = true
        pending.close()
        scope.cancel()
        mutableFrames.value = null
        onClose()
    }
}
