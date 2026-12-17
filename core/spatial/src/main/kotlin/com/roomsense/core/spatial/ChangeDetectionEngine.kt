package com.roomsense.core.spatial

import java.util.Locale
import kotlin.math.abs

data class ChangeDetectionConfig(
    /** Minimum connected voxels for an ADDED or REMOVED cluster (suppresses isolated depth noise). */
    val minGeometricClusterVoxels: Int = 3,
    /** Minimum connected voxels for an active acoustic/RF DISTURBED zone. */
    val minDisturbedClusterVoxels: Int = 1,
    /** Maximum centroid distance (meters) to match a cluster with its previous-frame identity. */
    val trackingMatchRadiusMeters: Float = 0.45f,
    /** Maximum distance (meters) to associate a removed + added cluster pair as a likely moved object. */
    val movedPairMaxDistanceMeters: Float = 4.0f,
    /** Allowed `addedVoxels / removedVoxels` ratio range to emit a moved-object hint. */
    val movedPairVolumeRatioMin: Float = 0.50f,
    val movedPairVolumeRatioMax: Float = 2.0f,
    /** Maximum entries retained in the timestamped change log. */
    val maxLogEvents: Int = 100,
)

/**
 * Stateful dynamic change detector that clusters raw [VoxelDiffEntry] cells via 6-connected BFS,
 * suppresses isolated depth speckle, estimates physical volumes in liters, pairs likely moved
 * objects, and emits deduplicated timestamped [ChangeLogEvent]s.
 */
class ChangeDetectionEngine(
    private val config: ChangeDetectionConfig = ChangeDetectionConfig(),
) {
    private data class TrackedCluster(
        val id: Int,
        val status: VoxelDiffStatus,
        val firstSeenEpochMillis: Long,
        var lastLoggedVoxelCount: Int,
        var centroidGrid: Vec3,
    )

    data class UpdateResult(
        val clusters: List<ChangeCluster>,
        val logNewestFirst: List<ChangeLogEvent>,
    )

    private var nextClusterId = 1
    private var nextEventId = 1L
    private val tracked = mutableListOf<TrackedCluster>()
    private val log = ArrayDeque<ChangeLogEvent>(config.maxLogEvents)

    fun reset() {
        tracked.clear()
        log.clear()
        nextClusterId = 1
    }

    fun resetClustersOnly() {
        tracked.clear()
    }

    fun appendSystemEvent(
        epochMillis: Long,
        summary: String,
        centroidRoom: Vec3 = Vec3.ZERO,
        voxelCount: Int = 0,
        status: VoxelDiffStatus = VoxelDiffStatus.ADDED,
    ): List<ChangeLogEvent> {
        append(
            ChangeLogEvent(
                id = nextEventId++,
                timestampEpochMillis = epochMillis,
                status = status,
                centroid = centroidRoom,
                voxelCount = voxelCount,
                summary = summary,
            ),
        )
        return log.toList().asReversed()
    }

    fun logNewestFirst(): List<ChangeLogEvent> = log.toList().asReversed()

    /** Replaces the event log from a newest-first archive snapshot (e.g. Phase 6 JSON import). */
    fun restoreLog(eventsNewestFirst: List<ChangeLogEvent>) {
        log.clear()
        val ordered = eventsNewestFirst.take(config.maxLogEvents).asReversed()
        var maxId = 0L
        for (e in ordered) {
            log.addLast(e)
            if (e.id > maxId) maxId = e.id
        }
        nextEventId = maxId + 1L
    }

    fun update(
        entries: List<VoxelDiffEntry>,
        voxelSizeMeters: Float,
        alignment: WorldOriginAlignment,
        epochMillis: Long,
    ): UpdateResult {
        val rawClusters = ArrayList<RawCluster>()
        for (status in VoxelDiffStatus.entries) {
            val minSize = if (status == VoxelDiffStatus.DISTURBED) {
                config.minDisturbedClusterVoxels
            } else {
                config.minGeometricClusterVoxels
            }
            clusterStatus(entries, status, voxelSizeMeters, minSize, rawClusters)
        }

        // Match raw clusters to previously tracked identities (greedy nearest same-status match).
        val remainingTracked = tracked.toMutableList()
        val matchedNext = ArrayList<TrackedCluster>(rawClusters.size)
        val built = ArrayList<ChangeCluster>(rawClusters.size)
        val half = voxelSizeMeters * 0.5f
        val volPerVoxelLiters = voxelSizeMeters * voxelSizeMeters * voxelSizeMeters * 1_000f

        for (rc in rawClusters) {
            val existing = remainingTracked
                .filter { it.status == rc.status && it.centroidGrid.distanceTo(rc.centroidGrid) <= config.trackingMatchRadiusMeters }
                .minByOrNull { it.centroidGrid.distanceTo(rc.centroidGrid) }

            val volumeLiters = rc.voxelCount * volPerVoxelLiters
            val centroidRoom = alignment.toRoomPoint(rc.centroidGrid)

            val track: TrackedCluster
            if (existing != null) {
                remainingTracked.remove(existing)
                existing.centroidGrid = rc.centroidGrid
                val growthRatio = abs(rc.voxelCount - existing.lastLoggedVoxelCount).toFloat() /
                    existing.lastLoggedVoxelCount.coerceAtLeast(1)
                if (growthRatio >= 0.50f && abs(rc.voxelCount - existing.lastLoggedVoxelCount) >= 5) {
                    existing.lastLoggedVoxelCount = rc.voxelCount
                    append(
                        ChangeLogEvent(
                            id = nextEventId++,
                            timestampEpochMillis = epochMillis,
                            status = rc.status,
                            centroid = centroidRoom,
                            voxelCount = rc.voxelCount,
                            volumeLiters = volumeLiters,
                            clusterId = existing.id,
                            summary = formatClusterSummary(rc.status, rc.voxelCount, volumeLiters, centroidRoom, updated = true),
                        ),
                    )
                }
                track = existing
            } else {
                track = TrackedCluster(
                    id = nextClusterId++,
                    status = rc.status,
                    firstSeenEpochMillis = epochMillis,
                    lastLoggedVoxelCount = rc.voxelCount,
                    centroidGrid = rc.centroidGrid,
                )
                append(
                    ChangeLogEvent(
                        id = nextEventId++,
                        timestampEpochMillis = epochMillis,
                        status = rc.status,
                        centroid = centroidRoom,
                        voxelCount = rc.voxelCount,
                        volumeLiters = volumeLiters,
                        clusterId = track.id,
                        summary = formatClusterSummary(rc.status, rc.voxelCount, volumeLiters, centroidRoom, updated = false),
                    ),
                )
            }
            matchedNext.add(track)
            built.add(
                ChangeCluster(
                    id = track.id,
                    status = rc.status,
                    voxelCount = rc.voxelCount,
                    minBoundGrid = Vec3(rc.minX - half, rc.minY - half, rc.minZ - half),
                    maxBoundGrid = Vec3(rc.maxX + half, rc.maxY + half, rc.maxZ + half),
                    centroidGrid = rc.centroidGrid,
                    centroidRoom = centroidRoom,
                    volumeLiters = volumeLiters,
                    confidence = rc.avgConfidence,
                    firstSeenEpochMillis = track.firstSeenEpochMillis,
                ),
            )
        }

        // Log resolved clusters that completely disappeared (e.g. a removed object put back).
        for (gone in remainingTracked) {
            if (gone.status != VoxelDiffStatus.DISTURBED) {
                val roomPos = alignment.toRoomPoint(gone.centroidGrid)
                append(
                    ChangeLogEvent(
                        id = nextEventId++,
                        timestampEpochMillis = epochMillis,
                        status = gone.status,
                        centroid = roomPos,
                        voxelCount = gone.lastLoggedVoxelCount,
                        clusterId = gone.id,
                        summary = "Resolved #${gone.id} (${gone.status.label.lowercase(Locale.US)})",
                    ),
                )
            }
        }

        tracked.clear()
        tracked.addAll(matchedNext)

        // Pair ADDED + REMOVED clusters of similar volume as a likely moved object.
        val paired = applyMovedObjectHints(built)
        return UpdateResult(
            clusters = paired.sortedByDescending { it.voxelCount },
            logNewestFirst = log.toList().asReversed(),
        )
    }

    private fun applyMovedObjectHints(clusters: List<ChangeCluster>): List<ChangeCluster> {
        val addedIndices = clusters.indices.filter { clusters[it].status == VoxelDiffStatus.ADDED }
        val removedIndices = clusters.indices.filter { clusters[it].status == VoxelDiffStatus.REMOVED }
        if (addedIndices.isEmpty() || removedIndices.isEmpty()) return clusters

        val out = clusters.toMutableList()
        val usedRemoved = HashSet<Int>()
        for (ai in addedIndices) {
            val a = out[ai]
            val bestRi = removedIndices
                .asSequence()
                .filter { it !in usedRemoved }
                .filter { ri ->
                    val r = out[ri]
                    val ratio = a.voxelCount.toFloat() / r.voxelCount.coerceAtLeast(1)
                    val dist = a.centroidGrid.distanceTo(r.centroidGrid)
                    ratio in config.movedPairVolumeRatioMin..config.movedPairVolumeRatioMax &&
                        dist <= config.movedPairMaxDistanceMeters
                }
                .minByOrNull { ri -> a.centroidGrid.distanceTo(out[ri].centroidGrid) }
            if (bestRi != null) {
                usedRemoved.add(bestRi)
                val r = out[bestRi]
                val distM = String.format(Locale.US, "%.1f m", a.centroidGrid.distanceTo(r.centroidGrid))
                out[ai] = a.copy(movedHint = "Likely moved from #${r.id} ($distM away)")
                out[bestRi] = r.copy(movedHint = "Likely moved to #${a.id} ($distM away)")
            }
        }
        return out
    }

    private fun clusterStatus(
        entries: List<VoxelDiffEntry>,
        status: VoxelDiffStatus,
        voxelSizeMeters: Float,
        minSize: Int,
        out: MutableList<RawCluster>,
    ) {
        val lookup = HashMap<Long, VoxelDiffEntry>()
        for (e in entries) {
            if (e.status == status) lookup[e.packedKey] = e
        }
        if (lookup.size < minSize) return

        val visited = HashSet<Long>(lookup.size)
        val queue = ArrayDeque<Long>()

        for ((startKey, _) in lookup) {
            if (!visited.add(startKey)) continue
            queue.addLast(startKey)

            var count = 0
            var sx = 0f; var sy = 0f; var sz = 0f
            var minX = Float.POSITIVE_INFINITY; var minY = Float.POSITIVE_INFINITY; var minZ = Float.POSITIVE_INFINITY
            var maxX = Float.NEGATIVE_INFINITY; var maxY = Float.NEGATIVE_INFINITY; var maxZ = Float.NEGATIVE_INFINITY
            var confSum = 0f

            while (queue.isNotEmpty()) {
                val cur = queue.removeFirst()
                val entry = lookup[cur] ?: continue
                val key = VoxelKey(cur)
                val c = key.toWorldCenter(voxelSizeMeters)
                count++
                sx += c.x; sy += c.y; sz += c.z
                if (c.x < minX) minX = c.x
                if (c.y < minY) minY = c.y
                if (c.z < minZ) minZ = c.z
                if (c.x > maxX) maxX = c.x
                if (c.y > maxY) maxY = c.y
                if (c.z > maxZ) maxZ = c.z
                confSum += entry.confidence

                val vx = key.x; val vy = key.y; val vz = key.z
                for (nIdx in 0 until 6) {
                    val nk = VoxelKey.pack(vx + DX[nIdx], vy + DY[nIdx], vz + DZ[nIdx]).packed
                    if (nk in lookup && visited.add(nk)) {
                        queue.addLast(nk)
                    }
                }
            }

            if (count >= minSize) {
                val inv = 1f / count
                out.add(
                    RawCluster(
                        status = status,
                        voxelCount = count,
                        centroidGrid = Vec3(sx * inv, sy * inv, sz * inv),
                        minX = minX, minY = minY, minZ = minZ,
                        maxX = maxX, maxY = maxY, maxZ = maxZ,
                        avgConfidence = confSum * inv,
                    ),
                )
            }
        }
    }

    private fun append(event: ChangeLogEvent) {
        if (log.size >= config.maxLogEvents) log.removeFirst()
        log.addLast(event)
    }

    private fun formatClusterSummary(
        status: VoxelDiffStatus,
        voxels: Int,
        volumeLiters: Float,
        centroidRoom: Vec3,
        updated: Boolean,
    ): String {
        val pos = String.format(Locale.US, "(%+.1f, %+.1f, %+.1f)m", centroidRoom.x, centroidRoom.y, centroidRoom.z)
        val vol = String.format(Locale.US, "%.0fL", volumeLiters.coerceAtLeast(1f))
        return when (status) {
            VoxelDiffStatus.ADDED ->
                if (updated) "Expanded +$voxels vox ($vol) at $pos" else "Added +$voxels vox ($vol) at $pos"
            VoxelDiffStatus.REMOVED ->
                if (updated) "Expanded -$voxels vox ($vol) at $pos" else "Removed -$voxels vox ($vol) at $pos"
            VoxelDiffStatus.DISTURBED ->
                "Signal disturbance ($voxels cell${if (voxels == 1) "" else "s"}) at $pos"
        }
    }

    private class RawCluster(
        val status: VoxelDiffStatus,
        val voxelCount: Int,
        val centroidGrid: Vec3,
        val minX: Float, val minY: Float, val minZ: Float,
        val maxX: Float, val maxY: Float, val maxZ: Float,
        val avgConfidence: Float,
    )

    companion object {
        private val DX = intArrayOf(1, -1, 0, 0, 0, 0)
        private val DY = intArrayOf(0, 0, 1, -1, 0, 0)
        private val DZ = intArrayOf(0, 0, 0, 0, 1, -1)
    }
}
