package com.roomsense.sensor.rf

import com.roomsense.core.spatial.Pose3D
import com.roomsense.core.spatial.Quat
import com.roomsense.core.spatial.Vec3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class WifiRssiMapperTest {

    @Test
    fun `detects sudden Fresnel shadowing drop without corrupting cell baseline`() {
        val mapper = WifiRssiMapper(shadowingDropThresholdDbm = 6.0f)
        val pose = Pose3D(Vec3(0.5f, 1.2f, 0.5f), Quat.IDENTITY, 1L)
        val bssid = "aa:bb:cc:dd:ee:01"

        // Establish steady -52 dBm baseline (4 readings)
        for (i in 0 until 4) {
            val res = mapper.ingestRssiBatch(pose, listOf(bssid to -52), 1_000_000_000L + i * 1_000_000_000L)
            assertTrue(res.anomalies.isEmpty())
        }

        // Sudden 12 dBm drop (person crossing LOS) -> must emit shadow anomaly
        val dipTs = 6_000_000_000L
        val dip = mapper.ingestRssiBatch(pose, listOf(bssid to -64), dipTs)
        assertEquals(1, dip.anomalies.size)
        assertEquals(bssid, dip.anomalies[0].bssid)
        assertTrue(dip.anomalies[0].dropDbm >= 11f)

        val cells = mapper.snapshotHeatmap(bssid, dipTs + 1_000_000_000L)
        assertEquals(1, cells.size)
        assertTrue(cells[0].isShadowAnomaly)
        assertEquals(-52f, cells[0].rssiDbm, 0.2f)
    }

    @Test
    fun `emits clamped horizontal drift correction once RTT anchor is locked`() {
        val mapper = WifiRssiMapper(maxDriftStepMeters = 0.12f)
        val bssid = "11:22:33:44:55:66"
        val apTruth = Vec3(0f, 1.2f, -3.0f)
        var ts = 1_000_000_000L

        for (i in 0 until 12) {
            val a = (i / 12f) * (2f * PI.toFloat())
            val p = Vec3(1.5f * cos(a), 1.2f, 1.5f * sin(a))
            mapper.ingestRttRange(
                poseGrid = Pose3D(p, Quat.IDENTITY, ts),
                rawBssid = bssid,
                distanceMeters = p.distanceTo(apTruth),
                distanceStdDevMeters = 0.18f,
                rssiDbm = -48,
                timestampNanos = ts,
            )
            ts += 500_000_000L
        }

        // Simulate SLAM drifted +0.8 m closer to AP (reported at z=0, true distance is 3.8 m instead of 3.0 m)
        val driftedPose = Pose3D(Vec3(0f, 1.2f, 0f), Quat.IDENTITY, ts)
        val delta = mapper.ingestRttRange(
            poseGrid = driftedPose,
            rawBssid = bssid,
            distanceMeters = 3.8f,
            distanceStdDevMeters = 0.20f,
            rssiDbm = -50,
            timestampNanos = ts,
        )
        assertNotNull("Expected drift correction after anchor lock", delta)
        assertTrue("Correction should push phone along +Z away from AP, got $delta", delta!!.z > 0.05f)
        assertEquals(0f, delta.y, 1e-5f)
        assertTrue("Correction step must be clamped <= 0.12 m", delta.length() <= 0.121f)
    }
}
