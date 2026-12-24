package dev.brahmkshatriya.kmplayer.internal

import dev.brahmkshatriya.kmplayer.KMAudioAnalyzer
import dev.brahmkshatriya.kmplayer.KMAudioAnalyzerConfig
import dev.brahmkshatriya.kmplayer.KMAudioFrame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sqrt

internal data class KMPcmClockState(
    val clockGeneration: Int,
    val positionUs: Long?,
    val playing: Boolean,
    val speed: Float,
)

internal interface KMPcmFrameClock {
    fun currentState(): KMPcmClockState
    suspend fun awaitChange()
}

private const val MAX_TIMED_QUEUE_SIZE = 256
private const val MAX_PACER_WAIT_MS = 8L

/** Receives PCM chunks; FFT work and optional playhead pacing run off the audio thread. */
internal class KMPcmSpectrumAnalyzer(
    private val config: KMAudioAnalyzerConfig,
    frameClock: KMPcmFrameClock? = null,
    private val onClose: () -> Unit,
) : KMAudioAnalyzer {
    private val mutableFrames = MutableStateFlow<KMAudioFrame?>(null)
    override val frames: StateFlow<KMAudioFrame?> = mutableFrames
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private class Chunk(
        val generation: Int,
        val sampleRateHz: Int,
        val samples: FloatArray,
        val startPtsUs: Long,
        val clockGeneration: Int,
    )

    private class TimedFrame(
        val generation: Int,
        val clockGeneration: Int,
        val ptsUs: Long,
        val frame: KMAudioFrame,
    )

    private val pending = Channel<Chunk>(
        capacity = if (frameClock != null) MAX_TIMED_QUEUE_SIZE else 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val timedFrames = frameClock?.let {
        Channel<TimedFrame>(capacity = MAX_TIMED_QUEUE_SIZE, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    }
    @Volatile private var stopped = false
    @Volatile private var generation = 0
    private var observedGeneration = -1
    private var rate = 0
    private val window = FloatArray(config.fftSize)
    private val fftSize = config.fftSize
    private val fft = KMRealFft(fftSize)
    private val weights = DoubleArray(fftSize) { index ->
        0.5 - 0.5 * cos(2.0 * PI * index / (fftSize - 1))
    }
    private val input = DoubleArray(fftSize)
    private val magnitudes = FloatArray(config.fftSize / 2)
    private var nextSample = 0
    private var filled = 0
    private var sinceFrame = 0
    private val previous = FloatArray(magnitudes.size)

    init {
        scope.launch {
            for (chunk in pending) accept(chunk)
        }
        frameClock?.let { clock ->
            scope.launch { runFramePacer(clock) }
        }
    }

    /** Safe to call from an audio callback. Samples are owned by the caller after this returns. */
    internal fun offer(
        samples: FloatArray,
        sampleRateHz: Int,
        startPtsUs: Long = Long.MIN_VALUE,
        clockGeneration: Int = 0,
    ) {
        if (!stopped && samples.isNotEmpty() && sampleRateHz > 0) {
            pending.trySend(Chunk(generation, sampleRateHz, samples.copyOf(), startPtsUs, clockGeneration))
        }
    }

    /** Transfers ownership of a newly allocated chunk; avoid a second audio-thread copy. */
    internal fun offerOwned(
        samples: FloatArray,
        sampleRateHz: Int,
        startPtsUs: Long = Long.MIN_VALUE,
        clockGeneration: Int = 0,
    ) {
        if (!stopped && samples.isNotEmpty() && sampleRateHz > 0) {
            pending.trySend(Chunk(generation, sampleRateHz, samples, startPtsUs, clockGeneration))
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
            resetDecoderState(sampleRate, chunk.generation)
        }
        val hop = (sampleRate / config.updateRateHz).coerceAtLeast(1)
        val windowCenterOffsetUs = (fftSize - 1) * 500_000L / sampleRate
        val timedChannel = timedFrames
        for (sampleIndex in chunk.samples.indices) {
            if (stopped || chunk.generation != generation) return
            val sample = chunk.samples[sampleIndex].coerceIn(-1f, 1f)
            window[nextSample] = sample
            nextSample = (nextSample + 1) % window.size
            if (filled < window.size) filled++
            sinceFrame++
            val frame = computeFrameIfDue(hop) ?: continue
            if (stopped || chunk.generation != generation) return
            if (timedChannel == null || chunk.startPtsUs == Long.MIN_VALUE) {
                mutableFrames.value = frame
            } else {
                val framePtsUs =
                    chunk.startPtsUs + (sampleIndex.toLong() * 1_000_000L) / sampleRate - windowCenterOffsetUs
                timedChannel.trySend(TimedFrame(chunk.generation, chunk.clockGeneration, framePtsUs, frame))
            }
        }
    }

    private fun resetDecoderState(sampleRate: Int, chunkGeneration: Int) {
        observedGeneration = chunkGeneration
        rate = sampleRate
        nextSample = 0
        filled = 0
        sinceFrame = 0
        window.fill(0f)
        previous.fill(0f)
        mutableFrames.value = null
    }

    private fun computeFrameIfDue(hop: Int): KMAudioFrame? {
        if (filled < window.size || sinceFrame < hop) return null
        sinceFrame = 0
        transformWindow()
        return makeFrame()
    }

    private suspend fun runFramePacer(clock: KMPcmFrameClock) {
        val queue = ArrayDeque<TimedFrame>()
        val incoming = checkNotNull(timedFrames)
        while (!stopped) {
            drainIncomingFrames(incoming, queue)
            if (queue.isEmpty()) {
                val first = incoming.receiveCatching().getOrNull() ?: return
                if (first.generation == generation) queue.addLast(first)
                continue
            }
            val waitMs = publishDueFrames(clock.currentState(), queue)
            if (waitMs == null) {
                clock.awaitChange()
            } else if (waitMs > 0L) {
                delay(waitMs)
            }
        }
    }

    private fun drainIncomingFrames(incoming: Channel<TimedFrame>, queue: ArrayDeque<TimedFrame>) {
        while (true) {
            val next = incoming.tryReceive().getOrNull() ?: break
            if (next.generation != generation) continue
            queue.addLast(next)
            while (queue.size > MAX_TIMED_QUEUE_SIZE) queue.removeFirst()
        }
    }

    private fun publishDueFrames(state: KMPcmClockState, queue: ArrayDeque<TimedFrame>): Long? {
        while (queue.isNotEmpty()) {
            val head = queue.first()
            if (head.generation != generation || head.clockGeneration < state.clockGeneration) {
                queue.removeFirst()
            } else {
                break
            }
        }
        if (queue.isEmpty()) return 0L
        val posUs = state.positionUs ?: return null
        if (!state.playing) return null
        var due: TimedFrame? = null
        while (queue.isNotEmpty()) {
            val head = queue.first()
            if (head.generation != generation || head.clockGeneration < state.clockGeneration) {
                queue.removeFirst()
                continue
            }
            if (head.clockGeneration > state.clockGeneration || head.ptsUs > posUs) break
            due = queue.removeFirst()
        }
        if (due != null && due.generation == generation && !stopped) {
            mutableFrames.value = due.frame
        }
        val next = queue.firstOrNull() ?: return 0L
        if (next.clockGeneration > state.clockGeneration) return null
        val remainingUs = (next.ptsUs - posUs).coerceAtLeast(0L)
        val speed = state.speed.takeIf { it.isFinite() && it > 0.05f } ?: 1f
        return ((remainingUs / speed) / 1_000f).toLong().coerceIn(1L, MAX_PACER_WAIT_MS)
    }

    private fun transformWindow() {
        for (index in input.indices) {
            input[index] = window[(nextSample + index) % window.size] * weights[index]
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
            val magnitude = magnitudes[bin] * (4f / size)
            val smooth = previous[bin] * config.smoothing + magnitude * (1f - config.smoothing)
            previous[bin] = smooth
            magnitudesDb[bin] = amplitudeDb(smooth).coerceAtMost(0f)
        }
        return KMAudioFrame(
            rate,
            size,
            magnitudesDb,
            waveform,
            sqrt(energy / size).toFloat().coerceIn(0f, 1f),
            peak,
        )
    }

    private fun amplitudeDb(amplitude: Float): Float = 20f * log10(amplitude.coerceAtLeast(1e-6f))

    override fun close() {
        if (stopped) return
        stopped = true
        pending.close()
        timedFrames?.close()
        scope.cancel()
        mutableFrames.value = null
        onClose()
    }

    internal suspend fun awaitClosed() {
        scope.coroutineContext[Job]?.join()
    }
}
