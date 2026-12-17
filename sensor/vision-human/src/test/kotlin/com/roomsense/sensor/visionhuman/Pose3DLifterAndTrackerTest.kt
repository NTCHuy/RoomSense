package com.roomsense.sensor.visionhuman

import com.roomsense.core.spatial.FrameId
import com.roomsense.core.spatial.Pose3D
import com.roomsense.core.spatial.Vec3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class Pose3DLifterAndTrackerTest {

    private fun standingWorldLandmarks(): List<WorldJoint> {
        val w = MutableList(33) { WorldJoint(0f, -0.68f, 0f, 1f) }
        w[PoseLandmarkIndex.NOSE] = WorldJoint(0f, -0.68f, -0.05f)
        // Standing upright facing camera (+Z in MediaPipe is away, -Z is toward camera).
        // Person facing -Z (away from viewer? Wait: camera at origin looks down -Z; person facing camera faces +Z!).
        // Person's right shoulder is at viewer's left (-X); left shoulder at viewer's right (+X).
        w[PoseLandmarkIndex.LEFT_SHOULDER] = WorldJoint(0.19f, -0.48f, 0f)
        w[PoseLandmarkIndex.RIGHT_SHOULDER] = WorldJoint(-0.19f, -0.48f, 0f)
        w[PoseLandmarkIndex.LEFT_ELBOW] = WorldJoint(0.24f, -0.20f, 0f)
        w[PoseLandmarkIndex.RIGHT_ELBOW] = WorldJoint(-0.24f, -0.20f, 0f)
        w[PoseLandmarkIndex.LEFT_WRIST] = WorldJoint(0.24f, 0.05f, 0f)
        w[PoseLandmarkIndex.RIGHT_WRIST] = WorldJoint(-0.24f, 0.05f, 0f)
        w[PoseLandmarkIndex.LEFT_HIP] = WorldJoint(0.10f, 0f, 0f)
        w[PoseLandmarkIndex.RIGHT_HIP] = WorldJoint(-0.10f, 0f, 0f)
        w[PoseLandmarkIndex.LEFT_KNEE] = WorldJoint(0.10f, 0.42f, 0f)
        w[PoseLandmarkIndex.RIGHT_KNEE] = WorldJoint(-0.10f, 0.42f, 0f)
        w[PoseLandmarkIndex.LEFT_ANKLE] = WorldJoint(0.10f, 0.84f, 0f)
        w[PoseLandmarkIndex.RIGHT_ANKLE] = WorldJoint(-0.10f, 0.84f, 0f)
        w[PoseLandmarkIndex.LEFT_HEEL] = WorldJoint(0.10f, 0.88f, 0.03f)
        w[PoseLandmarkIndex.RIGHT_HEEL] = WorldJoint(-0.10f, 0.88f, 0.03f)
        w[PoseLandmarkIndex.LEFT_FOOT_INDEX] = WorldJoint(0.10f, 0.88f, -0.10f)
        w[PoseLandmarkIndex.RIGHT_FOOT_INDEX] = WorldJoint(-0.10f, 0.88f, -0.10f)
        return w
    }

    @Test
    fun `lifts standing pose at 2_4 m using metric depth map and snaps to floor`() {
        val world = standingWorldLandmarks()
        val norm = MutableList(33) { NormalizedJoint(0.5f, 0.5f, 0f, 1f) }
        norm[PoseLandmarkIndex.LEFT_SHOULDER] = NormalizedJoint(0.58f, 0.30f, 0f)
        norm[PoseLandmarkIndex.RIGHT_SHOULDER] = NormalizedJoint(0.42f, 0.30f, 0f)
        norm[PoseLandmarkIndex.LEFT_HIP] = NormalizedJoint(0.54f, 0.52f, 0f)
        norm[PoseLandmarkIndex.RIGHT_HIP] = NormalizedJoint(0.46f, 0.52f, 0f)

        val dw = 64; val dh = 48
        val depthMm = ShortArray(dw * dh) { 2400.toShort() }
        val conf = ByteArray(dw * dh) { 220.toByte() }
        val depthGrid = DepthSampleGrid(100L, dw, dh, depthMm, conf)

        val camPose = Pose3D(position = Vec3(0f, 1.0f, 0f), frameId = FrameId.ARCORE_WORLD)
        val intr = UprightIntrinsics(256, 192, fx = 220f, fy = 220f, cx = 128f, cy = 96f)

        val obs = Pose3DLifter.lift(
            norm = norm,
            world = world,
            displayPoseGrid = camPose,
            uprightIntrinsics = intr,
            rotCwDeg = 0,
            depthGrid = depthGrid,
            floorElevationYGrid = 0f,
            timestampNanos = 100L,
        )
        assertNotNull(obs)
        obs!!
        assertTrue(obs.usedMetricDepth)
        assertEquals("Standing", obs.postureLabel)
        assertEquals(0f, obs.rootPoseGrid.position.x, 0.08f)
        assertEquals(0f, obs.rootPoseGrid.position.y, 0.02f)
        assertEquals(-2.40f, obs.rootPoseGrid.position.z, 0.08f)
        // Facing camera (+Z) means yaw ≈ ±180° (forward vector ≈ (0, 0, +1))
        val fwd = obs.rootPoseGrid.forward()
        assertTrue("Expected person facing +Z toward camera, got $fwd", fwd.z > 0.95f && abs(fwd.x) < 0.1f)
    }

    @Test
    fun `classifies sitting, lying, and reaching postures accurately`() {
        val base = MutableList(33) { Vec3(0f, 1.2f, 0f) }
        // Sitting: thighs forward (-Z), shins vertical down
        base[PoseLandmarkIndex.NOSE] = Vec3(0f, 1.18f, -0.05f)
        base[PoseLandmarkIndex.LEFT_SHOULDER] = Vec3(-0.18f, 0.98f, 0f)
        base[PoseLandmarkIndex.RIGHT_SHOULDER] = Vec3(0.18f, 0.98f, 0f)
        base[PoseLandmarkIndex.LEFT_HIP] = Vec3(-0.11f, 0.48f, 0f)
        base[PoseLandmarkIndex.RIGHT_HIP] = Vec3(0.11f, 0.48f, 0f)
        base[PoseLandmarkIndex.LEFT_KNEE] = Vec3(-0.12f, 0.46f, -0.38f)
        base[PoseLandmarkIndex.RIGHT_KNEE] = Vec3(0.12f, 0.46f, -0.38f)
        base[PoseLandmarkIndex.LEFT_ANKLE] = Vec3(-0.12f, 0.05f, -0.38f)
        base[PoseLandmarkIndex.RIGHT_ANKLE] = Vec3(0.12f, 0.05f, -0.38f)
        assertEquals("Sitting", Pose3DLifter.classifyPosture(base))

        // Lying: torso horizontal along +X
        val lying = base.toMutableList()
        lying[PoseLandmarkIndex.LEFT_SHOULDER] = Vec3(0.55f, 0.25f, -0.15f)
        lying[PoseLandmarkIndex.RIGHT_SHOULDER] = Vec3(0.55f, 0.25f, 0.15f)
        lying[PoseLandmarkIndex.LEFT_HIP] = Vec3(0f, 0.22f, -0.10f)
        lying[PoseLandmarkIndex.RIGHT_HIP] = Vec3(0f, 0.22f, 0.10f)
        assertEquals("Lying", Pose3DLifter.classifyPosture(lying))

        // Reaching: standing with right wrist above nose
        val reaching = base.toMutableList()
        reaching[PoseLandmarkIndex.NOSE] = Vec3(0f, 1.58f, 0f)
        reaching[PoseLandmarkIndex.LEFT_SHOULDER] = Vec3(-0.18f, 1.38f, 0f)
        reaching[PoseLandmarkIndex.RIGHT_SHOULDER] = Vec3(0.18f, 1.38f, 0f)
        reaching[PoseLandmarkIndex.LEFT_HIP] = Vec3(-0.11f, 0.90f, 0f)
        reaching[PoseLandmarkIndex.RIGHT_HIP] = Vec3(0.11f, 0.90f, 0f)
        reaching[PoseLandmarkIndex.LEFT_KNEE] = Vec3(-0.11f, 0.48f, 0f)
        reaching[PoseLandmarkIndex.RIGHT_KNEE] = Vec3(0.11f, 0.48f, 0f)
        reaching[PoseLandmarkIndex.LEFT_ANKLE] = Vec3(-0.11f, 0.06f, 0f)
        reaching[PoseLandmarkIndex.RIGHT_ANKLE] = Vec3(0.11f, 0.06f, 0f)
        reaching[PoseLandmarkIndex.RIGHT_WRIST] = Vec3(0.20f, 1.82f, 0f)
        reaching[PoseLandmarkIndex.LEFT_WRIST] = Vec3(-0.20f, 0.85f, 0f)
        assertEquals("Reaching", Pose3DLifter.classifyPosture(reaching))
    }

    @Test
    fun `track manager preserves stable IDs, smooths jitter, and expires occluded tracks`() {
        val tm = HumanTrackManager(coastExpiryNanos = 1_000_000_000L)
        fun obs(x: Float, z: Float, tNs: Long) = LiftedPoseObservation(
            rootPoseGrid = Pose3D(position = Vec3(x, 0f, z), timestampNanos = tNs),
            landmarksGrid = emptyList(),
            postureLabel = "Standing",
            confidence = 0.9f,
            estimatedHeightMeters = 1.72f,
            usedMetricDepth = true,
            timestampNanos = tNs,
        )

        val t0 = tm.update(listOf(obs(1.0f, -2.0f, 0L)), 0L)
        assertEquals(1, t0.size)
        val id = t0[0].trackId

        // Small jitter gets damped
        val t1 = tm.update(listOf(obs(1.20f, -2.0f, 100_000_000L)), 100_000_000L)
        assertEquals(id, t1[0].trackId)
        assertTrue(t1[0].rootPose.position.x > 1.0f && t1[0].rootPose.position.x < 1.20f)

        // Coasts at 500 ms (flagged occluded), expires after 1.1 s
        val coast = tm.update(emptyList(), 600_000_000L)
        assertEquals(1, coast.size)
        assertTrue(coast[0].isOccluded)

        val gone = tm.update(emptyList(), 1_300_000_000L)
        assertTrue(gone.isEmpty())
    }
}
