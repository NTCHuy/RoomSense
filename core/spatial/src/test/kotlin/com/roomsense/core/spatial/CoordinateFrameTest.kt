package com.roomsense.core.spatial

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.PI

class CoordinateFrameTest {

    @Test
    fun `pose transform and inverse transform round trip`() {
        val pose = Pose3D(
            position = Vec3(1.5f, -0.4f, 2.25f),
            rotation = Quat.fromEulerZyxDegrees(pitchXDeg = 18f, yawYDeg = -64f, rollZDeg = 11f),
            timestampNanos = 1_000L,
        )
        val local = Vec3(-0.75f, 1.12f, -3.4f)
        val world = pose.transformPoint(local)
        val recovered = pose.inverseTransformPoint(world)

        assertVec3Equals(local, recovered, 1e-4f)
        assertVec3Equals(Vec3.ZERO, pose.compose(pose.inverse()).position, 1e-4f)
    }

    @Test
    fun `yaw around +Y matches right-handed rule with -Z forward`() {
        val qLeft90 = Quat.fromYawDegrees(90f)
        val fwd = qLeft90.rotate(Vec3.FORWARD)
        assertVec3Equals(Vec3(-1f, 0f, 0f), fwd, 1e-5f)
        assertEquals(90f, qLeft90.toYawDegrees(), 1e-3f)
    }

    @Test
    fun `gravity aligned origin keeps pitch and roll while zeroing position and yaw`() {
        val rawAr = Pose3D(
            position = Vec3(2.0f, 1.4f, -3.0f),
            rotation = (Quat.fromYawDegrees(45f) * Quat.fromAxisAngle(Vec3.RIGHT, (20.0 * PI / 180.0).toFloat())).normalized(),
            frameId = FrameId.ARCORE_WORLD,
        )
        val alignment = WorldOriginAlignment.fromGravityAlignedAnchor(
            arCorePose = rawAr,
            floorElevationY = 0.0f,
        )
        val roomPose = alignment.toRoomPose(rawAr)

        assertEquals(0f, roomPose.position.x, 1e-4f)
        assertEquals(1.4f, roomPose.position.y, 1e-4f)
        assertEquals(0f, roomPose.position.z, 1e-4f)
        assertEquals(0f, roomPose.rotation.toYawDegrees(), 1e-2f)
        // Forward vector still pitched upward by +20 deg
        assert(roomPose.forward().y > 0.30f) { "Expected upward pitch preserved, got ${roomPose.forward()}" }
    }

    @Test
    fun `unprojectDepthPixel flips image Y and projects along -Z`() {
        val center = CoordinateFrame.unprojectDepthPixel(
            u = 320f, v = 240f, fx = 500f, fy = 500f, cx = 320f, cy = 240f, depthMeters = 2.0f,
        )
        assertVec3Equals(Vec3(0f, 0f, -2.0f), center, 1e-5f)

        val topRight = CoordinateFrame.unprojectDepthPixel(
            u = 570f, v = 0f, fx = 500f, fy = 500f, cx = 320f, cy = 240f, depthMeters = 2.0f,
        )
        assertVec3Equals(Vec3(1.0f, 0.96f, -2.0f), topRight, 1e-4f)
    }

    private fun assertVec3Equals(expected: Vec3, actual: Vec3, eps: Float) {
        assertEquals("x", expected.x, actual.x, eps)
        assertEquals("y", expected.y, actual.y, eps)
        assertEquals("z", expected.z, actual.z, eps)
    }
}
