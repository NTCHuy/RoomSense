package com.roomsense.sensor.rf

import com.roomsense.core.spatial.Pose3D
import com.roomsense.core.spatial.RfNodeKind
import com.roomsense.core.spatial.RfNodeModel
import com.roomsense.core.spatial.Vec3
import com.roomsense.core.spatial.VoxelKey
import com.roomsense.core.spatial.WifiHeatmapCell
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

data class WifiApMetadata(
    val bssid: String,
    val ssid: String,
    val frequencyMhz: Int,
    val isRttResponder: Boolean,
)

data class WifiApSummary(
    val bssid: String,
    val ssid: String,
    val frequencyMhz: Int,
    val lastRssiDbm: Int,
    val isRttResponder: Boolean,
    val cellCount: Int,
    val rttSampleCount: Int,
    val lastRttMeters: Float?,
)

data class WifiShadowAnomaly(
    val positionGrid: Vec3,
    val bssid: String,
    val dropDbm: Float,
    val variance: Float,
)

data class WifiBatchResult(
    val anomalies: List<WifiShadowAnomaly>,
    val primaryRssiDbm: Float?,
)

/**
 * Maintains:
 * 1. **Per-BSSID volumetric 3D Wi-Fi RSSI heatmap** tagged with 3D grid-root pose (`0.50 m` cells).
 * 2. **Signal-shadowing anomaly detection**: flags sudden RSSI drops (`<= -6 dBm`) relative to a
 *    cell's established baseline (human stepping across Fresnel zone or moved metallic obstacle).
 * 3. **IEEE 802.11mc Wi-Fi RTT AP localization & damped drift correction**: runs a dedicated
 *    [SyntheticApertureTrilaterator] per RTT-capable AP using inverse-variance FTM weights, and
 *    emits small horizontal translation corrections on revisit to clamp accumulated SLAM drift.
 */
class WifiRssiMapper(
    private val cellSizeMeters: Float = 0.50f,
    private val maxCellsPerBssid: Int = 320,
    private val maxRenderedCells: Int = 360,
    private val shadowingDropThresholdDbm: Float = 6.0f,
    private val anomalyHoldNanos: Long = 18_000_000_000L,
    private val driftDamping: Float = 0.22f,
    private val maxDriftStepMeters: Float = 0.12f,
) {
    private class CellAccumulator(
        val packedKey: Long,
        val center: Vec3,
        var rssiSum: Float = 0f,
        var count: Int = 0,
        var baselineMean: Float? = null,
        var lastUpdatedNanos: Long = 0L,
        var anomalyUntilNanos: Long = 0L,
    ) {
        val meanRssi: Float get() = if (count > 0) rssiSum / count else -95f
    }

    private class ApRecord(
        val bssid: String,
        var ssid: String = "",
        var frequencyMhz: Int = 0,
        var isRttResponder: Boolean = false,
        var lastRssiDbm: Int = -95,
        var lastRttMeters: Float? = null,
        var rttSampleCount: Int = 0,
        val cells: LinkedHashMap<Long, CellAccumulator> = LinkedHashMap(64),
        val rttTrilaterator: SyntheticApertureTrilaterator = SyntheticApertureTrilaterator(
            minObserverStepMeters = 0.25f,
            minTimeStepNanos = 2_000_000_000L,
            maxSampleAgeNanos = 240_000_000_000L,
            minApertureMeters = 0.50f,
            verticalRegularization = 0.06f,
            minUncertaintyMeters = 0.18f,
            maxUncertaintyMeters = 2.50f,
        ),
    )

    private val aps = LinkedHashMap<String, ApRecord>(32)
    private var totalAnomaliesDetected: Int = 0

    val apCount: Int get() = aps.size
    val anomalyCount: Int get() = totalAnomaliesDetected

    fun updateMetadata(metadata: Map<String, WifiApMetadata>) {
        for ((bssid, meta) in metadata) {
            val rec = aps.getOrPut(bssid) { ApRecord(bssid) }
            if (meta.ssid.isNotBlank()) rec.ssid = meta.ssid
            if (meta.frequencyMhz > 0) rec.frequencyMhz = meta.frequencyMhz
            if (meta.isRttResponder) rec.isRttResponder = true
        }
    }

    fun ingestRssiBatch(
        poseGrid: Pose3D,
        readings: List<Pair<String, Int>>,
        timestampNanos: Long,
    ): WifiBatchResult {
        if (readings.isEmpty()) return WifiBatchResult(emptyList(), null)

        val cellKey = VoxelKey.fromWorld(poseGrid.position, cellSizeMeters)
        val cellCenter = cellKey.toWorldCenter(cellSizeMeters)
        val anomalies = mutableListOf<WifiShadowAnomaly>()
        var strongest = Int.MIN_VALUE

        for ((rawBssid, rawRssi) in readings) {
            val bssid = rawBssid.lowercase()
            val rssi = rawRssi.coerceIn(-105, -15)
            if (rssi > strongest) strongest = rssi

            val ap = aps.getOrPut(bssid) { ApRecord(bssid) }
            ap.lastRssiDbm = rssi

            val cell = ap.cells.getOrPut(cellKey.packed) {
                if (ap.cells.size >= maxCellsPerBssid) {
                    ap.cells.keys.firstOrNull()?.let(ap.cells::remove)
                }
                CellAccumulator(cellKey.packed, cellCenter)
            }

            val baseline = cell.baselineMean
            val rssiF = rssi.toFloat()
            if (baseline != null && cell.count >= 3) {
                val drop = baseline - rssiF
                if (drop >= shadowingDropThresholdDbm) {
                    val variance = ((drop - 4.0f) / 3.5f).coerceIn(0.6f, 4.5f)
                    cell.anomalyUntilNanos = timestampNanos + anomalyHoldNanos
                    totalAnomaliesDetected++
                    anomalies.add(
                        WifiShadowAnomaly(
                            positionGrid = poseGrid.position,
                            bssid = bssid,
                            dropDbm = drop,
                            variance = variance,
                        ),
                    )
                    // Do not pollute the static baseline with a transient shadowing dip.
                    cell.lastUpdatedNanos = timestampNanos
                    continue
                }
            }

            cell.rssiSum += rssiF
            cell.count++
            cell.lastUpdatedNanos = timestampNanos
            cell.baselineMean = when {
                cell.baselineMean == null && cell.count >= 3 -> cell.meanRssi
                cell.baselineMean != null -> cell.baselineMean!! + 0.08f * (rssiF - cell.baselineMean!!)
                else -> null
            }
        }

        return WifiBatchResult(
            anomalies = anomalies,
            primaryRssiDbm = if (strongest == Int.MIN_VALUE) null else strongest.toFloat(),
        )
    }

    /**
     * Ingests a successful IEEE 802.11mc RTT FTM range measurement. Returns a damped horizontal
     * translation correction vector (in grid-root frame) when the AP anchor is already converged
     * and the measured range systematically disagrees with the phone's current SLAM position.
     */
    fun ingestRttRange(
        poseGrid: Pose3D,
        rawBssid: String,
        distanceMeters: Float,
        distanceStdDevMeters: Float,
        rssiDbm: Int,
        timestampNanos: Long,
    ): Vec3? {
        if (!distanceMeters.isFinite() || distanceMeters !in 0.10f..40.0f) return null
        val bssid = rawBssid.lowercase()
        val ap = aps.getOrPut(bssid) { ApRecord(bssid, isRttResponder = true) }
        ap.isRttResponder = true
        ap.lastRssiDbm = rssiDbm.coerceIn(-105, -15)
        ap.lastRttMeters = distanceMeters
        ap.rttSampleCount++

        val std = distanceStdDevMeters.coerceIn(0.10f, 3.0f)
        val weight = 1f / (std * std + 0.08f)

        val prior = ap.rttTrilaterator.currentEstimate
        val isLockedAnchor = prior != null &&
            prior.isConverged &&
            prior.sampleCount >= 6 &&
            prior.uncertaintyRadiusMeters <= 0.85f

        var driftDelta: Vec3? = null
        if (isLockedAnchor && std <= 1.2f) {
            val anchor = prior!!.position
            val diff = poseGrid.position - anchor
            val predDist = diff.length()
            if (predDist > 0.35f) {
                val residual = distanceMeters - predDist
                // Ignore tiny noise inside 1σ and reject gross NLOS multipath spikes (> 3.5 m).
                val deadband = max(0.25f, std * 0.9f)
                if (abs(residual) in deadband..3.5f) {
                    val stepMag = (abs(residual) - deadband) * driftDamping
                    val clampedMag = stepMag.coerceAtMost(maxDriftStepMeters)
                    val sign = if (residual > 0f) 1f else -1f
                    // Restrict drift clamp to the horizontal XZ plane (gravity anchors Y in ARCore).
                    val hx = diff.x
                    val hz = diff.z
                    val hLen = sqrt(hx * hx + hz * hz)
                    if (hLen > 0.25f) {
                        driftDelta = Vec3((hx / hLen) * clampedMag * sign, 0f, (hz / hLen) * clampedMag * sign)
                    }
                }
            }
        }

        // Still refine anchor gently while moving (or continue building before lock).
        ap.rttTrilaterator.addObservation(
            observerPosition = poseGrid.position,
            observerForward = poseGrid.forward(),
            rangeMeters = distanceMeters,
            weight = weight,
            timestampNanos = timestampNanos,
        )

        return driftDelta
    }

    /** Returns heatmap cells for a specific [selectedBssid], or the strongest AP per cell when `null`. */
    fun snapshotHeatmap(selectedBssid: String?, nowNanos: Long): List<WifiHeatmapCell> {
        val target = selectedBssid?.lowercase()?.takeIf { it.isNotBlank() }
        if (target != null) {
            val ap = aps[target] ?: return emptyList()
            return ap.cells.values
                .sortedByDescending { it.lastUpdatedNanos }
                .take(maxRenderedCells)
                .map { c ->
                    WifiHeatmapCell(
                        packedKey = c.packedKey,
                        centerGrid = c.center,
                        rssiDbm = c.meanRssi,
                        sampleCount = c.count,
                        isShadowAnomaly = nowNanos <= c.anomalyUntilNanos,
                        bssid = target,
                    )
                }
        }

        // Composite view: pick the strongest AP mean RSSI observed at each spatial cell.
        val merged = LinkedHashMap<Long, WifiHeatmapCell>(128)
        for ((bssid, ap) in aps) {
            for (c in ap.cells.values) {
                val mean = c.meanRssi
                val anomalous = nowNanos <= c.anomalyUntilNanos
                val prev = merged[c.packedKey]
                if (prev == null || mean > prev.rssiDbm || (anomalous && !prev.isShadowAnomaly)) {
                    merged[c.packedKey] = WifiHeatmapCell(
                        packedKey = c.packedKey,
                        centerGrid = c.center,
                        rssiDbm = if (prev != null) max(prev.rssiDbm, mean) else mean,
                        sampleCount = (prev?.sampleCount ?: 0) + c.count,
                        isShadowAnomaly = anomalous || (prev?.isShadowAnomaly == true),
                        bssid = bssid,
                    )
                }
            }
        }
        return if (merged.size <= maxRenderedCells) {
            merged.values.toList()
        } else {
            merged.values.sortedByDescending { it.rssiDbm }.take(maxRenderedCells)
        }
    }

    fun snapshotRttNodes(nowNanos: Long): List<RfNodeModel> {
        val out = mutableListOf<RfNodeModel>()
        for (ap in aps.values) {
            if (!ap.isRttResponder || ap.rttSampleCount == 0) continue
            val est = ap.rttTrilaterator.currentEstimate ?: continue
            val name = ap.ssid.ifBlank { "Wi-Fi AP · ${ap.bssid.takeLast(5).uppercase()}" }
            out.add(
                RfNodeModel(
                    id = "rtt:${ap.bssid}",
                    label = "$name (RTT)",
                    estimatedPosition = est.position,
                    uncertaintyRadiusMeters = est.uncertaintyRadiusMeters,
                    filteredRssiDbm = ap.lastRssiDbm.toFloat(),
                    sampleCount = est.sampleCount,
                    isPersonalDeviceHint = false,
                    kind = RfNodeKind.WIFI_RTT,
                    isConverged = est.isConverged,
                    apertureMeters = est.apertureMeters,
                    manufacturerLabel = "802.11mc AP",
                    estimatedRangeMeters = ap.lastRttMeters ?: 0f,
                    lastSeenNanos = nowNanos,
                ),
            )
        }
        return out
    }

    fun snapshotApSummaries(): List<WifiApSummary> = aps.values
        .sortedWith(compareByDescending<ApRecord> { it.isRttResponder }.thenByDescending { it.lastRssiDbm })
        .take(30)
        .map { ap ->
            WifiApSummary(
                bssid = ap.bssid,
                ssid = ap.ssid.ifBlank { "<Hidden SSID>" },
                frequencyMhz = ap.frequencyMhz,
                lastRssiDbm = ap.lastRssiDbm,
                isRttResponder = ap.isRttResponder,
                cellCount = ap.cells.size,
                rttSampleCount = ap.rttSampleCount,
                lastRttMeters = ap.lastRttMeters,
            )
        }

    fun reset() {
        aps.clear()
        totalAnomaliesDetected = 0
    }
}
