package com.roomsense.sensor.visual

import com.roomsense.core.sensors.DepthSourceMode
import com.roomsense.core.sensors.PersonMask
import com.roomsense.core.sensors.SensorFrame
import com.roomsense.core.spatial.Pose3D
import com.roomsense.core.spatial.Quat
import com.roomsense.core.spatial.SparseVoxelGrid
import com.roomsense.core.spatial.Vec3
import com.roomsense.core.spatial.VoxelGridConfig
import com.roomsense.core.spatial.VoxelKey
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DepthVoxelIntegratorTest {

    @Test
    fun `fuses valid depth wall, skips low confidence and human mask, and carves foreground`() {
        val grid = SparseVoxelGrid(VoxelGridConfig.COARSE_10CM)
        val integrator = DepthVoxelIntegrator()
        val cfg = DepthIntegratorConfig(pixelStride = 1, rayCarveStride = 1, minConfidence = 0.5f)

        val w = 16
        val h = 16
        val depth = ShortArray(w * h) { 2_000.toShort() } // flat wall at Z = -2.0 m
        val conf = ByteArray(w * h) { 240.toByte() }

        // Mark top-left quadrant as low confidence (must be ignored)
        for (y in 0 until 4) for (x in 0 until 4) conf[y * w + x] = 20

        // Seed a phantom obstacle at Z = -1.0 m right along the center ray
        val obstacle = Vec3(0f, 0f, -1.0f)
        repeat(3) { grid.integrateHit(obstacle, it.toLong()) }
        assertTrue(grid.isOccupied(VoxelKey.fromWorld(obstacle, 0.10f)))

        // Mask the far-right strip as a person (u >= 0.75)
        val mask = PersonMask { u, _ -> u >= 0.75f }

        val frame = SensorFrame.RawDepth(
            timestampNanos = 500L,
            arCorePose = Pose3D(Vec3.ZERO, Quat.IDENTITY, 500L),
            width = w,
            height = h,
            fx = 16f,
            fy = 16f,
            cx = 8f,
            cy = 8f,
            depthMillimeters = depth,
            confidence = conf,
            sourceMode = DepthSourceMode.RAW_DEPTH,
        )

        val stats = integrator.integrate(frame.copy(timestampNanos = 501L), grid, mask, cfg)
        assertTrue(stats.pointsFused > 0)
        assertTrue(stats.raysCarved > 0)
        assertTrue(stats.maskedPixels > 0)

        // Repeated depth frames should carve away the phantom obstacle and leave the Z=-2.0 m wall solid
        repeat(8) { i ->
            integrator.integrate(frame.copy(timestampNanos = 600L + i), grid, mask, cfg)
        }
        assertFalse(
            "Foreground phantom should be carved by DDA rays",
            grid.isOccupied(VoxelKey.fromWorld(obstacle, 0.10f)),
        )
        assertTrue(
            "Center wall at Z=-2.0m should be occupied",
            grid.isOccupied(VoxelKey.fromWorld(Vec3(0f, 0f, -2.0f), 0.10f)),
        )
        // Rightmost masked column corresponds to u=15 -> x = (15-8)*2/16 = +0.875 m (must remain empty)
        assertFalse(
            "Human-masked pixels must never bake into voxels",
            grid.isOccupied(VoxelKey.fromWorld(Vec3(0.875f, 0f, -2.0f), 0.10f)),
        )
    }
}
