package com.roomsense.core.spatial

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SparseVoxelGridTest {

    @Test
    fun `VoxelKey packs and unpacks positive, negative, and boundary 21-bit coords`() {
        val cases = listOf(
            Triple(0, 0, 0),
            Triple(-1, -1, -1),
            Triple(42, -17, 1024),
            Triple(VoxelKey.MIN_COORD, VoxelKey.MAX_COORD, -500_000),
            Triple(VoxelKey.MAX_COORD, VoxelKey.MIN_COORD, VoxelKey.MAX_COORD),
        )
        for ((x, y, z) in cases) {
            val key = VoxelKey.pack(x, y, z)
            assertEquals(x, key.x)
            assertEquals(y, key.y)
            assertEquals(z, key.z)

            val reconstructed = VoxelKey.fromChunkAndLocal(key.chunkKey(), key.localIndex())
            assertEquals(key, reconstructed)
        }
    }

    @Test
    fun `worldToVoxel handles negative coordinates consistently with floor division`() {
        val size = 0.05f
        val key = VoxelKey.fromWorld(Vec3(-0.02f, -0.05f, 0.05f), size)
        assertEquals(-1, key.x)
        assertEquals(-1, key.y)
        assertEquals(1, key.z)
        assertEquals(-1, key.chunkX)
        assertEquals(15, key.localX)
    }

    @Test
    fun `humanMasked hits are never baked into occupancy`() {
        val grid = SparseVoxelGrid(VoxelGridConfig.FINE_5CM)
        val pt = Vec3(0.5f, 1.2f, -1.0f)
        repeat(10) {
            grid.integrateHit(pt, timestampNanos = it.toLong(), humanMasked = true)
        }
        val key = VoxelKey.fromWorld(pt, grid.config.voxelSizeMeters)
        assertFalse(grid.isOccupied(key))
        assertEquals(0, grid.stats().occupiedVoxels)
        assertEquals(0, grid.stats().allocatedChunks)
    }

    @Test
    fun `baseline capture requires min observations and diff detects added, removed, disturbed`() {
        val config = VoxelGridConfig.COARSE_10CM.copy(minBaselineObservations = 3)
        val grid = SparseVoxelGrid(config)
        val wallPt = Vec3(0.15f, 0.55f, -1.05f)
        val stoolPt = Vec3(1.05f, 0.25f, 0.05f)
        val noisePt = Vec3(-1.05f, 0.25f, 0.05f)
        val newBoxPt = Vec3(-0.25f, 0.15f, 0.55f)
        val nlosPt = Vec3(2.05f, 1.05f, -0.55f)

        // Confirmed wall and stool (3 hits each)
        repeat(3) {
            grid.integrateHit(wallPt, it.toLong())
            grid.integrateHit(stoolPt, it.toLong())
        }
        // Single transient hit (must NOT enter baseline)
        grid.integrateHit(noisePt, 10L)

        val baseline = grid.captureBaseline(epochMillis = 1_000L)
        assertEquals(2, baseline.occupiedLogOdds.size)
        assertTrue(baseline.occupiedLogOdds.containsKey(VoxelKey.fromWorld(wallPt, 0.10f).packed))
        assertTrue(baseline.occupiedLogOdds.containsKey(VoxelKey.fromWorld(stoolPt, 0.10f).packed))
        assertFalse(baseline.occupiedLogOdds.containsKey(VoxelKey.fromWorld(noisePt, 0.10f).packed))

        // Carve away stool, add new box, emit disturbance
        repeat(12) { grid.integrateMiss(stoolPt, 100L + it) }
        repeat(3) { grid.integrateHit(newBoxPt, 200L + it) }
        grid.recordDisturbanceVariance(nlosPt, 0.9f, 300L, VoxelSourceBits.ACOUSTIC_ECHO)

        val diff = grid.computeDiff()
        assertEquals(1, diff.count { it.status == VoxelDiffStatus.REMOVED })
        assertEquals(1, diff.count { it.status == VoxelDiffStatus.ADDED })
        assertEquals(1, diff.count { it.status == VoxelDiffStatus.DISTURBED })
    }

    @Test
    fun `sample room populates occupied voxels and baseline diff cleanly`() {
        val engine = RoomMapEngine()
        engine.loadDemoRoom(nowNanos = 5_000_000L, epochMillis = 20_000L)
        val snap = engine.snapshot.value

        assertTrue(snap.isDemoRoomLoaded)
        assertTrue(snap.hasBaseline)
        assertTrue(snap.planes.size >= 4)
        assertTrue(snap.stats.occupiedVoxels > 20)
        assertTrue(snap.stats.addedVoxels > 0)
        assertTrue(snap.stats.removedVoxels > 0)
        assertTrue(snap.stats.disturbedVoxels > 0)
        assertTrue(snap.trajectoryGrid.size >= 10)
        assertTrue(snap.chunkMeshes.isNotEmpty())
        assertTrue(snap.changeClusters.isNotEmpty())
    }

    @Test
    fun `3D DDA ray carving clears intermediate voxels without eroding hit surface`() {
        val grid = SparseVoxelGrid(VoxelGridConfig.COARSE_10CM)
        val removedObstacle = Vec3(0.05f, 0.55f, -1.05f)
        val backWall = Vec3(0.05f, 0.55f, -2.55f)
        val camera = Vec3(0.05f, 0.55f, 0.05f)

        grid.integrateBatch { scope ->
            repeat(4) {
                scope.integrateHit(removedObstacle, it.toLong())
                scope.integrateHit(backWall, it.toLong())
            }
        }
        val obstacleKey = VoxelKey.fromWorld(removedObstacle, 0.10f)
        val wallKey = VoxelKey.fromWorld(backWall, 0.10f)
        assertTrue(grid.isOccupied(obstacleKey))
        assertTrue(grid.isOccupied(wallKey))

        // Shoot rays past the obstacle's old location to the back wall
        grid.integrateBatch { scope ->
            repeat(15) { i ->
                scope.carveRay(camera, backWall, timestampNanos = 100L + i, stopMarginMeters = 0.15f)
            }
        }
        assertFalse("Obstacle along ray should be carved away", grid.isOccupied(obstacleKey))
        assertTrue("Back wall hit surface must stay occupied", grid.isOccupied(wallKey))
    }
}
