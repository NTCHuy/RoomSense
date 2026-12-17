package com.roomsense.sensor.acoustic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

class Radix2FftTest {

    @Test
    fun `forward and inverse round trip preserves arbitrary complex signal`() {
        val n = 1024
        val fft = Radix2Fft(n)
        val origRe = DoubleArray(n) { i -> sin(2.0 * PI * 7 * i / n) + 0.4 * cos(2.0 * PI * 113 * i / n) }
        val origIm = DoubleArray(n) { i -> -0.3 * cos(2.0 * PI * 29 * i / n) }
        val re = origRe.copyOf()
        val im = origIm.copyOf()

        var timeEnergy = 0.0
        for (i in 0 until n) timeEnergy += re[i] * re[i] + im[i] * im[i]

        fft.forward(re, im)

        var freqEnergy = 0.0
        for (i in 0 until n) freqEnergy += re[i] * re[i] + im[i] * im[i]
        // Parseval's theorem: Σ |X[k]|² = N * Σ |x[n]|²
        assertEquals(timeEnergy, freqEnergy / n, 1e-6)

        fft.inverse(re, im)
        for (i in 0 until n) {
            assertEquals("re[$i]", origRe[i], re[i], 1e-9)
            assertEquals("im[$i]", origIm[i], im[i], 1e-9)
        }
    }

    @Test
    fun `isolates complex positive-frequency tone at exact bin`() {
        val n = 256
        val targetBin = 19
        val fft = Radix2Fft(n)
        val re = DoubleArray(n) { i -> cos(2.0 * PI * targetBin * i / n) }
        val im = DoubleArray(n) { i -> sin(2.0 * PI * targetBin * i / n) }

        fft.forward(re, im)
        for (k in 0 until n) {
            val mag = hypot(re[k], im[k])
            if (k == targetBin) {
                assertTrue("Expected peak ~256 at bin $targetBin, got $mag", abs(mag - n) < 1e-6)
            } else {
                assertTrue("Unexpected leakage $mag at bin $k", mag < 1e-6)
            }
        }
    }

    @Test
    fun `nextPowerOfTwo rounds up cleanly`() {
        assertEquals(2, Radix2Fft.nextPowerOfTwo(1))
        assertEquals(8, Radix2Fft.nextPowerOfTwo(8))
        assertEquals(16, Radix2Fft.nextPowerOfTwo(9))
        assertEquals(8192, Radix2Fft.nextPowerOfTwo(7618))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `rejects non power of two size`() {
        Radix2Fft(300)
    }
}
