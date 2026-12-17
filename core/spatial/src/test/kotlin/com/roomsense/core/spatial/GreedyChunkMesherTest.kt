package com.roomsense.core.spatial

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GreedyChunkMesherTest {

    @Test
    fun `single voxel emits 6 quads with valid CCW outward winding`() {
        val grid = SparseVoxelGrid(VoxelGridConfig.COARSE_10CM)
        grid.integrateBatch { s -> repeat(3) { s.integrateHit(Vec3(0.05f, 0.55f, 0.05f), it.toLong()) } }

        val meshes = grid.withReadLock { view ->
            view.chunks().flatMap { GreedyChunkMesher.meshChunk(it, view) }
        }
        assertEquals(1, meshes.size)
        assertEquals(6, meshes[0].quadCount)
        assertEquals(12, meshes[0].triangleCount)
        assertAllTrianglesCcw(meshes[0])
    }

    @Test
    fun `solid 4x1x4 slab merges into exactly 6 quads instead of 96`() {
        val grid = SparseVoxelGrid(VoxelGridConfig.COARSE_10CM)
        grid.integrateBatch { s ->
            for (x in 0 until 4) {
                for (z in 0 until 4) {
                    val p = Vec3((x + 0.5f) * 0.10f, 0.55f, (z + 0.5f) * 0.10f)
                    repeat(3) { s.integrateHit(p, it.toLong()) }
                }
            }
        }
        val meshes = grid.withReadLock { view ->
            view.chunks().flatMap { GreedyChunkMesher.meshChunk(it, view) }
        }
        assertEquals(1, meshes.size)
        assertEquals(6, meshes[0].quadCount)
        assertAllTrianglesCcw(meshes[0])
    }

    @Test
    fun `adjacent voxels across chunk boundary cull shared internal face`() {
        val grid = SparseVoxelGrid(VoxelGridConfig.COARSE_10CM)
        grid.integrateBatch { s ->
            // vx = 15 (chunk 0) and vx = 16 (chunk 1)
            repeat(3) {
                s.integrateHit(Vec3(1.55f, 0.55f, 0.05f), it.toLong())
                s.integrateHit(Vec3(1.65f, 0.55f, 0.05f), it.toLong())
            }
        }
        val meshes = grid.withReadLock { view ->
            view.chunks().flatMap { GreedyChunkMesher.meshChunk(it, view) }
        }
        assertEquals(2, meshes.size)
        val totalQuads = meshes.sumOf { it.quadCount }
        assertEquals(10, totalQuads)
        meshes.forEach(::assertAllTrianglesCcw)
    }

    @Test
    fun `diff mesh culls internal shared faces between adjacent added voxels`() {
        val entries = listOf(
            VoxelDiffEntry(VoxelKey.pack(1, 2, 3).packed, Vec3(0.15f, 0.25f, 0.35f), VoxelDiffStatus.ADDED, 2.5f, 0.9f),
            VoxelDiffEntry(VoxelKey.pack(2, 2, 3).packed, Vec3(0.25f, 0.25f, 0.35f), VoxelDiffStatus.ADDED, 2.5f, 0.9f),
        )
        val bundle = GreedyChunkMesher.meshSparseDiff(entries, voxelSizeMeters = 0.10f, version = 7L)
        assertNotNull(bundle.addedMesh)
        assertEquals(10, bundle.addedMesh!!.quadCount)
        assertAllTrianglesCcw(bundle.addedMesh!!)
    }

    private fun assertAllTrianglesCcw(mesh: ChunkMeshData) {
        val p = mesh.positions
        val n = mesh.normals
        val idx = mesh.indices
        for (t in 0 until idx.size step 3) {
            val i0 = idx[t] * 3
            val i1 = idx[t + 1] * 3
            val i2 = idx[t + 2] * 3
            val v0 = Vec3(p[i0], p[i0 + 1], p[i0 + 2])
            val v1 = Vec3(p[i1], p[i1 + 1], p[i1 + 2])
            val v2 = Vec3(p[i2], p[i2 + 1], p[i2 + 2])
            val norm = Vec3(n[i0], n[i0 + 1], n[i0 + 2])
            val windingDot = (v1 - v0).cross(v2 - v0).dot(norm)
            assertTrue("Triangle at $t has inverted winding (dot=$windingDot, norm=$norm)", windingDot > 1e-6f)
        }
    }
}
