package com.roomsense.core.spatial

import kotlinx.serialization.Serializable

/**
 * Toggleable visualization layers inside the dual-view AR / 3D Orbit viewer.
 */
@Serializable
enum class MapLayer(
    val shortLabel: String,
    val implementedInPhase: Int,
) {
    VISUAL_PLANES("Planes", 1),
    VOXELS("Voxels", 1),
    CHANGE_DIFF("Diff", 1),
    CAMERA_TRAJECTORY("Path", 1),
    WORLD_AXES("Grid", 1),
    BLE_RADAR("BLE", 3),
    RF_HEATMAP("Wi-Fi RF", 3),
    MAGNETIC_FIELD("Mag", 3),
    ACOUSTIC_WAVES("Sonar", 4),
    HUMAN_MODELS("Humans", 5),
}

/**
 * Controls how the Static Baseline and Dynamic Delta layers are rendered.
 */
@Serializable
enum class DiffMode(val shortLabel: String) {
    /** Live scan voxels in full height-coded color; diff overlay only shown if baseline exists & layer on. */
    SCAN_LIVE("Scan"),

    /** Dims static room voxels to translucent slate so green added, red ghost removed, and amber disturbed zones pop. */
    COMPARE_DIFF("Live Diff"),

    /** Displays only the frozen Static Baseline snapshot (no live dynamic delta). */
    BASELINE_ONLY("Baseline"),
}

/**
 * Elevation / modality color buckets merged separately by [GreedyChunkMesher] so each bucket
 * uses a single shared Filament PBR material with crisp normal-shaded depth perception.
 */
enum class VoxelVisualBucket {
    FLOOR_LOW,
    MID_STRUCTURE,
    UPPER_WALL,
    ACOUSTIC_FILL,
    DIFF_ADDED,
    DIFF_REMOVED,
    BASELINE,
}

/**
 * Greedy-meshed triangle geometry for one `(chunk, bucket)` pair (or a consolidated diff batch).
 *
 * Coordinates are expressed in the voxel grid root frame (matching `ARCORE_WORLD` for live scans
 * and `ROOM_WORLD` for synthetic demo rooms when `originAlignment == IDENTITY`).
 * Always check [isEmpty] before submitting to SceneView's `Geometry.Builder` (which rejects empty meshes).
 */
class ChunkMeshData(
    val chunkPackedKey: Long,
    val bucket: VoxelVisualBucket,
    val dirtyVersion: Long,
    /** Tightly packed `[x0, y0, z0, x1, y1, z1, ...]` vertex positions in meters. */
    val positions: FloatArray,
    /** Tightly packed unit outward normals `[nx0, ny0, nz0, ...]`, 1:1 with [positions]. */
    val normals: FloatArray,
    /** Triangle indices (3 per triangle, counter-clockwise outward winding). */
    val indices: IntArray,
) {
    val vertexCount: Int get() = positions.size / 3
    val triangleCount: Int get() = indices.size / 3
    val quadCount: Int get() = triangleCount / 2
    val isEmpty: Boolean get() = indices.isEmpty() || positions.isEmpty()
}

data class DiffMeshBundle(
    val version: Long = 0L,
    val addedMesh: ChunkMeshData? = null,
    val removedMesh: ChunkMeshData? = null,
)

@Serializable
enum class PlaneCategory {
    FLOOR,
    CEILING,
    WALL,
    HORIZONTAL_SURFACE,
}

/**
 * Immutable representation of an ARCore-detected plane in the grid root frame.
 */
@Serializable
data class DetectedPlane(
    val id: Int,
    val category: PlaneCategory,
    val centerPose: Pose3D,
    val extentX: Float,
    val extentZ: Float,
    /** Alternating `(x, z)` vertex coordinates in the plane's local frame (for Phase 6 glTF export). */
    val polygonXZ: List<Float> = emptyList(),
    val lastUpdatedNanos: Long = 0L,
)

@Serializable
enum class VoxelDiffStatus(val label: String) {
    ADDED("Added"),
    REMOVED("Removed"),
    DISTURBED("Disturbed"),
}

@Serializable
data class VoxelDiffEntry(
    val packedKey: Long,
    val center: Vec3,
    val status: VoxelDiffStatus,
    val deltaLogOdds: Float,
    val confidence: Float,
)

/**
 * Semantic 6-connected group of adjacent [VoxelDiffEntry] cells detected by [ChangeDetectionEngine].
 */
@Serializable
data class ChangeCluster(
    val id: Int,
    val status: VoxelDiffStatus,
    val voxelCount: Int,
    /** Axis-aligned minimum corner in grid root frame (for wireframe AABB rendering). */
    val minBoundGrid: Vec3,
    /** Axis-aligned maximum corner in grid root frame (for wireframe AABB rendering). */
    val maxBoundGrid: Vec3,
    /** Cluster centroid in grid root frame. */
    val centroidGrid: Vec3,
    /** Cluster centroid in user-aligned [FrameId.ROOM_WORLD] (for HUD/log display). */
    val centroidRoom: Vec3,
    val volumeLiters: Float,
    val confidence: Float,
    val firstSeenEpochMillis: Long,
    val movedHint: String? = null,
)

@Serializable
data class ChangeLogEvent(
    val id: Long,
    val timestampEpochMillis: Long,
    val status: VoxelDiffStatus,
    val centroid: Vec3,
    val voxelCount: Int,
    val summary: String,
    val volumeLiters: Float = 0f,
    val clusterId: Int = 0,
)

/** Radio modality producing a tracked [RfNodeModel] in Phase 3. */
@Serializable
enum class RfNodeKind(val shortLabel: String) {
    BLE("BLE"),
    WIFI_RTT("RTT AP"),
    UWB("UWB"),
}

/** Phase 3 spatial RF node contract (BLE synthetic-aperture trilateration / Wi-Fi RTT AP / UWB). */
@Serializable
data class RfNodeModel(
    val id: String,
    val label: String,
    val estimatedPosition: Vec3,
    val uncertaintyRadiusMeters: Float,
    val filteredRssiDbm: Float,
    val sampleCount: Int,
    val isPersonalDeviceHint: Boolean = false,
    val kind: RfNodeKind = RfNodeKind.BLE,
    val isConverged: Boolean = false,
    val apertureMeters: Float = 0f,
    val manufacturerLabel: String? = null,
    val txPowerDbm: Int? = null,
    val estimatedRangeMeters: Float = 0f,
    val rssiVarianceDbm2: Float = 0f,
    val lastSeenNanos: Long = 0L,
)

/** Coarse volumetric 3D Wi-Fi RSSI cell in grid-root coordinates for heatmap rendering. */
@Serializable
data class WifiHeatmapCell(
    val packedKey: Long,
    val centerGrid: Vec3,
    val rssiDbm: Float,
    val sampleCount: Int,
    val isShadowAnomaly: Boolean = false,
    val bssid: String = "",
)

/** Coarse 3-axis geomagnetic field vector in grid-root coordinates (µT) for quiver rendering. */
@Serializable
data class MagneticFieldSample(
    val packedKey: Long,
    val centerGrid: Vec3,
    val fieldMicroTesla: Vec3,
    val magnitudeMicroTesla: Float,
    val isAnomaly: Boolean = false,
)

/** Phase 4 active near-ultrasound acoustic echo return or NLOS disturbance marker (grid-root frame). */
@Serializable
data class AcousticEchoMarker(
    val position: Vec3,
    val strength: Float,
    val variance: Float,
    val id: String = "",
    val originGrid: Vec3? = null,
    val rangeMeters: Float = 0f,
    val snrDb: Float = 0f,
    val azimuthDegrees: Float? = null,
    val isDisturbance: Boolean = false,
    val lastSeenNanos: Long = 0L,
)

/** Phase 5 non-intrusive generic humanoid representation. */
@Serializable
enum class HumanPresenceKind {
    LINE_OF_SIGHT_POSE,
    INFERRED_NLOS_SILHOUETTE,
}

@Serializable
data class HumanPresenceModel(
    val trackId: String,
    val kind: HumanPresenceKind,
    /** Ground-contact root pose (feet at `Y`, facing `-Z`) in the canonical grid-root frame (`ARCORE_WORLD` live). */
    val rootPose: Pose3D,
    val postureLabel: String,
    val confidence: Float,
    val haloRadiusMeters: Float = 0.45f,
    /** Up to 33 MediaPipe 3D landmarks in the canonical grid-root frame (for 3D/AR rendering). */
    val landmarksGrid: List<Vec3> = emptyList(),
    /** Up to 33 MediaPipe 3D landmarks in [FrameId.ROOM_WORLD] (for HUD / Phase 6 export). */
    val landmarksRoom: List<Vec3> = emptyList(),
    val estimatedHeightMeters: Float = 1.70f,
    val sourceSummary: String = "",
    val isOccluded: Boolean = false,
    val lastSeenNanos: Long = 0L,
)

@Serializable
data class VoxelGridStats(
    val voxelSizeMeters: Float = VoxelGridConfig.DEFAULT.voxelSizeMeters,
    val allocatedChunks: Int = 0,
    val occupiedVoxels: Int = 0,
    val baselineVoxels: Int = 0,
    val addedVoxels: Int = 0,
    val removedVoxels: Int = 0,
    val disturbedVoxels: Int = 0,
    val activeTriangles: Int = 0,
    val activeQuads: Int = 0,
    val clusterCount: Int = 0,
    val depthFramesIntegrated: Long = 0L,
    val depthPointsFused: Long = 0L,
    val lastDepthIntegrationMs: Float = 0f,
    val rfNodeCount: Int = 0,
    val wifiHeatmapCount: Int = 0,
    val magneticSampleCount: Int = 0,
    val acousticMarkerCount: Int = 0,
    val acousticPingsProcessed: Long = 0L,
    val trackedHumanCount: Int = 0,
    val maskedDepthPixelsTotal: Long = 0L,
    val estimatedMemoryBytes: Long = 0L,
    val gridVersion: Long = 0L,
)

/**
 * Immutable snapshot published by [RoomMapEngine] for lock-free UI & Filament rendering.
 *
 * Frame convention:
 * - [chunkMeshes], [baselineMeshes], [diffMeshes], [changeClusters], [planes], [trajectoryGrid],
 *   and [devicePoseGrid] live in the voxel grid root frame (`ARCORE_WORLD` when live), so
 *   `ArRoomViewport` renders them at identity and `OrbitRoomViewport` applies [originAlignment]
 *   once on a single parent `Node` (preventing voxel aliasing when re-centering origin mid-scan).
 * - [devicePose] (in [FrameId.ROOM_WORLD]) and [ChangeLogEvent.centroid] are aligned for HUD display.
 */
data class RoomMapSnapshot(
    val devicePose: Pose3D = Pose3D.IDENTITY,
    val devicePoseGrid: Pose3D = Pose3D.IDENTITY,
    val originAlignment: WorldOriginAlignment = WorldOriginAlignment.IDENTITY,
    val diffMode: DiffMode = DiffMode.SCAN_LIVE,
    val planes: List<DetectedPlane> = emptyList(),
    val chunkMeshes: List<ChunkMeshData> = emptyList(),
    val baselineMeshes: List<ChunkMeshData> = emptyList(),
    val diffMeshes: DiffMeshBundle = DiffMeshBundle(),
    val diffEntries: List<VoxelDiffEntry> = emptyList(),
    val changeClusters: List<ChangeCluster> = emptyList(),
    val trajectoryGrid: List<Vec3> = emptyList(),
    val rfNodes: List<RfNodeModel> = emptyList(),
    val wifiHeatmapCells: List<WifiHeatmapCell> = emptyList(),
    val magneticSamples: List<MagneticFieldSample> = emptyList(),
    val selectedWifiBssid: String? = null,
    val acousticMarkers: List<AcousticEchoMarker> = emptyList(),
    val humans: List<HumanPresenceModel> = emptyList(),
    val changeLog: List<ChangeLogEvent> = emptyList(),
    val hasBaseline: Boolean = false,
    val baselineCapturedEpochMillis: Long? = null,
    val isDemoRoomLoaded: Boolean = false,
    val stats: VoxelGridStats = VoxelGridStats(),
)
