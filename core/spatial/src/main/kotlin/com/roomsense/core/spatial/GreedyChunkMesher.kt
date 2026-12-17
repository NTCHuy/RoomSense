package com.roomsense.core.spatial

/**
 * Pure-JVM 2D greedy mesher producing compact, normal-shaded, right-handed CCW triangle meshes
 * for `16 x 16 x 16` [VoxelChunk] blocks and sparse diff / baseline voxel sets.
 *
 * Typical indoor surfaces (floors, walls, desks) compress by **10x–40x** compared to emitting
 * one cube per voxel, allowing tens of thousands of voxels to render smoothly in one Filament
 * draw call per `(chunk, VoxelVisualBucket)`.
 */
object GreedyChunkMesher {

    private const val N = VoxelKey.CHUNK_SIZE
    private val EMPTY_BUCKET = -1

    /**
     * Generates greedy-meshed [ChunkMeshData] for a single [chunk], split by [VoxelVisualBucket].
     * Cross-chunk neighbor faces are culled via [readView].
     *
     * @param excludedPackedKeys Optional voxel keys to skip (e.g. `ADDED` diff voxels in
     *   [DiffMode.COMPARE_DIFF] so the green overlay never z-fights with dimmed baseline geometry).
     */
    fun meshChunk(
        chunk: VoxelChunk,
        readView: VoxelReadView,
        excludedPackedKeys: Set<Long> = emptySet(),
    ): List<ChunkMeshData> {
        if (chunk.occupiedCount == 0) return emptyList()

        val voxelSize = readView.config.voxelSizeMeters
        val originX = chunk.key.x shl VoxelKey.CHUNK_SHIFT
        val originY = chunk.key.y shl VoxelKey.CHUNK_SHIFT
        val originZ = chunk.key.z shl VoxelKey.CHUNK_SHIFT

        val builders = arrayOfNulls<MeshBuilder>(VoxelVisualBucket.entries.size)
        val mask = IntArray(N * N)
        val coord = IntArray(3)
        val neighbor = IntArray(3)
        val p00 = IntArray(3)
        val p10 = IntArray(3)
        val p11 = IntArray(3)
        val p01 = IntArray(3)

        fun visibleBucket(vx: Int, vy: Int, vz: Int): Int {
            val bucket = readView.bucketAt(vx, vy, vz) ?: return EMPTY_BUCKET
            if (excludedPackedKeys.isNotEmpty() && VoxelKey.pack(vx, vy, vz).packed in excludedPackedKeys) {
                return EMPTY_BUCKET
            }
            return bucket.ordinal
        }

        // Sweep each normal axis d in {0=X, 1=Y, 2=Z}; (u, v, d) is always right-handed (e_u x e_v = +e_d).
        for (d in 0 until 3) {
            val u = (d + 1) % 3
            val v = (d + 2) % 3

            for (positive in booleanArrayOf(true, false)) {
                val stepD = if (positive) 1 else -1
                val normalX = if (d == 0) stepD.toFloat() else 0f
                val normalY = if (d == 1) stepD.toFloat() else 0f
                val normalZ = if (d == 2) stepD.toFloat() else 0f

                for (slice in 0 until N) {
                    coord[d] = slice
                    neighbor[d] = slice + stepD

                    var anyFace = false
                    var mi = 0
                    for (lv in 0 until N) {
                        coord[v] = lv
                        neighbor[v] = lv
                        for (lu in 0 until N) {
                            coord[u] = lu
                            neighbor[u] = lu

                            val vx = originX + coord[0]
                            val vy = originY + coord[1]
                            val vz = originZ + coord[2]
                            val b = visibleBucket(vx, vy, vz)
                            if (b == EMPTY_BUCKET) {
                                mask[mi++] = EMPTY_BUCKET
                                continue
                            }
                            val nb = visibleBucket(
                                originX + neighbor[0],
                                originY + neighbor[1],
                                originZ + neighbor[2],
                            )
                            // Cull face if the adjacent voxel across the face is also occupied (solid & visible).
                            if (nb != EMPTY_BUCKET) {
                                mask[mi++] = EMPTY_BUCKET
                            } else {
                                mask[mi++] = b
                                anyFace = true
                            }
                        }
                    }

                    if (!anyFace) continue

                    val planeD = slice + if (positive) 1 else 0
                    for (lv in 0 until N) {
                        var lu = 0
                        while (lu < N) {
                            val b = mask[lv * N + lu]
                            if (b == EMPTY_BUCKET) {
                                lu++
                                continue
                            }

                            // Expand maximal width along u
                            var w = 1
                            while (lu + w < N && mask[lv * N + lu + w] == b) w++

                            // Expand maximal height along v while all cells in [lu, lu + w) match b
                            var h = 1
                            outer@ while (lv + h < N) {
                                val row = (lv + h) * N + lu
                                for (k in 0 until w) {
                                    if (mask[row + k] != b) break@outer
                                }
                                h++
                            }

                            // Clear merged rectangle from mask
                            for (dv in 0 until h) {
                                val row = (lv + dv) * N + lu
                                for (du in 0 until w) {
                                    mask[row + du] = EMPTY_BUCKET
                                }
                            }

                            p00[d] = planeD; p00[u] = lu; p00[v] = lv
                            p10[d] = planeD; p10[u] = lu + w; p10[v] = lv
                            p11[d] = planeD; p11[u] = lu + w; p11[v] = lv + h
                            p01[d] = planeD; p01[u] = lu; p01[v] = lv + h

                            val builder = builders[b] ?: MeshBuilder().also { builders[b] = it }
                            builder.addQuad(
                                x0 = (originX + p00[0]) * voxelSize,
                                y0 = (originY + p00[1]) * voxelSize,
                                z0 = (originZ + p00[2]) * voxelSize,
                                x1 = (originX + p10[0]) * voxelSize,
                                y1 = (originY + p10[1]) * voxelSize,
                                z1 = (originZ + p10[2]) * voxelSize,
                                x2 = (originX + p11[0]) * voxelSize,
                                y2 = (originY + p11[1]) * voxelSize,
                                z2 = (originZ + p11[2]) * voxelSize,
                                x3 = (originX + p01[0]) * voxelSize,
                                y3 = (originY + p01[1]) * voxelSize,
                                z3 = (originZ + p01[2]) * voxelSize,
                                nx = normalX,
                                ny = normalY,
                                nz = normalZ,
                                flipWinding = !positive,
                            )

                            lu += w
                        }
                    }
                }
            }
        }

        val out = ArrayList<ChunkMeshData>(3)
        for (i in builders.indices) {
            val b = builders[i] ?: continue
            if (b.isNotEmpty) {
                out.add(
                    b.build(
                        chunkPackedKey = chunk.key.packed,
                        bucket = VoxelVisualBucket.entries[i],
                        dirtyVersion = chunk.dirtyVersion,
                    ),
                )
            }
        }
        return out
    }

    /**
     * Builds face-culled consolidated triangle meshes for `ADDED` and `REMOVED` diff voxels.
     * Slightly inflates by [inflateMeters] (default 0.002 m) to prevent z-fighting when overlaid
     * on planes or adjacent static geometry.
     */
    fun meshSparseDiff(
        entries: List<VoxelDiffEntry>,
        voxelSizeMeters: Float,
        version: Long,
        inflateMeters: Float = 0.002f,
    ): DiffMeshBundle {
        if (entries.isEmpty()) return DiffMeshBundle(version = version)
        val addedKeys = HashSet<Long>()
        val removedKeys = HashSet<Long>()
        for (e in entries) {
            when (e.status) {
                VoxelDiffStatus.ADDED -> addedKeys.add(e.packedKey)
                VoxelDiffStatus.REMOVED -> removedKeys.add(e.packedKey)
                VoxelDiffStatus.DISTURBED -> Unit // Rendered as pulsing amber heat-zone spheres
            }
        }
        return DiffMeshBundle(
            version = version,
            addedMesh = meshKeySet(addedKeys, voxelSizeMeters, VoxelVisualBucket.DIFF_ADDED, version, -1L, inflateMeters),
            removedMesh = meshKeySet(removedKeys, voxelSizeMeters, VoxelVisualBucket.DIFF_REMOVED, version, -2L, inflateMeters),
        )
    }

    /**
     * Builds a face-culled chunked mesh set for a frozen [BaselineSnapshot] (used in [DiffMode.BASELINE_ONLY]).
     */
    fun meshBaseline(
        baseline: BaselineSnapshot,
        version: Long,
    ): List<ChunkMeshData> {
        if (baseline.occupiedLogOdds.isEmpty()) return emptyList()
        val mesh = meshKeySet(
            keys = baseline.occupiedLogOdds.keys,
            voxelSizeMeters = baseline.voxelSizeMeters,
            bucket = VoxelVisualBucket.BASELINE,
            version = version,
            meshId = -3L,
            inflateMeters = 0f,
        )
        return if (mesh != null) listOf(mesh) else emptyList()
    }

    private fun meshKeySet(
        keys: Set<Long>,
        voxelSizeMeters: Float,
        bucket: VoxelVisualBucket,
        version: Long,
        meshId: Long,
        inflateMeters: Float,
    ): ChunkMeshData? {
        if (keys.isEmpty()) return null
        val builder = MeshBuilder(initialQuads = keys.size * 2)
        val s = voxelSizeMeters
        val pad = inflateMeters

        for (packed in keys) {
            val k = VoxelKey(packed)
            val vx = k.x
            val vy = k.y
            val vz = k.z
            val x0 = vx * s - pad; val x1 = (vx + 1) * s + pad
            val y0 = vy * s - pad; val y1 = (vy + 1) * s + pad
            val z0 = vz * s - pad; val z1 = (vz + 1) * s + pad

            // +X (Y x Z = +X)
            if (VoxelKey.pack(vx + 1, vy, vz).packed !in keys) {
                builder.addQuad(x1, y0, z0, x1, y1, z0, x1, y1, z1, x1, y0, z1, 1f, 0f, 0f, flipWinding = false)
            }
            // -X
            if (VoxelKey.pack(vx - 1, vy, vz).packed !in keys) {
                builder.addQuad(x0, y0, z0, x0, y1, z0, x0, y1, z1, x0, y0, z1, -1f, 0f, 0f, flipWinding = true)
            }
            // +Y (Z x X = +Y)
            if (VoxelKey.pack(vx, vy + 1, vz).packed !in keys) {
                builder.addQuad(x0, y1, z0, x0, y1, z1, x1, y1, z1, x1, y1, z0, 0f, 1f, 0f, flipWinding = false)
            }
            // -Y
            if (VoxelKey.pack(vx, vy - 1, vz).packed !in keys) {
                builder.addQuad(x0, y0, z0, x0, y0, z1, x1, y0, z1, x1, y0, z0, 0f, -1f, 0f, flipWinding = true)
            }
            // +Z (X x Y = +Z)
            if (VoxelKey.pack(vx, vy, vz + 1).packed !in keys) {
                builder.addQuad(x0, y0, z1, x1, y0, z1, x1, y1, z1, x0, y1, z1, 0f, 0f, 1f, flipWinding = false)
            }
            // -Z
            if (VoxelKey.pack(vx, vy, vz - 1).packed !in keys) {
                builder.addQuad(x0, y0, z0, x1, y0, z0, x1, y1, z0, x0, y1, z0, 0f, 0f, -1f, flipWinding = true)
            }
        }
        return if (builder.isNotEmpty) builder.build(meshId, bucket, version) else null
    }

    private class MeshBuilder(initialQuads: Int = 64) {
        private var pos = FloatArray(initialQuads.coerceAtLeast(8) * 4 * 3)
        private var norm = FloatArray(pos.size)
        private var idx = IntArray(initialQuads.coerceAtLeast(8) * 6)
        private var posLen = 0
        private var idxLen = 0

        val isNotEmpty: Boolean get() = idxLen > 0

        fun addQuad(
            x0: Float, y0: Float, z0: Float,
            x1: Float, y1: Float, z1: Float,
            x2: Float, y2: Float, z2: Float,
            x3: Float, y3: Float, z3: Float,
            nx: Float, ny: Float, nz: Float,
            flipWinding: Boolean,
        ) {
            ensurePosCapacity(12)
            ensureIdxCapacity(6)
            val baseVertex = posLen / 3

            val p = pos; val n = norm; var o = posLen
            p[o] = x0; p[o + 1] = y0; p[o + 2] = z0
            p[o + 3] = x1; p[o + 4] = y1; p[o + 5] = z1
            p[o + 6] = x2; p[o + 7] = y2; p[o + 8] = z2
            p[o + 9] = x3; p[o + 10] = y3; p[o + 11] = z3

            n[o] = nx; n[o + 1] = ny; n[o + 2] = nz
            n[o + 3] = nx; n[o + 4] = ny; n[o + 5] = nz
            n[o + 6] = nx; n[o + 7] = ny; n[o + 8] = nz
            n[o + 9] = nx; n[o + 10] = ny; n[o + 11] = nz
            posLen = o + 12

            val iArr = idx; val io = idxLen
            if (!flipWinding) {
                iArr[io] = baseVertex
                iArr[io + 1] = baseVertex + 1
                iArr[io + 2] = baseVertex + 2
                iArr[io + 3] = baseVertex
                iArr[io + 4] = baseVertex + 2
                iArr[io + 5] = baseVertex + 3
            } else {
                iArr[io] = baseVertex
                iArr[io + 1] = baseVertex + 2
                iArr[io + 2] = baseVertex + 1
                iArr[io + 3] = baseVertex
                iArr[io + 4] = baseVertex + 3
                iArr[io + 5] = baseVertex + 2
            }
            idxLen = io + 6
        }

        fun build(chunkPackedKey: Long, bucket: VoxelVisualBucket, dirtyVersion: Long): ChunkMeshData =
            ChunkMeshData(
                chunkPackedKey = chunkPackedKey,
                bucket = bucket,
                dirtyVersion = dirtyVersion,
                positions = pos.copyOf(posLen),
                normals = norm.copyOf(posLen),
                indices = idx.copyOf(idxLen),
            )

        private fun ensurePosCapacity(extra: Int) {
            if (posLen + extra <= pos.size) return
            val newSize = maxOf(pos.size * 2, posLen + extra)
            pos = pos.copyOf(newSize)
            norm = norm.copyOf(newSize)
        }

        private fun ensureIdxCapacity(extra: Int) {
            if (idxLen + extra <= idx.size) return
            idx = idx.copyOf(maxOf(idx.size * 2, idxLen + extra))
        }
    }
}
