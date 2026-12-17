package com.roomsense.sensor.rf

import com.roomsense.core.spatial.Vec3
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class SyntheticApertureTrilateratorTest {

    @Test
    fun `returns unconverged high uncertainty estimate when aperture is too narrow`() {
        val tri = SyntheticApertureTrilaterator(minApertureMeters = 0.40f)
        val est = tri.addObservation(
            observerPosition = Vec3(0f, 1.3f, 0f),
            observerForward = Vec3(0f, 0f, -1f),
            rangeMeters = 2.5f,
            weight = 1f,
            timestampNanos = 1_000_000_000L,
        )
        assertFalse(est.isConverged)
        assertTrue(est.uncertaintyRadiusMeters >= 1.1f)
    }

    @Test
    fun `recovers known 3D beacon from walking trajectory using damped WNLS`() {
        val truth = Vec3(1.80f, 1.05f, -1.40f)
        val tri = SyntheticApertureTrilaterator(
            minObserverStepMeters = 0.20f,
            verticalRegularization = 0.04f,
            minUncertaintyMeters = 0.15f,
        )

        var ts = 1_000_000_000L
        var last = tri.currentEstimate
        // Walk a 16-point loop with modest 0.45 m vertical variation (realistic handheld scanning)
        for (i in 0 until 16) {
            val angle = (i / 16f) * (2f * PI.toFloat())
            val obs = Vec3(
                x = 1.4f * cos(angle),
                y = 1.25f + 0.22f * sin(angle * 2f),
                z = 1.2f * sin(angle),
            )
            val trueRange = obs.distanceTo(truth)
            last = tri.addObservation(
                observerPosition = obs,
                observerForward = Vec3(0f, 0f, -1f),
                rangeMeters = trueRange,
                weight = 1.0f,
                timestampNanos = ts,
            )
            ts += 500_000_000L
        }

        val est = last!!
        assertTrue("Expected convergence (unc=${est.uncertaintyRadiusMeters}, ap=${est.apertureMeters})", est.isConverged)
        val err = est.position.distanceTo(truth)
        assertTrue("3D localization error too large: $err m (est=${est.position})", err < 0.20f)
    }
}
