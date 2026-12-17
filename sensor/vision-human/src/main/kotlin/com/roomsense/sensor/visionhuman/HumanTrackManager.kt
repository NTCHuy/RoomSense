package com.roomsense.sensor.visionhuman

import com.roomsense.core.spatial.HumanPresenceKind
import com.roomsense.core.spatial.HumanPresenceModel
import com.roomsense.core.spatial.Pose3D
import com.roomsense.core.spatial.Vec3
import kotlin.math.sqrt

/**
 * Pure-JVM multi-person tracker associating [LiftedPoseObservation]s across frames into stable
 * `P1`, `P2`, … tracks with speed-adaptive exponential smoothing (low jitter while standing still,
 * responsive lag while walking) and a short occlusion coast window so avatars do not flicker.
 */
class HumanTrackManager(
    private val maxMatchDistanceMeters: Float = 0.85f,
    private val coastExpiryNanos: Long = 1_200_000_000L,
    private val minSmoothAlpha: Float = 0.28f,
    private val maxSmoothAlpha: Float = 0.78f,
    private val maxTracks: Int = 6,
) {
    private class ActiveTrack(
        val id: String,
        var rootPose: Pose3D,
        var landmarks: List<Vec3>,
        var posture: String,
        var confidence: Float,
        var heightMeters: Float,
        var usedDepth: Boolean,
        var horizontalSpeedMps: Float,
        var lastSeenNanos: Long,
        var hitCount: Int = 1,
    )

    private val tracks = ArrayList<ActiveTrack>(maxTracks)
    private var nextId = 1

    fun reset() {
        tracks.clear()
        nextId = 1
    }

    /** Updates active tracks with the latest observation batch and returns snapshot models. */
    fun update(observations: List<LiftedPoseObservation>, nowNanos: Long): List<HumanPresenceModel> {
        val matchedTrackIndices = HashSet<Int>()
        val matchedObsIndices = HashSet<Int>()

        // Greedy global closest-pair association in horizontal (X, Z) plane (robust to kneeling/sitting).
        if (tracks.isNotEmpty() && observations.isNotEmpty()) {
            val pairs = ArrayList<Triple<Float, Int, Int>>(tracks.size * observations.size)
            for (ti in tracks.indices) {
                val tp = tracks[ti].rootPose.position
                for (oi in observations.indices) {
                    val op = observations[oi].rootPoseGrid.position
                    val dx = tp.x - op.x
                    val dz = tp.z - op.z
                    val d = sqrt(dx * dx + dz * dz)
                    if (d <= maxMatchDistanceMeters) {
                        pairs.add(Triple(d, ti, oi))
                    }
                }
            }
            pairs.sortBy { it.first }
            for ((dist, ti, oi) in pairs) {
                if (ti in matchedTrackIndices || oi in matchedObsIndices) continue
                matchedTrackIndices.add(ti)
                matchedObsIndices.add(oi)
                val tr = tracks[ti]
                val obs = observations[oi]
                val dtSec = ((obs.timestampNanos - tr.lastSeenNanos).coerceAtLeast(1_000_000L)) * 1e-9f
                val instSpeed = (dist / dtSec).coerceIn(0f, 5f)
                tr.horizontalSpeedMps = tr.horizontalSpeedMps * 0.65f + instSpeed * 0.35f

                // Speed-adaptive alpha: smoother when stationary, snappier when moving.
                val speedFactor = (tr.horizontalSpeedMps / 1.2f).coerceIn(0f, 1f)
                val alpha = minSmoothAlpha + (maxSmoothAlpha - minSmoothAlpha) * speedFactor

                val smoothedPos = tr.rootPose.position.lerp(obs.rootPoseGrid.position, alpha)
                val smoothedRot = tr.rootPose.rotation.slerp(obs.rootPoseGrid.rotation, alpha)
                tr.rootPose = obs.rootPoseGrid.copy(position = smoothedPos, rotation = smoothedRot)

                tr.landmarks = if (tr.landmarks.size == obs.landmarksGrid.size) {
                    val lmAlpha = (alpha + 0.12f).coerceAtMost(0.88f)
                    List(obs.landmarksGrid.size) { i ->
                        tr.landmarks[i].lerp(obs.landmarksGrid[i], lmAlpha)
                    }
                } else {
                    obs.landmarksGrid
                }

                tr.posture = if (obs.postureLabel == "Standing" && tr.horizontalSpeedMps > 0.38f) {
                    "Walking"
                } else {
                    obs.postureLabel
                }
                tr.confidence = (tr.confidence * 0.45f + obs.confidence * 0.55f).coerceIn(0f, 1f)
                tr.heightMeters = tr.heightMeters * 0.85f + obs.estimatedHeightMeters * 0.15f
                tr.usedDepth = obs.usedMetricDepth
                tr.lastSeenNanos = obs.timestampNanos
                tr.hitCount++
            }
        }

        // Spawn new tracks for unmatched observations.
        for (oi in observations.indices) {
            if (oi in matchedObsIndices) continue
            if (tracks.size >= maxTracks) break
            val obs = observations[oi]
            tracks.add(
                ActiveTrack(
                    id = "P${nextId++}",
                    rootPose = obs.rootPoseGrid,
                    landmarks = obs.landmarksGrid,
                    posture = obs.postureLabel,
                    confidence = obs.confidence,
                    heightMeters = obs.estimatedHeightMeters,
                    usedDepth = obs.usedMetricDepth,
                    horizontalSpeedMps = 0f,
                    lastSeenNanos = obs.timestampNanos,
                ),
            )
        }

        return pruneAndExport(nowNanos)
    }

    /** Expires stale tracks and returns current LOS human models (useful during NLOS-only ticks). */
    fun pruneAndExport(nowNanos: Long): List<HumanPresenceModel> {
        tracks.removeAll { nowNanos - it.lastSeenNanos > coastExpiryNanos }
        return tracks.map { tr ->
            val ageMs = ((nowNanos - tr.lastSeenNanos).coerceAtLeast(0L)) / 1_000_000L
            val occluded = ageMs > 300L
            val decay = if (occluded) (1f - (ageMs - 300L) / 900f).coerceIn(0.25f, 1f) else 1f
            HumanPresenceModel(
                trackId = tr.id,
                kind = HumanPresenceKind.LINE_OF_SIGHT_POSE,
                rootPose = tr.rootPose,
                postureLabel = tr.posture,
                confidence = tr.confidence * decay,
                haloRadiusMeters = if (tr.usedDepth) 0.40f else 0.56f,
                landmarksGrid = tr.landmarks,
                estimatedHeightMeters = tr.heightMeters,
                sourceSummary = if (tr.usedDepth) "MediaPipe 33-pt + Depth" else "MediaPipe 33-pt (mono)",
                isOccluded = occluded,
                lastSeenNanos = tr.lastSeenNanos,
            )
        }
    }
}
