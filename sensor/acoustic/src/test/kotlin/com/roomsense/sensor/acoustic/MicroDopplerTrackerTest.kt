package com.roomsense.sensor.acoustic

import com.roomsense.core.spatial.Vec3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class MicroDopplerTrackerTest {

    @Test
    fun `stationary room stays calm while oscillating reflector raises variance at target bin`() {
        val bins = 64
        val targetBin = 28
        val tracker = MicroDopplerTracker(binCount = bins)

        // 1. Feed 6 identical stationary frames -> variance stays near 0
        var last = tracker.update(makeFrame(bins, targetBin, amp = 0.25f, phaseRad = 0.5f))
        repeat(6) {
            last = tracker.update(makeFrame(bins, targetBin, amp = 0.25f, phaseRad = 0.5f))
        }
        assertTrue("Stationary room variance should be < 0.15, got ${last.dopplerVariance}", last.dopplerVariance < 0.15f)

        // 2. Oscillate reflector phase by ±1.1 rad (e.g. ~1.5–2 mm subtle human motion at ~20 kHz)
        for (k in 0 until 8) {
            val phase = 0.5f + 1.1f * if (k % 2 == 0) 1f else -1f
            last = tracker.update(makeFrame(bins, targetBin, amp = 0.28f, phaseRad = phase))
        }
        assertTrue("Expected moving reflector variance >= 0.65, got ${last.dopplerVariance}", last.dopplerVariance >= 0.65f)
        assertNotNull(last.peakRangeMeters)
        val expectedRange = 0.30f + (5.50f - 0.30f) * (targetBin.toFloat() / (bins - 1))
        assertEquals(expectedRange, last.peakRangeMeters!!, 0.12f)
    }

    @Test
    fun `fast phone ego-motion suppresses false disturbance spikes`() {
        val bins = 64
        val tracker = MicroDopplerTracker(binCount = bins)
        tracker.update(makeFrame(bins, 20, amp = 0.30f, phaseRad = 0f))

        var last = tracker.update(
            frame = makeFrame(bins, 20, amp = 0.30f, phaseRad = PI.toFloat()),
            linearSpeedMps = 0.85f,
            angularSpeedRadPerSec = 0.2f,
        )
        repeat(5) { k ->
            last = tracker.update(
                frame = makeFrame(bins, 20, amp = 0.30f, phaseRad = if (k % 2 == 0) 0f else PI.toFloat()),
                linearSpeedMps = 0.85f,
                angularSpeedRadPerSec = 0.2f,
            )
        }
        assertTrue(last.isMotionAttenuated)
        assertTrue("Ego-motion should attenuate variance to < 0.25, got ${last.dopplerVariance}", last.dopplerVariance < 0.25f)
    }

    @Test
    fun `echoArcPoints preserves range and steers beam toward azimuth`() {
        val pts = AcousticGeometry.echoArcPoints(
            originGrid = Vec3.ZERO,
            forwardGrid = Vec3.FORWARD,
            rightGrid = Vec3.RIGHT,
            upGrid = Vec3.UP,
            rangeMeters = 2.0f,
            azimuthRad = (20.0 * PI / 180.0).toFloat(),
        )
        assertEquals(7, pts.size)
        for ((p, w) in pts) {
            assertEquals(2.0f, p.length(), 1e-4f)
            assertTrue(w in 0.4f..1.0f)
        }
        val center = pts.maxBy { it.second }.first
        assertTrue("Center of +20 deg beam should point toward +X, got $center", center.x > 0.5f)
        assertTrue(abs(center.y) < 1e-4f)
    }

    private fun makeFrame(bins: Int, targetBin: Int, amp: Float, phaseRad: Float): CompressedEchoFrame {
        val ranges = FloatArray(bins) { i -> 0.30f + (5.50f - 0.30f) * (i.toFloat() / (bins - 1)) }
        val mag = FloatArray(bins) { 0.002f }
        val re = FloatArray(bins) { 0.002f }
        val im = FloatArray(bins) { 0f }
        val norm = FloatArray(bins) { 0.02f }
        val snr = FloatArray(bins) { 0f }
        mag[targetBin] = amp
        re[targetBin] = amp * cos(phaseRad)
        im[targetBin] = amp * sin(phaseRad)
        norm[targetBin] = 1f
        snr[targetBin] = 30f
        return CompressedEchoFrame(
            timestampNanos = 0L,
            sampleRateHz = 48_000,
            directPeakLagSamples = 100f,
            directPeakAmplitude = 1f,
            directSnrDb = 50f,
            noiseFloor = 0.002f,
            rangeBinsMeters = ranges,
            envelopeSnrDb = snr,
            normalizedEnvelope = norm,
            rawBinMagnitude = mag,
            alignedBinReal = re,
            alignedBinImag = im,
            peaks = emptyList(),
            usedDualMic = false,
            processingTimeMs = 0.2f,
        )
    }
}
