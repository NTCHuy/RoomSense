package com.roomsense.sensor.visionhuman

import android.content.Context
import com.roomsense.core.common.MonotonicClock
import com.roomsense.core.common.VisionInferenceExecutor
import com.roomsense.core.sensors.HardwareCapabilityChecker
import com.roomsense.core.sensors.PersonMask
import com.roomsense.core.sensors.SensorFrame
import com.roomsense.core.sensors.SensorHealth
import com.roomsense.core.sensors.SensorModality
import com.roomsense.core.sensors.SensorModule
import com.roomsense.core.spatial.AcousticEchoMarker
import com.roomsense.core.spatial.HumanPresenceModel
import com.roomsense.core.spatial.Pose3D
import com.roomsense.core.spatial.RfNodeModel
import com.roomsense.core.spatial.WifiHeatmapCell
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Central Phase 5 coordinator executing MediaPipe 3D pose inference, segmentation-mask generation,
 * 2D+3D lifting, multi-person tracking, and RF/acoustic NLOS presence fusion exclusively on the
 * single-threaded `@VisionInferenceExecutor`.
 *
 * Never mutates `SparseVoxelGrid` directly: exposes a lock-free O(1) [currentMaskForDepth] lookup
 * consumed by `DepthVoxelIntegrator` and immutable [state] / [frames] streams.
 */
@Singleton
class HumanVisionCoordinator @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val clock: MonotonicClock,
    private val capabilityChecker: HardwareCapabilityChecker,
    @param:VisionInferenceExecutor private val executor: ExecutorService,
) : SensorModule {

    override val modality: SensorModality = SensorModality.HUMAN_VISION

    private val detector = MediaPipePoseDetector(context)
    private val tracker = HumanTrackManager()
    private val nlosEstimator = NlosHumanPresenceEstimator()

    private val isHostActive = AtomicBoolean(false)
    private val isModelReady = AtomicBoolean(false)
    private val isProcessingFrame = AtomicBoolean(false)
    private val configRef = AtomicReference(HumanVisionConfig())
    private val latestDepthRef = AtomicReference<DepthSampleGrid?>(null)
    private val floorYRef = AtomicReference<Float?>(null)
    private val latestMaskRef = AtomicReference<PersonMaskGrid?>(null)
    private val pendingFrameRef = AtomicReference<CapturedYuvFrame?>(null)
    private val pendingCuesRef = AtomicReference<EnvironmentalCueBatch?>(null)
    private val reloadRequested = AtomicBoolean(false)
    private val resumeProbeNeeded = AtomicBoolean(false)
    private val resetRequested = AtomicBoolean(false)
    private val stateDirty = AtomicBoolean(false)
    private val droppedFrames = AtomicLong(0L)

    private class EnvironmentalCueBatch(
        val rfNodes: List<RfNodeModel>,
        val wifiCells: List<WifiHeatmapCell>,
        val acousticMarkers: List<AcousticEchoMarker>,
    )

    // Mutated strictly inside @VisionInferenceExecutor
    private var framesProcessed = 0L
    private var latestLosHumans: List<HumanPresenceModel> = emptyList()
    private var latestNlosHumans: List<HumanPresenceModel> = emptyList()
    private var latestPreviewPoses: List<List<NormalizedJoint>> = emptyList()
    private var latestRfNodes: List<RfNodeModel> = emptyList()
    private var latestWifiCells: List<WifiHeatmapCell> = emptyList()
    private var latestAcousticMarkers: List<AcousticEchoMarker> = emptyList()
    private var lastInitReport: PoseInitReport = PoseInitReport(
        isReady = false,
        status = ModelAssetStatus.UNCHECKED,
        activeDelegateLabel = "CPU",
        modelFileName = PoseModelVariant.LITE.assetFileName,
        detailMessage = "Waiting for camera start",
    )

    private val _health = MutableStateFlow<SensorHealth>(SensorHealth.Idle)
    override val health: StateFlow<SensorHealth> = _health.asStateFlow()

    private val _state = MutableStateFlow(
        HumanVisionState(
            telemetry = HumanVisionTelemetry(storageHintPath = detector.storageHintPath()),
        ),
    )
    val state: StateFlow<HumanVisionState> = _state.asStateFlow()

    private val _frames = MutableSharedFlow<SensorFrame.HumanDetections>(
        replay = 0,
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val frames: SharedFlow<SensorFrame.HumanDetections> = _frames.asSharedFlow()

    /**
     * Non-blocking gate checked by `ArRoomViewport` before calling `Frame.acquireCameraImage()`.
     * Returns `false` while paused, disabled, busy, or when the `.task` model is missing so zero
     * unnecessary CPU image copies run on the AR callback thread.
     */
    fun canAcceptCameraFrame(): Boolean =
        isHostActive.get() &&
            configRef.get().enabled &&
            isModelReady.get() &&
            !isProcessingFrame.get() &&
            pendingFrameRef.get() == null

    /**
     * Returns the latest [PersonMask] for `DepthVoxelIntegrator` if it is enabled, contains at
     * least one human pixel, and is fresh/pose-aligned with the incoming depth frame.
     */
    fun currentMaskForDepth(depthTimestampNanos: Long, currentSensorPoseGrid: Pose3D): PersonMask? {
        val cfg = configRef.get()
        if (!cfg.enabled) return null
        val mask = latestMaskRef.get() ?: return null
        val maxAgeNs = cfg.maxMaskAgeMs.coerceIn(100L, 1_500L) * 1_000_000L
        return if (mask.isFreshFor(depthTimestampNanos, currentSensorPoseGrid, maxAgeNs)) mask else null
    }

    fun onHostResumed() = start()

    fun onHostPaused() = stop()

    override fun start() {
        isHostActive.set(true)
        if (!capabilityChecker.capabilities.value.hasCamera) {
            isModelReady.set(false)
            publishState(clock.elapsedNanos())
            return
        }
        resumeProbeNeeded.set(true)
        stateDirty.set(true)
        scheduleDrain()
    }

    override fun stop() {
        isHostActive.set(false)
        isModelReady.set(false)
        pendingFrameRef.set(null)
        latestMaskRef.set(null)
        stateDirty.set(true)
        scheduleDrain()
    }

    fun onLatestDepthFrame(depth: DepthSampleGrid) {
        latestDepthRef.set(depth)
    }

    fun onFloorElevation(floorYGrid: Float?) {
        floorYRef.set(floorYGrid)
    }

    fun submitCameraFrame(frame: CapturedYuvFrame) {
        if (!isHostActive.get() || !configRef.get().enabled || !isModelReady.get()) return
        val displaced = pendingFrameRef.getAndSet(frame)
        if (displaced != null) droppedFrames.incrementAndGet()
        scheduleDrain()
    }

    /**
     * Feeds latest Phase 3/4 environmental cues so NLOS silhouettes update continuously even when
     * no MediaPipe `.task` bundle is present or the camera is paused in 3D Orbit view.
     */
    fun updateEnvironmentalCues(
        rfNodes: List<RfNodeModel>,
        wifiCells: List<WifiHeatmapCell>,
        acousticMarkers: List<AcousticEchoMarker>,
    ) {
        pendingCuesRef.set(EnvironmentalCueBatch(rfNodes, wifiCells, acousticMarkers))
        scheduleDrain()
    }

    fun updateConfig(transform: (HumanVisionConfig) -> HumanVisionConfig) {
        val prev = configRef.get()
        val next = transform(prev)
        configRef.set(next)
        if (!next.enabled) {
            isModelReady.set(false)
            pendingFrameRef.set(null)
            latestMaskRef.set(null)
        }
        if (prev.enabled != next.enabled ||
            prev.modelVariant != next.modelVariant ||
            prev.delegate != next.delegate ||
            prev.maxPoses != next.maxPoses ||
            prev.enableSegmentationMask != next.enableSegmentationMask ||
            prev.minDetectionConfidence != next.minDetectionConfidence
        ) {
            reloadRequested.set(true)
        }
        stateDirty.set(true)
        _state.update { it.copy(config = next) }
        scheduleDrain()
    }

    fun recheckModelAssets() {
        reloadRequested.set(true)
        stateDirty.set(true)
        scheduleDrain()
    }

    fun reset() {
        latestMaskRef.set(null)
        latestDepthRef.set(null)
        pendingFrameRef.set(null)
        droppedFrames.set(0L)
        resetRequested.set(true)
        stateDirty.set(true)
        scheduleDrain()
    }

    /**
     * Schedules a single coalesced drain pass on the single-threaded `@VisionInferenceExecutor`.
     * Because all mutable inputs live in atomic mailboxes (`pendingFrameRef`, `pendingCuesRef`,
     * flags), `DiscardOldestPolicy` dropping a duplicate drain runnable can never drop a `stop()`,
     * `reset()`, `reload`, or leave a busy flag stuck.
     */
    private fun scheduleDrain() {
        runCatching { executor.execute(drainRunnable) }
    }

    private val drainRunnable = Runnable {
        var shouldPublish = stateDirty.getAndSet(false)
        var lastInfMs = _state.value.telemetry.lastInferenceMs
        var coveragePct = _state.value.telemetry.maskedPixelCoveragePct
        var usedSeg = _state.value.telemetry.usedSegmentationMask
        var hasLive = _state.value.hasLiveData

        if (resetRequested.getAndSet(false)) {
            tracker.reset()
            nlosEstimator.reset()
            framesProcessed = 0L
            latestLosHumans = emptyList()
            latestNlosHumans = emptyList()
            latestPreviewPoses = emptyList()
            lastInfMs = 0f
            coveragePct = 0f
            hasLive = false
            shouldPublish = true
        }

        val active = isHostActive.get()
        val cfg = configRef.get()
        val forceReload = reloadRequested.getAndSet(false)
        val resumeProbe = resumeProbeNeeded.getAndSet(false)

        if (!active || !cfg.enabled) {
            detector.close()
            if (isModelReady.getAndSet(false)) shouldPublish = true
            if (!cfg.enabled) {
                if (latestLosHumans.isNotEmpty() || latestPreviewPoses.isNotEmpty()) shouldPublish = true
                latestLosHumans = emptyList()
                latestPreviewPoses = emptyList()
            }
        } else if (forceReload ||
            lastInitReport.status == ModelAssetStatus.UNCHECKED ||
            (!isModelReady.get() && (resumeProbe ||
                (lastInitReport.status != ModelAssetStatus.MISSING_MODEL &&
                    lastInitReport.status != ModelAssetStatus.LOAD_ERROR)))
        ) {
            lastInitReport = detector.ensureInitialized(cfg, forceReload = forceReload)
            isModelReady.set(lastInitReport.isReady && isHostActive.get())
            shouldPublish = true
        }

        pendingCuesRef.getAndSet(null)?.let { cues ->
            latestRfNodes = cues.rfNodes
            latestWifiCells = cues.wifiCells
            latestAcousticMarkers = cues.acousticMarkers
        }

        val frame = pendingFrameRef.getAndSet(null)
        if (frame != null && isHostActive.get() && cfg.enabled && isModelReady.get()) {
            isProcessingFrame.set(true)
            try {
                val raw = detector.detect(frame, cfg)
                val nowNs = clock.elapsedNanos()
                if (raw != null) {
                    framesProcessed++
                    latestPreviewPoses = raw.normalizedPoses

                    val mask = PersonMaskGrid.build(
                        floatMasks = raw.floatMasks,
                        srcWidth = raw.maskWidth,
                        srcHeight = raw.maskHeight,
                        poses = raw.normalizedPoses,
                        uprightAspectW = frame.uprightIntrinsics.width,
                        uprightAspectH = frame.uprightIntrinsics.height,
                        longEdge = cfg.maskGridLongEdge,
                        threshold = cfg.maskThreshold,
                        dilationRadius = cfg.maskDilationRadius,
                        rotCwDeg = frame.rotCwDeg,
                        timestampNanos = frame.timestampNanos,
                        cameraPoseGrid = frame.sensorPoseGrid,
                    )
                    latestMaskRef.set(mask)

                    val depth = latestDepthRef.get()
                    val floorY = floorYRef.get()
                    val count = minOf(raw.normalizedPoses.size, raw.worldPoses.size)
                    val observations = ArrayList<LiftedPoseObservation>(count)
                    for (i in 0 until count) {
                        Pose3DLifter.lift(
                            norm = raw.normalizedPoses[i],
                            world = raw.worldPoses[i],
                            displayPoseGrid = frame.displayPoseGrid,
                            uprightIntrinsics = frame.uprightIntrinsics,
                            rotCwDeg = frame.rotCwDeg,
                            depthGrid = depth,
                            floorElevationYGrid = floorY,
                            // Use CLOCK_BOOTTIME so tracker coast expiry matches nowNanos on all devices.
                            timestampNanos = nowNs,
                        )?.let(observations::add)
                    }
                    latestLosHumans = tracker.update(observations, nowNs)
                    lastInfMs = raw.inferenceMs
                    coveragePct = mask.coverageFraction * 100f
                    usedSeg = mask.fromSegmentation
                    hasLive = true
                } else {
                    latestLosHumans = tracker.pruneAndExport(nowNs)
                }
                shouldPublish = true
            } finally {
                isProcessingFrame.set(false)
            }
        } else {
            val nowNs = clock.elapsedNanos()
            val prevLos = latestLosHumans
            latestLosHumans = tracker.pruneAndExport(nowNs)
            if (latestLosHumans != prevLos) shouldPublish = true
        }

        val nowNs = clock.elapsedNanos()
        val prevNlos = latestNlosHumans
        if (!cfg.enableNlosInference) {
            if (latestNlosHumans.isNotEmpty()) shouldPublish = true
            nlosEstimator.reset()
            latestNlosHumans = emptyList()
        } else {
            refreshNlos(cfg, nowNs)
            if (latestNlosHumans != prevNlos) {
                if (latestNlosHumans.isNotEmpty()) hasLive = true
                shouldPublish = true
            }
        }

        if (shouldPublish) {
            publishState(
                nowNanos = nowNs,
                lastInferenceMs = lastInfMs,
                coveragePct = coveragePct,
                usedSegmentation = usedSeg,
                hasLive = hasLive,
            )
        }
    }

    private fun refreshNlos(cfg: HumanVisionConfig, nowNanos: Long) {
        latestNlosHumans = if (cfg.enableNlosInference) {
            nlosEstimator.update(
                rfNodes = latestRfNodes,
                wifiCells = latestWifiCells,
                acousticMarkers = latestAcousticMarkers,
                activeLosHumans = latestLosHumans,
                floorElevationYGrid = floorYRef.get(),
                nowNanos = nowNanos,
            )
        } else {
            emptyList()
        }
    }

    private fun publishState(
        nowNanos: Long,
        lastInferenceMs: Float = _state.value.telemetry.lastInferenceMs,
        coveragePct: Float = _state.value.telemetry.maskedPixelCoveragePct,
        usedSegmentation: Boolean = _state.value.telemetry.usedSegmentationMask,
        hasLive: Boolean = _state.value.hasLiveData,
    ) {
        val cfg = configRef.get()
        val combined = latestLosHumans + latestNlosHumans
        val nextHealth = when {
            !cfg.enabled && latestNlosHumans.isEmpty() -> SensorHealth.Idle
            !cfg.enabled && latestNlosHumans.isNotEmpty() -> SensorHealth.Active
            lastInitReport.status == ModelAssetStatus.MISSING_MODEL ->
                SensorHealth.Degraded("Model missing · ${lastInitReport.modelFileName}")
            lastInitReport.status == ModelAssetStatus.LOAD_ERROR ->
                SensorHealth.Error(lastInitReport.detailMessage)
            isHostActive.get() && lastInitReport.isReady -> SensorHealth.Active
            isHostActive.get() && lastInitReport.status == ModelAssetStatus.UNCHECKED -> SensorHealth.Starting
            else -> SensorHealth.Idle
        }
        _health.value = nextHealth
        _state.value = HumanVisionState(
            health = nextHealth,
            config = cfg,
            telemetry = HumanVisionTelemetry(
                framesProcessed = framesProcessed,
                framesDropped = droppedFrames.get(),
                lastInferenceMs = lastInferenceMs,
                activeDelegateLabel = lastInitReport.activeDelegateLabel,
                losTrackCount = latestLosHumans.size,
                nlosTrackCount = latestNlosHumans.size,
                maskedPixelCoveragePct = coveragePct,
                usedSegmentationMask = usedSegmentation,
                modelStatus = lastInitReport.status,
                modelFileName = cfg.modelVariant.assetFileName,
                storageHintPath = detector.storageHintPath(),
                detailMessage = lastInitReport.detailMessage,
                lastUpdateNanos = nowNanos,
            ),
            humans = combined,
            previewPoses = latestPreviewPoses,
            hasLiveData = hasLive,
        )
        if (combined.isNotEmpty()) {
            _frames.tryEmit(SensorFrame.HumanDetections(nowNanos, combined))
        }
    }
}
