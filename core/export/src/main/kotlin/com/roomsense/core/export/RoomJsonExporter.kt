package com.roomsense.core.export

import com.roomsense.core.spatial.AcousticEchoMarker
import com.roomsense.core.spatial.BaselineSnapshot
import com.roomsense.core.spatial.ChangeCluster
import com.roomsense.core.spatial.ChangeLogEvent
import com.roomsense.core.spatial.DetectedPlane
import com.roomsense.core.spatial.DiffMode
import com.roomsense.core.spatial.ExportedVoxelData
import com.roomsense.core.spatial.HumanPresenceModel
import com.roomsense.core.spatial.MagneticFieldSample
import com.roomsense.core.spatial.PlaneCategory
import com.roomsense.core.spatial.Pose3D
import com.roomsense.core.spatial.RfNodeModel
import com.roomsense.core.spatial.RoomMapSnapshot
import com.roomsense.core.spatial.Vec3
import com.roomsense.core.spatial.VoxelGridConfig
import com.roomsense.core.spatial.VoxelGridStats
import com.roomsense.core.spatial.WifiHeatmapCell
import com.roomsense.core.spatial.WorldOriginAlignment
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import kotlin.math.max
import kotlin.math.min

/**
 * Versioned, human-readable, lossless RoomSense spatial archive (`*.roomsense.json`, schema v1).
 *
 * Voxel and baseline fields use compact Structure-of-Arrays flat lists (roughly 8–12× smaller than
 * one JSON object per voxel) while remaining 100% standard RFC 8259 JSON. All grid-root entities
 * preserve their exact `ARCORE_WORLD` coordinates alongside [originAlignment] so reloading into
 * `RoomMapEngine` reproduces the exact voxel mesh and `ROOM_WORLD` alignment without aliasing.
 *
 * Privacy guarantee: contains strictly geometric, anonymized RF/acoustic, and generic featureless
 * humanoid pose metadata — zero raw RGB pixels, zero raw PCM audio, zero cloud identifiers.
 */
@Serializable
data class RoomArchiveV1(
    val schemaVersion: Int = ROOMSENSE_ARCHIVE_SCHEMA_VERSION,
    val appVersion: String = ROOMSENSE_EXPORT_APP_VERSION,
    val exportedAtEpochMillis: Long,
    val roomName: String,
    val coordinateFrame: String = "RIGHT_HANDED_Y_UP_METRIC_NEG_Z_FORWARD",
    val voxelSizeMeters: Float = VoxelGridConfig.DEFAULT.voxelSizeMeters,
    val originAlignment: WorldOriginAlignment = WorldOriginAlignment.IDENTITY,
    val diffMode: DiffMode = DiffMode.SCAN_LIVE,
    val devicePoseGrid: Pose3D = Pose3D.IDENTITY,
    val devicePoseRoom: Pose3D = Pose3D.IDENTITY,
    val metrics: RoomExportMetrics = RoomExportMetrics(),
    val stats: VoxelGridStats = VoxelGridStats(),
    val baselineCapturedEpochMillis: Long? = null,
    // Compact Structure-of-Arrays sparse voxel & baseline payload
    val voxelKeysPacked: List<Long> = emptyList(),
    val voxelLogOdds: List<Float> = emptyList(),
    val voxelObservations: List<Int> = emptyList(),
    val voxelLayerFlags: List<Int> = emptyList(),
    val voxelColorsArgb: List<Int> = emptyList(),
    val disturbanceKeysPacked: List<Long> = emptyList(),
    val disturbanceVariances: List<Float> = emptyList(),
    val baselineKeysPacked: List<Long> = emptyList(),
    val baselineLogOdds: List<Float> = emptyList(),
    // Semantic & multi-modal overlays (grid-root frame; trajectoryRoom provided for external tools)
    val planes: List<DetectedPlane> = emptyList(),
    val trajectoryGrid: List<Vec3> = emptyList(),
    val trajectoryRoom: List<Vec3> = emptyList(),
    val changeClusters: List<ChangeCluster> = emptyList(),
    val changeLog: List<ChangeLogEvent> = emptyList(),
    val rfNodes: List<RfNodeModel> = emptyList(),
    val wifiHeatmapCells: List<WifiHeatmapCell> = emptyList(),
    val magneticSamples: List<MagneticFieldSample> = emptyList(),
    val acousticMarkers: List<AcousticEchoMarker> = emptyList(),
    val humans: List<HumanPresenceModel> = emptyList(),
)

data class RestoredArchivePayload(
    val archive: RoomArchiveV1,
    val voxelData: ExportedVoxelData,
    val baseline: BaselineSnapshot?,
)

/** Pure-JVM JSON archive builder, serializer, deserializer, and room metrics calculator. */
object RoomJsonExporter {

    private val compactJson = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
        prettyPrint = false
    }

    private val prettyJson = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
        prettyPrint = true
        prettyPrintIndent = "  "
    }

    /** Computes room-aligned (`ROOM_WORLD`) bounding box, dimensions, and floor area estimate. */
    fun computeMetrics(snapshot: RoomMapSnapshot): RoomExportMetrics {
        val align = snapshot.originAlignment
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var minZ = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var maxZ = Float.NEGATIVE_INFINITY
        var any = false

        fun includeGrid(p: Vec3) {
            val r = align.toRoomPoint(p)
            if (!r.x.isFinite() || !r.y.isFinite() || !r.z.isFinite()) return
            any = true
            if (r.x < minX) minX = r.x
            if (r.y < minY) minY = r.y
            if (r.z < minZ) minZ = r.z
            if (r.x > maxX) maxX = r.x
            if (r.y > maxY) maxY = r.y
            if (r.z > maxZ) maxZ = r.z
        }

        for (mesh in snapshot.chunkMeshes) {
            val pos = mesh.positions
            var i = 0
            while (i + 2 < pos.size) {
                includeGrid(Vec3(pos[i], pos[i + 1], pos[i + 2]))
                i += 3
            }
        }
        snapshot.diffMeshes.addedMesh?.let { m ->
            var i = 0
            while (i + 2 < m.positions.size) {
                includeGrid(Vec3(m.positions[i], m.positions[i + 1], m.positions[i + 2]))
                i += 3
            }
        }

        var floorPlaneArea = 0f
        for (plane in snapshot.planes) {
            val hx = plane.extentX * 0.5f
            val hz = plane.extentZ * 0.5f
            includeGrid(plane.centerPose.transformPoint(Vec3(-hx, 0f, -hz)))
            includeGrid(plane.centerPose.transformPoint(Vec3(hx, 0f, -hz)))
            includeGrid(plane.centerPose.transformPoint(Vec3(hx, 0f, hz)))
            includeGrid(plane.centerPose.transformPoint(Vec3(-hx, 0f, hz)))
            if (plane.category == PlaneCategory.FLOOR) {
                floorPlaneArea += max(0f, plane.extentX) * max(0f, plane.extentZ)
            }
        }
        for (pt in snapshot.trajectoryGrid) includeGrid(pt)

        val bMin = if (any) Vec3(minX, minY, minZ) else Vec3.ZERO
        val bMax = if (any) Vec3(maxX, maxY, maxZ) else Vec3.ZERO
        val dims = if (any) Vec3(max(0f, maxX - minX), max(0f, maxY - minY), max(0f, maxZ - minZ)) else Vec3.ZERO
        val bboxArea = dims.x * dims.z
        val estArea = if (floorPlaneArea > 0.25f) min(floorPlaneArea, max(bboxArea, floorPlaneArea)) else bboxArea

        return RoomExportMetrics(
            boundsMinRoom = bMin,
            boundsMaxRoom = bMax,
            dimensionsMeters = dims,
            estimatedFloorAreaM2 = estArea,
            estimatedVolumeM3 = dims.x * dims.y * dims.z,
            occupiedVoxelCount = snapshot.stats.occupiedVoxels,
            baselineVoxelCount = snapshot.stats.baselineVoxels,
            triangleCount = snapshot.stats.activeTriangles,
            planeCount = snapshot.planes.size,
            rfNodeCount = snapshot.rfNodes.size,
            acousticMarkerCount = snapshot.acousticMarkers.size,
            humanCount = snapshot.humans.size,
        )
    }

    fun buildArchive(
        roomName: String,
        snapshot: RoomMapSnapshot,
        voxelData: ExportedVoxelData,
        baseline: BaselineSnapshot?,
        options: ExportOptions = ExportOptions(),
        exportedAtEpochMillis: Long = System.currentTimeMillis(),
    ): RoomArchiveV1 {
        val includeVoxels = options.includeVoxels
        val baseKeys = if (includeVoxels && baseline != null) baseline.occupiedLogOdds.keys.toList() else emptyList()
        val baseLo = if (includeVoxels && baseline != null) baseKeys.map { baseline.occupiedLogOdds[it] ?: 0f } else emptyList()
        val align = snapshot.originAlignment

        return RoomArchiveV1(
            exportedAtEpochMillis = exportedAtEpochMillis,
            roomName = roomName,
            voxelSizeMeters = voxelData.voxelSizeMeters,
            originAlignment = align,
            diffMode = if (includeVoxels) snapshot.diffMode else DiffMode.SCAN_LIVE,
            devicePoseGrid = snapshot.devicePoseGrid,
            devicePoseRoom = snapshot.devicePose,
            metrics = computeMetrics(snapshot),
            stats = snapshot.stats,
            baselineCapturedEpochMillis = if (includeVoxels) baseline?.capturedEpochMillis else null,
            voxelKeysPacked = if (includeVoxels) voxelData.packedKeys.toList() else emptyList(),
            voxelLogOdds = if (includeVoxels) voxelData.logOdds.toList() else emptyList(),
            voxelObservations = if (includeVoxels) voxelData.observations.toList() else emptyList(),
            voxelLayerFlags = if (includeVoxels) voxelData.layerFlags.toList() else emptyList(),
            voxelColorsArgb = if (includeVoxels) voxelData.argbColors.toList() else emptyList(),
            disturbanceKeysPacked = if (includeVoxels && options.includeDiff) voxelData.disturbanceKeys.toList() else emptyList(),
            disturbanceVariances = if (includeVoxels && options.includeDiff) voxelData.disturbanceVariances.toList() else emptyList(),
            baselineKeysPacked = baseKeys,
            baselineLogOdds = baseLo,
            planes = if (options.includePlanes) snapshot.planes else emptyList(),
            trajectoryGrid = if (options.includeTrajectory) snapshot.trajectoryGrid else emptyList(),
            trajectoryRoom = if (options.includeTrajectory) snapshot.trajectoryGrid.map(align::toRoomPoint) else emptyList(),
            changeClusters = if (options.includeDiff) snapshot.changeClusters else emptyList(),
            changeLog = if (options.includeDiff) snapshot.changeLog else emptyList(),
            rfNodes = if (options.includeRf) snapshot.rfNodes else emptyList(),
            wifiHeatmapCells = if (options.includeRf) snapshot.wifiHeatmapCells else emptyList(),
            magneticSamples = if (options.includeRf) snapshot.magneticSamples else emptyList(),
            acousticMarkers = if (options.includeAcoustic) snapshot.acousticMarkers else emptyList(),
            humans = if (options.includeHumans) snapshot.humans else emptyList(),
        )
    }

    fun encode(archive: RoomArchiveV1, prettyPrint: Boolean = false): String {
        val codec = if (prettyPrint) prettyJson else compactJson
        return codec.encodeToString(RoomArchiveV1.serializer(), archive)
    }

    fun decode(jsonText: String): Result<RoomArchiveV1> = runCatching {
        val parsed = compactJson.decodeFromString(RoomArchiveV1.serializer(), jsonText)
        require(parsed.schemaVersion in 1..ROOMSENSE_ARCHIVE_SCHEMA_VERSION) {
            "Unsupported archive schema version ${parsed.schemaVersion}"
        }
        require(parsed.voxelSizeMeters.isFinite() && parsed.voxelSizeMeters in 0.02f..0.50f) {
            "Invalid voxelSizeMeters ${parsed.voxelSizeMeters}"
        }
        parsed
    }

    fun writeToStream(archive: RoomArchiveV1, output: OutputStream, prettyPrint: Boolean = false): Long {
        val bytes = encode(archive, prettyPrint).toByteArray(StandardCharsets.UTF_8)
        output.write(bytes)
        output.flush()
        return bytes.size.toLong()
    }

    fun readFromStream(input: InputStream, maxBytes: Int = 64 * 1024 * 1024): Result<RestoredArchivePayload> =
        runCatching {
            val out = java.io.ByteArrayOutputStream(16 * 1024)
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                require(total <= maxBytes) { "Archive file exceeds ${maxBytes / (1024 * 1024)} MB safety cap" }
                out.write(buf, 0, n)
            }
            val text = String(out.toByteArray(), StandardCharsets.UTF_8)
            val archive = decode(text).getOrThrow()
            toRestoreData(archive)
        }

    fun toRestoreData(archive: RoomArchiveV1): RestoredArchivePayload {
        val count = minOf(
            archive.voxelKeysPacked.size,
            archive.voxelLogOdds.size,
            archive.voxelObservations.size,
            archive.voxelLayerFlags.size,
            archive.voxelColorsArgb.size,
        )
        val distCount = minOf(archive.disturbanceKeysPacked.size, archive.disturbanceVariances.size)
        val voxels = ExportedVoxelData(
            voxelSizeMeters = archive.voxelSizeMeters,
            packedKeys = LongArray(count) { archive.voxelKeysPacked[it] },
            logOdds = FloatArray(count) { archive.voxelLogOdds[it] },
            observations = IntArray(count) { archive.voxelObservations[it] },
            layerFlags = IntArray(count) { archive.voxelLayerFlags[it] },
            argbColors = IntArray(count) { archive.voxelColorsArgb[it] },
            disturbanceKeys = LongArray(distCount) { archive.disturbanceKeysPacked[it] },
            disturbanceVariances = FloatArray(distCount) { archive.disturbanceVariances[it] },
        )
        val baseEpoch = archive.baselineCapturedEpochMillis
        val baseCount = minOf(archive.baselineKeysPacked.size, archive.baselineLogOdds.size)
        val baseline = if (baseEpoch != null && baseCount > 0) {
            val map = HashMap<Long, Float>(baseCount)
            for (i in 0 until baseCount) {
                val lo = archive.baselineLogOdds[i]
                if (lo.isFinite()) map[archive.baselineKeysPacked[i]] = lo
            }
            BaselineSnapshot(
                capturedEpochMillis = baseEpoch,
                voxelSizeMeters = archive.voxelSizeMeters,
                occupiedLogOdds = map,
            )
        } else {
            null
        }
        return RestoredArchivePayload(archive, voxels, baseline)
    }
}
