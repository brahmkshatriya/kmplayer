package dev.brahmkshatriya.kmplayer.internal

import dev.brahmkshatriya.kmplayer.KMAudioAnalyzerConfig
import dev.brahmkshatriya.kmplayer.KMAudioFrame
import dev.brahmkshatriya.kmplayer.KMPlayerError
import dev.brahmkshatriya.kmplayer.KMResult
import org.khronos.webgl.Float32Array
import org.w3c.dom.HTMLMediaElement
import kotlin.math.abs
import kotlin.math.sqrt

// A media element may only be passed to createMediaElementSource once.
// Keep its output route alive across analyzer and gain changes; retire it with the player.
private val audioSources: dynamic = js("new WeakMap()")

private fun webAudioSupported(): Boolean =
    js("Boolean(window.AudioContext || window.webkitAudioContext)") as Boolean

private fun ensureAudioRecord(media: HTMLMediaElement, initialGain: Double): dynamic {
    val existing = audioSources.get(media)
    if (existing != null) return existing
    if (!webAudioSupported()) return null
    val context: dynamic = js("new (window.AudioContext || window.webkitAudioContext)()")
    val source = context.createMediaElementSource(media)
    val gain = context.createGain()
    gain.gain.value = initialGain
    source.connect(gain)
    gain.connect(context.destination)
    val record: dynamic = js("({})")
    record.context = context
    record.source = source
    record.gain = gain
    audioSources.set(media, record)
    return record
}

internal actual fun openWebSpectrumReader(
    media: HTMLMediaElement,
    config: KMAudioAnalyzerConfig,
    initialGain: Double,
): KMResult<WebSpectrumReader> = try {
    val record = ensureAudioRecord(media, initialGain)
        ?: return KMResult.Failure(KMPlayerError("audio-analysis-unavailable", "Web Audio is unavailable"))
    val context = record.context
    val source = record.source
    val analyser = context.createAnalyser()
    analyser.fftSize = config.fftSize
    analyser.smoothingTimeConstant = config.smoothing
    // Tap source directly before the GainNode so spectrum frames ignore volume and mute changes.
    source.connect(analyser)
    context.resume()
    val rate = (context.sampleRate as Number).toInt()
    val spectrum = Float32Array(config.fftSize / 2)
    val wave = Float32Array(config.fftSize)
    KMResult.Success(object : WebSpectrumReader {
        private var closed = false
        override fun snapshot(includeWaveform: Boolean): KMAudioFrame {
            analyser.getFloatFrequencyData(spectrum)
            analyser.getFloatTimeDomainData(wave)
            val db = FloatArray(spectrum.length) { i ->
                normalizeWebMagnitudeDb((spectrum.asDynamic()[i] as Number).toFloat())
            }
            val samples = if (includeWaveform) FloatArray(wave.length) else null
            var energy = 0.0
            var peak = 0f
            for (i in 0 until wave.length) {
                val value = (wave.asDynamic()[i] as Number).toFloat()
                samples?.set(i, value)
                energy += value * value
                peak = maxOf(peak, abs(value))
            }
            return KMAudioFrame(rate, config.fftSize, db, samples,
                sqrt(energy / wave.length).toFloat().coerceIn(0f, 1f), peak.coerceIn(0f, 1f))
        }

        override fun close() {
            if (closed) return
            closed = true
            source.disconnect(analyser)
            analyser.disconnect()
        }
    })
} catch (error: Throwable) {
    KMResult.Failure(KMPlayerError("audio-analysis-unavailable", error.message ?: "Web Audio is unavailable", error))
}

internal actual fun attachWebAudioGain(media: HTMLMediaElement, gain: Double): Boolean = try {
    val record = ensureAudioRecord(media, gain) ?: return false
    record.gain.gain.value = gain
    record.context.resume()
    true
} catch (_: Throwable) {
    false
}

internal actual fun setWebAudioGain(media: HTMLMediaElement, gain: Double) {
    val record = audioSources.get(media) ?: return
    record.gain.gain.value = gain
}

internal actual fun hasWebAudioMedia(media: HTMLMediaElement): Boolean =
    audioSources.get(media) != null

internal actual fun releaseWebAudioMedia(media: HTMLMediaElement) {
    val record = audioSources.get(media) ?: return
    record.source.disconnect()
    record.gain.disconnect()
    record.context.close()
    audioSources.delete(media)
}

internal actual fun resumeWebAudioMedia(media: HTMLMediaElement) {
    val record = audioSources.get(media) ?: return
    record.context.resume()
}
