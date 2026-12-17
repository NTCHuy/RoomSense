package com.roomsense.sensor.visionhuman

import com.roomsense.core.spatial.AcousticEchoMarker
import com.roomsense.core.spatial.HumanPresenceKind
import com.roomsense.core.spatial.HumanPresenceModel
import com.roomsense.core.spatial.Pose3D
import com.roomsense.core.spatial.RfNodeKind
import com.roomsense.core.spatial.RfNodeModel
import com.roomsense.core.spatial.Vec3
import com.roomsense.core.spatial.WifiHeatmapCell
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NlosHumanPresenceEstimatorTest {

    private fun personalBle(pos: Vec3, variance: Float = 8.0f) = RfNodeModel(
        id = "ble:watch",
        label = "Watch",
        estimatedPosition = pos,
        uncertaintyRadiusMeters = 0.65f,
        filteredRssiDbm = -58f,
        sampleCount = 12,
        isPersonalDeviceHint = true,
        kind = RfNodeKind.BLE,
        isConverged = true,
        rssiVarianceDbm2 = variance,
    )

    private fun wifiShadow(pos: Vec3) = WifiHeatmapCell(
        packedKey = 1L,
        centerGrid = pos,
        rssiDbm = -68f,
        sampleCount = 5,
        isShadowAnomaly = true,
        bssid = "aa:bb:cc:dd:ee:ff",
    )

    private fun acousticDist(pos: Vec3, variance: Float = 0.92f, ts: Long = 100L) = AcousticEchoMarker(
        id = "ac_1",
        position = pos,
        strength = 0.7f,
        variance = variance,
        isDisturbance = true,
        lastSeenNanos = ts,
    )

    @Test
    fun `single weak Wi-Fi shadow or single BLE node alone does not emit false NLOS silhouette`() {
        val est = NlosHumanPresenceEstimator()
        assertTrue(est.update(listOf(personalBle(Vec3(1f, 0f, -1f))), emptyList(), emptyList(), emptyList(), 0f, 100L).isEmpty())
        assertTrue(est.update(emptyList(), listOf(wifiShadow(Vec3(1f, 1f, -1f))), emptyList(), emptyList(), 0f, 100L).isEmpty())
    }

    @Test
    fun `corroborated BLE personal device plus Wi-Fi shadow emits NLOS silhouette`() {
        val est = NlosHumanPresenceEstimator()
        val res = est.update(
            rfNodes = listOf(personalBle(Vec3(1.5f, 1.0f, -1.0f))),
            wifiCells = listOf(wifiShadow(Vec3(1.8f, 1.1f, -1.2f))),
            acousticMarkers = emptyList(),
            activeLosHumans = emptyList(),
            floorElevationYGrid = 0f,
            nowNanos = 100L,
        )
        assertEquals(1, res.size)
        assertEquals(HumanPresenceKind.INFERRED_NLOS_SILHOUETTE, res[0].kind)
        assertTrue(res[0].confidence >= 0.48f)
        assertTrue(res[0].sourceSummary.contains("BLE") && res[0].sourceSummary.contains("Wi-Fi"))
    }

    @Test
    fun `strong acoustic micro-Doppler emits NLOS and is suppressed near visible LOS human`() {
        val est = NlosHumanPresenceEstimator()
        val pos = Vec3(2.0f, 1.0f, -1.5f)
        val nlos = est.update(emptyList(), emptyList(), listOf(acousticDist(pos)), emptyList(), 0f, 100L)
        assertEquals(1, nlos.size)

        val losHuman = HumanPresenceModel(
            trackId = "P1",
            kind = HumanPresenceKind.LINE_OF_SIGHT_POSE,
            rootPose = Pose3D(position = Vec3(2.2f, 0f, -1.6f)),
            postureLabel = "Standing",
            confidence = 0.9f,
        )
        val suppressed = est.update(emptyList(), emptyList(), listOf(acousticDist(pos)), listOf(losHuman), 0f, 200L)
        assertTrue("NLOS should be suppressed when LOS track covers the same spot", suppressed.isEmpty())
    }
}
