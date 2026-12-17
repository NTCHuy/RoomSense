package com.roomsense.sensor.visionhuman

import com.roomsense.core.spatial.AcousticEchoMarker
import com.roomsense.core.spatial.FrameId
import com.roomsense.core.spatial.HumanPresenceKind
import com.roomsense.core.spatial.HumanPresenceModel
import com.roomsense.core.spatial.Pose3D
import com.roomsense.core.spatial.Quat
import com.roomsense.core.spatial.RfNodeModel
import com.roomsense.core.spatial.TrackingQuality
import com.roomsense.core.spatial.Vec3
import com.roomsense.core.spatial.WifiHeatmapCell
import kotlin.math.sqrt

/**
 * Pure-JVM non-line-of-sight (NLOS) human presence estimator correlating three independent
 * non-visual cues:
 * 1. Moving or high-variance **personal BLE** devices (phone, watch, earbuds).
 * 2. **Wi-Fi RSSI Fresnel shadowing** anomaly cells (`>= 6 dBm` dip).
 * 3. **Acoustic FMCW micro-Doppler** disturbance markers (`variance >= 0.65`).
 *
 * Uses independent-evidence pooling `P = 1 - Π(1 - p_i)` over spatially clustered cues and
 * suppresses duplicates near an active [HumanPresenceKind.LINE_OF_SIGHT_POSE] track.
 */
class NlosHumanPresenceEstimator(
    private val clusterRadiusMeters: Float = 1.60f,
    private val losSuppressionRadiusMeters: Float = 1.25f,
    private val minConfidence: Float = 0.48f,
    private val expiryNanos: Long = 3_500_000_000L,
    private val maxTracks: Int = 4,
) {
    private enum class CueKind(val tag: String) {
        BLE_PERSONAL("BLE"),
        WIFI_SHADOW("Wi-Fi Δ"),
        ACOUSTIC_DOPPLER("Acoustic Δ"),
    }

    private data class Cue(
        val kind: CueKind,
        val position: Vec3,
        val probability: Float,
        val uncertaintyRadius: Float,
    )

    private class NlosTrack(
        val id: String,
        var position: Vec3,
        var confidence: Float,
        var haloRadius: Float,
        var sourceSummary: String,
        var lastSeenNanos: Long,
    )

    private val blePrevPositions = HashMap<String, Vec3>()
    private val tracks = ArrayList<NlosTrack>(maxTracks)
    private var nextId = 1

    fun reset() {
        blePrevPositions.clear()
        tracks.clear()
        nextId = 1
    }

    fun update(
        rfNodes: List<RfNodeModel>,
        wifiCells: List<WifiHeatmapCell>,
        acousticMarkers: List<AcousticEchoMarker>,
        activeLosHumans: List<HumanPresenceModel>,
        floorElevationYGrid: Float?,
        nowNanos: Long,
    ): List<HumanPresenceModel> {
        val cues = ArrayList<Cue>(16)

        // 1. Personal BLE devices showing RSSI motion variance or physical displacement.
        for (node in rfNodes) {
            if (!node.isPersonalDeviceHint || !node.isConverged) continue
            val prev = blePrevPositions.put(node.id, node.estimatedPosition)
            val moved = prev != null && horizDist(prev, node.estimatedPosition) >= 0.20f
            val highVar = node.rssiVarianceDbm2 >= 2.5f
            if (!moved && !highVar) continue
            val p = ((if (moved) 0.36f else 0.20f) + ((node.rssiVarianceDbm2 - 2.5f) * 0.025f).coerceIn(0f, 0.22f))
                .coerceIn(0.22f, 0.44f) // alone stays below minConfidence; needs corroboration
            cues.add(Cue(CueKind.BLE_PERSONAL, node.estimatedPosition, p, node.uncertaintyRadiusMeters.coerceIn(0.45f, 1.35f)))
        }

        // 2. Active Wi-Fi RSSI shadowing anomaly cells.
        for (cell in wifiCells) {
            if (!cell.isShadowAnomaly) continue
            cues.add(Cue(CueKind.WIFI_SHADOW, cell.centerGrid, 0.34f, 0.85f)) // alone needs corroboration
        }

        // 3. Active acoustic micro-Doppler disturbance markers.
        for (marker in acousticMarkers) {
            if (!marker.isDisturbance || marker.variance < 0.65f) continue
            val ageNs = (nowNanos - marker.lastSeenNanos).coerceAtLeast(0L)
            if (marker.lastSeenNanos > 0L && ageNs > expiryNanos) continue
            val p = (0.36f + (marker.variance - 0.65f) * 0.55f).coerceIn(0.36f, 0.68f)
            cues.add(Cue(CueKind.ACOUSTIC_DOPPLER, marker.position, p, 0.62f))
        }

        // Greedy spatial clustering of cues (keeping strongest probability per distinct CueKind inside each cluster).
        val used = BooleanArray(cues.size)
        val candidates = ArrayList<Candidate>()
        for (i in cues.indices) {
            if (used[i]) continue
            used[i] = true
            val group = ArrayList<Cue>(4)
            group.add(cues[i])
            for (j in i + 1 until cues.size) {
                if (used[j]) continue
                if (horizDist(cues[i].position, cues[j].position) <= clusterRadiusMeters) {
                    used[j] = true
                    group.add(cues[j])
                }
            }

            // Pick best cue per modality so 10 adjacent Wi-Fi cells don't self-amplify into fake certainty.
            val byKind = LinkedHashMap<CueKind, Cue>()
            for (c in group) {
                val cur = byKind[c.kind]
                if (cur == null || c.probability > cur.probability) byKind[c.kind] = c
            }

            var invProduct = 1f
            var sumW = 0f
            var wx = 0f
            var wz = 0f
            var minHalo = 1.20f
            for (c in byKind.values) {
                invProduct *= (1f - c.probability)
                val w = c.probability / (c.uncertaintyRadius * c.uncertaintyRadius).coerceAtLeast(0.16f)
                wx += c.position.x * w
                wz += c.position.z * w
                sumW += w
                if (c.uncertaintyRadius < minHalo) minHalo = c.uncertaintyRadius
            }
            val fusedConf = (1f - invProduct).coerceIn(0f, 0.92f)
            if (fusedConf < minConfidence || sumW <= 0f) continue

            val groundY = floorElevationYGrid ?: 0f
            val pos = Vec3(wx / sumW, groundY, wz / sumW)

            // Suppress NLOS duplicate when a visible LOS human is already tracked there.
            val nearLos = activeLosHumans.any { horizDist(it.rootPose.position, pos) <= losSuppressionRadiusMeters }
            if (nearLos) continue

            val summary = byKind.keys.joinToString(" + ") { it.tag }
            candidates.add(Candidate(pos, fusedConf, minHalo.coerceIn(0.45f, 1.15f), summary))
        }

        // Associate candidates with existing NLOS tracks for smooth persistence.
        val matched = HashSet<Int>()
        for (cand in candidates) {
            var bestIdx = -1
            var bestDist = clusterRadiusMeters
            for (ti in tracks.indices) {
                if (ti in matched) continue
                val d = horizDist(tracks[ti].position, cand.position)
                if (d <= bestDist) {
                    bestDist = d
                    bestIdx = ti
                }
            }
            if (bestIdx >= 0) {
                matched.add(bestIdx)
                val tr = tracks[bestIdx]
                tr.position = tr.position.lerp(cand.position, 0.35f)
                tr.confidence = tr.confidence * 0.45f + cand.confidence * 0.55f
                tr.haloRadius = tr.haloRadius * 0.6f + cand.haloRadius * 0.4f
                tr.sourceSummary = cand.summary
                tr.lastSeenNanos = nowNanos
            } else if (tracks.size < maxTracks) {
                tracks.add(
                    NlosTrack(
                        id = "N${nextId++}",
                        position = cand.position,
                        confidence = cand.confidence,
                        haloRadius = cand.haloRadius,
                        sourceSummary = cand.summary,
                        lastSeenNanos = nowNanos,
                    ),
                )
            }
        }

        // Also drop existing coasting NLOS tracks if a LOS person walks right into view over them.
        tracks.removeAll { tr ->
            nowNanos - tr.lastSeenNanos > expiryNanos ||
                activeLosHumans.any { horizDist(it.rootPose.position, tr.position) <= losSuppressionRadiusMeters * 0.85f }
        }

        return tracks.map { tr ->
            val ageMs = ((nowNanos - tr.lastSeenNanos).coerceAtLeast(0L)) / 1_000_000L
            val decay = if (ageMs > 1_200L) (1f - (ageMs - 1_200L) / 2_300f).coerceIn(0.30f, 1f) else 1f
            HumanPresenceModel(
                trackId = tr.id,
                kind = HumanPresenceKind.INFERRED_NLOS_SILHOUETTE,
                rootPose = Pose3D(
                    position = tr.position,
                    rotation = Quat.IDENTITY,
                    timestampNanos = tr.lastSeenNanos,
                    frameId = FrameId.ARCORE_WORLD,
                    trackingQuality = TrackingQuality.TRACKING,
                ),
                postureLabel = "Inferred (NLOS)",
                confidence = tr.confidence * decay,
                haloRadiusMeters = tr.haloRadius,
                estimatedHeightMeters = 1.70f,
                sourceSummary = tr.sourceSummary,
                isOccluded = true,
                lastSeenNanos = tr.lastSeenNanos,
            )
        }
    }

    private data class Candidate(
        val position: Vec3,
        val confidence: Float,
        val haloRadius: Float,
        val summary: String,
    )

    private fun horizDist(a: Vec3, b: Vec3): Float {
        val dx = a.x - b.x
        val dz = a.z - b.z
        return sqrt(dx * dx + dz * dz)
    }
}
