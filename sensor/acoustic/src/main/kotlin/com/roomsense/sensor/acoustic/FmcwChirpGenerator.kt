package com.roomsense.sensor.acoustic

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pre-synthesized linear FMCW up-chirp template and single-PRI PCM-16 transmit frame.
 *
 * The analytic matched-filter reference `h[n] = refReal[n] + j * refImag[n]` is normalized so
 * `Σ (refReal[n]² + refImag[n]²) = 2.0` (`Σ refReal[n]² ≈ 1.0`). Correlating a received echo
 * `A * txUnit[n - τ]` against `conj(h)` therefore yields a peak magnitude `|R[τ]| ≈ A` independent
 * of carrier phase.
 */
class FmcwChirpTemplate(
    val sampleRateHz: Int,
    val startHz: Float,
    val endHz: Float,
    val chirpSamples: Int,
    val frameSamples: Int,
    /** Unit-peak (windowed) real TX chirp in `[-1, 1]`, length [chirpSamples]. */
    val txUnit: FloatArray,
    /** Energy-normalized analytic matched-filter reference (in-phase), length [chirpSamples]. */
    val refReal: DoubleArray,
    /** Energy-normalized analytic matched-filter reference (quadrature), length [chirpSamples]. */
    val refImag: DoubleArray,
    /** Complete mono PCM-16 PRI frame (scaled chirp + trailing silence guard), length [frameSamples]. */
    val txFramePcm16: ShortArray,
    /** Exact L2 norm of [txUnit] (`sqrt(Σ txUnit[n]²)`). */
    val txUnitL2Norm: Double,
)

/**
 * Pure-JVM generator for Tukey-tapered near-ultrasound linear FMCW chirps.
 */
object FmcwChirpGenerator {

    fun generate(config: AcousticConfig): FmcwChirpTemplate {
        val fs = config.sampleRateHz.coerceIn(16_000, 192_000)
        val f0 = config.effectiveStartHz.toDouble()
        val f1 = config.effectiveEndHz.toDouble()
        val chirpSamples = (fs * (config.chirpDurationMs / 1000.0)).roundToInt().coerceAtLeast(64)
        val minFrameSamples = chirpSamples + (fs * 0.045).roundToInt() // >= 45 ms listening guard
        val frameSamples = (fs * (config.framePeriodMs / 1000.0)).roundToInt()
            .coerceAtLeast(minFrameSamples)
        val alpha = config.tukeyAlpha.toDouble().coerceIn(0.0, 1.0)
        val gain = config.txGain.toDouble().coerceIn(0.05, 0.90)

        val durationSec = chirpSamples.toDouble() / fs
        val sweepRate = (f1 - f0) / durationSec

        val txUnit = FloatArray(chirpSamples)
        val refReal = DoubleArray(chirpSamples)
        val refImag = DoubleArray(chirpSamples)

        var realEnergy = 0.0
        val denom = (chirpSamples - 1).coerceAtLeast(1).toDouble()
        for (n in 0 until chirpSamples) {
            val t = n.toDouble() / fs
            val w = tukeyWindow(n / denom, alpha)
            val phase = 2.0 * PI * (f0 * t + 0.5 * sweepRate * t * t)
            val c = w * cos(phase)
            val s = w * sin(phase)
            txUnit[n] = c.toFloat()
            refReal[n] = c
            refImag[n] = s
            realEnergy += c * c
        }

        val l2 = sqrt(realEnergy.coerceAtLeast(1e-12))
        // Divide by energy (l2^2) so correlation against A * txUnit yields |R| ≈ A.
        val scale = 1.0 / (l2 * l2)
        for (n in 0 until chirpSamples) {
            refReal[n] *= scale
            refImag[n] *= scale
        }

        val txFramePcm16 = ShortArray(frameSamples)
        val pcmScale = gain * 32767.0
        for (n in 0 until chirpSamples) {
            // 16-sample leading silence avoids any DAC ramp edge on stream start
            val dst = n + LEADING_SILENCE_SAMPLES
            if (dst < frameSamples) {
                val sample = (txUnit[n] * pcmScale).roundToInt().coerceIn(-32767, 32767)
                txFramePcm16[dst] = sample.toShort()
            }
        }

        return FmcwChirpTemplate(
            sampleRateHz = fs,
            startHz = f0.toFloat(),
            endHz = f1.toFloat(),
            chirpSamples = chirpSamples,
            frameSamples = frameSamples,
            txUnit = txUnit,
            refReal = refReal,
            refImag = refImag,
            txFramePcm16 = txFramePcm16,
            txUnitL2Norm = l2,
        )
    }

    /**
     * Cosine-tapered Tukey window defined on normalized position `u ∈ [0, 1]`.
     * Endpoints `u = 0` and `u = 1` are strictly `0.0` for `alpha > 0`, preventing speaker clicks.
     */
    internal fun tukeyWindow(u: Double, alpha: Double): Double {
        if (alpha <= 0.0) return 1.0
        if (alpha >= 1.0) return 0.5 * (1.0 - cos(2.0 * PI * u))
        val half = 0.5 * alpha
        return when {
            u < half -> 0.5 * (1.0 - cos(PI * u / half))
            u > 1.0 - half -> 0.5 * (1.0 - cos(PI * (1.0 - u) / half))
            else -> 1.0
        }
    }

    const val LEADING_SILENCE_SAMPLES = 16
}
