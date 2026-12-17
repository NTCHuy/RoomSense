package com.roomsense.sensor.acoustic

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Pure-JVM iterative in-place radix-2 Cooley-Tukey FFT/IFFT over `DoubleArray` buffers.
 *
 * Precomputes the bit-reversal permutation and twiddle factors for a fixed power-of-two [size]
 * so zero heap allocations or trigonometric calls occur on the real-time `@AudioDspExecutor` path.
 *
 * Conventions:
 * - [forward]: `X[k] = Σ_{n=0}^{N-1} x[n] * exp(-j 2π k n / N)`
 * - [inverse]: `x[n] = (1/N) * Σ_{k=0}^{N-1} X[k] * exp(+j 2π k n / N)`
 */
class Radix2Fft(val size: Int) {

    init {
        require(size >= 2 && (size and (size - 1)) == 0) {
            "FFT size must be a power of two >= 2, got $size"
        }
    }

    private val levels: Int = Integer.numberOfTrailingZeros(size)
    private val bitRev = IntArray(size) { i ->
        Integer.reverse(i) ushr (32 - levels)
    }
    private val cosTable = DoubleArray(size / 2) { k ->
        cos(2.0 * PI * k / size)
    }
    private val sinTable = DoubleArray(size / 2) { k ->
        sin(2.0 * PI * k / size)
    }

    fun forward(real: DoubleArray, imag: DoubleArray) {
        transform(real, imag, inverse = false)
    }

    fun inverse(real: DoubleArray, imag: DoubleArray) {
        transform(real, imag, inverse = true)
        val invN = 1.0 / size
        for (i in 0 until size) {
            real[i] *= invN
            imag[i] *= invN
        }
    }

    private fun transform(real: DoubleArray, imag: DoubleArray, inverse: Boolean) {
        val n = size
        require(real.size >= n && imag.size >= n) {
            "FFT buffers must have length >= $n (got real=${real.size}, imag=${imag.size})"
        }

        // 1. Bit-reversal permutation
        for (i in 0 until n) {
            val j = bitRev[i]
            if (j > i) {
                val tr = real[i]; real[i] = real[j]; real[j] = tr
                val ti = imag[i]; imag[i] = imag[j]; imag[j] = ti
            }
        }

        // 2. Iterative butterfly stages
        val sign = if (inverse) 1.0 else -1.0
        var len = 2
        while (len <= n) {
            val half = len ushr 1
            val tableStep = n / len
            var i = 0
            while (i < n) {
                var k = 0
                for (j in i until i + half) {
                    val wr = cosTable[k]
                    val wi = sign * sinTable[k]
                    val m = j + half
                    val vr = real[m] * wr - imag[m] * wi
                    val vi = real[m] * wi + imag[m] * wr
                    real[m] = real[j] - vr
                    imag[m] = imag[j] - vi
                    real[j] += vr
                    imag[j] += vi
                    k += tableStep
                }
                i += len
            }
            len = len shl 1
        }
    }

    companion object {
        fun nextPowerOfTwo(minValue: Int): Int {
            var v = minValue.coerceAtLeast(2) - 1
            v = v or (v ushr 1)
            v = v or (v ushr 2)
            v = v or (v ushr 4)
            v = v or (v ushr 8)
            v = v or (v ushr 16)
            return v + 1
        }
    }
}
