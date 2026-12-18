package com.roomsense.sensor.visual

import com.roomsense.core.sensors.DepthSourceMode
import com.roomsense.core.spatial.FrameId
import com.roomsense.core.spatial.Pose3D
import com.roomsense.core.spatial.Quat
import com.roomsense.core.spatial.SparseVoxelGrid
import com.roomsense.core.spatial.TrackingQuality
import com.roomsense.core.spatial.Vec3
import com.roomsense.core.spatial.VoxelGridConfig
import com.roomsense.core.spatial.VoxelKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class MonocularFlowDepthEstimatorTest {

    @Test
    fun `triangulates textured wall at 2m from camera translation and fuses into voxel grid`() {
        val w = 120
        val h = 90
        val fx = 110f
        val fy = 110f
        val cx = w * 0.5f
        val cy = h * 0.5f
        val wallZ = -2.0f

        fun renderWallView(camPos: Vec3): ByteArray {
            val out = ByteArray(w * h)
            for (v in 0 until h) {
                for (u in 0 until w) {
                    val depth = abs(wallZ - camPos.z)
                    val wx = camPos.x + (u - cx) * depth / fx
                    val wy = camPos.y - (v - cy) * depth / fy
                    val pattern = (
                        128f +
                            55f * sin(wx * 9.5f) * cos(wy * 8.3f) +
                            40f * sin((wx + wy) * 17.0f)
                        ).toInt().coerceIn(0, 255)
                    out[v * w + u] = pattern.toByte()
                }
            }
            return out
        }

        val estimator = MonocularFlowDepthEstimator()
        val pose0 = Pose3D(Vec3(0f, 1.35f, 0f), Quat.IDENTITY, 1_000L, FrameId.ARCORE_WORLD, TrackingQuality.PDR_FALLBACK)
        val pose1 = Pose3D(Vec3(0.18f, 1.35f, 0f), Quat.IDENTITY, 2_000L, FrameId.ARCORE_WORLD, TrackingQuality.PDR_FALLBACK)

        val first = estimator.processFrame(1_000L, w, h, renderWallView(pose0.position), pose0, fx, fy, cx, cy)
        assertEquals(null, first)

        val depthFrame = estimator.processFrame(2_000L, w, h, renderWallView(pose1.position), pose1, fx, fy, cx, cy)
        assertNotNull("Expected monocular parallax depth frame after 18 cm baseline", depthFrame)
        assertEquals(DepthSourceMode.MONOCULAR_PARALLAX, depthFrame!!.sourceMode)

        val validDepths = depthFrame.depthMillimeters
            .map { (it.toInt() and 0xFFFF) * 0.001f }
            .filter { it > 0.1f }
        assertTrue("Expected at least 20 valid triangulated patches, got ${validDepths.size}", validDepths.size >= 20)

        val medianDepth = validDepths.sorted()[validDepths.size / 2]
        assertTrue("Expected median depth near 2.0m, got $medianDepth", abs(medianDepth - 2.0f) < 0.25f)

        val grid = SparseVoxelGrid(VoxelGridConfig.COARSE_10CM)
        val integrator = DepthVoxelIntegrator()
        repeat(4) { idx ->
            integrator.integrate(depthFrame.copy(timestampNanos = 2_000L + idx), grid)
        }
        assertTrue(
            "Expected wall voxel near Z=-2.0m to be occupied",
            grid.isOccupied(VoxelKey.fromWorld(Vec3(0f, 1.35f, -2.0f), 0.10f)) ||
                grid.stats().occupiedVoxels >= 10,
        )
    }
}
