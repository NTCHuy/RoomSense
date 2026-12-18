package com.roomsense.sensor.rf

import com.roomsense.core.spatial.FrameId
import com.roomsense.core.spatial.Pose3D
import com.roomsense.core.spatial.Quat
import com.roomsense.core.spatial.TrackingQuality
import com.roomsense.core.spatial.Vec3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ImuBarometerPdrTest {

    @Test
    fun `advances pose on step impulse and adjusts Y from barometer during ARCore drop`() {
        val pdr = ImuBarometerPdr()
        val g = 9.80665f

        // Anchor while ARCore is tracking at origin facing -Z
        pdr.onBarometer(1013.25f)
        pdr.onVisualPose(Pose3D(Vec3(0f, 1.20f, 0f), Quat.IDENTITY, 1_000_000_000L, FrameId.ARCORE_WORLD, TrackingQuality.TRACKING))

        // While tracking, IMU returns null (visual SLAM owns pose)
        assertNull(pdr.onImu(1_020_000_000L, Vec3(0f, g, 0f), Vec3.ZERO))

        // Drop ARCore tracking
        pdr.onVisualPose(Pose3D(Vec3(0f, 1.20f, 0f), Quat.IDENTITY, 1_040_000_000L, FrameId.ARCORE_WORLD, TrackingQuality.LIMITED_RELOCALIZING))

        // Drop pressure (~0.12 hPa ≈ +1.0 m altitude rise) several times to overcome EMA
        repeat(25) { pdr.onBarometer(1013.0f) }

        // Feed a clear step waveform (peak +4.5 m/s², then valley -3.0 m/s²) at 50 Hz
        val profile = floatArrayOf(0f, 1.8f, 3.8f, 4.5f, 3.2f, 1.0f, -0.8f, -2.5f, -3.0f, -1.2f, 0f)
        var ts = 1_060_000_000L
        var latest: Pose3D? = null
        for (dyn in profile) {
            latest = pdr.onImu(ts, Vec3(0f, g + dyn, 0f), Vec3.ZERO)
            ts += 20_000_000L
        }

        assertNotNull(latest)
        assertEquals(TrackingQuality.PDR_FALLBACK, latest!!.trackingQuality)
        assertEquals(1, pdr.stepCount)
        assertTrue("Expected forward -Z motion, got ${latest.position}", latest.position.z < -0.30f)
        assertTrue("Expected upward barometric elevation shift, got ${latest.position.y}", latest.position.y > 1.8f)

        // Regaining ARCore tracking clears fallback
        pdr.onVisualPose(Pose3D(Vec3(0.2f, 1.25f, -0.6f), Quat.IDENTITY, ts + 20_000_000L, FrameId.ARCORE_WORLD, TrackingQuality.TRACKING))
        assertNull(pdr.onImu(ts + 40_000_000L, Vec3(0f, g, 0f), Vec3.ZERO))
    }

    @Test
    fun `standalone non-ARCore mode runs continuously without visual seed and supports manual step nudge`() {
        val pdr = ImuBarometerPdr(maxFallbackDurationSec = 1.0f)
        val g = 9.80665f

        pdr.setStandaloneMode(true, initialHeightMeters = 1.40f)
        pdr.onOrientation(Quat.fromYawDegrees(90f))

        val first = pdr.onImu(1_000_000_000L, Vec3(0f, g, 0f), Vec3.ZERO)
        assertNotNull(first)
        assertEquals(TrackingQuality.PDR_FALLBACK, first!!.trackingQuality)
        assertEquals(1.40f, first.position.y, 0.01f)

        // Advance well past maxFallbackDurationSec (5 seconds later) — must keep emitting in standalone mode
        val later = pdr.onImu(6_000_000_000L, Vec3(0f, g, 0f), Vec3.ZERO)
        assertNotNull("Standalone mode must not expire after maxFallbackDurationSec", later)

        val nudged = pdr.nudgeStep(0.60f, 6_050_000_000L)
        assertNotNull(nudged)
        assertEquals(1, pdr.stepCount)
        assertTrue("Expected forward movement on manual nudge", nudged!!.position.distanceTo(Vec3(0f, 1.40f, 0f)) > 0.55f)
    }
}
