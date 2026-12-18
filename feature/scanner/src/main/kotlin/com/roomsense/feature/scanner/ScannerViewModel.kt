package com.roomsense.feature.scanner

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.view.Surface
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.ar.core.ArCoreApk
import com.roomsense.core.common.MonotonicClock
import com.roomsense.core.common.SpatialFusionDispatcher
import com.roomsense.core.export.BinarySensorRecorder
import com.roomsense.core.export.BinarySensorReplayer
import com.roomsense.core.export.ExportArtifact
import com.roomsense.core.export.ExportOptions
import com.roomsense.core.export.GltfFormat
import com.roomsense.core.export.RecordingStatus
import com.roomsense.core.export.ReplayPacket
import com.roomsense.core.export.ReplayPlaybackState
import com.roomsense.core.export.RestoredArchivePayload
import com.roomsense.core.export.RoomExportMetrics
import com.roomsense.core.export.RoomExportStorage
import com.roomsense.core.export.RoomJsonExporter
import com.roomsense.core.export.SavedFileEntry
import com.roomsense.core.export.SensorLogSummary
import com.roomsense.core.export.formatByteSize
import com.roomsense.core.permissions.PermissionGroup
import com.roomsense.core.permissions.PermissionManager
import com.roomsense.core.permissions.PermissionSnapshot
import com.roomsense.core.sensors.ArCoreInstallState
import com.roomsense.core.sensors.DepthSourceMode
import com.roomsense.core.sensors.DeviceCapabilities
import com.roomsense.core.sensors.HardwareCapabilityChecker
import com.roomsense.core.sensors.ReplayModeState
import com.roomsense.core.sensors.SensorAvailability
import com.roomsense.core.sensors.SensorFrame
import com.roomsense.core.sensors.SensorHealth
import com.roomsense.core.sensors.SensorModality
import com.roomsense.core.sensors.SensorPillState
import com.roomsense.core.spatial.DetectedPlane
import com.roomsense.core.spatial.DiffMode
import com.roomsense.core.spatial.HumanPresenceModel
import com.roomsense.core.spatial.MapLayer
import com.roomsense.core.spatial.PlaneCategory
import com.roomsense.core.spatial.Pose3D
import com.roomsense.core.spatial.RoomMapEngine
import com.roomsense.core.spatial.RoomMapSnapshot
import com.roomsense.core.spatial.TrackingQuality
import com.roomsense.core.spatial.VoxelGridConfig
import com.roomsense.core.spatial.VoxelSourceBits
import com.roomsense.sensor.acoustic.AcousticConfig
import com.roomsense.sensor.acoustic.AcousticGeometry
import com.roomsense.sensor.acoustic.AcousticSonarCoordinator
import com.roomsense.sensor.acoustic.AcousticSonarState
import com.roomsense.sensor.acoustic.AcousticSpatialWrite
import com.roomsense.sensor.rf.RfFusionCoordinator
import com.roomsense.sensor.rf.RfFusionState
import com.roomsense.sensor.rf.RfSpatialWrite
import com.roomsense.sensor.visionhuman.CapturedYuvFrame
import com.roomsense.sensor.visionhuman.DepthSampleGrid
import com.roomsense.sensor.visionhuman.HumanVisionConfig
import com.roomsense.sensor.visionhuman.HumanVisionCoordinator
import com.roomsense.sensor.visionhuman.HumanVisionState
import com.roomsense.sensor.visionhuman.ModelAssetStatus
import com.roomsense.sensor.visual.DepthVoxelIntegrator
import com.roomsense.sensor.visual.MonocularFlowDepthEstimator
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject

enum class ViewportMode {
    LIVE_AR,
    ORBIT_3D,
}

enum class LayerPreset(val label: String, val layers: Set<MapLayer>) {
    ALL("All", MapLayer.entries.toSet()),
    GEOMETRY(
        "Geo",
        setOf(
            MapLayer.VISUAL_PLANES,
            MapLayer.VOXELS,
            MapLayer.CHANGE_DIFF,
            MapLayer.CAMERA_TRAJECTORY,
            MapLayer.WORLD_AXES,
        ),
    ),
    RF(
        "RF",
        setOf(
            MapLayer.VISUAL_PLANES,
            MapLayer.VOXELS,
            MapLayer.BLE_RADAR,
            MapLayer.RF_HEATMAP,
            MapLayer.MAGNETIC_FIELD,
            MapLayer.CAMERA_TRAJECTORY,
        ),
    ),
    PRESENCE(
        "Presence",
        setOf(
            MapLayer.VISUAL_PLANES,
            MapLayer.VOXELS,
            MapLayer.ACOUSTIC_WAVES,
            MapLayer.HUMAN_MODELS,
            MapLayer.BLE_RADAR,
            MapLayer.WORLD_AXES,
        ),
    ),
}

private data class LocalScannerState(
    val viewportMode: ViewportMode = ViewportMode.LIVE_AR,
    val userPinnedMode: Boolean = false,
    val enabledLayers: Set<MapLayer> = DEFAULT_LAYERS,
    val isScanningPaused: Boolean = false,
    val isHudHidden: Boolean = false,
    val showMiniMap: Boolean = true,
    val orbitCameraPreset: OrbitCameraPreset = OrbitCameraPreset.ISO,
    val isImportedArchiveLoaded: Boolean = false,
    val isSensorFusionMode: Boolean = false,
    val arTrackingQuality: TrackingQuality = TrackingQuality.LIMITED_INITIALIZING,
    val arTrackingGuidance: String? = null,
    val arSessionError: String? = null,
    val lastDepthSourceMode: DepthSourceMode? = null,
    val depthHealthy: Boolean = false,
    val showLayersStrip: Boolean = false,
    val showPermissionsDialog: Boolean = false,
    val showDiagnosticsSheet: Boolean = false,
    val showChangeLogDialog: Boolean = false,
    val showRfInspector: Boolean = false,
    val rfInspectorTab: Int = 0,
    val showAcousticInspector: Boolean = false,
    val showHumanInspector: Boolean = false,
    val showExportDialog: Boolean = false,
    val exportDialogTab: ExportDialogTab = ExportDialogTab.EXPORT,
    val exportOptions: ExportOptions = ExportOptions(),
    val exportRoomName: String = "",
    val recordSessionName: String = "",
    val isExportBusy: Boolean = false,
    val lastExportArtifact: ExportArtifact? = null,
    val savedExports: List<SavedFileEntry> = emptyList(),
    val savedRecordings: List<SensorLogSummary> = emptyList(),
    val storageHint: String = "",
    val orbitResetToken: Int = 0,
    val transientBanner: String? = null,
    val hasShownInitialPrompt: Boolean = false,
) {
    companion object {
        val DEFAULT_LAYERS = setOf(
            MapLayer.VISUAL_PLANES,
            MapLayer.VOXELS,
            MapLayer.CHANGE_DIFF,
            MapLayer.CAMERA_TRAJECTORY,
            MapLayer.WORLD_AXES,
            MapLayer.BLE_RADAR,
            MapLayer.ACOUSTIC_WAVES,
            MapLayer.HUMAN_MODELS,
        )
    }
}

private data class CoreScannerTuple(
    val local: LocalScannerState,
    val map: RoomMapSnapshot,
    val caps: DeviceCapabilities,
    val perms: PermissionSnapshot,
)

private data class SensorExportTuple(
    val rf: RfFusionState,
    val acoustic: AcousticSonarState,
    val human: HumanVisionState,
    val recording: RecordingStatus,
    val replay: ReplayPlaybackState,
)

data class ScannerUiState(
    val viewportMode: ViewportMode = ViewportMode.LIVE_AR,
    val enabledLayers: Set<MapLayer> = LocalScannerState.DEFAULT_LAYERS,
    val isScanningPaused: Boolean = false,
    val isHudHidden: Boolean = false,
    val showMiniMap: Boolean = true,
    val orbitCameraPreset: OrbitCameraPreset = OrbitCameraPreset.ISO,
    val isImportedArchiveLoaded: Boolean = false,
    val isSensorFusionMode: Boolean = false,
    val mapSnapshot: RoomMapSnapshot = RoomMapSnapshot(),
    val roomMetrics: RoomExportMetrics = RoomExportMetrics(),
    val rfState: RfFusionState = RfFusionState(),
    val acousticState: AcousticSonarState = AcousticSonarState(),
    val humanVisionState: HumanVisionState = HumanVisionState(),
    val recordingState: RecordingStatus = RecordingStatus(),
    val replayState: ReplayPlaybackState = ReplayPlaybackState(),
    val capabilities: DeviceCapabilities = DeviceCapabilities(),
    val permissions: PermissionSnapshot = PermissionSnapshot(),
    val sensorPills: List<SensorPillState> = emptyList(),
    val arTrackingQuality: TrackingQuality = TrackingQuality.LIMITED_INITIALIZING,
    val arTrackingGuidance: String? = null,
    val arSessionError: String? = null,
    val lastDepthSourceMode: DepthSourceMode? = null,
    val depthHealthy: Boolean = false,
    val replayMode: ReplayModeState = ReplayModeState.LIVE,
    val showLayersStrip: Boolean = false,
    val showPermissionsDialog: Boolean = false,
    val showDiagnosticsSheet: Boolean = false,
    val showChangeLogDialog: Boolean = false,
    val showRfInspector: Boolean = false,
    val rfInspectorTab: Int = 0,
    val showAcousticInspector: Boolean = false,
    val showHumanInspector: Boolean = false,
    val showExportDialog: Boolean = false,
    val exportDialogTab: ExportDialogTab = ExportDialogTab.EXPORT,
    val exportOptions: ExportOptions = ExportOptions(),
    val exportRoomName: String = "",
    val recordSessionName: String = "",
    val isExportBusy: Boolean = false,
    val lastExportArtifact: ExportArtifact? = null,
    val savedExports: List<SavedFileEntry> = emptyList(),
    val savedRecordings: List<SensorLogSummary> = emptyList(),
    val storageHint: String = "",
    val orbitResetToken: Int = 0,
    val transientBanner: String? = null,
)

@HiltViewModel
class ScannerViewModel @Inject constructor(
    private val mapEngine: RoomMapEngine,
    private val depthIntegrator: DepthVoxelIntegrator,
    private val rfCoordinator: RfFusionCoordinator,
    private val acousticCoordinator: AcousticSonarCoordinator,
    private val humanVisionCoordinator: HumanVisionCoordinator,
    private val recorder: BinarySensorRecorder,
    private val replayer: BinarySensorReplayer,
    private val exportStorage: RoomExportStorage,
    private val capabilityChecker: HardwareCapabilityChecker,
    private val permissionManager: PermissionManager,
    private val clock: MonotonicClock,
    @param:SpatialFusionDispatcher private val spatialDispatcher: CoroutineDispatcher,
) : ViewModel() {

    private val local = MutableStateFlow(LocalScannerState(storageHint = exportStorage.displayStorageHint()))
    private val frameIngestBusy = AtomicBoolean(false)
    private val depthIngestBusy = AtomicBoolean(false)
    private var planeSeedCounter = 0
    private var bannerJob: Job? = null
    private var replayJob: Job? = null
    private var replayRunToken: Long = 0L
    private var activeReplayPath: String? = null
    private var lastReplayPose: Pose3D = Pose3D.IDENTITY
    private var lastMetricsSnapshot: RoomMapSnapshot? = null
    private var cachedMetrics: RoomExportMetrics = RoomExportMetrics()

    // Kotlin `combine` typed overloads cap at 5 flows: 4 + 5 nested inside an outer 2-flow combine.
    val uiState: StateFlow<ScannerUiState> = combine(
        combine(
            local,
            mapEngine.snapshot,
            capabilityChecker.capabilities,
            permissionManager.snapshot,
        ) { loc, map, caps, perms -> CoreScannerTuple(loc, map, caps, perms) },
        combine(
            rfCoordinator.state,
            acousticCoordinator.state,
            humanVisionCoordinator.state,
            recorder.state,
            replayer.state,
        ) { rf, acoustic, human, rec, rep -> SensorExportTuple(rf, acoustic, human, rec, rep) },
    ) { core, sens ->
        val loc = core.local
        val map = core.map
        val metrics = if (map === lastMetricsSnapshot) {
            cachedMetrics
        } else {
            lastMetricsSnapshot = map
            RoomJsonExporter.computeMetrics(map).also { cachedMetrics = it }
        }
        val effectiveReplayMode = when {
            sens.recording.isRecording -> ReplayModeState.RECORDING
            sens.replay.isReplaying -> ReplayModeState.REPLAYING
            map.isDemoRoomLoaded -> ReplayModeState.DEMO_SYNTHETIC
            else -> ReplayModeState.LIVE
        }
        ScannerUiState(
            viewportMode = loc.viewportMode,
            enabledLayers = loc.enabledLayers,
            isScanningPaused = loc.isScanningPaused,
            isHudHidden = loc.isHudHidden,
            showMiniMap = loc.showMiniMap,
            orbitCameraPreset = loc.orbitCameraPreset,
            isImportedArchiveLoaded = loc.isImportedArchiveLoaded,
            isSensorFusionMode = loc.isSensorFusionMode,
            mapSnapshot = map,
            roomMetrics = metrics,
            rfState = sens.rf,
            acousticState = sens.acoustic,
            humanVisionState = sens.human,
            recordingState = sens.recording,
            replayState = sens.replay,
            capabilities = core.caps,
            permissions = core.perms,
            sensorPills = buildSensorPills(
                core.caps, core.perms, loc, effectiveReplayMode, map, sens.rf, sens.acoustic, sens.human,
            ),
            arTrackingQuality = loc.arTrackingQuality,
            arTrackingGuidance = loc.arTrackingGuidance,
            arSessionError = loc.arSessionError,
            lastDepthSourceMode = loc.lastDepthSourceMode,
            depthHealthy = loc.depthHealthy,
            replayMode = effectiveReplayMode,
            showLayersStrip = loc.showLayersStrip,
            showPermissionsDialog = loc.showPermissionsDialog,
            showDiagnosticsSheet = loc.showDiagnosticsSheet,
            showChangeLogDialog = loc.showChangeLogDialog,
            showRfInspector = loc.showRfInspector,
            rfInspectorTab = loc.rfInspectorTab,
            showAcousticInspector = loc.showAcousticInspector,
            showHumanInspector = loc.showHumanInspector,
            showExportDialog = loc.showExportDialog,
            exportDialogTab = loc.exportDialogTab,
            exportOptions = loc.exportOptions,
            exportRoomName = loc.exportRoomName,
            recordSessionName = loc.recordSessionName,
            isExportBusy = loc.isExportBusy,
            lastExportArtifact = loc.lastExportArtifact,
            savedExports = loc.savedExports,
            savedRecordings = loc.savedRecordings,
            storageHint = loc.storageHint,
            orbitResetToken = loc.orbitResetToken,
            transientBanner = loc.transientBanner,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = ScannerUiState(),
    )

    init {
        // Attach Phase 6 non-blocking recording tees (zero work when recorder is idle).
        rfCoordinator.setFrameTap { frame -> recorder.record(frame) }
        viewModelScope.launch {
            acousticCoordinator.frames.collect { frame ->
                if (!replayer.isReplayingNow) recorder.record(frame)
            }
        }
        refreshLibrary()

        // On ARCore-less devices with Camera + IMU, activate live Sensor-Fusion mapping instead of
        // forcing the static demo room. Only fall back to 3D Orbit demo on headless emulators.
        viewModelScope.launch {
            capabilityChecker.capabilities.collect { caps ->
                val arUnavailable = caps.arCoreInstallState == ArCoreInstallState.UNSUPPORTED_DEVICE ||
                    caps.arCoreInstallState == ArCoreInstallState.UNKNOWN_ERROR
                if (arUnavailable && caps.supportsSensorFusionFallback) {
                    val wasEnabled = local.value.isSensorFusionMode
                    rfCoordinator.setStandalonePdrEnabled(true)
                    if (!wasEnabled) {
                        humanVisionCoordinator.onFloorElevation(0f)
                        local.update {
                            it.copy(
                                isSensorFusionMode = true,
                                arTrackingQuality = TrackingQuality.PDR_FALLBACK,
                                arTrackingGuidance = null,
                            )
                        }
                        showBanner("Sensor-Fusion mode active (Camera2 + IMU-PDR + Sonar)")
                    }
                    return@collect
                }
                if (!arUnavailable && local.value.isSensorFusionMode) {
                    rfCoordinator.setStandalonePdrEnabled(false)
                    local.update { it.copy(isSensorFusionMode = false) }
                }
                val loc = local.value
                if (!loc.userPinnedMode &&
                    !replayer.isReplayingNow &&
                    !loc.isImportedArchiveLoaded &&
                    arUnavailable &&
                    !caps.supportsSensorFusionFallback &&
                    loc.viewportMode == ViewportMode.LIVE_AR
                ) {
                    local.update { it.copy(viewportMode = ViewportMode.ORBIT_3D) }
                    loadDemoRoomInternal(showMessage = false)
                    showBanner("ARCore & sensors unavailable — loaded 3D demo room")
                }
            }
        }

        // Route Phase 3 RF/geomagnetic/PDR spatial writes exclusively through @SpatialFusionDispatcher.
        viewModelScope.launch(spatialDispatcher) {
            rfCoordinator.spatialWrites.collect { write ->
                if (mapEngine.snapshot.value.isDemoRoomLoaded || local.value.isImportedArchiveLoaded) return@collect
                when (write) {
                    is RfSpatialWrite.Magnetic -> {
                        if (!local.value.isScanningPaused) {
                            mapEngine.grid.recordMagneticSample(write.positionGrid, write.fieldUt, write.timestampNanos)
                        }
                    }
                    is RfSpatialWrite.WifiRssi -> {
                        if (!local.value.isScanningPaused) {
                            mapEngine.grid.recordRfRssiSample(write.positionGrid, write.rssiDbm, write.timestampNanos)
                        }
                    }
                    is RfSpatialWrite.RfShadowAnomaly -> {
                        mapEngine.grid.recordDisturbanceVariance(
                            worldPoint = write.positionGrid,
                            variance = write.variance,
                            timestampNanos = write.timestampNanos,
                            sourceBit = VoxelSourceBits.RF_ANOMALY,
                        )
                        mapEngine.notifyGridSideChannelChanged(clock.epochMillis())
                    }
                    is RfSpatialWrite.RttDriftCorrection -> {
                        mapEngine.applyDriftCorrection(write.deltaGrid, clock.epochMillis())
                    }
                    is RfSpatialWrite.PdrFallbackPose -> {
                        if (!replayer.isReplayingNow && local.value.arTrackingQuality != TrackingQuality.TRACKING) {
                            acousticCoordinator.onPose(write.poseGrid)
                            val synthFloor = if (local.value.isSensorFusionMode) {
                                MonocularFlowDepthEstimator.buildSyntheticFloorPlane(write.poseGrid)
                            } else {
                                null
                            }
                            mapEngine.onPdrFallbackPose(
                                pdrGridPose = write.poseGrid,
                                epochMillis = clock.epochMillis(),
                                syntheticFloorPlane = synthFloor,
                            )
                        }
                    }
                }
            }
        }

        // Push coalesced RF/Wi-Fi/Mag visualization lists into RoomMapEngine (no voxel re-meshing).
        viewModelScope.launch(spatialDispatcher) {
            rfCoordinator.state.collect { rf ->
                if (!rf.hasLiveData || mapEngine.snapshot.value.isDemoRoomLoaded || local.value.isImportedArchiveLoaded) return@collect
                mapEngine.updateRfLayer(
                    rfNodes = rf.rfNodes,
                    wifiHeatmapCells = rf.wifiHeatmapCells,
                    magneticSamples = rf.magneticSamples,
                    selectedWifiBssid = rf.selectedWifiBssid,
                    epochMillis = clock.epochMillis(),
                )
            }
        }

        // Route Phase 4 FMCW acoustic echo & micro-Doppler writes exclusively through @SpatialFusionDispatcher.
        viewModelScope.launch(spatialDispatcher) {
            acousticCoordinator.spatialWrites.collect { write ->
                if (mapEngine.snapshot.value.isDemoRoomLoaded || local.value.isImportedArchiveLoaded) return@collect
                when (write) {
                    is AcousticSpatialWrite.EchoArcHit -> {
                        if (local.value.isScanningPaused) return@collect
                        val arcPoints = AcousticGeometry.echoArcPoints(
                            originGrid = write.originGrid,
                            forwardGrid = write.forwardGrid,
                            rightGrid = write.rightGrid,
                            upGrid = write.upGrid,
                            rangeMeters = write.rangeMeters,
                            azimuthRad = write.azimuthRad,
                        )
                        // Fill glass/dark/blank-wall gaps without thickening already-mapped visual-depth surfaces.
                        val grid = mapEngine.grid
                        val gapPoints = arcPoints.filter { (pt, _) ->
                            !grid.hasVisualDepthNear(pt, radiusVoxels = 1)
                        }
                        if (gapPoints.isNotEmpty()) {
                            grid.integrateBatch { scope ->
                                for ((pt, relWeight) in gapPoints) {
                                    scope.integrateHit(
                                        worldPoint = pt,
                                        timestampNanos = write.timestampNanos,
                                        sourceBit = VoxelSourceBits.ACOUSTIC_ECHO,
                                        weight = write.weight * relWeight,
                                    )
                                }
                            }
                            mapEngine.notifyGridSideChannelChanged(clock.epochMillis())
                        }
                    }
                    is AcousticSpatialWrite.DisturbanceSpike -> {
                        mapEngine.grid.recordDisturbanceVariance(
                            worldPoint = write.positionGrid,
                            variance = write.variance,
                            timestampNanos = write.timestampNanos,
                            sourceBit = VoxelSourceBits.ACOUSTIC_ECHO,
                        )
                        mapEngine.notifyGridSideChannelChanged(clock.epochMillis())
                    }
                }
            }
        }

        // Push coalesced acoustic marker list into RoomMapEngine (no voxel re-meshing).
        viewModelScope.launch(spatialDispatcher) {
            var lastMarkerCount = -1
            var lastPings = -1L
            acousticCoordinator.state.collect { ac ->
                if (mapEngine.snapshot.value.isDemoRoomLoaded || local.value.isImportedArchiveLoaded) return@collect
                if (!ac.hasLiveData && mapEngine.snapshot.value.acousticMarkers.isEmpty()) return@collect
                if (ac.markers.size == lastMarkerCount && ac.telemetry.pingsProcessed == lastPings) return@collect
                lastMarkerCount = ac.markers.size
                lastPings = ac.telemetry.pingsProcessed
                mapEngine.updateAcousticLayer(
                    markers = ac.markers,
                    pingsProcessed = ac.telemetry.pingsProcessed,
                    epochMillis = clock.epochMillis(),
                )
            }
        }

        // Push Phase 5 tracked humans (LOS poses + NLOS silhouettes) into RoomMapEngine (no voxel re-meshing).
        viewModelScope.launch(spatialDispatcher) {
            var lastHumans: List<HumanPresenceModel> = emptyList()
            humanVisionCoordinator.state.collect { hv ->
                if (mapEngine.snapshot.value.isDemoRoomLoaded ||
                    local.value.isImportedArchiveLoaded ||
                    replayer.isReplayingNow
                ) return@collect
                if (hv.humans == lastHumans) return@collect
                lastHumans = hv.humans
                if (recorder.isRecordingNow) {
                    recorder.record(SensorFrame.HumanDetections(clock.elapsedNanos(), hv.humans))
                }
                mapEngine.updateHumansLayer(
                    humansGrid = hv.humans,
                    epochMillis = clock.epochMillis(),
                )
            }
        }

        // Forward Phase 3/4 environmental cues into Phase 5 NLOS presence estimator.
        viewModelScope.launch {
            combine(rfCoordinator.state, acousticCoordinator.state) { rf, ac ->
                Triple(rf.rfNodes, rf.wifiHeatmapCells, ac.markers)
            }.distinctUntilChanged().collect { (rfNodes, wifiCells, markers) ->
                if (mapEngine.snapshot.value.isDemoRoomLoaded ||
                    local.value.isImportedArchiveLoaded ||
                    replayer.isReplayingNow
                ) return@collect
                humanVisionCoordinator.updateEnvironmentalCues(rfNodes, wifiCells, markers)
            }
        }
    }

    fun onScreenResumed(activity: Activity?) {
        permissionManager.refresh(activity)
        capabilityChecker.refreshArCoreAvailability()
        rfCoordinator.start(displayRotationDeg(activity))
        acousticCoordinator.onHostResumed()
        humanVisionCoordinator.onHostResumed()

        val loc = local.value
        val perms = permissionManager.snapshot.value
        val caps = capabilityChecker.capabilities.value
        if (!loc.hasShownInitialPrompt &&
            !perms.hasCamera &&
            (caps.arCoreInstallState != ArCoreInstallState.UNSUPPORTED_DEVICE || caps.supportsSensorFusionFallback)
        ) {
            local.update { it.copy(showPermissionsDialog = true, hasShownInitialPrompt = true) }
        }
    }

    fun onScreenPaused() {
        rfCoordinator.stop()
        acousticCoordinator.onHostPaused()
        humanVisionCoordinator.onHostPaused()
    }

    override fun onCleared() {
        replayJob?.cancel()
        replayer.stop()
        if (recorder.isRecordingNow) recorder.stopSession()
        rfCoordinator.setFrameTap(null)
        rfCoordinator.setReplayMode(false)
        rfCoordinator.stop()
        acousticCoordinator.onHostPaused()
        humanVisionCoordinator.onHostPaused()
        super.onCleared()
    }

    fun onPermissionsResult(requested: Collection<String>, activity: Activity?) {
        permissionManager.markRequested(requested, activity)
        rfCoordinator.refreshPermissionsAndRestart()
        acousticCoordinator.refreshPermissionsAndRestart()
        humanVisionCoordinator.recheckModelAssets()
    }

    fun openAppSettings(activity: Activity?) {
        if (activity != null) permissionManager.openAppSettings(activity)
    }

    fun requestArCoreInstall(activity: Activity?) {
        if (activity == null) return
        runCatching {
            val status = ArCoreApk.getInstance().requestInstall(activity, true)
            if (status == ArCoreApk.InstallStatus.INSTALLED) {
                capabilityChecker.refreshArCoreAvailability()
                local.update { it.copy(arSessionError = null) }
            }
        }.onFailure { err ->
            showBanner(err.message ?: "ARCore installation was cancelled")
        }
    }

    fun setViewportMode(mode: ViewportMode) {
        if (mode == ViewportMode.LIVE_AR && replayer.isReplayingNow) {
            stopReplay(showMessage = false)
        }
        local.update {
            it.copy(
                viewportMode = mode,
                userPinnedMode = true,
                depthHealthy = if (mode == ViewportMode.ORBIT_3D) false else it.depthHealthy,
            )
        }
    }

    fun nudgeSensorFusionStep() {
        if (!local.value.isSensorFusionMode) return
        rfCoordinator.nudgeStandaloneStep()
    }

    fun toggleScanningPaused() {
        val nextPaused = !local.value.isScanningPaused
        local.update { it.copy(isScanningPaused = nextPaused) }
        showBanner(if (nextPaused) "Spatial mapping paused" else "Spatial mapping resumed")
    }

    fun toggleLayer(layer: MapLayer) {
        if (layer.implementedInPhase > CURRENT_PHASE) {
            showBanner("${layer.shortLabel} overlay activates in Phase ${layer.implementedInPhase}")
            return
        }
        local.update { cur ->
            val next = if (layer in cur.enabledLayers) cur.enabledLayers - layer else cur.enabledLayers + layer
            cur.copy(enabledLayers = next)
        }
    }

    fun toggleLayersStrip() {
        local.update { it.copy(showLayersStrip = !it.showLayersStrip) }
    }

    fun setPermissionsDialogVisible(visible: Boolean) {
        local.update { it.copy(showPermissionsDialog = visible) }
    }

    fun setDiagnosticsSheetVisible(visible: Boolean) {
        local.update { it.copy(showDiagnosticsSheet = visible) }
    }

    fun setChangeLogDialogVisible(visible: Boolean) {
        local.update { it.copy(showChangeLogDialog = visible) }
    }

    fun setRfInspectorVisible(visible: Boolean, initialTab: Int? = null) {
        local.update {
            it.copy(
                showRfInspector = visible,
                rfInspectorTab = initialTab ?: it.rfInspectorTab,
            )
        }
    }

    fun setAcousticInspectorVisible(visible: Boolean) {
        local.update { it.copy(showAcousticInspector = visible) }
    }

    fun setHumanInspectorVisible(visible: Boolean) {
        local.update { it.copy(showHumanInspector = visible) }
    }

    fun onSensorPillClicked(modality: SensorModality) {
        when (modality) {
            SensorModality.BLE_RADAR -> setRfInspectorVisible(true, initialTab = 0)
            SensorModality.WIFI_RSSI,
            SensorModality.WIFI_RTT,
            -> setRfInspectorVisible(true, initialTab = 1)
            SensorModality.MAGNETOMETER,
            SensorModality.IMU_BAROMETER,
            SensorModality.UWB,
            -> setRfInspectorVisible(true, initialTab = 2)
            SensorModality.ACOUSTIC_SONAR -> setAcousticInspectorVisible(true)
            SensorModality.HUMAN_VISION -> setHumanInspectorVisible(true)
            SensorModality.ARCORE_SLAM,
            SensorModality.RAW_DEPTH,
            -> setDiagnosticsSheetVisible(true)
        }
    }

    fun toggleHudHidden() {
        local.update { it.copy(isHudHidden = !it.isHudHidden) }
    }

    fun toggleMiniMap() {
        local.update { it.copy(showMiniMap = !it.showMiniMap) }
    }

    fun applyLayerPreset(preset: LayerPreset) {
        local.update { it.copy(enabledLayers = preset.layers) }
        showBanner("Layer preset: ${preset.label}")
    }

    fun selectOrbitCameraPreset(preset: OrbitCameraPreset) {
        local.update {
            it.copy(
                orbitCameraPreset = preset,
                orbitResetToken = it.orbitResetToken + 1,
            )
        }
    }

    // ── Phase 6: Export, JSON Archive Reload, Binary Sensor Recording & Replay ──────────────

    fun openExportDialog(tab: ExportDialogTab = ExportDialogTab.EXPORT) {
        val now = clock.epochMillis()
        local.update { cur ->
            cur.copy(
                showExportDialog = true,
                exportDialogTab = tab,
                exportRoomName = cur.exportRoomName.ifBlank { exportStorage.defaultRoomName(now) },
                recordSessionName = cur.recordSessionName.ifBlank { exportStorage.defaultSessionName(now) },
            )
        }
        refreshLibrary()
    }

    fun setExportDialogVisible(visible: Boolean) {
        if (visible) openExportDialog() else local.update { it.copy(showExportDialog = false) }
    }

    fun selectExportDialogTab(tab: ExportDialogTab) {
        local.update { it.copy(exportDialogTab = tab) }
        if (tab != ExportDialogTab.EXPORT) refreshLibrary()
    }

    fun updateExportRoomName(name: String) {
        local.update { it.copy(exportRoomName = name.take(48)) }
    }

    fun updateRecordSessionName(name: String) {
        local.update { it.copy(recordSessionName = name.take(48)) }
    }

    fun updateExportOptions(transform: (ExportOptions) -> ExportOptions) {
        local.update { it.copy(exportOptions = transform(it.exportOptions)) }
    }

    fun refreshLibrary() {
        viewModelScope.launch {
            val exports = exportStorage.listExports()
            val recordings = exportStorage.listRecordings()
            local.update { it.copy(savedExports = exports, savedRecordings = recordings) }
        }
    }

    fun exportGltf(format: GltfFormat) {
        val loc = local.value
        if (loc.isExportBusy) return
        local.update { it.copy(isExportBusy = true) }
        val snap = mapEngine.snapshot.value
        val now = clock.epochMillis()
        val name = loc.exportRoomName.ifBlank { exportStorage.defaultRoomName(now) }
        viewModelScope.launch {
            val res = exportStorage.exportGltf(name, snap, format, loc.exportOptions, now)
            res.onSuccess { artifact ->
                local.update { it.copy(isExportBusy = false, lastExportArtifact = artifact) }
                refreshLibrary()
                showBanner(artifact.summary)
            }.onFailure { err ->
                local.update { it.copy(isExportBusy = false) }
                showBanner(err.message ?: "glTF export failed")
            }
        }
    }

    fun exportJson() {
        val loc = local.value
        if (loc.isExportBusy) return
        local.update { it.copy(isExportBusy = true) }
        val now = clock.epochMillis()
        val name = loc.exportRoomName.ifBlank { exportStorage.defaultRoomName(now) }
        viewModelScope.launch {
            val (snap, voxels, baseline) = withContext(spatialDispatcher) {
                val (v, b) = mapEngine.exportGridAndBaseline()
                Triple(mapEngine.snapshot.value, v, b)
            }
            val res = exportStorage.exportJson(name, snap, voxels, baseline, loc.exportOptions, now)
            res.onSuccess { artifact ->
                local.update { it.copy(isExportBusy = false, lastExportArtifact = artifact) }
                refreshLibrary()
                showBanner(artifact.summary)
            }.onFailure { err ->
                local.update { it.copy(isExportBusy = false) }
                showBanner(err.message ?: "JSON export failed")
            }
        }
    }

    fun importJsonFromFile(filePath: String) {
        if (local.value.isExportBusy) return
        local.update { it.copy(isExportBusy = true) }
        viewModelScope.launch {
            val res = exportStorage.readJsonArchiveFile(filePath)
            applyRestoredArchive(res)
        }
    }

    fun importJsonFromUri(uri: Uri) {
        if (local.value.isExportBusy) return
        local.update { it.copy(isExportBusy = true) }
        viewModelScope.launch {
            val res = exportStorage.readJsonArchiveUri(uri)
            applyRestoredArchive(res)
        }
    }

    private suspend fun applyRestoredArchive(result: Result<RestoredArchivePayload>) {
        result.onSuccess { payload ->
            if (replayer.isReplayingNow) stopReplay(showMessage = false)
            val arch = payload.archive
            rfCoordinator.reset()
            acousticCoordinator.reset()
            humanVisionCoordinator.reset()
            local.update {
                it.copy(
                    isExportBusy = false,
                    showExportDialog = false,
                    viewportMode = ViewportMode.ORBIT_3D,
                    userPinnedMode = true,
                    isImportedArchiveLoaded = true,
                    orbitResetToken = it.orbitResetToken + 1,
                )
            }
            withContext(spatialDispatcher) {
                mapEngine.restoreRoom(
                    voxelData = payload.voxelData,
                    baselineSnapshot = payload.baseline,
                    originAlignment = arch.originAlignment,
                    diffMode = arch.diffMode,
                    devicePoseGrid = arch.devicePoseGrid,
                    planes = arch.planes,
                    trajectoryGrid = arch.trajectoryGrid,
                    rfNodes = arch.rfNodes,
                    wifiHeatmapCells = arch.wifiHeatmapCells,
                    magneticSamples = arch.magneticSamples,
                    acousticMarkers = arch.acousticMarkers,
                    humansGrid = arch.humans,
                    changeLogNewestFirst = arch.changeLog,
                    nowNanos = clock.elapsedNanos(),
                    epochMillis = clock.epochMillis(),
                )
            }
            showBanner("Loaded archive \"${arch.roomName}\" (${payload.voxelData.size} vox)")
        }.onFailure { err ->
            local.update { it.copy(isExportBusy = false) }
            showBanner(err.message ?: "Failed to import JSON archive")
        }
    }

    fun toggleRecording() {
        if (recorder.isRecordingNow) stopRecording() else startRecording()
    }

    fun startRecording() {
        if (replayer.isReplayingNow) {
            showBanner("Stop active replay before recording")
            return
        }
        val now = clock.epochMillis()
        val name = local.value.recordSessionName.ifBlank { exportStorage.defaultSessionName(now) }
        recorder.startSession(name).onSuccess {
            local.update { it.copy(recordSessionName = name) }
            showBanner("Recording .rslg session \"$name\"")
        }.onFailure { err ->
            showBanner(err.message ?: "Could not start recording")
        }
    }

    fun stopRecording() {
        if (!recorder.isRecordingNow) return
        viewModelScope.launch {
            recorder.stopSessionAsync().onSuccess { path ->
                val file = java.io.File(path)
                val size = if (file.isFile) formatByteSize(file.length()) else ""
                local.update { it.copy(recordSessionName = exportStorage.defaultSessionName(clock.epochMillis())) }
                refreshLibrary()
                showBanner("Saved recording ${file.name} ($size)")
            }.onFailure { err ->
                showBanner(err.message ?: "Recording stop failed")
            }
        }
    }

    fun generateSampleRecording() {
        if (local.value.isExportBusy || recorder.isRecordingNow) return
        local.update { it.copy(isExportBusy = true) }
        viewModelScope.launch {
            exportStorage.generateSampleRecording(clock.epochMillis()).onSuccess { summary ->
                local.update { it.copy(isExportBusy = false) }
                refreshLibrary()
                showBanner("Created ${summary.fileName} (${summary.frameCount} frames)")
            }.onFailure { err ->
                local.update { it.copy(isExportBusy = false) }
                showBanner(err.message ?: "Sample generation failed")
            }
        }
    }

    fun importRecordingFromUri(uri: Uri) {
        if (local.value.isExportBusy) return
        local.update { it.copy(isExportBusy = true) }
        viewModelScope.launch {
            exportStorage.importRecordingUri(uri).onSuccess { entry ->
                local.update { it.copy(isExportBusy = false) }
                refreshLibrary()
                showBanner("Imported ${entry.name} (${formatByteSize(entry.sizeBytes)})")
            }.onFailure { err ->
                local.update { it.copy(isExportBusy = false) }
                showBanner(err.message ?: "Invalid .rslg recording")
            }
        }
    }

    fun startReplay(filePath: String, startFraction: Float = 0f) {
        if (recorder.isRecordingNow) {
            showBanner("Stop recording before starting replay")
            return
        }
        replayJob?.cancel()
        replayer.stop()
        activeReplayPath = filePath
        lastReplayPose = Pose3D.IDENTITY

        rfCoordinator.setReplayMode(true)
        rfCoordinator.reset()
        acousticCoordinator.setEnabled(false)
        acousticCoordinator.reset()
        humanVisionCoordinator.reset()

        local.update {
            it.copy(
                viewportMode = ViewportMode.ORBIT_3D,
                userPinnedMode = true,
                isImportedArchiveLoaded = false,
                showExportDialog = false,
                orbitResetToken = it.orbitResetToken + 1,
            )
        }

        val myToken = ++replayRunToken
        replayJob = viewModelScope.launch {
            try {
                withContext(spatialDispatcher) {
                    mapEngine.clear(clock.epochMillis())
                }
                var lastIdx = -1
                replayer.openSessionDetailed(filePath, fastForwardToFraction = startFraction)
                    .collect { packet ->
                        if (packet.frameIndex == 0 && lastIdx > 0) {
                            // Clean reset when looping back to frame 0
                            rfCoordinator.reset()
                            acousticCoordinator.reset()
                            withContext(spatialDispatcher) { mapEngine.clear(clock.epochMillis()) }
                        }
                        lastIdx = packet.frameIndex
                        dispatchReplayPacket(packet)
                    }
                rfCoordinator.flushSnapshot()
                showBanner("Replay finished — open Export & Replay to play again")
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                showBanner(t.message ?: "Replay failed")
            } finally {
                if (replayRunToken == myToken) {
                    rfCoordinator.setReplayMode(false)
                }
            }
        }
    }

    private suspend fun dispatchReplayPacket(packet: ReplayPacket) {
        val nowEpoch = clock.epochMillis()
        when (val frame = packet.frame) {
            is SensorFrame.VisualPose -> {
                lastReplayPose = frame.arCorePose
                rfCoordinator.onVisualPose(frame.arCorePose)
                acousticCoordinator.onPose(frame.arCorePose)
                withContext(spatialDispatcher) {
                    mapEngine.onVisualTrackingUpdate(frame.arCorePose, arCorePlanes = null, epochMillis = nowEpoch)
                }
            }
            is SensorFrame.PlaneBatch -> {
                frame.planes
                    .filter { it.category == PlaneCategory.FLOOR }
                    .minOfOrNull { it.centerPose.position.y }
                    ?.let(humanVisionCoordinator::onFloorElevation)
                withContext(spatialDispatcher) {
                    mapEngine.onVisualTrackingUpdate(lastReplayPose, frame.planes, nowEpoch)
                }
            }
            is SensorFrame.RawDepth -> {
                withContext(spatialDispatcher) {
                    val stats = depthIntegrator.integrate(frame, mapEngine.grid, personMask = null)
                    mapEngine.onDepthIntegrated(
                        pointsFused = stats.pointsFused,
                        integrationMs = stats.durationMs,
                        maskedPixels = stats.maskedPixels,
                        epochMillis = nowEpoch,
                    )
                }
            }
            is SensorFrame.AcousticEchoProfile -> acousticCoordinator.injectReplayProfile(frame)
            is SensorFrame.HumanDetections -> {
                withContext(spatialDispatcher) {
                    mapEngine.updateHumansLayer(frame.detections, nowEpoch)
                }
            }
            is SensorFrame.BleAdvertisement,
            is SensorFrame.WifiRssiBatch,
            is SensorFrame.WifiRttRange,
            is SensorFrame.Imu,
            is SensorFrame.Environment,
            -> rfCoordinator.injectReplayFrame(frame)
            is SensorFrame.UwbRange -> Unit
        }
    }

    fun stopReplay(showMessage: Boolean = true) {
        replayer.stop()
        replayJob?.cancel()
        replayJob = null
        rfCoordinator.setReplayMode(false)
        if (showMessage) showBanner("Replay stopped")
    }

    fun toggleReplayPaused() = replayer.togglePaused()

    fun cycleReplaySpeed() {
        val next = replayer.cycleSpeed()
        showBanner("Replay speed ${next}×")
    }

    fun toggleReplayLooping() {
        replayer.toggleLooping()
        showBanner(if (replayer.state.value.isLooping) "Replay loop enabled" else "Replay loop off")
    }

    fun restartReplay() {
        val path = activeReplayPath ?: replayer.state.value.filePath ?: return
        startReplay(path, startFraction = 0f)
    }

    fun seekReplayToFraction(fraction: Float) {
        val path = activeReplayPath ?: replayer.state.value.filePath ?: return
        startReplay(path, startFraction = fraction.coerceIn(0f, 1f))
    }

    fun copyFileToUri(sourcePath: String, destinationUri: Uri, displayName: String) {
        viewModelScope.launch {
            exportStorage.copyFileToUri(sourcePath, destinationUri).onSuccess { bytes ->
                showBanner("Saved $displayName (${formatByteSize(bytes)})")
            }.onFailure { err ->
                showBanner(err.message ?: "Save As failed")
            }
        }
    }

    fun buildShareIntent(path: String, mimeType: String, name: String): Result<Intent> =
        exportStorage.buildShareIntent(path, mimeType, "Share $name")

    fun deleteSavedFile(path: String) {
        if (replayer.isReplayingNow && replayer.state.value.filePath == path) {
            stopReplay(showMessage = false)
        }
        viewModelScope.launch {
            val ok = exportStorage.deleteFile(path)
            if (ok) {
                local.update { cur ->
                    cur.copy(
                        lastExportArtifact = cur.lastExportArtifact?.takeIf { it.entry.path != path },
                    )
                }
                refreshLibrary()
                showBanner("Deleted file")
            }
        }
    }

    fun toggleHumanVisionEnabled() {
        val next = !humanVisionCoordinator.state.value.config.enabled
        humanVisionCoordinator.updateConfig { it.copy(enabled = next) }
        showBanner(if (next) "Human pose & voxel masking enabled" else "Human pose masking paused")
    }

    fun updateHumanVisionConfig(transform: (HumanVisionConfig) -> HumanVisionConfig) {
        humanVisionCoordinator.updateConfig(transform)
    }

    fun recheckHumanModelAssets() {
        humanVisionCoordinator.recheckModelAssets()
        showBanner("Rescanning MediaPipe .task model bundles…")
    }

    fun resetHumanTracks() {
        humanVisionCoordinator.reset()
        viewModelScope.launch(spatialDispatcher) {
            mapEngine.updateHumansLayer(emptyList(), clock.epochMillis())
        }
        showBanner("Tracked human avatars cleared")
    }

    fun toggleSonarEnabled() {
        val next = !acousticCoordinator.state.value.isEnabledByUser
        acousticCoordinator.setEnabled(next)
        if (next) {
            local.update { it.copy(enabledLayers = it.enabledLayers + MapLayer.ACOUSTIC_WAVES) }
            showBanner("Acoustic sonar armed (near-ultrasound)")
        } else {
            showBanner("Acoustic sonar stopped")
        }
    }

    fun updateAcousticConfig(transform: (AcousticConfig) -> AcousticConfig) {
        acousticCoordinator.updateConfig(transform)
    }

    fun resetAcousticHistory() {
        acousticCoordinator.reset()
        viewModelScope.launch(spatialDispatcher) {
            mapEngine.updateAcousticLayer(emptyList(), 0L, clock.epochMillis())
        }
        showBanner("Acoustic echo markers & history cleared")
    }

    fun selectWifiBssid(bssid: String?) {
        rfCoordinator.selectWifiBssid(bssid)
    }

    fun triggerWifiScanNow() {
        rfCoordinator.triggerWifiScanNow()
        showBanner("Scanning Wi-Fi access points…")
    }

    fun resetRfHistory() {
        rfCoordinator.reset()
        showBanner("RF, Wi-Fi heatmap & magnetometer history cleared")
    }

    fun resetOrbitCamera() {
        local.update { it.copy(orbitResetToken = it.orbitResetToken + 1) }
    }

    fun continueInDemoMode() {
        if (replayer.isReplayingNow) stopReplay(showMessage = false)
        local.update {
            it.copy(
                showPermissionsDialog = false,
                viewportMode = ViewportMode.ORBIT_3D,
                userPinnedMode = true,
                isImportedArchiveLoaded = false,
            )
        }
        loadDemoRoomInternal(showMessage = true)
    }

    fun loadDemoRoom() {
        if (replayer.isReplayingNow) stopReplay(showMessage = false)
        local.update {
            it.copy(
                viewportMode = ViewportMode.ORBIT_3D,
                userPinnedMode = true,
                isImportedArchiveLoaded = false,
            )
        }
        loadDemoRoomInternal(showMessage = true)
    }

    private fun loadDemoRoomInternal(showMessage: Boolean) {
        viewModelScope.launch(spatialDispatcher) {
            mapEngine.loadDemoRoom(
                nowNanos = clock.elapsedNanos(),
                epochMillis = clock.epochMillis(),
            )
            if (showMessage) {
                showBanner("Loaded demo room (voxels, Live Diff, RF, Sonar & Humans)")
            }
        }
    }

    fun simulateDemoChange() {
        if (replayer.isReplayingNow) stopReplay(showMessage = false)
        local.update {
            it.copy(
                viewportMode = ViewportMode.ORBIT_3D,
                userPinnedMode = true,
                isImportedArchiveLoaded = false,
            )
        }
        viewModelScope.launch(spatialDispatcher) {
            val summary = mapEngine.simulateDemoChange(
                nowNanos = clock.elapsedNanos(),
                epochMillis = clock.epochMillis(),
            )
            showBanner(summary)
        }
    }

    fun setDiffMode(mode: DiffMode) {
        viewModelScope.launch(spatialDispatcher) {
            mapEngine.setDiffMode(mode, clock.epochMillis())
        }
    }

    fun setVoxelResolution(config: VoxelGridConfig) {
        viewModelScope.launch(spatialDispatcher) {
            val wasDemo = mapEngine.snapshot.value.isDemoRoomLoaded
            val nowEpoch = clock.epochMillis()
            mapEngine.setVoxelConfig(config, nowEpoch)
            if (wasDemo) {
                mapEngine.loadDemoRoom(clock.elapsedNanos(), nowEpoch)
            }
            showBanner("Voxel resolution set to ${config.label}")
        }
    }

    fun recenterOrigin() {
        viewModelScope.launch(spatialDispatcher) {
            mapEngine.recenterOrigin(clock.epochMillis())
            showBanner("Room origin aligned to current pose & floor")
        }
    }

    fun captureBaseline() {
        viewModelScope.launch(spatialDispatcher) {
            val base = mapEngine.captureBaseline(clock.epochMillis())
            showBanner("Baseline locked (${base.occupiedLogOdds.size} confirmed voxels)")
        }
    }

    fun clearBaseline() {
        viewModelScope.launch(spatialDispatcher) {
            mapEngine.clearBaseline(clock.epochMillis())
            showBanner("Baseline cleared — back to live scan")
        }
    }

    fun clearMap() {
        if (replayer.isReplayingNow) stopReplay(showMessage = false)
        rfCoordinator.reset()
        acousticCoordinator.reset()
        humanVisionCoordinator.reset()
        viewModelScope.launch(spatialDispatcher) {
            mapEngine.clear(clock.epochMillis())
            planeSeedCounter = 0
            local.update {
                it.copy(
                    isImportedArchiveLoaded = false,
                    depthHealthy = false,
                )
            }
            showBanner("Spatial map, RF, acoustic & human history cleared")
        }
    }

    /**
     * Non-blocking gate checked by `ArRoomViewport` before copying ARCore depth image planes so
     * no CPU copy occurs while the previous depth frame is still fusing on `@SpatialFusionDispatcher`.
     */
    fun canAcceptDepthFrame(): Boolean = !depthIngestBusy.get()

    /** Non-blocking gate checked by `ArRoomViewport` before calling `Frame.acquireCameraImage()`. */
    fun canAcceptCameraFrame(): Boolean = humanVisionCoordinator.canAcceptCameraFrame()

    fun onCameraFrameExtracted(frame: CapturedYuvFrame) {
        if (mapEngine.snapshot.value.isDemoRoomLoaded || replayer.isReplayingNow || local.value.isImportedArchiveLoaded) return
        humanVisionCoordinator.submitCameraFrame(frame)
    }

    /** Ingests a freshly extracted ARCore depth + confidence frame on `@SpatialFusionDispatcher`. */
    fun onDepthFrameExtracted(depthFrame: SensorFrame.RawDepth) {
        if (replayer.isReplayingNow) return
        if (recorder.isRecordingNow && !local.value.isScanningPaused) {
            recorder.record(depthFrame)
        }
        // Keep latest depth snapshot available to Pose3DLifter even if voxel integration is paused.
        humanVisionCoordinator.onLatestDepthFrame(
            DepthSampleGrid(
                timestampNanos = depthFrame.timestampNanos,
                width = depthFrame.width,
                height = depthFrame.height,
                depthMillimeters = depthFrame.depthMillimeters,
                confidence = depthFrame.confidence,
            ),
        )
        if (local.value.isScanningPaused) return
        if (!depthIngestBusy.compareAndSet(false, true)) return
        viewModelScope.launch(spatialDispatcher) {
            try {
                if (mapEngine.snapshot.value.isDemoRoomLoaded || local.value.isImportedArchiveLoaded) return@launch
                val personMask = humanVisionCoordinator.currentMaskForDepth(
                    depthTimestampNanos = depthFrame.timestampNanos,
                    currentSensorPoseGrid = depthFrame.arCorePose,
                )
                val stats = depthIntegrator.integrate(
                    frame = depthFrame,
                    grid = mapEngine.grid,
                    personMask = personMask,
                )
                mapEngine.onDepthIntegrated(
                    pointsFused = stats.pointsFused,
                    integrationMs = stats.durationMs,
                    maskedPixels = stats.maskedPixels,
                    epochMillis = clock.epochMillis(),
                )
                local.update { cur ->
                    if (cur.lastDepthSourceMode == stats.sourceMode && cur.depthHealthy) {
                        cur
                    } else {
                        cur.copy(lastDepthSourceMode = stats.sourceMode, depthHealthy = true)
                    }
                }
            } finally {
                depthIngestBusy.set(false)
            }
        }
    }

    /**
     * Called from the ARCore render-submission callback after copying lightweight immutable data.
     * Drops incoming updates if the spatial fusion worker is still processing the previous tick so
     * the render thread never stalls or accumulates stale pose queues.
     */
    fun onArFrameExtracted(
        arCorePose: Pose3D,
        arCorePlanes: List<DetectedPlane>?,
        trackingQuality: TrackingQuality,
        guidance: String?,
    ) {
        if (replayer.isReplayingNow) return
        if (recorder.isRecordingNow) {
            recorder.record(SensorFrame.VisualPose(arCorePose.timestampNanos, arCorePose))
            if (!arCorePlanes.isNullOrEmpty()) {
                recorder.record(SensorFrame.PlaneBatch(arCorePose.timestampNanos, arCorePlanes))
            }
        }
        rfCoordinator.onVisualPose(arCorePose)
        acousticCoordinator.onPose(arCorePose)
        if (!arCorePlanes.isNullOrEmpty()) {
            arCorePlanes
                .filter { it.category == PlaneCategory.FLOOR }
                .minOfOrNull { it.centerPose.position.y }
                ?.let(humanVisionCoordinator::onFloorElevation)
        }

        val wasImported = local.value.isImportedArchiveLoaded
        val clearImported = wasImported && trackingQuality == TrackingQuality.TRACKING
        local.update { cur ->
            val depthStillOk = cur.depthHealthy && trackingQuality == TrackingQuality.TRACKING
            if (cur.arTrackingQuality == trackingQuality &&
                cur.arTrackingGuidance == guidance &&
                cur.arSessionError == null &&
                cur.depthHealthy == depthStillOk &&
                !clearImported
            ) {
                cur
            } else {
                cur.copy(
                    arTrackingQuality = trackingQuality,
                    arTrackingGuidance = guidance,
                    arSessionError = null,
                    depthHealthy = depthStillOk,
                    isImportedArchiveLoaded = if (clearImported) false else cur.isImportedArchiveLoaded,
                )
            }
        }
        if (wasImported && !clearImported) return
        if (!frameIngestBusy.compareAndSet(false, true)) return
        viewModelScope.launch(spatialDispatcher) {
            try {
                if (clearImported) mapEngine.clear(clock.epochMillis())
                mapEngine.onVisualTrackingUpdate(
                    arCoreCameraPose = arCorePose,
                    arCorePlanes = arCorePlanes,
                    epochMillis = clock.epochMillis(),
                )

                // Graceful fallback on devices lacking ARCore Depth API: seed coarse voxels from planes (~1 Hz).
                val caps = capabilityChecker.capabilities.value
                val lacksDepthApi = caps.supportsRawDepth == false && caps.supportsAutomaticDepth == false
                if (lacksDepthApi &&
                    !local.value.isScanningPaused &&
                    trackingQuality == TrackingQuality.TRACKING &&
                    !arCorePlanes.isNullOrEmpty() &&
                    (++planeSeedCounter % 5 == 0)
                ) {
                    val seeded = depthIntegrator.seedPlanePriors(
                        planes = arCorePlanes,
                        grid = mapEngine.grid,
                        timestampNanos = arCorePose.timestampNanos,
                    )
                    if (seeded > 0L) {
                        mapEngine.onVisualTrackingUpdate(
                            arCoreCameraPose = arCorePose,
                            arCorePlanes = null,
                            epochMillis = clock.epochMillis(),
                        )
                    }
                }
            } finally {
                frameIngestBusy.set(false)
            }
        }
    }

    fun onDepthSupportDetected(rawDepthSupported: Boolean, automaticDepthSupported: Boolean) {
        capabilityChecker.updateDepthSupport(rawDepthSupported, automaticDepthSupported)
    }

    fun onTrackingFailureChanged(guidance: String?) {
        local.update { it.copy(arTrackingGuidance = guidance) }
    }

    fun onArSessionFailed(message: String) {
        local.update {
            it.copy(
                arSessionError = message,
                arTrackingQuality = TrackingQuality.LOST,
                depthHealthy = false,
            )
        }
    }

    fun showBanner(message: String) {
        bannerJob?.cancel()
        local.update { it.copy(transientBanner = message) }
        bannerJob = viewModelScope.launch {
            delay(3_000L)
            local.update { cur -> if (cur.transientBanner == message) cur.copy(transientBanner = null) else cur }
        }
    }

    @Suppress("DEPRECATION")
    private fun displayRotationDeg(activity: Activity?): Int {
        val rot = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            activity?.display?.rotation
        } else {
            activity?.windowManager?.defaultDisplay?.rotation
        }
        return when (rot) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    private fun buildSensorPills(
        caps: DeviceCapabilities,
        perms: PermissionSnapshot,
        loc: LocalScannerState,
        replayMode: ReplayModeState,
        map: RoomMapSnapshot,
        rf: RfFusionState,
        acoustic: AcousticSonarState,
        human: HumanVisionState,
    ): List<SensorPillState> {
        val isDemo = replayMode == ReplayModeState.DEMO_SYNTHETIC
        val isReplay = replayMode == ReplayModeState.REPLAYING
        if (isReplay) {
            return SensorModality.entries.map { modality ->
                val detail = when (modality) {
                    SensorModality.RAW_DEPTH -> "Replaying .rslg · ${map.stats.occupiedVoxels} vox (${map.stats.depthFramesIntegrated} frames)"
                    SensorModality.BLE_RADAR -> "Replaying .rslg · ${rf.bleDetectedCount} heard · ${rf.rfNodes.size} localized"
                    SensorModality.ACOUSTIC_SONAR -> "Replaying .rslg · ${acoustic.telemetry.pingsProcessed} profiles · ${map.acousticMarkers.size} markers"
                    SensorModality.HUMAN_VISION -> "Replaying .rslg · ${map.humans.size} generic avatar(s)"
                    else -> "Offline .rslg sensor replay stream active"
                }
                SensorPillState(modality, SensorAvailability.REPLAY_MODE, SensorHealth.Active, detail)
            }
        }
        return SensorModality.entries.map { modality ->
            when (modality) {
                SensorModality.ARCORE_SLAM -> when {
                    isDemo -> SensorPillState(
                        modality, SensorAvailability.REPLAY_MODE, SensorHealth.Active,
                        "Synthetic 3D room replay active",
                    )
                    loc.isSensorFusionMode -> when {
                        !perms.hasCamera -> SensorPillState(
                            modality, SensorAvailability.MISSING_PERMISSION, SensorHealth.Idle,
                            "Grant Camera permission to start Sensor-Fusion scan",
                        )
                        loc.viewportMode == ViewportMode.ORBIT_3D -> SensorPillState(
                            modality, SensorAvailability.AVAILABLE, SensorHealth.Idle,
                            "Sensor-Fusion paused while inspecting 3D Orbit view",
                        )
                        rf.environment.pdrActive -> SensorPillState(
                            modality, SensorAvailability.AVAILABLE, SensorHealth.Active,
                            "Sensor-Fusion 6-DoF · IMU-PDR (${rf.environment.pdrStepCount} steps)",
                        )
                        else -> SensorPillState(
                            modality, SensorAvailability.AVAILABLE, SensorHealth.Starting,
                            "Initializing Sensor-Fusion (IMU + Rotation Vector)…",
                        )
                    }
                    !caps.hasCamera || caps.arCoreInstallState == ArCoreInstallState.UNSUPPORTED_DEVICE -> SensorPillState(
                        modality, SensorAvailability.UNSUPPORTED_HARDWARE, SensorHealth.Unavailable,
                        "ARCore is not supported on this device",
                    )
                    caps.arCoreInstallState == ArCoreInstallState.SUPPORTED_NEEDS_INSTALL_OR_UPDATE -> SensorPillState(
                        modality, SensorAvailability.ARCORE_UPDATE_REQUIRED, SensorHealth.Degraded("Update ARCore"),
                        "Install or update Google Play Services for AR",
                    )
                    !perms.hasCamera -> SensorPillState(
                        modality, SensorAvailability.MISSING_PERMISSION, SensorHealth.Idle,
                        "Grant Camera permission to start SLAM",
                    )
                    loc.arSessionError != null -> SensorPillState(
                        modality, SensorAvailability.AVAILABLE, SensorHealth.Error(loc.arSessionError),
                        loc.arSessionError,
                    )
                    loc.viewportMode == ViewportMode.ORBIT_3D -> SensorPillState(
                        modality, SensorAvailability.AVAILABLE, SensorHealth.Idle,
                        "Paused while inspecting 3D Orbit view",
                    )
                    loc.arTrackingQuality == TrackingQuality.TRACKING -> SensorPillState(
                        modality, SensorAvailability.AVAILABLE, SensorHealth.Active,
                        "6-DoF tracking locked (Y-up metric)",
                    )
                    rf.environment.pdrActive -> SensorPillState(
                        modality, SensorAvailability.AVAILABLE, SensorHealth.Degraded("IMU-PDR fallback"),
                        "Bridging tracking drop via IMU + barometer (${rf.environment.pdrStepCount} steps)",
                    )
                    else -> SensorPillState(
                        modality, SensorAvailability.AVAILABLE, SensorHealth.Starting,
                        loc.arTrackingGuidance ?: "Initializing visual-inertial SLAM…",
                    )
                }

                SensorModality.RAW_DEPTH -> when {
                    isDemo -> SensorPillState(
                        modality, SensorAvailability.REPLAY_MODE, SensorHealth.Active,
                        "Synthetic voxel depth · ${map.stats.occupiedVoxels} voxels (${map.stats.activeTriangles} tris)",
                    )
                    loc.isSensorFusionMode -> when {
                        !perms.hasCamera -> SensorPillState(
                            modality, SensorAvailability.MISSING_PERMISSION, SensorHealth.Idle,
                            "Grant Camera permission for Parallax MVS depth",
                        )
                        loc.isScanningPaused -> SensorPillState(
                            modality, SensorAvailability.AVAILABLE, SensorHealth.Idle,
                            "Parallax MVS paused (${map.stats.depthFramesIntegrated} frames integrated)",
                        )
                        loc.viewportMode == ViewportMode.ORBIT_3D -> SensorPillState(
                            modality, SensorAvailability.AVAILABLE, SensorHealth.Idle,
                            "${map.stats.depthFramesIntegrated} MVS frames fused · inspecting 3D view",
                        )
                        loc.depthHealthy -> {
                            val ms = String.format(Locale.US, "%.1f", map.stats.lastDepthIntegrationMs)
                            SensorPillState(
                                modality, SensorAvailability.AVAILABLE, SensorHealth.Active,
                                "Parallax MVS fusing · ${map.stats.depthFramesIntegrated} frames (${ms} ms/frame)",
                            )
                        }
                        else -> SensorPillState(
                            modality, SensorAvailability.AVAILABLE, SensorHealth.Starting,
                            "Walk or tap +Step to build parallax baseline…",
                        )
                    }
                    !caps.hasCamera || caps.arCoreInstallState == ArCoreInstallState.UNSUPPORTED_DEVICE -> SensorPillState(
                        modality, SensorAvailability.UNSUPPORTED_HARDWARE, SensorHealth.Unavailable,
                        "Requires ARCore Depth API",
                    )
                    caps.supportsRawDepth == false && caps.supportsAutomaticDepth == false -> SensorPillState(
                        modality, SensorAvailability.UNSUPPORTED_HARDWARE, SensorHealth.Degraded("Plane fallback"),
                        "Depth API unsupported — seeding coarse voxels from tracked planes",
                    )
                    !perms.hasCamera -> SensorPillState(
                        modality, SensorAvailability.MISSING_PERMISSION, SensorHealth.Idle,
                        "Grant Camera permission for Depth API",
                    )
                    loc.isScanningPaused -> SensorPillState(
                        modality, SensorAvailability.AVAILABLE, SensorHealth.Idle,
                        "Voxel fusion paused (${map.stats.depthFramesIntegrated} frames integrated)",
                    )
                    loc.viewportMode == ViewportMode.ORBIT_3D -> SensorPillState(
                        modality, SensorAvailability.AVAILABLE, SensorHealth.Idle,
                        "${map.stats.depthFramesIntegrated} depth frames fused · inspecting 3D view",
                    )
                    loc.depthHealthy -> {
                        val modeLabel = loc.lastDepthSourceMode?.shortLabel ?: "Depth"
                        val ms = String.format(Locale.US, "%.1f", map.stats.lastDepthIntegrationMs)
                        SensorPillState(
                            modality, SensorAvailability.AVAILABLE, SensorHealth.Active,
                            "$modeLabel fusing · ${map.stats.depthFramesIntegrated} frames (${ms} ms/frame)",
                        )
                    }
                    caps.supportsRawDepth == true || caps.supportsAutomaticDepth == true -> SensorPillState(
                        modality, SensorAvailability.AVAILABLE, SensorHealth.Starting,
                        "Waiting for first ARCore depth frame…",
                    )
                    else -> SensorPillState(
                        modality, SensorAvailability.AVAILABLE, SensorHealth.Starting,
                        "Probing Depth API once AR session opens…",
                    )
                }

                SensorModality.BLE_RADAR -> when {
                    isDemo -> SensorPillState(
                        modality, SensorAvailability.REPLAY_MODE, SensorHealth.Active,
                        "Synthetic BLE/RTT radar · ${map.rfNodes.size} nodes (${map.rfNodes.count { it.isConverged }} locked)",
                    )
                    !caps.hasBluetoothLe -> SensorPillState(
                        modality, SensorAvailability.UNSUPPORTED_HARDWARE, SensorHealth.Unavailable,
                        "No BLE radio on this device",
                    )
                    !perms.isGranted(PermissionGroup.BLUETOOTH) || !perms.isGranted(PermissionGroup.LOCATION_WIFI) ->
                        SensorPillState(
                            modality, SensorAvailability.MISSING_PERMISSION, SensorHealth.Idle,
                            "Grant Bluetooth + Location permissions for BLE radar",
                        )
                    else -> {
                        val locked = rf.rfNodes.count { it.isConverged }
                        val detail = when (val h = rf.bleHealth) {
                            is SensorHealth.Active -> if (rf.rfNodes.isNotEmpty()) {
                                "LOW_LATENCY · ${rf.bleDetectedCount} heard · $locked locked · ${rf.environment.bleOutliersRejected} fades dropped"
                            } else {
                                "LOW_LATENCY · ${rf.bleDetectedCount} heard · move with SLAM to trilaterate"
                            }
                            is SensorHealth.Degraded -> h.reason
                            is SensorHealth.Error -> h.message
                            else -> "BLE scanner idle"
                        }
                        SensorPillState(modality, SensorAvailability.AVAILABLE, rf.bleHealth, detail)
                    }
                }

                SensorModality.WIFI_RSSI -> when {
                    isDemo -> SensorPillState(
                        modality, SensorAvailability.REPLAY_MODE, SensorHealth.Active,
                        "Synthetic 3D RSSI heatmap · ${map.wifiHeatmapCells.size} cells",
                    )
                    !caps.hasWifi -> SensorPillState(
                        modality, SensorAvailability.UNSUPPORTED_HARDWARE, SensorHealth.Unavailable,
                        "No Wi-Fi hardware",
                    )
                    !perms.isGranted(PermissionGroup.LOCATION_WIFI) -> SensorPillState(
                        modality, SensorAvailability.MISSING_PERMISSION, SensorHealth.Idle,
                        "Grant Location / Nearby Wi-Fi for RSSI heatmap",
                    )
                    else -> {
                        val detail = when (val h = rf.wifiHealth) {
                            is SensorHealth.Active ->
                                "${rf.availableAps.size} APs · ${rf.wifiHeatmapCells.size} cells · ${rf.environment.wifiShadowAnomalies} shadow alerts"
                            is SensorHealth.Degraded -> h.reason
                            is SensorHealth.Error -> h.message
                            else -> "Wi-Fi scanner idle"
                        }
                        SensorPillState(modality, SensorAvailability.AVAILABLE, rf.wifiHealth, detail)
                    }
                }

                SensorModality.WIFI_RTT -> when {
                    isDemo -> SensorPillState(
                        modality, SensorAvailability.REPLAY_MODE, SensorHealth.Active,
                        "Synthetic 802.11mc AP anchor locked (±0.28 m)",
                    )
                    !caps.hasWifiRtt -> SensorPillState(
                        modality, SensorAvailability.UNSUPPORTED_HARDWARE, SensorHealth.Unavailable,
                        "802.11mc RTT unsupported (optional)",
                    )
                    !perms.isGranted(PermissionGroup.LOCATION_WIFI) -> SensorPillState(
                        modality, SensorAvailability.MISSING_PERMISSION, SensorHealth.Idle,
                        "Grant Nearby Wi-Fi + Location for 802.11mc RTT",
                    )
                    else -> {
                        val rttAps = rf.availableAps.count { it.isRttResponder }
                        val detail = when (val h = rf.rttHealth) {
                            is SensorHealth.Active ->
                                "$rttAps responder(s) · ${rf.environment.rttDriftCorrectionsApplied} drift clamps"
                            is SensorHealth.Degraded -> h.reason
                            else -> if (rttAps == 0) "No 802.11mc APs in range" else "$rttAps responder(s) ready"
                        }
                        SensorPillState(modality, SensorAvailability.AVAILABLE, rf.rttHealth, detail)
                    }
                }

                SensorModality.MAGNETOMETER -> when {
                    isDemo -> SensorPillState(
                        modality, SensorAvailability.REPLAY_MODE, SensorHealth.Active,
                        "Synthetic 3-axis field · ${map.magneticSamples.size} vectors (${map.magneticSamples.count { it.isAnomaly }} anomalies)",
                    )
                    !caps.hasMagnetometer -> SensorPillState(
                        modality, SensorAvailability.UNSUPPORTED_HARDWARE, SensorHealth.Unavailable,
                        "No magnetometer sensor",
                    )
                    else -> {
                        val magText = if (rf.environment.magneticMagnitudeUt > 0f) {
                            String.format(Locale.US, "%.1f µT", rf.environment.magneticMagnitudeUt)
                        } else {
                            "waiting"
                        }
                        val detail = when (val h = rf.magHealth) {
                            is SensorHealth.Active -> "$magText · ${rf.magneticSamples.size} mapped vectors"
                            is SensorHealth.Degraded -> h.reason
                            else -> "20 Hz 3-axis magnetometer starting…"
                        }
                        SensorPillState(modality, SensorAvailability.AVAILABLE, rf.magHealth, detail)
                    }
                }

                SensorModality.IMU_BAROMETER -> {
                    val imuOk = caps.hasAccelerometer && caps.hasGyroscope
                    when {
                        isDemo -> SensorPillState(
                            modality, SensorAvailability.REPLAY_MODE, SensorHealth.Active,
                            "PDR standby · barometer elevation stabilization ready",
                        )
                        !imuOk && !caps.hasBarometer -> SensorPillState(
                            modality, SensorAvailability.UNSUPPORTED_HARDWARE, SensorHealth.Unavailable,
                            "No accelerometer, gyro, or barometer",
                        )
                        else -> {
                            val baroText = rf.environment.pressureHpa?.let {
                                String.format(Locale.US, " · %.1f hPa", it)
                            } ?: ""
                            val luxText = rf.environment.illuminanceLux?.let {
                                String.format(Locale.US, " · %.0f lux", it)
                            } ?: ""
                            val mode = if (rf.environment.pdrActive) "PDR ACTIVE" else "PDR standby"
                            SensorPillState(
                                modality = modality,
                                availability = SensorAvailability.AVAILABLE,
                                health = rf.imuHealth,
                                detail = "50 Hz $mode (${rf.environment.pdrStepCount} steps)$baroText$luxText",
                            )
                        }
                    }
                }

                SensorModality.UWB -> when {
                    !caps.hasUwb -> SensorPillState(
                        modality, SensorAvailability.UNSUPPORTED_HARDWARE, SensorHealth.Unavailable,
                        "No UWB chip (optional)",
                    )
                    !perms.isGranted(PermissionGroup.UWB) -> SensorPillState(
                        modality, SensorAvailability.MISSING_PERMISSION, SensorHealth.Idle,
                        "Grant UWB permission to probe optional passive fallback",
                    )
                    else -> SensorPillState(
                        modality,
                        SensorAvailability.AVAILABLE,
                        rf.uwbHealth,
                        rf.environment.uwbStatus.statusDetail,
                    )
                }

                SensorModality.ACOUSTIC_SONAR -> when {
                    isDemo && !acoustic.isEmitting -> SensorPillState(
                        modality, SensorAvailability.REPLAY_MODE, SensorHealth.Active,
                        "Synthetic FMCW sonar · ${map.acousticMarkers.size} echo markers (glass & doorway)",
                    )
                    !caps.hasMicrophone -> SensorPillState(
                        modality, SensorAvailability.UNSUPPORTED_HARDWARE, SensorHealth.Unavailable,
                        "No microphone on this device",
                    )
                    !perms.isGranted(PermissionGroup.AUDIO) -> SensorPillState(
                        modality, SensorAvailability.MISSING_PERMISSION, SensorHealth.Idle,
                        "Grant Microphone permission for FMCW acoustic sonar",
                    )
                    else -> {
                        val tel = acoustic.telemetry
                        val detail = when (val h = acoustic.health) {
                            is SensorHealth.Active -> {
                                val peakStr = tel.strongestRangeMeters?.let {
                                    String.format(Locale.US, " · %.2fm (%.0fdB)", it, tel.strongestSnrDb)
                                } ?: ""
                                "${acoustic.config.bandPreset.shortLabel} · ${tel.pingsProcessed} pings$peakStr · var ${
                                    String.format(Locale.US, "%.2f", tel.dopplerVariance)
                                }"
                            }
                            is SensorHealth.Starting -> "Opening ${tel.backend.label} at ${tel.sampleRateHz} Hz…"
                            is SensorHealth.Degraded -> h.reason
                            is SensorHealth.Error -> h.message
                            else -> if (tel.headphonesConnected) {
                                "Standby · headphones connected (muted for safety)"
                            } else {
                                "Standby (silent) · open Sonar inspector to emit ${acoustic.config.bandPreset.shortLabel}"
                            }
                        }
                        SensorPillState(modality, SensorAvailability.AVAILABLE, acoustic.health, detail)
                    }
                }

                SensorModality.HUMAN_VISION -> when {
                    isDemo -> {
                        val los = map.humans.count { it.kind == com.roomsense.core.spatial.HumanPresenceKind.LINE_OF_SIGHT_POSE }
                        val nlos = map.humans.size - los
                        SensorPillState(
                            modality, SensorAvailability.REPLAY_MODE, SensorHealth.Active,
                            "Synthetic avatars · $los LOS (33-pt) · $nlos NLOS doorway",
                        )
                    }
                    !caps.hasCamera -> SensorPillState(
                        modality, SensorAvailability.UNSUPPORTED_HARDWARE, SensorHealth.Unavailable,
                        "No camera on this device",
                    )
                    !perms.hasCamera -> SensorPillState(
                        modality, SensorAvailability.MISSING_PERMISSION, SensorHealth.Idle,
                        "Grant Camera permission for MediaPipe pose masking",
                    )
                    !human.config.enabled -> SensorPillState(
                        modality, SensorAvailability.AVAILABLE, SensorHealth.Idle,
                        "Disabled · tap Humans / ppl to enable masking",
                    )
                    human.telemetry.modelStatus == ModelAssetStatus.MISSING_MODEL -> SensorPillState(
                        modality, SensorAvailability.AVAILABLE,
                        SensorHealth.Degraded("Missing .task"),
                        "Add ${human.telemetry.modelFileName} (NLOS RF/Sonar still active)",
                    )
                    human.telemetry.modelStatus == ModelAssetStatus.LOAD_ERROR -> SensorPillState(
                        modality, SensorAvailability.AVAILABLE,
                        SensorHealth.Error(human.telemetry.detailMessage),
                        human.telemetry.detailMessage,
                    )
                    human.health is SensorHealth.Active -> {
                        val tel = human.telemetry
                        val msStr = if (tel.lastInferenceMs > 0f) {
                            String.format(Locale.US, " · %.0fms", tel.lastInferenceMs)
                        } else ""
                        SensorPillState(
                            modality, SensorAvailability.AVAILABLE, SensorHealth.Active,
                            "${tel.losTrackCount} LOS / ${tel.nlosTrackCount} NLOS · ${map.stats.maskedDepthPixelsTotal} px masked$msStr (${tel.activeDelegateLabel})",
                        )
                    }
                    else -> SensorPillState(
                        modality, SensorAvailability.AVAILABLE, human.health,
                        human.telemetry.detailMessage,
                    )
                }
            }
        }
    }

    companion object {
        const val CURRENT_PHASE = 6
    }
}
