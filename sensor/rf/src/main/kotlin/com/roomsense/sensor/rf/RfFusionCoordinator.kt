package com.roomsense.sensor.rf

import com.roomsense.core.common.ApplicationScope
import com.roomsense.core.common.MonotonicClock
import com.roomsense.core.common.RfFusionDispatcher
import com.roomsense.core.sensors.SensorFrame
import com.roomsense.core.sensors.SensorHealth
import com.roomsense.core.spatial.CoordinateFrame
import com.roomsense.core.spatial.MagneticFieldSample
import com.roomsense.core.spatial.Pose3D
import com.roomsense.core.spatial.RfNodeKind
import com.roomsense.core.spatial.RfNodeModel
import com.roomsense.core.spatial.TrackingQuality
import com.roomsense.core.spatial.Vec3
import com.roomsense.core.spatial.WifiHeatmapCell
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

data class EnvironmentTelemetry(
    val pressureHpa: Float? = null,
    val illuminanceLux: Float? = null,
    val magneticMagnitudeUt: Float = 0f,
    val magneticWorldUt: Vec3 = Vec3.ZERO,
    val pdrActive: Boolean = false,
    val pdrStepCount: Int = 0,
    val rttDriftCorrectionsApplied: Int = 0,
    val bleOutliersRejected: Int = 0,
    val wifiShadowAnomalies: Int = 0,
    val uwbStatus: UwbStatusInfo = UwbStatusInfo(),
)

data class RfFusionState(
    val bleHealth: SensorHealth = SensorHealth.Idle,
    val wifiHealth: SensorHealth = SensorHealth.Idle,
    val rttHealth: SensorHealth = SensorHealth.Idle,
    val magHealth: SensorHealth = SensorHealth.Idle,
    val imuHealth: SensorHealth = SensorHealth.Idle,
    val uwbHealth: SensorHealth = SensorHealth.Idle,
    val bleDetectedCount: Int = 0,
    val rfNodes: List<RfNodeModel> = emptyList(),
    val wifiHeatmapCells: List<WifiHeatmapCell> = emptyList(),
    val availableAps: List<WifiApSummary> = emptyList(),
    val selectedWifiBssid: String? = null,
    val magneticSamples: List<MagneticFieldSample> = emptyList(),
    val environment: EnvironmentTelemetry = EnvironmentTelemetry(),
    val hasLiveData: Boolean = false,
)

/**
 * Spatial mutations emitted from `@RfFusionDispatcher` and executed exclusively by
 * `@SpatialFusionDispatcher` inside `ScannerViewModel` / `RoomMapEngine`.
 */
sealed interface RfSpatialWrite {
    data class Magnetic(val positionGrid: Vec3, val fieldUt: Vec3, val timestampNanos: Long) : RfSpatialWrite
    data class WifiRssi(val positionGrid: Vec3, val rssiDbm: Float, val timestampNanos: Long) : RfSpatialWrite
    data class RfShadowAnomaly(val positionGrid: Vec3, val variance: Float, val timestampNanos: Long) : RfSpatialWrite
    data class RttDriftCorrection(val deltaGrid: Vec3) : RfSpatialWrite
    data class PdrFallbackPose(val poseGrid: Pose3D) : RfSpatialWrite
}

/**
 * Central Phase 3 coordinator executing all BLE/Wi-Fi/RTT/Magnetometer/IMU-PDR signal processing
 * on a dedicated single-lane `@RfFusionDispatcher` without ever locking `SparseVoxelGrid` directly.
 */
@Singleton
class RfFusionCoordinator @Inject constructor(
    private val bleScanner: BleRadarScanner,
    private val wifiScanner: WifiRfScanner,
    private val inertialScanner: InertialEnvironmentScanner,
    private val uwbFallback: UwbPassiveFallback,
    private val clock: MonotonicClock,
    @param:ApplicationScope private val appScope: CoroutineScope,
    @param:RfFusionDispatcher rfDispatcher: CoroutineDispatcher,
) {
    // Serialize all mutable RF map/filter access onto 1 lane backed by @RfFusionDispatcher.
    private val serialDispatcher: CoroutineDispatcher = rfDispatcher.limitedParallelism(1)

    private class BleTrack(
        val key: String,
        var address: String,
        var label: String,
        var manufacturerLabel: String?,
        var txPowerDbm: Int?,
        var isPersonalHint: Boolean,
        val filter: BleSignalFilter = BleSignalFilter(),
        val trilaterator: SyntheticApertureTrilaterator = SyntheticApertureTrilaterator(),
        var lastRssiVariance: Float = 0f,
        var lastRangeMeters: Float = 2.0f,
        var lastSeenNanos: Long = 0L,
    )

    private val bleTracks = LinkedHashMap<String, BleTrack>(64)
    private val wifiMapper = WifiRssiMapper()
    private val magMapper = GeomagneticMapper()
    private val pdr = ImuBarometerPdr()

    // Ring buffer of recent ARCore/PDR poses in grid-root frame for timestamp-aligned RF tagging.
    private val poseHistory = ArrayDeque<Pose3D>(POSE_HISTORY_CAPACITY)
    @Volatile
    private var displayRotationDegrees: Int = 0
    @Volatile
    private var selectedBssid: String? = null

    private var lastPressureHpa: Float? = null
    private var lastLux: Float? = null
    private var lastPdrEmitNanos = 0L
    private var rttCorrectionCount = 0
    private var hasLiveData = false
    private var dirty = false

    private val _state = MutableStateFlow(RfFusionState())
    val state: StateFlow<RfFusionState> = _state.asStateFlow()

    private val _spatialWrites = MutableSharedFlow<RfSpatialWrite>(
        replay = 0,
        extraBufferCapacity = 128,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val spatialWrites: SharedFlow<RfSpatialWrite> = _spatialWrites.asSharedFlow()

    private val lifecycleLock = Any()
    private var collectorsStarted = false
    private var hostStarted = false
    private var publishJob: Job? = null
    private val jobs = mutableListOf<Job>()

    @Volatile
    private var frameTap: ((SensorFrame) -> Unit)? = null

    @Volatile
    private var replayMode: Boolean = false
    @Volatile
    private var lastReplayNanos: Long = 0L

    /** Installs or clears an optional Phase 6 recording tee (invoked on live RF/IMU frames only). */
    fun setFrameTap(tap: ((SensorFrame) -> Unit)?) {
        frameTap = tap
    }

    /** Enables continuous non-ARCore IMU + RotationVector + Step-PDR tracking on ARCore-less phones. */
    fun setStandalonePdrEnabled(enabled: Boolean) {
        appScope.launch(serialDispatcher) {
            pdr.setStandaloneMode(enabled)
            if (enabled) {
                inertialScanner.latestWorldOrientation()?.let(pdr::onOrientation)
            }
            dirty = true
            publishSnapshot(force = true)
        }
    }

    /** Manually advances the standalone pose forward along the current horizontal heading. */
    fun nudgeStandaloneStep(distanceMeters: Float = 0.55f) {
        appScope.launch(serialDispatcher) {
            inertialScanner.latestWorldOrientation()?.let(pdr::onOrientation)
            val nowNs = clock.elapsedNanos()
            val stepped = pdr.nudgeStep(distanceMeters, nowNs) ?: return@launch
            if (poseHistory.size >= POSE_HISTORY_CAPACITY) poseHistory.removeFirst()
            poseHistory.addLast(stepped)
            _spatialWrites.tryEmit(RfSpatialWrite.PdrFallbackPose(stepped))
            dirty = true
            publishSnapshot(force = true)
        }
    }

    /**
     * Switches between live hardware RF/IMU scanners and offline `.rslg` replay. While enabled,
     * physical scanners are paused while the coalesced snapshot publisher stays active so injected
     * frames flow identically into `RoomMapEngine` and the HUD.
     */
    fun setReplayMode(enabled: Boolean) {
        val prev = replayMode
        replayMode = enabled
        if (enabled == prev) return
        if (enabled) {
            bleScanner.stop()
            wifiScanner.stop()
            inertialScanner.stop()
            uwbFallback.stop()
            synchronized(lifecycleLock) {
                for (j in jobs) j.cancel()
                jobs.clear()
                collectorsStarted = false
                ensurePublishLoopLocked()
            }
            appScope.launch(serialDispatcher) { lastReplayNanos = 0L }
        } else {
            val shouldRestartLive = synchronized(lifecycleLock) {
                lastReplayNanos = 0L
                if (!hostStarted) {
                    publishJob?.cancel()
                    publishJob = null
                }
                hostStarted
            }
            if (shouldRestartLive) start(displayRotationDegrees)
        }
    }

    /** Injects one timestamp-rebased RF/IMU/Environment frame during offline `.rslg` replay. */
    fun injectReplayFrame(frame: SensorFrame) {
        if (!replayMode) return
        appScope.launch(serialDispatcher) {
            if (!replayMode) return@launch
            if (frame.timestampNanos > lastReplayNanos) lastReplayNanos = frame.timestampNanos
            when (frame) {
                is SensorFrame.BleAdvertisement -> handleBle(frame)
                is SensorFrame.WifiRssiBatch -> handleWifiBatch(frame, emptyMap())
                is SensorFrame.WifiRttRange -> handleRttRange(frame)
                is SensorFrame.Imu -> handleImu(frame)
                is SensorFrame.Environment -> handleEnv(frame)
                else -> Unit
            }
        }
    }

    /** Forces an immediate RF state snapshot emission (e.g. after seeking or finishing replay). */
    fun flushSnapshot() {
        appScope.launch(serialDispatcher) {
            dirty = true
            publishSnapshot(force = true)
        }
    }

    private fun ensurePublishLoopLocked() {
        if (publishJob?.isActive == true) return
        // Publish coalesced UI/3D layer snapshots at ~2.5 Hz (never spam Filament per packet).
        publishJob = appScope.launch(serialDispatcher) {
            while (isActive) {
                delay(PUBLISH_INTERVAL_MS)
                publishSnapshot()
            }
        }
    }

    fun start(displayRotationDeg: Int = 0) {
        displayRotationDegrees = displayRotationDeg
        inertialScanner.setDisplayRotationDegrees(displayRotationDeg)
        synchronized(lifecycleLock) {
            hostStarted = true
            if (replayMode) {
                ensurePublishLoopLocked()
                return
            }
        }
        bleScanner.start()
        wifiScanner.start()
        inertialScanner.start()
        uwbFallback.start()

        synchronized(lifecycleLock) {
            if (collectorsStarted) return
            collectorsStarted = true

            jobs += appScope.launch(serialDispatcher) {
                bleScanner.frames.collect(::handleBle)
            }
            jobs += appScope.launch(serialDispatcher) {
                wifiScanner.rssiBatches.collect { (batch, meta) -> handleWifiBatch(batch, meta) }
            }
            jobs += appScope.launch(serialDispatcher) {
                wifiScanner.rttRanges.collect(::handleRttRange)
            }
            jobs += appScope.launch(serialDispatcher) {
                inertialScanner.imuFrames.collect(::handleImu)
            }
            jobs += appScope.launch(serialDispatcher) {
                inertialScanner.envFrames.collect(::handleEnv)
            }
            ensurePublishLoopLocked()
        }
    }

    /** Re-attempts starting any hardware scanner whose runtime permission was just granted. */
    /** Manually triggers an immediate Wi-Fi scan and refreshes RF snapshot. */
    fun triggerWifiScanNow() {
        wifiScanner.triggerScanNow()
        appScope.launch(serialDispatcher) {
            dirty = true
            publishSnapshot(force = true)
        }
    }

    fun refreshPermissionsAndRestart() {
        synchronized(lifecycleLock) {
            if (!collectorsStarted || replayMode) return
        }
        bleScanner.start()
        wifiScanner.start()
        uwbFallback.start()
    }

    fun stop() {
        bleScanner.stop()
        wifiScanner.stop()
        inertialScanner.stop()
        uwbFallback.stop()
        synchronized(lifecycleLock) {
            hostStarted = false
            collectorsStarted = false
            for (j in jobs) j.cancel()
            jobs.clear()
            if (!replayMode) {
                publishJob?.cancel()
                publishJob = null
            }
        }
        publishHealthOnly()
    }

    fun onVisualPose(arCorePose: Pose3D, displayRotationDeg: Int = displayRotationDegrees) {
        displayRotationDegrees = displayRotationDeg
        inertialScanner.setDisplayRotationDegrees(displayRotationDeg)
        appScope.launch(serialDispatcher) {
            pdr.onVisualPose(arCorePose)
            if (arCorePose.trackingQuality == TrackingQuality.TRACKING) {
                if (poseHistory.size >= POSE_HISTORY_CAPACITY) poseHistory.removeFirst()
                poseHistory.addLast(arCorePose)
            }
        }
    }

    fun selectWifiBssid(bssid: String?) {
        selectedBssid = bssid
        appScope.launch(serialDispatcher) {
            dirty = true
            publishSnapshot(force = true)
        }
    }

    fun reset() {
        appScope.launch(serialDispatcher) {
            bleTracks.clear()
            wifiMapper.reset()
            magMapper.reset()
            pdr.reset()
            poseHistory.clear()
            rttCorrectionCount = 0
            hasLiveData = false
            dirty = true
            publishSnapshot(force = true)
        }
    }

    private fun handleBle(frame: SensorFrame.BleAdvertisement) {
        if (!replayMode) frameTap?.invoke(frame)
        hasLiveData = true
        val track = bleTracks.getOrPut(frame.deviceKey) {
            if (bleTracks.size >= MAX_BLE_TRACKS) {
                evictStaleBleTrack()
            }
            BleTrack(
                key = frame.deviceKey,
                address = frame.address,
                label = BleDeviceIdentity.displayLabel(frame.address, frame.deviceName, frame.manufacturerId),
                manufacturerLabel = BleDeviceIdentity.manufacturerName(frame.manufacturerId),
                txPowerDbm = frame.txPowerDbm,
                isPersonalHint = BleDeviceIdentity.isPersonalDeviceHint(
                    frame.manufacturerId, frame.serviceUuids, frame.deviceName,
                ),
            )
        }

        track.address = frame.address
        track.lastSeenNanos = frame.timestampNanos
        if (!frame.deviceName.isNullOrBlank()) {
            track.label = BleDeviceIdentity.displayLabel(frame.address, frame.deviceName, frame.manufacturerId)
            track.isPersonalHint = BleDeviceIdentity.isPersonalDeviceHint(
                frame.manufacturerId, frame.serviceUuids, frame.deviceName,
            )
        }
        if (frame.txPowerDbm != null) track.txPowerDbm = frame.txPowerDbm

        val txRef = track.txPowerDbm ?: BleSignalFilter.DEFAULT_TX_POWER_AT_1M_DBM
        val out = track.filter.ingest(frame.rssiDbm, frame.timestampNanos, txRef)
        track.lastRssiVariance = out.windowVarianceDbm2
        track.lastRangeMeters = out.estimatedRangeMeters
        dirty = true

        if (!out.accepted) return

        val pose = lookupPose(frame.timestampNanos) ?: return
        // Weight closer, lower-variance BLE observations higher in WNLS trilateration.
        val rangePenalty = 1f / (1f + out.estimatedRangeMeters * 0.45f)
        val varPenalty = 1f / (1f + out.posteriorVariance * 0.2f)
        track.trilaterator.addObservation(
            observerPosition = pose.position,
            observerForward = pose.forward(),
            rangeMeters = out.estimatedRangeMeters,
            weight = (rangePenalty * varPenalty).coerceIn(0.05f, 1.5f),
            timestampNanos = frame.timestampNanos,
        )
    }

    private fun handleWifiBatch(batch: SensorFrame.WifiRssiBatch, meta: Map<String, WifiApMetadata>) {
        if (!replayMode) frameTap?.invoke(batch)
        hasLiveData = true
        wifiMapper.updateMetadata(meta)
        val pose = lookupPose(batch.timestampNanos) ?: return
        val res = wifiMapper.ingestRssiBatch(pose, batch.readings, batch.timestampNanos)
        res.primaryRssiDbm?.let { rssi ->
            _spatialWrites.tryEmit(RfSpatialWrite.WifiRssi(pose.position, rssi, batch.timestampNanos))
        }
        for (anomaly in res.anomalies) {
            _spatialWrites.tryEmit(
                RfSpatialWrite.RfShadowAnomaly(anomaly.positionGrid, anomaly.variance, batch.timestampNanos),
            )
        }
        dirty = true
    }

    private fun handleRttRange(frame: SensorFrame.WifiRttRange) {
        if (!replayMode) frameTap?.invoke(frame)
        hasLiveData = true
        val pose = lookupPose(frame.timestampNanos) ?: return
        val driftDelta = wifiMapper.ingestRttRange(
            poseGrid = pose,
            rawBssid = frame.bssid,
            distanceMeters = frame.distanceMeters,
            distanceStdDevMeters = frame.distanceStdDevMeters,
            rssiDbm = frame.rssiDbm,
            timestampNanos = frame.timestampNanos,
        )
        if (driftDelta != null) {
            rttCorrectionCount++
            _spatialWrites.tryEmit(RfSpatialWrite.RttDriftCorrection(driftDelta))
        }
        dirty = true
    }

    private fun handleImu(frame: SensorFrame.Imu) {
        if (!replayMode) {
            frameTap?.invoke(frame)
            pdr.onOrientation(inertialScanner.latestWorldOrientation())
        }
        val rot = displayRotationDegrees
        val accel = if (rot != 0) CoordinateFrame.remapImuForDisplayRotation(frame.accelMps2, rot) else frame.accelMps2
        val gyro = if (rot != 0) CoordinateFrame.remapImuForDisplayRotation(frame.gyroRadPerSec, rot) else frame.gyroRadPerSec

        val pdrPose = pdr.onImu(frame.timestampNanos, accel, gyro)
        if (pdrPose != null && frame.timestampNanos - lastPdrEmitNanos >= PDR_EMIT_INTERVAL_NANOS) {
            lastPdrEmitNanos = frame.timestampNanos
            if (poseHistory.size >= POSE_HISTORY_CAPACITY) poseHistory.removeFirst()
            poseHistory.addLast(pdrPose)
            _spatialWrites.tryEmit(RfSpatialWrite.PdrFallbackPose(pdrPose))
            dirty = true
        }

        val magRaw = frame.magneticMicroTesla
        if (magRaw != null) {
            val mag = if (rot != 0) CoordinateFrame.remapImuForDisplayRotation(magRaw, rot) else magRaw
            val pose = lookupPose(frame.timestampNanos) ?: pdrPose
            if (pose != null) {
                val worldMag = magMapper.ingest(pose, mag, frame.timestampNanos)
                if (worldMag != null) {
                    hasLiveData = true
                    _spatialWrites.tryEmit(RfSpatialWrite.Magnetic(pose.position, worldMag, frame.timestampNanos))
                    dirty = true
                }
            }
        }
    }

    private fun handleEnv(frame: SensorFrame.Environment) {
        if (!replayMode) frameTap?.invoke(frame)
        frame.pressureHpa?.let { p ->
            lastPressureHpa = p
            pdr.onBarometer(p)
        }
        frame.illuminanceLux?.let { lastLux = it }
        dirty = true
    }

    private fun lookupPose(timestampNanos: Long): Pose3D? {
        if (poseHistory.isEmpty()) return pdr.currentPose()
        val newest = poseHistory.last()
        if (timestampNanos >= newest.timestampNanos) {
            return if (timestampNanos - newest.timestampNanos <= MAX_POSE_STALENESS_NANOS || pdr.isFallbackActive) {
                newest
            } else {
                null
            }
        }
        var prev = poseHistory.first()
        if (timestampNanos <= prev.timestampNanos) {
            return if (prev.timestampNanos - timestampNanos <= MAX_POSE_STALENESS_NANOS || pdr.isFallbackActive) {
                prev
            } else {
                null
            }
        }
        for (cur in poseHistory) {
            if (cur.timestampNanos >= timestampNanos) {
                val span = (cur.timestampNanos - prev.timestampNanos).coerceAtLeast(1L)
                val t = ((timestampNanos - prev.timestampNanos).toDouble() / span.toDouble()).toFloat().coerceIn(0f, 1f)
                return Pose3D(
                    position = prev.position + (cur.position - prev.position) * t,
                    rotation = prev.rotation.slerp(cur.rotation, t),
                    timestampNanos = timestampNanos,
                    frameId = cur.frameId,
                    trackingQuality = cur.trackingQuality,
                )
            }
            prev = cur
        }
        return newest
    }

    private fun evictStaleBleTrack() {
        val oldestKey = bleTracks.values.minByOrNull { it.lastSeenNanos }?.key
        if (oldestKey != null) bleTracks.remove(oldestKey)
    }

    private fun publishHealthOnly() {
        val cur = _state.value
        _state.value = cur.copy(
            bleHealth = bleScanner.health.value,
            wifiHealth = wifiScanner.health.value,
            rttHealth = wifiScanner.rttHealth.value,
            magHealth = inertialScanner.magHealth.value,
            imuHealth = inertialScanner.health.value,
            uwbHealth = uwbFallback.health.value,
        )
    }

    private fun publishSnapshot(force: Boolean = false) {
        val cur = _state.value
        val healthChanged = cur.bleHealth != bleScanner.health.value ||
            cur.wifiHealth != wifiScanner.health.value ||
            cur.rttHealth != wifiScanner.rttHealth.value ||
            cur.magHealth != inertialScanner.magHealth.value ||
            cur.imuHealth != inertialScanner.health.value ||
            cur.uwbHealth != uwbFallback.health.value ||
            cur.environment.uwbStatus != uwbFallback.status.value

        if (!force && !dirty && !healthChanged) return
        dirty = false

        val now = if (replayMode && lastReplayNanos > 0L) lastReplayNanos else clock.elapsedNanos()
        // Drop silent BLE advertisers after 45 s so stale passers-by do not clutter the room.
        val iter = bleTracks.values.iterator()
        while (iter.hasNext()) {
            val t = iter.next()
            if (now >= t.lastSeenNanos && now - t.lastSeenNanos > BLE_EXPIRY_NANOS) iter.remove()
        }

        val nodes = ArrayList<RfNodeModel>(bleTracks.size + 4)
        var totalRejected = 0
        val latestObserverPos = poseHistory.lastOrNull()?.position ?: pdr.currentPose()?.position ?: Vec3(0f, ImuBarometerPdr.DEFAULT_HANDHELD_HEIGHT_M, 0f)
        for (t in bleTracks.values) {
            totalRejected += t.filter.rejectedOutliers
            if (!t.filter.hasEstimate) continue
            val est = t.trilaterator.currentEstimate
            val pos = if (est != null) {
                est.position
            } else {
                // Provisional ring placement around the user until walking builds a synthetic aperture.
                val range = t.lastRangeMeters.coerceIn(0.6f, 12.0f)
                val angleRad = ((t.key.hashCode() and 0xFFFF) / 65536.0) * (2.0 * PI)
                Vec3(
                    x = latestObserverPos.x + (range * sin(angleRad)).toFloat(),
                    y = (latestObserverPos.y - 0.35f).coerceAtLeast(0.4f),
                    z = latestObserverPos.z - (range * cos(angleRad)).toFloat(),
                )
            }
            nodes.add(
                RfNodeModel(
                    id = t.key,
                    label = t.label,
                    estimatedPosition = pos,
                    uncertaintyRadiusMeters = est?.uncertaintyRadiusMeters ?: t.lastRangeMeters.coerceIn(1.5f, 8.0f),
                    filteredRssiDbm = t.filter.filteredRssiDbm,
                    sampleCount = est?.sampleCount ?: 1,
                    isPersonalDeviceHint = t.isPersonalHint,
                    kind = RfNodeKind.BLE,
                    isConverged = est?.isConverged ?: false,
                    apertureMeters = est?.apertureMeters ?: 0f,
                    manufacturerLabel = t.manufacturerLabel,
                    txPowerDbm = t.txPowerDbm,
                    estimatedRangeMeters = t.lastRangeMeters,
                    rssiVarianceDbm2 = t.lastRssiVariance,
                    lastSeenNanos = t.lastSeenNanos,
                ),
            )
        }
        nodes.addAll(wifiMapper.snapshotRttNodes(now))
        nodes.sortWith(
            compareByDescending<RfNodeModel> { it.kind == RfNodeKind.WIFI_RTT }
                .thenByDescending { it.isConverged }
                .thenByDescending { it.filteredRssiDbm },
        )
        val topNodes = if (nodes.size > MAX_RENDERED_NODES) nodes.subList(0, MAX_RENDERED_NODES) else nodes

        val bssid = selectedBssid
        _state.value = RfFusionState(
            bleHealth = bleScanner.health.value,
            wifiHealth = wifiScanner.health.value,
            rttHealth = wifiScanner.rttHealth.value,
            magHealth = inertialScanner.magHealth.value,
            imuHealth = inertialScanner.health.value,
            uwbHealth = uwbFallback.health.value,
            bleDetectedCount = bleTracks.size,
            rfNodes = topNodes,
            wifiHeatmapCells = wifiMapper.snapshotHeatmap(bssid, now),
            availableAps = wifiMapper.snapshotApSummaries(),
            selectedWifiBssid = bssid,
            magneticSamples = magMapper.snapshotSamples(),
            environment = EnvironmentTelemetry(
                pressureHpa = lastPressureHpa,
                illuminanceLux = lastLux,
                magneticMagnitudeUt = magMapper.latestMagnitudeUt,
                magneticWorldUt = magMapper.latestWorldFieldUt,
                pdrActive = pdr.isFallbackActive,
                pdrStepCount = pdr.stepCount,
                rttDriftCorrectionsApplied = rttCorrectionCount,
                bleOutliersRejected = totalRejected,
                wifiShadowAnomalies = wifiMapper.anomalyCount,
                uwbStatus = uwbFallback.status.value,
            ),
            hasLiveData = hasLiveData,
        )
    }

    companion object {
        private const val POSE_HISTORY_CAPACITY = 64
        private const val MAX_BLE_TRACKS = 48
        private const val MAX_RENDERED_NODES = 16
        private const val MAX_POSE_STALENESS_NANOS = 2_500_000_000L
        private const val BLE_EXPIRY_NANOS = 45_000_000_000L
        private const val PDR_EMIT_INTERVAL_NANOS = 50_000_000L // 20 Hz for smooth non-AR fusion
        private const val PUBLISH_INTERVAL_MS = 400L            // ~2.5 Hz snapshot coalesce
    }
}
