package com.roomsense.core.spatial

import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.sqrt

data class VoxelGridConfig(
    /** Edge length of each cubic voxel in meters (5 cm–10 cm recommended for indoor rooms). */
    val voxelSizeMeters: Float = 0.08f,
    /** Log-odds increment added when a sensor observes a surface hit in a voxel. */
    val logOddsHit: Float = 1.15f,
    /** Log-odds decrement added when a ray passes cleanly through free space in a voxel. */
    val logOddsMiss: Float = -0.45f,
    /** Lower saturation clamp `L_min` (prevents slow adaptation when a new object arrives). */
    val logOddsMin: Float = -5.0f,
    /** Upper saturation clamp `L_max` (prevents slow adaptation when an object is removed). */
    val logOddsMax: Float = 7.0f,
    /** Threshold above which a voxel is classified as occupied (`L = 0.85` ≈ 70% probability). */
    val occupiedThreshold: Float = 0.85f,
    /** Minimum confirming observations required before promoting a voxel into the static baseline. */
    val minBaselineObservations: Int = 3,
    /** Minimum log-odds delta from baseline to emit a dynamic change diff entry. */
    val diffLogOddsThreshold: Float = 1.25f,
    /** Acoustic/RF variance above which a voxel is flagged as actively disturbed. */
    val disturbanceVarianceThreshold: Float = 0.65f,
) {
    init {
        require(voxelSizeMeters in 0.02f..0.50f) {
            "voxelSizeMeters must be in 0.02..0.50 m, got $voxelSizeMeters"
        }
        require(logOddsMin < 0f && logOddsMax > 0f)
        require(minBaselineObservations >= 1)
    }

    val voxelVolumeLiters: Float
        get() = voxelSizeMeters * voxelSizeMeters * voxelSizeMeters * 1_000f

    val label: String get() = "${(voxelSizeMeters * 100f).toInt()}cm"

    companion object {
        val FINE_5CM = VoxelGridConfig(voxelSizeMeters = 0.05f)
        val BALANCED_8CM = VoxelGridConfig(voxelSizeMeters = 0.08f)
        val COARSE_10CM = VoxelGridConfig(voxelSizeMeters = 0.10f)
        val DEFAULT = BALANCED_8CM
    }
}

/**
 * Structure-of-Arrays (SoA) `16 x 16 x 16` chunk storing occupancy in flat primitive arrays.
 *
 * Secondary modalities (geomagnetic field, RF RSSI, acoustic disturbance variance) are lazily
 * allocated per chunk only when Phase 3/4 writes data into that chunk.
 */
class VoxelChunk(val key: ChunkKey) {
    val logOdds = FloatArray(VoxelKey.CHUNK_VOLUME)
    val observationCount = ShortArray(VoxelKey.CHUNK_VOLUME)
    val lastUpdatedNanos = LongArray(VoxelKey.CHUNK_VOLUME)
    val layerFlags = ByteArray(VoxelKey.CHUNK_VOLUME)
    val argbColor = IntArray(VoxelKey.CHUNK_VOLUME)

    // Lazily allocated Phase 3–4 volumetric side-channels
    var magneticX: FloatArray? = null
    var magneticY: FloatArray? = null
    var magneticZ: FloatArray? = null
    var magneticCount: ShortArray? = null

    var rfRssiSumDbm: FloatArray? = null
    var rfSampleCount: ShortArray? = null

    var acousticVariance: FloatArray? = null

    var occupiedCount: Int = 0
    var dirtyVersion: Long = 0L

    fun estimatedBytes(): Long {
        var bytes = VoxelKey.CHUNK_VOLUME.toLong() * (4 + 2 + 8 + 1 + 4) + 128L
        if (magneticX != null) bytes += VoxelKey.CHUNK_VOLUME.toLong() * (4 * 3 + 2)
        if (rfRssiSumDbm != null) bytes += VoxelKey.CHUNK_VOLUME.toLong() * (4 + 2)
        if (acousticVariance != null) bytes += VoxelKey.CHUNK_VOLUME.toLong() * 4
        return bytes
    }
}

/**
 * Frozen sparse snapshot of confirmed static voxels captured when the user taps "Snapshot Baseline".
 */
data class BaselineSnapshot(
    val capturedEpochMillis: Long,
    val voxelSizeMeters: Float,
    /** Map from packed 64-bit [VoxelKey.packed] to baseline log-odds value. */
    val occupiedLogOdds: Map<Long, Float>,
)

/**
 * Compact Structure-of-Arrays export of occupied voxels, carved baseline cells, and active
 * disturbance variance entries for lossless Phase 6 JSON room archiving and reload.
 */
class ExportedVoxelData(
    val voxelSizeMeters: Float,
    val packedKeys: LongArray,
    val logOdds: FloatArray,
    val observations: IntArray,
    val layerFlags: IntArray,
    val argbColors: IntArray,
    val disturbanceKeys: LongArray = LongArray(0),
    val disturbanceVariances: FloatArray = FloatArray(0),
) {
    val size: Int get() = packedKeys.size
}

/**
 * Unlocked batch-write view exposed inside [SparseVoxelGrid.integrateBatch] so an entire depth
 * frame (thousands of hits + carved rays) acquires the write lock only once.
 */
interface VoxelWriteScope {
    fun integrateHit(
        worldPoint: Vec3,
        timestampNanos: Long,
        sourceBit: Int = VoxelSourceBits.VISUAL_DEPTH,
        weight: Float = 1f,
        argbColor: Int = SparseVoxelGrid.DEFAULT_VOXEL_ARGB,
        humanMasked: Boolean = false,
    ): VoxelKey

    fun integrateMiss(
        worldPoint: Vec3,
        timestampNanos: Long,
        weight: Float = 1f,
    ): VoxelKey

    /**
     * Traverses free space from [origin] toward [hitPoint] using Amanatides & Woo 3D DDA, stopping
     * [stopMarginMeters] before [hitPoint] (or at [maxCarveMeters]) so the hit surface itself is
     * never eroded. Actively carves away removed/moved objects.
     */
    fun carveRay(
        origin: Vec3,
        hitPoint: Vec3,
        timestampNanos: Long,
        maxCarveMeters: Float = 3.8f,
        stopMarginMeters: Float = 0.14f,
        missWeight: Float = 1f,
    )
}

/**
 * Unlocked read-only view exposed inside [SparseVoxelGrid.withReadLock] for lock-free meshing.
 */
interface VoxelReadView {
    val config: VoxelGridConfig
    val version: Long
    fun chunks(): Collection<VoxelChunk>
    fun chunkAt(chunkKey: ChunkKey): VoxelChunk?
    fun isOccupied(vx: Int, vy: Int, vz: Int): Boolean
    fun bucketAt(vx: Int, vy: Int, vz: Int): VoxelVisualBucket?
}

/**
 * Sparse chunked 3D log-odds occupancy grid supporting:
 * - Single-lock batched depth integration and 3D DDA free-space ray-carving
 * - Cross-chunk boundary dirty propagation for seamless incremental greedy meshing
 * - Human-masked voxel exclusion (so moving people are never baked into static geometry)
 * - Static Baseline capture and real-time Dynamic Delta diffing (`ADDED`, `REMOVED`, `DISTURBED`)
 */
class SparseVoxelGrid(
    val config: VoxelGridConfig = VoxelGridConfig.DEFAULT,
) {
    private val lock = ReentrantReadWriteLock()
    private val chunks = HashMap<Long, VoxelChunk>(64)
    private var totalOccupied: Int = 0
    private var gridVersion: Long = 0L
    private var baseline: BaselineSnapshot? = null
    private val invVoxelSize: Float = 1f / config.voxelSizeMeters

    private val writeScope = object : VoxelWriteScope {
        override fun integrateHit(
            worldPoint: Vec3,
            timestampNanos: Long,
            sourceBit: Int,
            weight: Float,
            argbColor: Int,
            humanMasked: Boolean,
        ): VoxelKey {
            val key = VoxelKey.fromWorld(worldPoint, config.voxelSizeMeters)
            integrateDeltaUnlocked(
                key = key,
                delta = config.logOddsHit * weight.coerceIn(0.05f, 2f),
                timestampNanos = timestampNanos,
                sourceBit = sourceBit,
                argbColor = argbColor,
                humanMasked = humanMasked,
            )
            return key
        }

        override fun integrateMiss(
            worldPoint: Vec3,
            timestampNanos: Long,
            weight: Float,
        ): VoxelKey {
            val key = VoxelKey.fromWorld(worldPoint, config.voxelSizeMeters)
            integrateDeltaUnlocked(
                key = key,
                delta = config.logOddsMiss * weight.coerceIn(0.05f, 2f),
                timestampNanos = timestampNanos,
                sourceBit = VoxelSourceBits.NONE,
                argbColor = 0,
                humanMasked = false,
            )
            return key
        }

        override fun carveRay(
            origin: Vec3,
            hitPoint: Vec3,
            timestampNanos: Long,
            maxCarveMeters: Float,
            stopMarginMeters: Float,
            missWeight: Float,
        ) {
            carveRayUnlocked(origin, hitPoint, timestampNanos, maxCarveMeters, stopMarginMeters, missWeight)
        }
    }

    private val readView = object : VoxelReadView {
        override val config: VoxelGridConfig get() = this@SparseVoxelGrid.config
        override val version: Long get() = gridVersion
        override fun chunks(): Collection<VoxelChunk> = chunks.values
        override fun chunkAt(chunkKey: ChunkKey): VoxelChunk? = chunks[chunkKey.packed]
        override fun isOccupied(vx: Int, vy: Int, vz: Int): Boolean = isOccupiedUnlocked(vx, vy, vz)
        override fun bucketAt(vx: Int, vy: Int, vz: Int): VoxelVisualBucket? = bucketAtUnlocked(vx, vy, vz)
    }

    fun <T> integrateBatch(block: (VoxelWriteScope) -> T): T = lock.write { block(writeScope) }

    fun <T> withReadLock(block: (VoxelReadView) -> T): T = lock.read { block(readView) }

    fun integrateHit(
        worldPoint: Vec3,
        timestampNanos: Long,
        sourceBit: Int = VoxelSourceBits.VISUAL_DEPTH,
        weight: Float = 1f,
        argbColor: Int = DEFAULT_VOXEL_ARGB,
        humanMasked: Boolean = false,
    ): VoxelKey = lock.write {
        writeScope.integrateHit(worldPoint, timestampNanos, sourceBit, weight, argbColor, humanMasked)
    }

    fun integrateMiss(
        worldPoint: Vec3,
        timestampNanos: Long,
        weight: Float = 1f,
    ): VoxelKey = lock.write {
        writeScope.integrateMiss(worldPoint, timestampNanos, weight)
    }

    fun integrateLogOddsDelta(
        key: VoxelKey,
        delta: Float,
        timestampNanos: Long,
        sourceBit: Int,
        argbColor: Int,
        humanMasked: Boolean = false,
    ) = lock.write {
        integrateDeltaUnlocked(key, delta, timestampNanos, sourceBit, argbColor, humanMasked)
    }

    private fun integrateDeltaUnlocked(
        key: VoxelKey,
        delta: Float,
        timestampNanos: Long,
        sourceBit: Int,
        argbColor: Int,
        humanMasked: Boolean,
    ) {
        if (humanMasked) {
            val existing = chunks[key.chunkKey().packed] ?: return
            val idx = key.localIndex()
            existing.layerFlags[idx] =
                (existing.layerFlags[idx].toInt() or VoxelSourceBits.HUMAN_MASKED_RECENTLY).toByte()
            return
        }

        val chunkKey = key.chunkKey()
        // For free-space misses, skip allocating brand-new empty air chunks to keep memory minimal.
        val chunk = if (delta < 0f) {
            chunks[chunkKey.packed] ?: return
        } else {
            chunks.getOrPut(chunkKey.packed) { VoxelChunk(chunkKey) }
        }
        val idx = key.localIndex()

        val prev = chunk.logOdds[idx]
        val wasOccupied = prev >= config.occupiedThreshold
        val next = (prev + delta).coerceIn(config.logOddsMin, config.logOddsMax)
        val isOccupied = next >= config.occupiedThreshold

        val changed = next != prev
        chunk.logOdds[idx] = next
        chunk.lastUpdatedNanos[idx] = timestampNanos

        if (delta > 0f) {
            val currentCount = chunk.observationCount[idx].toInt() and 0xFFFF
            if (currentCount < 0xFFFF) {
                chunk.observationCount[idx] = (currentCount + 1).toShort()
            }
            if (argbColor != 0) {
                chunk.argbColor[idx] = argbColor
            }
            if (sourceBit != VoxelSourceBits.NONE) {
                val clearedHuman = chunk.layerFlags[idx].toInt() and VoxelSourceBits.HUMAN_MASKED_RECENTLY.inv()
                chunk.layerFlags[idx] = (clearedHuman or sourceBit).toByte()
            }
        }

        if (!wasOccupied && isOccupied) {
            chunk.occupiedCount++
            totalOccupied++
            gridVersion++
            chunk.dirtyVersion = gridVersion
            dirtyBoundaryNeighborsUnlocked(key, gridVersion)
        } else if (wasOccupied && !isOccupied) {
            chunk.occupiedCount--
            totalOccupied--
            gridVersion++
            chunk.dirtyVersion = gridVersion
            dirtyBoundaryNeighborsUnlocked(key, gridVersion)
        } else if (changed) {
            gridVersion++
        }
    }

    /**
     * Marks adjacent chunks dirty when a boundary voxel (`local == 0` or `15`) flips occupancy so
     * incremental greedy meshing updates shared cross-chunk faces immediately.
     */
    private fun dirtyBoundaryNeighborsUnlocked(key: VoxelKey, version: Long) {
        val lx = key.localX
        val ly = key.localY
        val lz = key.localZ
        val cx = key.chunkX
        val cy = key.chunkY
        val cz = key.chunkZ
        if (lx == 0) chunks[ChunkKey.pack(cx - 1, cy, cz).packed]?.dirtyVersion = version
        else if (lx == VoxelKey.CHUNK_MASK) chunks[ChunkKey.pack(cx + 1, cy, cz).packed]?.dirtyVersion = version
        if (ly == 0) chunks[ChunkKey.pack(cx, cy - 1, cz).packed]?.dirtyVersion = version
        else if (ly == VoxelKey.CHUNK_MASK) chunks[ChunkKey.pack(cx, cy + 1, cz).packed]?.dirtyVersion = version
        if (lz == 0) chunks[ChunkKey.pack(cx, cy, cz - 1).packed]?.dirtyVersion = version
        else if (lz == VoxelKey.CHUNK_MASK) chunks[ChunkKey.pack(cx, cy, cz + 1).packed]?.dirtyVersion = version
    }

    /**
     * Amanatides & Woo fast 3D DDA traversal from [origin] to `min(dist - stopMarginMeters, maxCarveMeters)`.
     */
    private fun carveRayUnlocked(
        origin: Vec3,
        hitPoint: Vec3,
        timestampNanos: Long,
        maxCarveMeters: Float,
        stopMarginMeters: Float,
        missWeight: Float,
    ) {
        val dx = hitPoint.x - origin.x
        val dy = hitPoint.y - origin.y
        val dz = hitPoint.z - origin.z
        val dist = sqrt(dx * dx + dy * dy + dz * dz)
        val carveDist = minOf(dist - stopMarginMeters, maxCarveMeters)
        if (carveDist <= config.voxelSizeMeters * 0.5f || dist < 1e-4f) return

        val invDist = 1f / dist
        val dirX = dx * invDist
        val dirY = dy * invDist
        val dirZ = dz * invDist

        val ox = origin.x * invVoxelSize
        val oy = origin.y * invVoxelSize
        val oz = origin.z * invVoxelSize

        var vx = floor(ox).toInt()
        var vy = floor(oy).toInt()
        var vz = floor(oz).toInt()

        val stepX = if (dirX > 0f) 1 else if (dirX < 0f) -1 else 0
        val stepY = if (dirY > 0f) 1 else if (dirY < 0f) -1 else 0
        val stepZ = if (dirZ > 0f) 1 else if (dirZ < 0f) -1 else 0

        val tDeltaX = if (stepX != 0) abs(config.voxelSizeMeters / dirX) else Float.POSITIVE_INFINITY
        val tDeltaY = if (stepY != 0) abs(config.voxelSizeMeters / dirY) else Float.POSITIVE_INFINITY
        val tDeltaZ = if (stepZ != 0) abs(config.voxelSizeMeters / dirZ) else Float.POSITIVE_INFINITY

        var tMaxX = when {
            stepX > 0 -> ((vx + 1) - ox) * tDeltaX
            stepX < 0 -> (ox - vx) * tDeltaX
            else -> Float.POSITIVE_INFINITY
        }
        var tMaxY = when {
            stepY > 0 -> ((vy + 1) - oy) * tDeltaY
            stepY < 0 -> (oy - vy) * tDeltaY
            else -> Float.POSITIVE_INFINITY
        }
        var tMaxZ = when {
            stepZ > 0 -> ((vz + 1) - oz) * tDeltaZ
            stepZ < 0 -> (oz - vz) * tDeltaZ
            else -> Float.POSITIVE_INFINITY
        }

        val missDelta = config.logOddsMiss * missWeight.coerceIn(0.05f, 2f)
        val maxSteps = ((carveDist * invVoxelSize) * 3f).toInt().coerceIn(1, 256)
        var t = 0f

        for (step in 0 until maxSteps) {
            if (vx in VoxelKey.MIN_COORD..VoxelKey.MAX_COORD &&
                vy in VoxelKey.MIN_COORD..VoxelKey.MAX_COORD &&
                vz in VoxelKey.MIN_COORD..VoxelKey.MAX_COORD
            ) {
                integrateDeltaUnlocked(
                    key = VoxelKey.pack(vx, vy, vz),
                    delta = missDelta,
                    timestampNanos = timestampNanos,
                    sourceBit = VoxelSourceBits.NONE,
                    argbColor = 0,
                    humanMasked = false,
                )
            }
            if (tMaxX < tMaxY) {
                if (tMaxX < tMaxZ) {
                    t = tMaxX
                    tMaxX += tDeltaX
                    vx += stepX
                } else {
                    t = tMaxZ
                    tMaxZ += tDeltaZ
                    vz += stepZ
                }
            } else {
                if (tMaxY < tMaxZ) {
                    t = tMaxY
                    tMaxY += tDeltaY
                    vy += stepY
                } else {
                    t = tMaxZ
                    tMaxZ += tDeltaZ
                    vz += stepZ
                }
            }
            if (t >= carveDist) break
        }
    }

    /** Records a running-mean 3-axis geomagnetic field vector (microtesla) into the voxel's chunk (Phase 3). */
    fun recordMagneticSample(worldPoint: Vec3, fieldMicroTesla: Vec3, timestampNanos: Long) = lock.write {
        val key = VoxelKey.fromWorld(worldPoint, config.voxelSizeMeters)
        val chunk = chunks.getOrPut(key.chunkKey().packed) { VoxelChunk(key.chunkKey()) }
        val mx = chunk.magneticX ?: FloatArray(VoxelKey.CHUNK_VOLUME).also { chunk.magneticX = it }
        val my = chunk.magneticY ?: FloatArray(VoxelKey.CHUNK_VOLUME).also { chunk.magneticY = it }
        val mz = chunk.magneticZ ?: FloatArray(VoxelKey.CHUNK_VOLUME).also { chunk.magneticZ = it }
        val mc = chunk.magneticCount ?: ShortArray(VoxelKey.CHUNK_VOLUME).also { chunk.magneticCount = it }

        val idx = key.localIndex()
        val prevN = mc[idx].toInt() and 0xFFFF
        val n = (prevN + 1).coerceAtMost(0xFFFF)
        mx[idx] += (fieldMicroTesla.x - mx[idx]) / n
        my[idx] += (fieldMicroTesla.y - my[idx]) / n
        mz[idx] += (fieldMicroTesla.z - mz[idx]) / n
        mc[idx] = n.toShort()
        chunk.lastUpdatedNanos[idx] = timestampNanos
        gridVersion++
    }

    /** Records a Wi-Fi RSSI observation (dBm) for volumetric RF heatmap interpolation (Phase 3). */
    fun recordRfRssiSample(worldPoint: Vec3, rssiDbm: Float, timestampNanos: Long) = lock.write {
        val key = VoxelKey.fromWorld(worldPoint, config.voxelSizeMeters)
        val chunk = chunks.getOrPut(key.chunkKey().packed) { VoxelChunk(key.chunkKey()) }
        val sum = chunk.rfRssiSumDbm ?: FloatArray(VoxelKey.CHUNK_VOLUME).also { chunk.rfRssiSumDbm = it }
        val cnt = chunk.rfSampleCount ?: ShortArray(VoxelKey.CHUNK_VOLUME).also { chunk.rfSampleCount = it }

        val idx = key.localIndex()
        val currentN = cnt[idx].toInt() and 0xFFFF
        if (currentN < 0xFFFF) {
            sum[idx] += rssiDbm
            cnt[idx] = (currentN + 1).toShort()
        }
        chunk.lastUpdatedNanos[idx] = timestampNanos
        gridVersion++
    }

    /** Updates active acoustic echo or RF shadowing variance at [worldPoint] (Phases 3–4). */
    fun recordDisturbanceVariance(
        worldPoint: Vec3,
        variance: Float,
        timestampNanos: Long,
        sourceBit: Int = VoxelSourceBits.ACOUSTIC_ECHO,
    ) = lock.write {
        val key = VoxelKey.fromWorld(worldPoint, config.voxelSizeMeters)
        val chunk = chunks.getOrPut(key.chunkKey().packed) { VoxelChunk(key.chunkKey()) }
        val arr = chunk.acousticVariance ?: FloatArray(VoxelKey.CHUNK_VOLUME).also { chunk.acousticVariance = it }
        val idx = key.localIndex()
        arr[idx] = variance.coerceAtLeast(0f)
        if (variance >= config.disturbanceVarianceThreshold) {
            chunk.layerFlags[idx] = (chunk.layerFlags[idx].toInt() or sourceBit).toByte()
        }
        chunk.lastUpdatedNanos[idx] = timestampNanos
        gridVersion++
    }

    fun getLogOdds(key: VoxelKey): Float = lock.read {
        chunks[key.chunkKey().packed]?.logOdds?.get(key.localIndex()) ?: 0f
    }

    fun getOccupancyProbability(key: VoxelKey): Float = logOddsToProbability(getLogOdds(key))

    fun getObservationCount(key: VoxelKey): Int = lock.read {
        (chunks[key.chunkKey().packed]?.observationCount?.get(key.localIndex())?.toInt() ?: 0) and 0xFFFF
    }

    fun isOccupied(key: VoxelKey): Boolean = getLogOdds(key) >= config.occupiedThreshold

    /**
     * Returns `true` if any occupied voxel within `[−radiusVoxels, +radiusVoxels]` of [worldPoint]
     * carries [VoxelSourceBits.VISUAL_DEPTH]. Used by Phase 4 acoustic fusion so sonar echoes fill
     * missing glass/dark/blank-wall gaps without thickening already-mapped visual surfaces.
     */
    fun hasVisualDepthNear(worldPoint: Vec3, radiusVoxels: Int = 1): Boolean = lock.read {
        val center = VoxelKey.fromWorld(worldPoint, config.voxelSizeMeters)
        val cx = center.x
        val cy = center.y
        val cz = center.z
        val r = radiusVoxels.coerceIn(0, 4)
        for (dz in -r..r) {
            for (dy in -r..r) {
                for (dx in -r..r) {
                    val vx = cx + dx
                    val vy = cy + dy
                    val vz = cz + dz
                    if (vx !in VoxelKey.MIN_COORD..VoxelKey.MAX_COORD ||
                        vy !in VoxelKey.MIN_COORD..VoxelKey.MAX_COORD ||
                        vz !in VoxelKey.MIN_COORD..VoxelKey.MAX_COORD
                    ) continue
                    val k = VoxelKey.pack(vx, vy, vz)
                    val chunk = chunks[k.chunkKey().packed] ?: continue
                    val idx = k.localIndex()
                    if (chunk.logOdds[idx] >= config.occupiedThreshold &&
                        (chunk.layerFlags[idx].toInt() and VoxelSourceBits.VISUAL_DEPTH) != 0
                    ) {
                        return@read true
                    }
                }
            }
        }
        false
    }

    fun version(): Long = lock.read { gridVersion }

    fun getBaseline(): BaselineSnapshot? = lock.read { baseline }

    /**
     * Promotes all currently occupied voxels with at least [VoxelGridConfig.minBaselineObservations]
     * confirming hits into the persistent **Static Baseline Map**.
     */
    fun captureBaseline(epochMillis: Long): BaselineSnapshot = lock.write {
        val map = HashMap<Long, Float>(totalOccupied.coerceAtLeast(16))
        for (chunk in chunks.values) {
            if (chunk.occupiedCount == 0) continue
            for (i in 0 until VoxelKey.CHUNK_VOLUME) {
                val lo = chunk.logOdds[i]
                val obs = chunk.observationCount[i].toInt() and 0xFFFF
                val flags = chunk.layerFlags[i].toInt()
                if (lo >= config.occupiedThreshold &&
                    obs >= config.minBaselineObservations &&
                    (flags and VoxelSourceBits.HUMAN_MASKED_RECENTLY) == 0
                ) {
                    chunk.layerFlags[i] = (flags or VoxelSourceBits.STATIC_BASELINE).toByte()
                    val vKey = VoxelKey.fromChunkAndLocal(chunk.key, i)
                    map[vKey.packed] = lo
                } else {
                    chunk.layerFlags[i] = (flags and VoxelSourceBits.STATIC_BASELINE.inv()).toByte()
                }
            }
        }
        val snapshot = BaselineSnapshot(
            capturedEpochMillis = epochMillis,
            voxelSizeMeters = config.voxelSizeMeters,
            occupiedLogOdds = map,
        )
        baseline = snapshot
        gridVersion++
        snapshot
    }

    fun clearBaseline() = lock.write {
        baseline = null
        for (chunk in chunks.values) {
            for (i in 0 until VoxelKey.CHUNK_VOLUME) {
                chunk.layerFlags[i] = (chunk.layerFlags[i].toInt() and VoxelSourceBits.STATIC_BASELINE.inv()).toByte()
            }
        }
        gridVersion++
    }

    /**
     * Computes the **Dynamic Delta Layer** comparing current occupancy & disturbance variance
     * against the stored [BaselineSnapshot].
     */
    fun computeDiff(maxEntries: Int = 4_000): List<VoxelDiffEntry> = lock.read {
        val base = baseline ?: return@read emptyList()
        val results = ArrayList<VoxelDiffEntry>(128)

        // 1. REMOVED: occupied in baseline, now free or strongly carved below threshold.
        for ((packed, baseLo) in base.occupiedLogOdds) {
            val key = VoxelKey(packed)
            val currentLo = chunks[key.chunkKey().packed]?.logOdds?.get(key.localIndex()) ?: 0f
            val delta = currentLo - baseLo
            if (currentLo < config.occupiedThreshold && delta <= -config.diffLogOddsThreshold) {
                results.add(
                    VoxelDiffEntry(
                        packedKey = packed,
                        center = key.toWorldCenter(config.voxelSizeMeters),
                        status = VoxelDiffStatus.REMOVED,
                        deltaLogOdds = delta,
                        confidence = (abs(delta) / (config.logOddsMax - config.logOddsMin)).coerceIn(0f, 1f),
                    ),
                )
            }
        }

        // 2. ADDED and DISTURBED in current grid.
        for (chunk in chunks.values) {
            val varianceArr = chunk.acousticVariance
            if (chunk.occupiedCount == 0 && varianceArr == null) continue
            for (i in 0 until VoxelKey.CHUNK_VOLUME) {
                val lo = chunk.logOdds[i]
                val vKey = VoxelKey.fromChunkAndLocal(chunk.key, i)
                if (lo >= config.occupiedThreshold && !base.occupiedLogOdds.containsKey(vKey.packed)) {
                    val obs = chunk.observationCount[i].toInt() and 0xFFFF
                    if (obs >= 2 && lo >= config.diffLogOddsThreshold) {
                        results.add(
                            VoxelDiffEntry(
                                packedKey = vKey.packed,
                                center = vKey.toWorldCenter(config.voxelSizeMeters),
                                status = VoxelDiffStatus.ADDED,
                                deltaLogOdds = lo,
                                confidence = logOddsToProbability(lo),
                            ),
                        )
                    }
                } else if (varianceArr != null && varianceArr[i] >= config.disturbanceVarianceThreshold) {
                    results.add(
                        VoxelDiffEntry(
                            packedKey = vKey.packed,
                            center = vKey.toWorldCenter(config.voxelSizeMeters),
                            status = VoxelDiffStatus.DISTURBED,
                            deltaLogOdds = varianceArr[i],
                            confidence = varianceArr[i].coerceIn(0f, 1f),
                        ),
                    )
                }
            }
        }

        if (results.size <= maxEntries) results else {
            results.sortedByDescending { abs(it.deltaLogOdds) }.take(maxEntries)
        }
    }

    fun stats(
        diffEntries: List<VoxelDiffEntry> = emptyList(),
        activeTriangles: Int = 0,
        activeQuads: Int = 0,
        clusterCount: Int = 0,
        depthFramesIntegrated: Long = 0L,
        depthPointsFused: Long = 0L,
        lastDepthIntegrationMs: Float = 0f,
        rfNodeCount: Int = 0,
        wifiHeatmapCount: Int = 0,
        magneticSampleCount: Int = 0,
        acousticMarkerCount: Int = 0,
        acousticPingsProcessed: Long = 0L,
        trackedHumanCount: Int = 0,
        maskedDepthPixelsTotal: Long = 0L,
    ): VoxelGridStats = lock.read {
        var mem = 0L
        for (chunk in chunks.values) mem += chunk.estimatedBytes()
        VoxelGridStats(
            voxelSizeMeters = config.voxelSizeMeters,
            allocatedChunks = chunks.size,
            occupiedVoxels = totalOccupied,
            baselineVoxels = baseline?.occupiedLogOdds?.size ?: 0,
            addedVoxels = diffEntries.count { it.status == VoxelDiffStatus.ADDED },
            removedVoxels = diffEntries.count { it.status == VoxelDiffStatus.REMOVED },
            disturbedVoxels = diffEntries.count { it.status == VoxelDiffStatus.DISTURBED },
            activeTriangles = activeTriangles,
            activeQuads = activeQuads,
            clusterCount = clusterCount,
            depthFramesIntegrated = depthFramesIntegrated,
            depthPointsFused = depthPointsFused,
            lastDepthIntegrationMs = lastDepthIntegrationMs,
            rfNodeCount = rfNodeCount,
            wifiHeatmapCount = wifiHeatmapCount,
            magneticSampleCount = magneticSampleCount,
            acousticMarkerCount = acousticMarkerCount,
            acousticPingsProcessed = acousticPingsProcessed,
            trackedHumanCount = trackedHumanCount,
            maskedDepthPixelsTotal = maskedDepthPixelsTotal,
            estimatedMemoryBytes = mem,
            gridVersion = gridVersion,
        )
    }

    fun clear() = lock.write {
        chunks.clear()
        totalOccupied = 0
        baseline = null
        gridVersion++
    }

    /**
     * Captures all occupied voxels (plus any baseline voxels carved below threshold so `REMOVED`
     * diffs survive round-trip) and active disturbance variances under a single read lock.
     */
    fun exportOccupiedVoxels(): ExportedVoxelData = lock.read {
        val baseMap = baseline?.occupiedLogOdds
        val keys = ArrayList<Long>(totalOccupied.coerceAtLeast(16))
        val loList = ArrayList<Float>(totalOccupied.coerceAtLeast(16))
        val obsList = ArrayList<Int>(totalOccupied.coerceAtLeast(16))
        val flagList = ArrayList<Int>(totalOccupied.coerceAtLeast(16))
        val colorList = ArrayList<Int>(totalOccupied.coerceAtLeast(16))
        val distKeys = ArrayList<Long>(16)
        val distVars = ArrayList<Float>(16)

        for (chunk in chunks.values) {
            val varArr = chunk.acousticVariance
            if (chunk.occupiedCount == 0 && baseMap == null && varArr == null) continue
            for (i in 0 until VoxelKey.CHUNK_VOLUME) {
                val lo = chunk.logOdds[i]
                val vKey = VoxelKey.fromChunkAndLocal(chunk.key, i)
                val pk = vKey.packed
                val keepForDiff = baseMap != null && lo != 0f && baseMap.containsKey(pk)
                if (lo >= config.occupiedThreshold || keepForDiff) {
                    keys.add(pk)
                    loList.add(lo)
                    obsList.add(chunk.observationCount[i].toInt() and 0xFFFF)
                    flagList.add(chunk.layerFlags[i].toInt() and 0xFF)
                    colorList.add(chunk.argbColor[i])
                }
                if (varArr != null && varArr[i] >= config.disturbanceVarianceThreshold) {
                    distKeys.add(pk)
                    distVars.add(varArr[i])
                }
            }
        }
        ExportedVoxelData(
            voxelSizeMeters = config.voxelSizeMeters,
            packedKeys = keys.toLongArray(),
            logOdds = loList.toFloatArray(),
            observations = obsList.toIntArray(),
            layerFlags = flagList.toIntArray(),
            argbColors = colorList.toIntArray(),
            disturbanceKeys = distKeys.toLongArray(),
            disturbanceVariances = distVars.toFloatArray(),
        )
    }

    /**
     * Replaces all grid contents and optional static [baselineSnapshot] from a previously exported
     * [ExportedVoxelData] archive under a single write lock.
     */
    fun restoreFromExport(
        data: ExportedVoxelData,
        baselineSnapshot: BaselineSnapshot?,
        nowNanos: Long = 0L,
    ) = lock.write {
        chunks.clear()
        totalOccupied = 0
        baseline = null
        gridVersion++
        val ver = gridVersion

        val count = minOf(
            data.packedKeys.size,
            data.logOdds.size,
            data.observations.size,
            data.layerFlags.size,
            data.argbColors.size,
        )
        for (i in 0 until count) {
            val lo = data.logOdds[i]
            if (!lo.isFinite()) continue
            val key = VoxelKey(data.packedKeys[i])
            val chunkKey = key.chunkKey()
            val chunk = chunks.getOrPut(chunkKey.packed) { VoxelChunk(chunkKey) }
            val idx = key.localIndex()
            val clamped = lo.coerceIn(config.logOddsMin, config.logOddsMax)
            val wasOcc = chunk.logOdds[idx] >= config.occupiedThreshold
            val isOcc = clamped >= config.occupiedThreshold
            chunk.logOdds[idx] = clamped
            chunk.observationCount[idx] = data.observations[i].coerceIn(0, 0xFFFF).toShort()
            chunk.layerFlags[idx] = (data.layerFlags[i] and 0xFF).toByte()
            chunk.argbColor[idx] = data.argbColors[i]
            chunk.lastUpdatedNanos[idx] = nowNanos
            chunk.dirtyVersion = ver
            if (!wasOcc && isOcc) {
                chunk.occupiedCount++
                totalOccupied++
            } else if (wasOcc && !isOcc) {
                chunk.occupiedCount--
                totalOccupied--
            }
        }

        val distCount = minOf(data.disturbanceKeys.size, data.disturbanceVariances.size)
        for (i in 0 until distCount) {
            val v = data.disturbanceVariances[i]
            if (!v.isFinite() || v <= 0f) continue
            val key = VoxelKey(data.disturbanceKeys[i])
            val chunk = chunks.getOrPut(key.chunkKey().packed) { VoxelChunk(key.chunkKey()) }
            val arr = chunk.acousticVariance ?: FloatArray(VoxelKey.CHUNK_VOLUME).also { chunk.acousticVariance = it }
            arr[key.localIndex()] = v
            chunk.dirtyVersion = ver
        }

        if (baselineSnapshot != null &&
            abs(baselineSnapshot.voxelSizeMeters - config.voxelSizeMeters) < 1e-4f
        ) {
            baseline = baselineSnapshot
            for (pk in baselineSnapshot.occupiedLogOdds.keys) {
                val key = VoxelKey(pk)
                val chunk = chunks[key.chunkKey().packed] ?: continue
                val idx = key.localIndex()
                chunk.layerFlags[idx] = (chunk.layerFlags[idx].toInt() or VoxelSourceBits.STATIC_BASELINE).toByte()
            }
        }
    }

    private fun isOccupiedUnlocked(vx: Int, vy: Int, vz: Int): Boolean {
        if (vx !in VoxelKey.MIN_COORD..VoxelKey.MAX_COORD ||
            vy !in VoxelKey.MIN_COORD..VoxelKey.MAX_COORD ||
            vz !in VoxelKey.MIN_COORD..VoxelKey.MAX_COORD
        ) return false
        val key = VoxelKey.pack(vx, vy, vz)
        val chunk = chunks[key.chunkKey().packed] ?: return false
        return chunk.logOdds[key.localIndex()] >= config.occupiedThreshold
    }

    private fun bucketAtUnlocked(vx: Int, vy: Int, vz: Int): VoxelVisualBucket? {
        if (vx !in VoxelKey.MIN_COORD..VoxelKey.MAX_COORD ||
            vy !in VoxelKey.MIN_COORD..VoxelKey.MAX_COORD ||
            vz !in VoxelKey.MIN_COORD..VoxelKey.MAX_COORD
        ) return null
        val key = VoxelKey.pack(vx, vy, vz)
        val chunk = chunks[key.chunkKey().packed] ?: return null
        val idx = key.localIndex()
        if (chunk.logOdds[idx] < config.occupiedThreshold) return null
        val flags = chunk.layerFlags[idx].toInt()
        if ((flags and VoxelSourceBits.ACOUSTIC_ECHO) != 0 &&
            (flags and VoxelSourceBits.VISUAL_DEPTH) == 0
        ) {
            return VoxelVisualBucket.ACOUSTIC_FILL
        }
        val yMeters = (vy + 0.5f) * config.voxelSizeMeters
        return when {
            yMeters < 0.28f -> VoxelVisualBucket.FLOOR_LOW
            yMeters < 1.25f -> VoxelVisualBucket.MID_STRUCTURE
            else -> VoxelVisualBucket.UPPER_WALL
        }
    }

    companion object {
        const val DEFAULT_VOXEL_ARGB: Int = 0xCC38BDF8.toInt()

        fun logOddsToProbability(logOdds: Float): Float =
            1f / (1f + exp(-logOdds.toDouble()).toFloat())
    }
}
