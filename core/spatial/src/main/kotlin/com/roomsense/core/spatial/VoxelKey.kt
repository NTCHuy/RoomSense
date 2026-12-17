package com.roomsense.core.spatial

import kotlin.math.floor

/**
 * Signed 21-bit-per-axis voxel coordinate packed into a single 64-bit [Long].
 *
 * Valid integer range per axis: `[-1_048_576, +1_048_575]`.
 * At 5 cm voxel resolution this addresses `±52.4 km` along every axis without wrapping.
 */
@JvmInline
value class VoxelKey(val packed: Long) {
    val x: Int get() = ((packed shl 1) shr 43).toInt()
    val y: Int get() = ((packed shl 22) shr 43).toInt()
    val z: Int get() = ((packed shl 43) shr 43).toInt()

    val chunkX: Int get() = x shr CHUNK_SHIFT
    val chunkY: Int get() = y shr CHUNK_SHIFT
    val chunkZ: Int get() = z shr CHUNK_SHIFT

    val localX: Int get() = x and CHUNK_MASK
    val localY: Int get() = y and CHUNK_MASK
    val localZ: Int get() = z and CHUNK_MASK

    fun chunkKey(): ChunkKey = ChunkKey.pack(chunkX, chunkY, chunkZ)

    fun localIndex(): Int = (localY shl (CHUNK_SHIFT * 2)) or (localZ shl CHUNK_SHIFT) or localX

    fun toWorldCenter(voxelSizeMeters: Float): Vec3 = Vec3(
        x = (x + 0.5f) * voxelSizeMeters,
        y = (y + 0.5f) * voxelSizeMeters,
        z = (z + 0.5f) * voxelSizeMeters,
    )

    fun offset(dx: Int, dy: Int, dz: Int): VoxelKey = pack(x + dx, y + dy, z + dz)

    override fun toString(): String = "Voxel($x, $y, $z)"

    companion object {
        const val CHUNK_SHIFT = 4
        const val CHUNK_SIZE = 1 shl CHUNK_SHIFT // 16 voxels per chunk edge
        const val CHUNK_MASK = CHUNK_SIZE - 1    // 0xF
        const val CHUNK_VOLUME = CHUNK_SIZE * CHUNK_SIZE * CHUNK_SIZE // 4,096 voxels

        private const val MASK_21 = 0x1F_FFFFL
        const val MIN_COORD = -(1 shl 20)
        const val MAX_COORD = (1 shl 20) - 1

        fun pack(x: Int, y: Int, z: Int): VoxelKey {
            require(x in MIN_COORD..MAX_COORD && y in MIN_COORD..MAX_COORD && z in MIN_COORD..MAX_COORD) {
                "Voxel coordinate ($x, $y, $z) outside 21-bit signed range [$MIN_COORD, $MAX_COORD]"
            }
            val bits = ((x.toLong() and MASK_21) shl 42) or
                ((y.toLong() and MASK_21) shl 21) or
                (z.toLong() and MASK_21)
            return VoxelKey(bits)
        }

        fun fromWorld(point: Vec3, voxelSizeMeters: Float): VoxelKey = pack(
            x = floor(point.x / voxelSizeMeters).toInt(),
            y = floor(point.y / voxelSizeMeters).toInt(),
            z = floor(point.z / voxelSizeMeters).toInt(),
        )

        fun fromChunkAndLocal(chunk: ChunkKey, localIndex: Int): VoxelKey {
            val lx = localIndex and CHUNK_MASK
            val lz = (localIndex shr CHUNK_SHIFT) and CHUNK_MASK
            val ly = (localIndex shr (CHUNK_SHIFT * 2)) and CHUNK_MASK
            return pack(
                x = (chunk.x shl CHUNK_SHIFT) + lx,
                y = (chunk.y shl CHUNK_SHIFT) + ly,
                z = (chunk.z shl CHUNK_SHIFT) + lz,
            )
        }
    }
}

/**
 * Signed 21-bit-per-axis key identifying a `16 x 16 x 16` [VoxelChunk] block.
 */
@JvmInline
value class ChunkKey(val packed: Long) {
    val x: Int get() = ((packed shl 1) shr 43).toInt()
    val y: Int get() = ((packed shl 22) shr 43).toInt()
    val z: Int get() = ((packed shl 43) shr 43).toInt()

    override fun toString(): String = "Chunk($x, $y, $z)"

    companion object {
        private const val MASK_21 = 0x1F_FFFFL

        fun pack(cx: Int, cy: Int, cz: Int): ChunkKey {
            val bits = ((cx.toLong() and MASK_21) shl 42) or
                ((cy.toLong() and MASK_21) shl 21) or
                (cz.toLong() and MASK_21)
            return ChunkKey(bits)
        }
    }
}

/**
 * Bitmask flags stored per voxel inside `VoxelChunk.layerFlags`.
 */
object VoxelSourceBits {
    const val NONE: Int = 0
    const val STATIC_BASELINE: Int = 1 shl 0
    const val VISUAL_DEPTH: Int = 1 shl 1
    const val ACOUSTIC_ECHO: Int = 1 shl 2
    const val RF_ANOMALY: Int = 1 shl 3
    const val MAGNETIC_ANOMALY: Int = 1 shl 4
    const val PLANE_PRIOR: Int = 1 shl 5
    const val HUMAN_MASKED_RECENTLY: Int = 1 shl 6
}
