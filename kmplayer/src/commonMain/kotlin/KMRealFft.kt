package dev.brahmkshatriya.kmplayer.internal

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** Reusable real-input FFT. Bluestein's algorithm handles non-power-of-two windows. */
internal class KMRealFft(private val size: Int) {
    private val length = if (size and (size - 1) == 0) size else
        1 shl (Int.SIZE_BITS - (2 * size - 2).countLeadingZeroBits())
    private val real = DoubleArray(length)
    private val imaginary = DoubleArray(length)
    private val convolution = if (length == size) null else Convolution()

    fun magnitudes(samples: DoubleArray, result: FloatArray) {
        imaginary.fill(0.0)
        val scale = if (convolution == null) {
            samples.copyInto(real)
            transform(real, imaginary)
            1.0
        } else {
            real.fill(0.0, fromIndex = size)
            for (index in samples.indices) {
                real[index] = samples[index] * convolution.cosine[index]
                imaginary[index] = -samples[index] * convolution.sine[index]
            }
            transform(real, imaginary)
            for (index in real.indices) {
                val re = real[index]
                val im = imaginary[index]
                real[index] = re * convolution.real[index] - im * convolution.imaginary[index]
                // Conjugate before the forward transform to compute the inverse.
                imaginary[index] = -(re * convolution.imaginary[index] + im * convolution.real[index])
            }
            transform(real, imaginary)
            // Both omitted conjugation and the output chirp preserve magnitudes.
            1.0 / length
        }
        for (index in result.indices) {
            result[index] = (hypot(real[index], imaginary[index]) * scale).toFloat()
        }
    }

    private inner class Convolution {
        private val phase = DoubleArray(size) { PI * (it.toLong() * it % (2L * size)) / size }
        val cosine = DoubleArray(size) { cos(phase[it]) }
        val sine = DoubleArray(size) { sin(phase[it]) }
        val real = DoubleArray(length)
        val imaginary = DoubleArray(length)

        init {
            real[0] = 1.0
            for (index in 1 until size) {
                real[index] = cosine[index]
                real[length - index] = cosine[index]
                imaginary[index] = sine[index]
                imaginary[length - index] = sine[index]
            }
            transform(real, imaginary)
        }
    }

    private fun transform(real: DoubleArray, imaginary: DoubleArray) {
        var reversed = 0
        for (index in 1 until length) {
            var bit = length shr 1
            while (reversed and bit != 0) {
                reversed = reversed xor bit
                bit = bit shr 1
            }
            reversed = reversed xor bit
            if (index < reversed) {
                val re = real[index]
                val im = imaginary[index]
                real[index] = real[reversed]
                imaginary[index] = imaginary[reversed]
                real[reversed] = re
                imaginary[reversed] = im
            }
        }
        var span = 2
        while (span <= length) {
            val angle = -2.0 * PI / span
            val stepReal = cos(angle)
            val stepImaginary = sin(angle)
            for (start in 0 until length step span) {
                var wr = 1.0
                var wi = 0.0
                for (offset in 0 until span / 2) {
                    val a = start + offset
                    val b = a + span / 2
                    val tr = wr * real[b] - wi * imaginary[b]
                    val ti = wr * imaginary[b] + wi * real[b]
                    real[b] = real[a] - tr
                    imaginary[b] = imaginary[a] - ti
                    real[a] += tr
                    imaginary[a] += ti
                    val nextWr = wr * stepReal - wi * stepImaginary
                    wi = wr * stepImaginary + wi * stepReal
                    wr = nextWr
                }
            }
            span = span shl 1
        }
    }
}
