package com.roomsense.core.spatial

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChangeDetectionEngineTest {

    @Test
    fun `clusters 6-connected voxels, filters speckle, and pairs moved objects`() {
        val engine = ChangeDetectionEngine(ChangeDetectionConfig(minGeometricClusterVoxels = 3))
        val size = 0.10f

        val entries = mutableListOf<VoxelDiffEntry>()
        // Removed 2x2x1 object (4 voxels) around x=0
        for (x in 0..1) for (z in 0..1) {
            val k = VoxelKey.pack(x, 1, z)
            entries += VoxelDiffEntry(k.packed, k.toWorldCenter(size), VoxelDiffStatus.REMOVED, -3.5f, 0.85f)
        }
        // Added 2x2x1 object (4 voxels) 1.5 m away (x=15..16) -> should get movedHint
        for (x in 15..16) for (z in 0..1) {
            val k = VoxelKey.pack(x, 1, z)
            entries += VoxelDiffEntry(k.packed, k.toWorldCenter(size), VoxelDiffStatus.ADDED, 3.0f, 0.92f)
        }
        // Isolated 2-voxel speckle -> must be filtered out
        val s1 = VoxelKey.pack(50, 1, 50)
        val s2 = VoxelKey.pack(51, 1, 50)
        entries += VoxelDiffEntry(s1.packed, s1.toWorldCenter(size), VoxelDiffStatus.ADDED, 2.0f, 0.7f)
        entries += VoxelDiffEntry(s2.packed, s2.toWorldCenter(size), VoxelDiffStatus.ADDED, 2.0f, 0.7f)

        val first = engine.update(entries, size, WorldOriginAlignment.IDENTITY, epochMillis = 10_000L)
        assertEquals(2, first.clusters.size)
        val added = first.clusters.first { it.status == VoxelDiffStatus.ADDED }
        val removed = first.clusters.first { it.status == VoxelDiffStatus.REMOVED }
        assertEquals(4, added.voxelCount)
        assertEquals(4f, added.volumeLiters, 0.05f) // 4 * (0.1^3) * 1000 = 4 L
        assertNotNull(added.movedHint)
        assertNotNull(removed.movedHint)
        assertEquals(2, first.logNewestFirst.size)

        // Repeating the exact same diff must NOT duplicate log entries
        val second = engine.update(entries, size, WorldOriginAlignment.IDENTITY, epochMillis = 11_000L)
        assertEquals(2, second.logNewestFirst.size)
        assertTrue(second.clusters.map { it.id }.toSet() == first.clusters.map { it.id }.toSet())
    }
}
