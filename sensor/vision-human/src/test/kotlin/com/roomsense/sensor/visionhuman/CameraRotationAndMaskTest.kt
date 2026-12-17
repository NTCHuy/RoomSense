package com.roomsense.sensor.visionhuman

import com.roomsense.core.spatial.FrameId
import com.roomsense.core.spatial.Pose3D
import com.roomsense.core.spatial.Quat
import com.roomsense.core.spatial.Vec3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI

class CameraRotationAndMaskTest {

    @Test
    fun `sensor and upright UV conversions are exact inverses for all quarter turns`() {
        val testPoints = listOf(0.12f to 0.34f, 0.85f to 0.10f, 0.0f to 1.0f, 0.5f to 0.5f)
        for (deg in listOf(0, 90, 180, 270)) {
            for ((u, v) in testPoints) {
                val (uu, vu) = CameraRotationMath.sensorToUprightUv(u, v, deg)
                val (us, vs) = CameraRotationMath.uprightToSensorUv(uu, vu, deg)
                assertEquals("u round-trip at $deg", u, us, 1e-5f)
                assertEquals("v round-trip at $deg", v, vs, 1e-5f)
            }
        }
    }

    @Test
    fun `portrait phone 90 deg CW rotation is inferred from sensor vs display poses`() {
        // Physical sensor is rotated +90 deg CCW relative to display? Specifically display +Y sits at sensor -X.
        // Rotating a vector by +90 deg around +Z sends +Y -> -X.
        val sensorPose = Pose3D.IDENTITY.copy(frameId = FrameId.ARCORE_WORLD)
        val displayPose = Pose3D(
            position = Vec3.ZERO,
            rotation = Quat.fromAxisAngle(Vec3(0f, 0f, 1f), (PI / 2.0).toFloat()),
            frameId = FrameId.ARCORE_WORLD,
        )
        assertEquals(90, CameraRotationMath.computeSensorToDisplayCwDegrees(sensorPose, displayPose))
        // Left edge of sensor (u=0, v=0.5) becomes top center of upright image (u=0.5, v=0).
        val (uu, vu) = CameraRotationMath.sensorToUprightUv(0f, 0.5f, 90)
        assertEquals(0.5f, uu, 1e-5f)
        assertEquals(0.0f, vu, 1e-5f)
    }

    @Test
    fun `mask grid rotates coordinates, dilates edges, and expires on stale timestamp or large swing`() {
        // Place a small foreground patch at upright (u=0.5, v=0.25) -> upper center
        val srcW = 32
        val srcH = 64
        val fm = FloatArray(srcW * srcH)
        fm[16 * srcW + 16] = 0.95f

        val ts = 1_000_000_000L
        val pose = Pose3D.IDENTITY
        val mask = PersonMaskGrid.build(
            floatMasks = listOf(fm),
            srcWidth = srcW,
            srcHeight = srcH,
            poses = emptyList(),
            uprightAspectW = srcW,
            uprightAspectH = srcH,
            longEdge = 64,
            threshold = 0.5f,
            dilationRadius = 1,
            rotCwDeg = 90,
            timestampNanos = ts,
            cameraPoseGrid = pose,
        )
        assertTrue(mask.fromSegmentation)
        assertTrue(mask.hasAnyHumanPixel)

        // Convert upright (0.5, 0.25) -> sensor UV at rotCw=90
        val (us, vs) = CameraRotationMath.uprightToSensorUv(0.5f, 0.25f, 90)
        assertTrue("Center patch pixel should be masked", mask.isHumanPixel(us, vs))
        assertFalse("Far corner should not be masked", mask.isHumanPixel(0.95f, 0.95f))

        // Freshness checks
        assertTrue(mask.isFreshFor(ts + 100_000_000L, pose, maxAgeNanos = 450_000_000L))
        assertFalse(mask.isFreshFor(ts + 900_000_000L, pose, maxAgeNanos = 450_000_000L))
        val swungPose = pose.copy(rotation = Quat.fromYawDegrees(35f))
        assertFalse(mask.isFreshFor(ts + 50_000_000L, swungPose, maxAgeNanos = 450_000_000L))
    }

    @Test
    fun `skeleton fallback mask covers torso when segmentation masks are absent`() {
        val pose = PoseLandmarkIndex.demoPreviewPose()
        val mask = PersonMaskGrid.build(
            floatMasks = emptyList(),
            srcWidth = 0,
            srcHeight = 0,
            poses = listOf(pose),
            uprightAspectW = 48,
            uprightAspectH = 64,
            longEdge = 64,
            threshold = 0.45f,
            dilationRadius = 1,
            rotCwDeg = 0,
            timestampNanos = 10L,
            cameraPoseGrid = Pose3D.IDENTITY,
        )
        assertFalse(mask.fromSegmentation)
        assertTrue(mask.coverageFraction in 0.05f..0.75f)
        assertTrue("Torso center should be masked", mask.isHumanPixel(0.50f, 0.43f))
        assertFalse("Top-left background should stay unmasked", mask.isHumanPixel(0.05f, 0.05f))
    }
}
