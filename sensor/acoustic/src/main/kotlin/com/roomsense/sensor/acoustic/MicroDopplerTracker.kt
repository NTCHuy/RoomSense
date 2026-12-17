package com.roomsense.sensor.acoustic

import java.util.Arrays
import kotlin.math.abs
import kotlin.math.hypot

data class MicroDopplerResult(
    /** Normalized peak disturbance score (`< 0.35` calm, `>= 0.65` triggers `DISTURBED` voxel). */
    val dopplerVariance: Float,
    /** Range (meters) of the bin exhibiting maximum micro-Doppler / envelope disturbance, or `null`. */
    val peakRangeMeters: Float?,
    /** Per-bin smoothed disturbance curve in `[0, 1.5]` matching `CompressedEchoFrame.rangeBinsMeters`. */
    val binDisturbance: FloatArray,
    /** `true` when phone translation/rotation attenuated variance to prevent ego-motion false positives. */
    val isMotionAttenuated: Boolean,
)

/**
 * Tracks ping-to-ping coherent complex phase shifts and envelope fluctuations across uniform range
 * bins to detect moving people, swinging doors, and non-line-of-sight (NLOS) disturbances.
 *
 * Self-referenced phase alignment from [FmcwPulseCompressor] cancels arbitrary DAC/ADC clock phase
 * drift, while [linearSpeedMps] / [angularSpeedRadPerSec] gating suppresses false alarms caused by
 * the user walking or panning the smartphone rapidly.
 */
class MicroDopplerTracker(
    private val binCount: Int = 128,
    private val stationarySpeedMps: Float = 0.18f,
    private val fastSpeedMps: Float = 0.45f,
    private val stationaryOmegaRadPerSec: Float = 0.40f,
    private val fastOmegaRadPerSec: Float = 1.10f,
) {
    private val prevRe = FloatArray(binCount)
    private val prevIm = FloatArray(binCount)
    private val magEma = FloatArray(binCount)
    private val binVar = FloatArray(binCount)
    private var initialized = false

    fun reset() {
        initialized = false
        Arrays.fill(prevRe, 0f)
        Arrays.fill(prevIm, 0f)
        Arrays.fill(magEma, 0f)
        Arrays.fill(binVar, 0f)
    }

    fun update(
        frame: CompressedEchoFrame,
        linearSpeedMps: Float = 0f,
        angularSpeedRadPerSec: Float = 0f,
    ): MicroDopplerResult {
        val n = binCount.coerceAtMost(frame.rawBinMagnitude.size)
        val linGate = rampDown(linearSpeedMps, stationarySpeedMps, fastSpeedMps)
        val angGate = rampDown(angularSpeedRadPerSec, stationaryOmegaRadPerSec, fastOmegaRadPerSec)
        val motionGate = minOf(linGate, angGate)
        val isAttenuated = motionGate < 0.75f

        if (!initialized) {
            for (i in 0 until n) {
                prevRe[i] = frame.alignedBinReal[i]
                prevIm[i] = frame.alignedBinImag[i]
                magEma[i] = frame.rawBinMagnitude[i]
                binVar[i] = 0f
            }
            initialized = true
            return MicroDopplerResult(
                dopplerVariance = 0f,
                peakRangeMeters = null,
                binDisturbance = binVar.copyOf(n),
                isMotionAttenuated = isAttenuated,
            )
        }

        val floor = frame.noiseFloor.coerceAtLeast(1e-5f)
        val emaAlpha = if (isAttenuated) 0.30f else 0.10f
        var maxVar = 0f
        var maxIdx = -1

        for (i in 0 until n) {
            val re = frame.alignedBinReal[i]
            val im = frame.alignedBinImag[i]
            val mag = frame.rawBinMagnitude[i]
            val bg = magEma[i]

            // Presence gate ensures pure thermal noise in empty far bins cannot trigger disturbance.
            val strong = maxOf(mag, bg)
            val presence = ((strong - 1.6f * floor) / (3.0f * floor)).coerceIn(0f, 1f)

            val norm = (bg + 2.0f * floor)
            val complexDiff = hypot((re - prevRe[i]).toDouble(), (im - prevIm[i]).toDouble()).toFloat() / norm
            val magDiff = abs(mag - bg) / norm
            val instant = (0.65f * complexDiff + 0.35f * magDiff) * presence * motionGate * SENSITIVITY_GAIN

            val prevV = binVar[i]
            val alpha = if (instant > prevV) 0.48f else if (isAttenuated) 0.35f else 0.14f
            val nextV = (prevV + alpha * (instant - prevV)).coerceIn(0f, 1.5f)
            binVar[i] = nextV

            if (nextV > maxVar) {
                maxVar = nextV
                maxIdx = i
            }

            prevRe[i] = re
            prevIm[i] = im
            magEma[i] = bg + emaAlpha * (mag - bg)
        }

        val peakRange = if (maxIdx >= 0 && maxVar >= 0.25f) frame.rangeBinsMeters[maxIdx] else null
        return MicroDopplerResult(
            dopplerVariance = maxVar,
            peakRangeMeters = peakRange,
            binDisturbance = binVar.copyOf(n),
            isMotionAttenuated = isAttenuated,
        )
    }

    private fun rampDown(value: Float, low: Float, high: Float): Float = when {
        value <= low -> 1f
        value >= high -> 0f
        else -> 1f - ((value - low) / (high - low))
    }

    companion object {
        /** Calibrates `~0.6+` rad coherent reflector shift or `>= 25%` echo jump into `[0.65, 1.2]`. */
        private const val SENSITIVITY_GAIN = 1.65f
    }
}
