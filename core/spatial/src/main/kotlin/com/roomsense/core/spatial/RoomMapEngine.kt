package com.roomsense.core.spatial

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Pure-Kotlin spatial state coordinator owning the [SparseVoxelGrid], incremental greedy chunk
 * mesh cache, [ChangeDetectionEngine], [WorldOriginAlignment], tracked planes, and trajectory.
 *
 * All mutating methods must run on the dedicated single-threaded `@SpatialFusionDispatcher`.
 * UI and Filament consumers collect immutable [snapshot] emissions with zero locking.
 *
 * Re-centering origin mid-scan updates only [originAlignment] (never rotates or re-indexes the
 * discrete voxel grid), avoiding aliasing and avoiding re-meshing already-built chunks.
 */
class RoomMapEngine(
    initialConfig: VoxelGridConfig = VoxelGridConfig.DEFAULT,
    private val maxTrajectoryPoints: Int = 500,
    private val minTrajectoryStepMeters: Float = 0.08f,
    private val changeDetector: ChangeDetectionEngine = ChangeDetectionEngine(),
) {
    var grid: SparseVoxelGrid = SparseVoxelGrid(initialConfig)
        private set

    private var alignment: WorldOriginAlignment = WorldOriginAlignment.IDENTITY
    private var diffMode: DiffMode = DiffMode.SCAN_LIVE
    private var latestGridPose: Pose3D = Pose3D.IDENTITY.copy(frameId = FrameId.ARCORE_WORLD)
    private var latestRoomPose: Pose3D = Pose3D.IDENTITY.copy(frameId = FrameId.ROOM_WORLD)
    private val planes = LinkedHashMap<Int, DetectedPlane>()
    private val trajectoryGrid = ArrayDeque<Vec3>(maxTrajectoryPoints)

    // Incremental mesh cache: chunkPackedKey -> (meshedDirtyVersion, meshes)
    private val chunkMeshCache = HashMap<Long, CachedChunkEntry>(64)
    private var cachedGridVersion = -1L
    private var cachedExcludedKeys: Set<Long> = emptySet()
    private var cachedBaselineEpoch: Long? = null
    private var cachedBaselineMeshes: List<ChunkMeshData> = emptyList()
    private var cachedChunkMeshes: List<ChunkMeshData> = emptyList()
    private var cachedDiffEntries: List<VoxelDiffEntry> = emptyList()
    private var cachedDiffMeshes: DiffMeshBundle = DiffMeshBundle()
    private var cachedClusters: List<ChangeCluster> = emptyList()
    private var cachedRfNodes: List<RfNodeModel> = emptyList()
    private var cachedWifiHeatmapCells: List<WifiHeatmapCell> = emptyList()
    private var cachedMagneticSamples: List<MagneticFieldSample> = emptyList()
    private var selectedWifiBssid: String? = null
    private var cachedAcousticMarkers: List<AcousticEchoMarker> = emptyList()
    private var acousticPingsProcessed: Long = 0L
    private var cachedHumans: List<HumanPresenceModel> = emptyList()
    private var maskedDepthPixelsTotal: Long = 0L
    private var cachedStats: VoxelGridStats = VoxelGridStats(voxelSizeMeters = initialConfig.voxelSizeMeters)
    private var meshRevision = 1L

    private var isDemoRoomLoaded = false
    private var simulatedChangeCounter = 0
    private var depthFramesIntegrated = 0L
    private var depthPointsFused = 0L
    private var lastDepthIntegrationMs = 0f

    private val _snapshot = MutableStateFlow(RoomMapSnapshot())
    val snapshot: StateFlow<RoomMapSnapshot> = _snapshot.asStateFlow()

    /** Ingests a new ARCore camera pose and optional plane batch (called off the main thread). */
    fun onVisualTrackingUpdate(
        arCoreCameraPose: Pose3D,
        arCorePlanes: List<DetectedPlane>? = null,
        epochMillis: Long = System.currentTimeMillis(),
    ) {
        if (isDemoRoomLoaded && arCoreCameraPose.trackingQuality == TrackingQuality.TRACKING) {
            clearInternal()
        }
        latestGridPose = arCoreCameraPose
        latestRoomPose = alignment.toRoomPose(arCoreCameraPose)

        if (arCoreCameraPose.trackingQuality == TrackingQuality.TRACKING) {
            val prev = trajectoryGrid.lastOrNull()
            if (prev == null || prev.distanceTo(arCoreCameraPose.position) >= minTrajectoryStepMeters) {
                if (trajectoryGrid.size >= maxTrajectoryPoints) trajectoryGrid.removeFirst()
                trajectoryGrid.addLast(arCoreCameraPose.position)
            }
        }

        if (arCorePlanes != null) {
            planes.clear()
            for (plane in arCorePlanes) {
                planes[plane.id] = plane
            }
        }

        publish(epochMillis)
    }

    /**
     * Records completed depth-frame integration telemetry and refreshes dirty chunk meshes + diff.
     */
    fun onDepthIntegrated(
        pointsFused: Long,
        integrationMs: Float,
        maskedPixels: Long = 0L,
        epochMillis: Long = System.currentTimeMillis(),
    ) {
        depthFramesIntegrated++
        depthPointsFused += pointsFused
        maskedDepthPixelsTotal += maskedPixels
        lastDepthIntegrationMs = integrationMs
        publish(epochMillis)
    }

    /**
     * Publishes short-term IMU + barometer PDR pose updates while ARCore tracking is temporarily
     * dropped (`PAUSED` / `LOST`), keeping trajectory and HUD responsive without writing depth.
     */
    fun onPdrFallbackPose(
        pdrGridPose: Pose3D,
        epochMillis: Long = System.currentTimeMillis(),
        syntheticFloorPlane: DetectedPlane? = null,
    ) {
        if (isDemoRoomLoaded) return
        val tagged = pdrGridPose.copy(
            frameId = FrameId.ARCORE_WORLD,
            trackingQuality = TrackingQuality.PDR_FALLBACK,
        )
        latestGridPose = tagged
        latestRoomPose = alignment.toRoomPose(tagged)
        if (syntheticFloorPlane != null) {
            planes[syntheticFloorPlane.id] = syntheticFloorPlane
        }
        val prev = trajectoryGrid.lastOrNull()
        if (prev == null || prev.distanceTo(tagged.position) >= minTrajectoryStepMeters) {
            if (trajectoryGrid.size >= maxTrajectoryPoints) trajectoryGrid.removeFirst()
            trajectoryGrid.addLast(tagged.position)
        }
        publish(epochMillis, forceSnapshotOnly = true)
    }

    /**
     * Updates the Phase 3 RF / geomagnetic visualization layers without invalidating voxel meshes.
     */
    fun updateRfLayer(
        rfNodes: List<RfNodeModel>,
        wifiHeatmapCells: List<WifiHeatmapCell>,
        magneticSamples: List<MagneticFieldSample>,
        selectedWifiBssid: String?,
        epochMillis: Long = System.currentTimeMillis(),
    ) {
        if (isDemoRoomLoaded) return
        cachedRfNodes = rfNodes
        cachedWifiHeatmapCells = wifiHeatmapCells
        cachedMagneticSamples = magneticSamples
        this.selectedWifiBssid = selectedWifiBssid
        publish(epochMillis, forceSnapshotOnly = true)
    }

    /**
     * Updates the Phase 4 FMCW acoustic echo & disturbance marker overlay without re-meshing voxels.
     */
    fun updateAcousticLayer(
        markers: List<AcousticEchoMarker>,
        pingsProcessed: Long,
        epochMillis: Long = System.currentTimeMillis(),
    ) {
        if (isDemoRoomLoaded) return
        cachedAcousticMarkers = markers
        acousticPingsProcessed = pingsProcessed
        publish(epochMillis, forceSnapshotOnly = true)
    }

    /**
     * Updates the Phase 5 tracked human presence overlay (LOS articulated poses + inferred NLOS
     * silhouettes) without invalidating voxel chunk meshes. Populates `landmarksRoom` via the
     * current [alignment] for Phase 6 export & HUD consumers.
     */
    fun updateHumansLayer(
        humansGrid: List<HumanPresenceModel>,
        epochMillis: Long = System.currentTimeMillis(),
    ) {
        if (isDemoRoomLoaded) return
        cachedHumans = projectHumansToRoom(humansGrid)
        publish(epochMillis, forceSnapshotOnly = true)
    }

    private fun projectHumansToRoom(humansGrid: List<HumanPresenceModel>): List<HumanPresenceModel> =
        humansGrid.map { h ->
            if (h.landmarksGrid.isEmpty()) h else h.copy(landmarksRoom = h.landmarksGrid.map(alignment::toRoomPoint))
        }

    /** Re-runs diff/stats (reusing unchanged chunk meshes) after a side-channel disturbance write. */
    fun notifyGridSideChannelChanged(epochMillis: Long = System.currentTimeMillis()) {
        publish(epochMillis)
    }

    /**
     * Applies a small damped translation correction (typically from IEEE 802.11mc Wi-Fi RTT
     * anchor revisit) to [alignment] without modifying or re-meshing discrete voxel chunks.
     */
    fun applyDriftCorrection(
        deltaTranslationGrid: Vec3,
        epochMillis: Long = System.currentTimeMillis(),
    ) {
        if (deltaTranslationGrid.lengthSquared() < 1e-8f) return
        val cur = alignment.roomFromArCore
        val deltaRoom = cur.rotation.rotate(deltaTranslationGrid)
        alignment = WorldOriginAlignment(
            roomFromArCore = cur.copy(position = cur.position + deltaRoom),
        )
        latestRoomPose = alignment.toRoomPose(latestGridPose)
        cachedClusters = cachedClusters.map { c ->
            c.copy(centroidRoom = alignment.toRoomPoint(c.centroidGrid))
        }
        if (cachedHumans.isNotEmpty()) cachedHumans = projectHumansToRoom(cachedHumans)
        publish(epochMillis, forceSnapshotOnly = true)
    }

    /**
     * Re-centers [FrameId.ROOM_WORLD] at the user's current gravity-aligned pose (`Y = 0` snapped
     * to the lowest tracked floor plane if available) without modifying or re-meshing voxels.
     */
    fun recenterOrigin(epochMillis: Long = System.currentTimeMillis()) {
        val lowestFloorY = planes.values
            .filter { it.category == PlaneCategory.FLOOR }
            .minOfOrNull { it.centerPose.position.y }
            ?: latestGridPose.position.y

        alignment = WorldOriginAlignment.fromGravityAlignedAnchor(
            arCorePose = latestGridPose,
            floorElevationY = lowestFloorY,
        )
        latestRoomPose = alignment.toRoomPose(latestGridPose)
        // Re-project displayed cluster room centroids without changing voxel identities
        cachedClusters = cachedClusters.map { c ->
            c.copy(centroidRoom = alignment.toRoomPoint(c.centroidGrid))
        }
        if (cachedHumans.isNotEmpty()) cachedHumans = projectHumansToRoom(cachedHumans)
        publish(epochMillis, forceSnapshotOnly = true)
    }

    fun setDiffMode(mode: DiffMode, epochMillis: Long = System.currentTimeMillis()) {
        val resolved = if (mode != DiffMode.SCAN_LIVE && grid.getBaseline() == null) {
            DiffMode.SCAN_LIVE
        } else {
            mode
        }
        if (resolved == diffMode) return
        diffMode = resolved
        // Entering/leaving COMPARE_DIFF changes whether ADDED voxels are excluded from static chunks
        invalidateMeshCache()
        publish(epochMillis)
    }

    /** Freezes confirmed static voxels as the baseline layer for dynamic diffing. */
    fun captureBaseline(epochMillis: Long = System.currentTimeMillis()): BaselineSnapshot {
        val base = grid.captureBaseline(epochMillis)
        changeDetector.resetClustersOnly()
        changeDetector.appendSystemEvent(
            epochMillis = epochMillis,
            summary = "Baseline locked (${base.occupiedLogOdds.size} confirmed voxels)",
            centroidRoom = latestRoomPose.position,
            voxelCount = base.occupiedLogOdds.size,
        )
        cachedBaselineEpoch = null // trigger baseline mesh rebuild on demand
        invalidateMeshCache()
        publish(epochMillis)
        return base
    }

    fun clearBaseline(epochMillis: Long = System.currentTimeMillis()) {
        grid.clearBaseline()
        diffMode = DiffMode.SCAN_LIVE
        cachedBaselineEpoch = null
        cachedBaselineMeshes = emptyList()
        changeDetector.resetClustersOnly()
        changeDetector.appendSystemEvent(
            epochMillis = epochMillis,
            summary = "Baseline cleared",
            centroidRoom = latestRoomPose.position,
            status = VoxelDiffStatus.REMOVED,
        )
        invalidateMeshCache()
        publish(epochMillis)
    }

    /** Switches voxel edge size (5 cm / 8 cm / 10 cm) and resets the accumulated voxel grid. */
    fun setVoxelConfig(newConfig: VoxelGridConfig, epochMillis: Long = System.currentTimeMillis()) {
        if (newConfig.voxelSizeMeters == grid.config.voxelSizeMeters) return
        grid = SparseVoxelGrid(newConfig)
        clearInternal(keepPlanesAndPose = true)
        changeDetector.appendSystemEvent(
            epochMillis = epochMillis,
            summary = "Voxel resolution set to ${newConfig.label}",
            centroidRoom = latestRoomPose.position,
        )
        publish(epochMillis)
    }

    /** Loads the synthetic Phase 2 demo room to exercise greedy meshing & Live Diff offline. */
    fun loadDemoRoom(nowNanos: Long, epochMillis: Long = System.currentTimeMillis()) {
        clearInternal()
        val demo = SampleRoomGenerator.populate(grid, nowNanos, epochMillis)
        isDemoRoomLoaded = true
        diffMode = DiffMode.COMPARE_DIFF
        latestGridPose = demo.devicePose.copy(frameId = FrameId.ARCORE_WORLD)
        latestRoomPose = demo.devicePose
        demo.planes.forEach { planes[it.id] = it }
        trajectoryGrid.addAll(demo.trajectory)
        cachedRfNodes = demo.rfNodes
        cachedWifiHeatmapCells = demo.wifiHeatmapCells
        cachedMagneticSamples = demo.magneticSamples
        selectedWifiBssid = null
        cachedAcousticMarkers = demo.acousticMarkers
        acousticPingsProcessed = 0L
        cachedHumans = projectHumansToRoom(demo.humans)
        changeDetector.appendSystemEvent(
            epochMillis = epochMillis - 12_000L,
            summary = "Demo baseline captured (4.2m × 3.4m studio)",
            voxelCount = grid.getBaseline()?.occupiedLogOdds?.size ?: 0,
        )
        publish(epochMillis)
    }

    /** Applies a synthetic add/remove/restore edit against the current demo room baseline. */
    fun simulateDemoChange(nowNanos: Long, epochMillis: Long = System.currentTimeMillis()): String {
        if (!isDemoRoomLoaded) {
            loadDemoRoom(nowNanos, epochMillis)
            return "Loaded demo room with baseline & diff"
        }
        val msg = SampleRoomGenerator.applySimulatedChange(grid, simulatedChangeCounter++, nowNanos)
        if (diffMode == DiffMode.SCAN_LIVE && grid.getBaseline() != null) {
            diffMode = DiffMode.COMPARE_DIFF
            invalidateMeshCache()
        }
        publish(epochMillis)
        return msg
    }

    fun clear(epochMillis: Long = System.currentTimeMillis()) {
        clearInternal()
        publish(epochMillis)
    }

    /** Captures the live voxel grid and optional static baseline snapshot for Phase 6 export. */
    fun exportGridAndBaseline(): Pair<ExportedVoxelData, BaselineSnapshot?> =
        grid.exportOccupiedVoxels() to grid.getBaseline()

    /**
     * Restores a complete multi-modal room archive (voxels, baseline, alignment, planes,
     * trajectory, RF/Wi-Fi/Mag, acoustic markers, generic human avatars, and change log) for
     * offline 3D Orbit inspection. Must be invoked on `@SpatialFusionDispatcher`.
     */
    fun restoreRoom(
        voxelData: ExportedVoxelData,
        baselineSnapshot: BaselineSnapshot?,
        originAlignment: WorldOriginAlignment,
        diffMode: DiffMode,
        devicePoseGrid: Pose3D,
        planes: List<DetectedPlane>,
        trajectoryGrid: List<Vec3>,
        rfNodes: List<RfNodeModel>,
        wifiHeatmapCells: List<WifiHeatmapCell>,
        magneticSamples: List<MagneticFieldSample>,
        acousticMarkers: List<AcousticEchoMarker>,
        humansGrid: List<HumanPresenceModel>,
        changeLogNewestFirst: List<ChangeLogEvent>,
        nowNanos: Long = 0L,
        epochMillis: Long = System.currentTimeMillis(),
    ) {
        val clampedSize = voxelData.voxelSizeMeters.coerceIn(0.02f, 0.50f)
        if (kotlin.math.abs(clampedSize - grid.config.voxelSizeMeters) > 1e-4f) {
            grid = SparseVoxelGrid(VoxelGridConfig(voxelSizeMeters = clampedSize))
        }
        clearInternal()
        grid.restoreFromExport(voxelData, baselineSnapshot, nowNanos)
        alignment = originAlignment
        this.diffMode = if (diffMode != DiffMode.SCAN_LIVE && grid.getBaseline() == null) {
            DiffMode.SCAN_LIVE
        } else {
            diffMode
        }
        latestGridPose = devicePoseGrid
        latestRoomPose = alignment.toRoomPose(devicePoseGrid)
        for (p in planes) {
            this.planes[p.id] = p
        }
        val trimmedPath = if (trajectoryGrid.size > maxTrajectoryPoints) {
            trajectoryGrid.takeLast(maxTrajectoryPoints)
        } else {
            trajectoryGrid
        }
        this.trajectoryGrid.addAll(trimmedPath)
        cachedRfNodes = rfNodes
        cachedWifiHeatmapCells = wifiHeatmapCells
        cachedMagneticSamples = magneticSamples
        cachedAcousticMarkers = acousticMarkers
        cachedHumans = projectHumansToRoom(humansGrid)
        invalidateMeshCache()
        publish(epochMillis)
        // Restore exact archived change log after publish so initial cluster matching does not duplicate entries.
        changeDetector.restoreLog(changeLogNewestFirst)
        _snapshot.value = _snapshot.value.copy(changeLog = changeDetector.logNewestFirst())
    }

    private fun clearInternal(keepPlanesAndPose: Boolean = false) {
        grid.clear()
        changeDetector.reset()
        chunkMeshCache.clear()
        cachedChunkMeshes = emptyList()
        cachedBaselineMeshes = emptyList()
        cachedBaselineEpoch = null
        cachedDiffEntries = emptyList()
        cachedDiffMeshes = DiffMeshBundle()
        cachedClusters = emptyList()
        cachedRfNodes = emptyList()
        cachedWifiHeatmapCells = emptyList()
        cachedMagneticSamples = emptyList()
        selectedWifiBssid = null
        cachedAcousticMarkers = emptyList()
        acousticPingsProcessed = 0L
        cachedHumans = emptyList()
        maskedDepthPixelsTotal = 0L
        cachedGridVersion = -1L
        cachedExcludedKeys = emptySet()
        diffMode = DiffMode.SCAN_LIVE
        isDemoRoomLoaded = false
        simulatedChangeCounter = 0
        depthFramesIntegrated = 0L
        depthPointsFused = 0L
        lastDepthIntegrationMs = 0f
        if (!keepPlanesAndPose) {
            planes.clear()
            trajectoryGrid.clear()
            alignment = WorldOriginAlignment.IDENTITY
        }
    }

    private fun invalidateMeshCache() {
        chunkMeshCache.clear()
        cachedExcludedKeys = emptySet()
        cachedGridVersion = -1L
        meshRevision++
    }

    private fun evictChunkAndNeighbors(key: VoxelKey) {
        val cx = key.chunkX; val cy = key.chunkY; val cz = key.chunkZ
        chunkMeshCache.remove(ChunkKey.pack(cx, cy, cz).packed)
        if (key.localX == 0) chunkMeshCache.remove(ChunkKey.pack(cx - 1, cy, cz).packed)
        else if (key.localX == VoxelKey.CHUNK_MASK) chunkMeshCache.remove(ChunkKey.pack(cx + 1, cy, cz).packed)
        if (key.localY == 0) chunkMeshCache.remove(ChunkKey.pack(cx, cy - 1, cz).packed)
        else if (key.localY == VoxelKey.CHUNK_MASK) chunkMeshCache.remove(ChunkKey.pack(cx, cy + 1, cz).packed)
        if (key.localZ == 0) chunkMeshCache.remove(ChunkKey.pack(cx, cy, cz - 1).packed)
        else if (key.localZ == VoxelKey.CHUNK_MASK) chunkMeshCache.remove(ChunkKey.pack(cx, cy, cz + 1).packed)
    }

    private fun publish(epochMillis: Long, forceSnapshotOnly: Boolean = false) {
        val currentVersion = grid.version()
        val baseline = grid.getBaseline()

        if (!forceSnapshotOnly && currentVersion != cachedGridVersion) {
            cachedDiffEntries = if (baseline != null) grid.computeDiff() else emptyList()
            val addedKeys: Set<Long> = if (diffMode == DiffMode.COMPARE_DIFF && cachedDiffEntries.isNotEmpty()) {
                cachedDiffEntries.asSequence()
                    .filter { it.status == VoxelDiffStatus.ADDED }
                    .mapTo(HashSet()) { it.packedKey }
            } else {
                emptySet()
            }

            // Invalidate only the chunks whose excluded ADDED-diff membership changed (plus 6 neighbors).
            if (addedKeys != cachedExcludedKeys) {
                for (pk in addedKeys) {
                    if (pk !in cachedExcludedKeys) evictChunkAndNeighbors(VoxelKey(pk))
                }
                for (pk in cachedExcludedKeys) {
                    if (pk !in addedKeys) evictChunkAndNeighbors(VoxelKey(pk))
                }
                cachedExcludedKeys = addedKeys
                meshRevision++
            }

            // Re-mesh only dirty or uncached chunks under a single read lock.
            val activeKeys = HashSet<Long>()
            val allMeshes = ArrayList<ChunkMeshData>(chunkMeshCache.size.coerceAtLeast(8))
            grid.withReadLock { view ->
                for (chunk in view.chunks()) {
                    if (chunk.occupiedCount == 0) continue
                    val key = chunk.key.packed
                    activeKeys.add(key)
                    val cached = chunkMeshCache[key]
                    val meshes = if (cached != null && cached.sourceDirtyVersion == chunk.dirtyVersion) {
                        cached.meshes
                    } else {
                        val token = ++meshRevision
                        val rebuilt = GreedyChunkMesher.meshChunk(chunk, view, addedKeys).map { m ->
                            ChunkMeshData(m.chunkPackedKey, m.bucket, token, m.positions, m.normals, m.indices)
                        }
                        chunkMeshCache[key] = CachedChunkEntry(chunk.dirtyVersion, rebuilt)
                        rebuilt
                    }
                    allMeshes.addAll(meshes)
                }
            }
            chunkMeshCache.keys.retainAll(activeKeys)
            cachedChunkMeshes = allMeshes

            cachedDiffMeshes = GreedyChunkMesher.meshSparseDiff(
                entries = cachedDiffEntries,
                voxelSizeMeters = grid.config.voxelSizeMeters,
                version = currentVersion,
            )

            if (baseline != null) {
                val det = changeDetector.update(
                    entries = cachedDiffEntries,
                    voxelSizeMeters = grid.config.voxelSizeMeters,
                    alignment = alignment,
                    epochMillis = epochMillis,
                )
                cachedClusters = det.clusters
                if (diffMode == DiffMode.BASELINE_ONLY && cachedBaselineEpoch != baseline.capturedEpochMillis) {
                    cachedBaselineMeshes = GreedyChunkMesher.meshBaseline(baseline, baseline.capturedEpochMillis)
                    cachedBaselineEpoch = baseline.capturedEpochMillis
                }
            } else {
                cachedClusters = emptyList()
                cachedBaselineMeshes = emptyList()
                cachedBaselineEpoch = null
            }

            var tris = 0
            var quads = 0
            for (m in cachedChunkMeshes) {
                tris += m.triangleCount
                quads += m.quadCount
            }
            cachedDiffMeshes.addedMesh?.let { tris += it.triangleCount; quads += it.quadCount }
            cachedDiffMeshes.removedMesh?.let { tris += it.triangleCount; quads += it.quadCount }

            cachedStats = grid.stats(
                diffEntries = cachedDiffEntries,
                activeTriangles = tris,
                activeQuads = quads,
                clusterCount = cachedClusters.size,
                depthFramesIntegrated = depthFramesIntegrated,
                depthPointsFused = depthPointsFused,
                lastDepthIntegrationMs = lastDepthIntegrationMs,
                rfNodeCount = cachedRfNodes.size,
                wifiHeatmapCount = cachedWifiHeatmapCells.size,
                magneticSampleCount = cachedMagneticSamples.size,
                acousticMarkerCount = cachedAcousticMarkers.size,
                acousticPingsProcessed = acousticPingsProcessed,
                trackedHumanCount = cachedHumans.size,
                maskedDepthPixelsTotal = maskedDepthPixelsTotal,
            )
            cachedGridVersion = currentVersion
        } else if (diffMode == DiffMode.BASELINE_ONLY && baseline != null && cachedBaselineEpoch != baseline.capturedEpochMillis) {
            cachedBaselineMeshes = GreedyChunkMesher.meshBaseline(baseline, baseline.capturedEpochMillis)
            cachedBaselineEpoch = baseline.capturedEpochMillis
        }

        if (depthFramesIntegrated != cachedStats.depthFramesIntegrated ||
            cachedRfNodes.size != cachedStats.rfNodeCount ||
            cachedWifiHeatmapCells.size != cachedStats.wifiHeatmapCount ||
            cachedMagneticSamples.size != cachedStats.magneticSampleCount ||
            cachedAcousticMarkers.size != cachedStats.acousticMarkerCount ||
            acousticPingsProcessed != cachedStats.acousticPingsProcessed ||
            cachedHumans.size != cachedStats.trackedHumanCount ||
            maskedDepthPixelsTotal != cachedStats.maskedDepthPixelsTotal
        ) {
            cachedStats = cachedStats.copy(
                depthFramesIntegrated = depthFramesIntegrated,
                depthPointsFused = depthPointsFused,
                lastDepthIntegrationMs = lastDepthIntegrationMs,
                rfNodeCount = cachedRfNodes.size,
                wifiHeatmapCount = cachedWifiHeatmapCells.size,
                magneticSampleCount = cachedMagneticSamples.size,
                acousticMarkerCount = cachedAcousticMarkers.size,
                acousticPingsProcessed = acousticPingsProcessed,
                trackedHumanCount = cachedHumans.size,
                maskedDepthPixelsTotal = maskedDepthPixelsTotal,
            )
        }

        _snapshot.value = RoomMapSnapshot(
            devicePose = latestRoomPose,
            devicePoseGrid = latestGridPose,
            originAlignment = alignment,
            diffMode = diffMode,
            planes = planes.values.toList(),
            chunkMeshes = cachedChunkMeshes,
            baselineMeshes = cachedBaselineMeshes,
            diffMeshes = cachedDiffMeshes,
            diffEntries = cachedDiffEntries,
            changeClusters = cachedClusters,
            trajectoryGrid = trajectoryGrid.toList(),
            rfNodes = cachedRfNodes,
            wifiHeatmapCells = cachedWifiHeatmapCells,
            magneticSamples = cachedMagneticSamples,
            selectedWifiBssid = selectedWifiBssid,
            acousticMarkers = cachedAcousticMarkers,
            humans = cachedHumans,
            changeLog = changeDetector.logNewestFirst(),
            hasBaseline = baseline != null,
            baselineCapturedEpochMillis = baseline?.capturedEpochMillis,
            isDemoRoomLoaded = isDemoRoomLoaded,
            stats = cachedStats,
        )
    }

    private class CachedChunkEntry(
        val sourceDirtyVersion: Long,
        val meshes: List<ChunkMeshData>,
    )
}
