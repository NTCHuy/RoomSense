package com.roomsense.sensor.rf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class BleSignalFilterTest {

    @Test
    fun `drops deep multipath fade below mean minus 2 sigma while accepting proximity surge`() {
        val filter = BleSignalFilter(windowSize = 10, minSamplesBeforeRejection = 5, outlierSigma = 2.0f)
        val stableSamples = intArrayOf(-60, -61, -59, -60, -62, -59, -60)
        var ts = 1_000_000_000L
        for (rssi in stableSamples) {
            val out = filter.ingest(rssi, ts)
            assertTrue("Nominal RSSI $rssi should be accepted", out.accepted)
            ts += 250_000_000L
        }
        val beforeFade = filter.filteredRssiDbm

        // Deep downward multipath fade (-88 dBm is far below mean - 2σ ≈ -63 dBm)
        val fadeOut = filter.ingest(-88, ts)
        assertFalse("Deep fade should be rejected", fadeOut.accepted)
        assertEquals(1, fadeOut.rejectedOutliers)
        assertEquals(beforeFade, fadeOut.filteredRssiDbm, 1e-4f)

        // Single-direction: strong upward surge when approaching beacon (-42 dBm) MUST be accepted
        ts += 250_000_000L
        val surgeOut = filter.ingest(-42, ts)
        assertTrue("Upward RSSI jump should be accepted", surgeOut.accepted)
        assertTrue(surgeOut.filteredRssiDbm > beforeFade)
    }

    @Test
    fun `log distance path loss matches 1m reference and grows with attenuation`() {
        val d1 = BleSignalFilter.rssiToDistanceMeters(rssiDbm = -59f, txPowerAt1mDbm = -59, pathLossExponent = 2.6f)
        assertEquals(1.0f, d1, 0.01f)

        val dFar = BleSignalFilter.rssiToDistanceMeters(rssiDbm = -85f, txPowerAt1mDbm = -59, pathLossExponent = 2.6f)
        assertEquals(10.0f, dFar, 0.05f)
        assertTrue(abs(dFar - d1) > 8f)
    }

    @Test
    fun `stable device key survives randomized MAC rotation when name or signature matches`() {
        // Locally-administered MACs (first octet has bit 0x02 set: 0x42, 0x6A)
        val k1 = BleDeviceIdentity.stableDeviceKey("42:11:22:33:44:55", "Fitness Watch", 0x0087, "a1b2c3d4", emptyList())
        val k2 = BleDeviceIdentity.stableDeviceKey("6A:99:88:77:66:55", "Fitness Watch", 0x0087, "a1b2c3d4", emptyList())
        assertEquals(k1, k2)

        assertTrue(BleDeviceIdentity.isPersonalDeviceHint(0x0087, emptyList(), "Fitness Watch"))
        assertFalse(BleDeviceIdentity.isPersonalDeviceHint(0x004C, emptyList(), "Living Room TV"))
    }

    @Test
    fun `adapts smoothly when user walks away from beacon without locking out`() {
        val filter = BleSignalFilter(windowSize = 8, minSamplesBeforeRejection = 5, outlierSigma = 2.0f)
        var ts = 1_000_000_000L
        // Close to beacon (-58 dBm)
        repeat(6) {
            filter.ingest(-58, ts)
            ts += 250_000_000L
        }
        // Walk steadily farther away (-70 dBm)
        var acceptedCount = 0
        repeat(8) {
            val out = filter.ingest(-70, ts)
            if (out.accepted) acceptedCount++
            ts += 250_000_000L
        }
        assertTrue("Filter should recover after sustained distance increase (accepted=$acceptedCount)", acceptedCount >= 5)
        assertTrue("Filtered RSSI should track downward toward -70 dBm (got=${filter.filteredRssiDbm})", filter.filteredRssiDbm < -64f)
    }
}
