@file:OptIn(ExperimentalWasmJsInterop::class)

package dev.brahmkshatriya.kmplayer.internal

import dev.brahmkshatriya.kmplayer.KMAudioAnalyzerConfig
import dev.brahmkshatriya.kmplayer.KMAudioFrame
import dev.brahmkshatriya.kmplayer.KMPlayerError
import dev.brahmkshatriya.kmplayer.KMResult
import org.w3c.dom.HTMLMediaElement
import kotlin.math.abs
import kotlin.math.sqrt

private external interface WasmAnalyzerHandle : JsAny {
    fun update()
    fun magnitude(index: Int): Double
    fun sample(index: Int): Double
    fun sampleRate(): Int
    fun close()
}

@Suppress("unused")
private fun openHandle(
    media: HTMLMediaElement,
    fftSize: Int,
    smoothing: Double,
    initialGain: Double,
): WasmAnalyzerHandle? = js("""(() => {
    if (!globalThis.AudioContext && !globalThis.webkitAudioContext) return null;
    const cache = globalThis.__kmplayerAudioSourceCache ||
        (globalThis.__kmplayerAudioSourceCache = new WeakMap());
    let record = cache.get(media);
    if (!record) {
        const context = new (globalThis.AudioContext || globalThis.webkitAudioContext)();
        const source = context.createMediaElementSource(media);
        const gainNode = context.createGain();
        gainNode.gain.value = initialGain;
        source.connect(gainNode);
        gainNode.connect(context.destination);
        record = { context, source, gainNode };
        cache.set(media, record);
    }
    const { context, source } = record;
    const analyser = context.createAnalyser();
    analyser.fftSize = fftSize;
    analyser.smoothingTimeConstant = smoothing;
    // Tap source directly before the GainNode so spectrum frames ignore volume and mute changes.
    source.connect(analyser);
    context.resume().catch(() => {});
    const spectrum = new Float32Array(fftSize / 2);
    const waveform = new Float32Array(fftSize);
    return {
        update() { analyser.getFloatFrequencyData(spectrum); analyser.getFloatTimeDomainData(waveform); },
        magnitude(i) { return spectrum[i]; },
        sample(i) { return waveform[i]; },
        sampleRate() { return context.sampleRate; },
        close() { source.disconnect(analyser); analyser.disconnect(); }
    };
})()""")

@Suppress("unused")
private fun attachWasmGain(media: HTMLMediaElement, gain: Double): Boolean = js("""(() => {
    if (!globalThis.AudioContext && !globalThis.webkitAudioContext) return false;
    const cache = globalThis.__kmplayerAudioSourceCache ||
        (globalThis.__kmplayerAudioSourceCache = new WeakMap());
    let record = cache.get(media);
    if (!record) {
        const context = new (globalThis.AudioContext || globalThis.webkitAudioContext)();
        const source = context.createMediaElementSource(media);
        const gainNode = context.createGain();
        gainNode.gain.value = gain;
        source.connect(gainNode);
        gainNode.connect(context.destination);
        record = { context, source, gainNode };
        cache.set(media, record);
    } else {
        record.gainNode.gain.value = gain;
    }
    record.context.resume().catch(() => {});
    return true;
})()""")

@Suppress("unused")
private fun setWasmGain(media: HTMLMediaElement, gain: Double): Unit = js("""(() => {
    const cache = globalThis.__kmplayerAudioSourceCache;
    const record = cache && cache.get(media);
    if (record) record.gainNode.gain.value = gain;
})()""")

@Suppress("unused")
private fun hasWasmRecord(media: HTMLMediaElement): Boolean = js("""(() => {
    const cache = globalThis.__kmplayerAudioSourceCache;
    return Boolean(cache && cache.get(media));
})()""")

internal actual fun attachWebAudioGain(media: HTMLMediaElement, gain: Double): Boolean = try {
    attachWasmGain(media, gain)
} catch (_: Throwable) {
    false
}

internal actual fun setWebAudioGain(media: HTMLMediaElement, gain: Double) {
    setWasmGain(media, gain)
}

internal actual fun hasWebAudioMedia(media: HTMLMediaElement): Boolean =
    hasWasmRecord(media)

internal actual fun releaseWebAudioMedia(media: HTMLMediaElement) {
    closeWebAudioMedia(media)
}

@Suppress("unused")
private fun closeWebAudioMedia(media: HTMLMediaElement): Unit = js("""(() => {
    const cache = globalThis.__kmplayerAudioSourceCache;
    const record = cache && cache.get(media);
    if (!record) return;
    record.source.disconnect();
    record.gainNode.disconnect();
    record.context.close();
    cache.delete(media);
})()""")

internal actual fun resumeWebAudioMedia(media: HTMLMediaElement) {
    resumeWasmAudioMedia(media)
}

@Suppress("unused")
private fun resumeWasmAudioMedia(media: HTMLMediaElement): Unit = js("""(() => {
    const cache = globalThis.__kmplayerAudioSourceCache;
    const record = cache && cache.get(media);
    if (record) record.context.resume().catch(() => {});
})()""")

internal actual fun openWebSpectrumReader(
    media: HTMLMediaElement,
    config: KMAudioAnalyzerConfig,
    initialGain: Double,
): KMResult<WebSpectrumReader> = try {
    val handle = openHandle(media, config.fftSize, config.smoothing.toDouble(), initialGain)
        ?: return KMResult.Failure(KMPlayerError("audio-analysis-unavailable", "Web Audio is unavailable"))
    KMResult.Success(object : WebSpectrumReader {
        private var closed = false
        override fun snapshot(includeWaveform: Boolean): KMAudioFrame {
            handle.update()
            val db = FloatArray(config.fftSize / 2) { i ->
                normalizeWebMagnitudeDb(handle.magnitude(i).toFloat())
            }
            val samples = if (includeWaveform) FloatArray(config.fftSize) else null
            var energy = 0.0
            var peak = 0f
            for (i in 0 until config.fftSize) {
                val value = handle.sample(i).toFloat()
                samples?.set(i, value)
                energy += value * value
                peak = maxOf(peak, abs(value))
            }
            return KMAudioFrame(handle.sampleRate(), config.fftSize, db, samples,
                sqrt(energy / config.fftSize).toFloat().coerceIn(0f, 1f), peak.coerceIn(0f, 1f))
        }

        override fun close() {
            if (closed) return
            closed = true
            handle.close()
        }
    })
} catch (error: Throwable) {
    KMResult.Failure(KMPlayerError("audio-analysis-unavailable", error.message ?: "Web Audio is unavailable", error))
}
