package dev.brahmkshatriya.kmplayer.internal

import dev.brahmkshatriya.kmplayer.KMAudioAnalyzer
import dev.brahmkshatriya.kmplayer.KMAudioAnalyzerConfig
import dev.brahmkshatriya.kmplayer.KMAudioFrame
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.log10
import kotlin.math.pow

// The spectrum plugin divides by N and uses a Hamming window with mean gain 0.54.
// A bin-centered sine reads at 0.54 / 2 of its time-domain peak.
private val gstFullScaleOffsetDb = 20f * log10(2f / 0.54f)

internal fun normalizeGStreamerMagnitudeDb(magnitude: Float): Float =
    if (magnitude.isFinite() && magnitude > -120f) {
        (magnitude + gstFullScaleOffsetDb).coerceAtMost(0f)
    } else -120f

/** Convert GStreamer's spectrum to the same full-scale sinusoid units as the PCM analyzer. */
internal class KMGstreamerSpectrumAnalyzer(
    private val config: KMAudioAnalyzerConfig,
    private val onClose: () -> Unit,
) : KMAudioAnalyzer {
    private val mutableFrames = MutableStateFlow<KMAudioFrame?>(null)
    override val frames: StateFlow<KMAudioFrame?> = mutableFrames
    internal val bandCount: Int get() = config.fftSize / 2
    private val previous = FloatArray(config.fftSize / 2)
    private var closed = false

    internal fun publish(sampleRateHz: Int, rawDb: FloatArray, peak: Float? = null) {
        if (closed || sampleRateHz <= 0 || rawDb.size != previous.size) return
        val db = FloatArray(rawDb.size)
        for (i in rawDb.indices) {
            val normalizedDb = normalizeGStreamerMagnitudeDb(rawDb[i])
            val amplitude = 10f.pow(normalizedDb / 20f)
            val smoothed = (previous[i] * config.smoothing + amplitude * (1f - config.smoothing))
                .coerceAtLeast(1e-6f)
            previous[i] = smoothed
            db[i] = (20f * log10(smoothed)).coerceIn(-120f, 0f)
        }
        mutableFrames.value = KMAudioFrame(sampleRateHz, config.fftSize, db, null, null, peak)
    }

    internal fun clear() {
        mutableFrames.value = null
        previous.fill(0f)
    }

    override fun close() {
        if (closed) return
        closed = true
        clear()
        onClose()
    }
}
