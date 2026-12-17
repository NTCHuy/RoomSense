package com.roomsense.core.export

import com.roomsense.core.spatial.AcousticEchoMarker
import com.roomsense.core.spatial.ChunkMeshData
import com.roomsense.core.spatial.DetectedPlane
import com.roomsense.core.spatial.HumanPresenceKind
import com.roomsense.core.spatial.HumanPresenceModel
import com.roomsense.core.spatial.PlaneCategory
import com.roomsense.core.spatial.Pose3D
import com.roomsense.core.spatial.Quat
import com.roomsense.core.spatial.RfNodeKind
import com.roomsense.core.spatial.RfNodeModel
import com.roomsense.core.spatial.RoomMapSnapshot
import com.roomsense.core.spatial.Vec3
import com.roomsense.core.spatial.VoxelVisualBucket
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.EnumMap
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

data class GltfExportStats(
    val format: GltfFormat,
    val bytesWritten: Long,
    val nodeCount: Int,
    val triangleCount: Int,
    val vertexCount: Int,
)

/**
 * Pure-JVM, spec-compliant **glTF 2.0** exporter supporting both binary **`.glb`** (default,
 * single-file container for Blender, Three.js, gltf.report, Unity, Godot, and QuickLook) and
 * self-contained embedded-URI **`.gltf`**.
 *
 * Geometry guarantees:
 * - All vertices and normals are transformed from the canonical grid-root frame into
 *   `FrameId.ROOM_WORLD` via `snapshot.originAlignment.roomFromArCore` (right-handed, Y-up,
 *   metric, `-Z` forward — zero axis swizzle required for glTF 2.0).
 * - Preserves outward CCW triangle winding and unit-length normals under rigid SE(3) transforms.
 * - Uses `UNSIGNED_SHORT` (5123) when `vertexCount < 65_535` (reserving `0xFFFF`, the glTF 2.0
 *   primitive restart sentinel) and automatically promotes to `UNSIGNED_INT` (5125) above it.
 * - Pads every `bufferView` to a 4-byte boundary, emits exact `min`/`max` on every `POSITION`
 *   accessor, pads the GLB JSON chunk with ASCII spaces (`0x20`), and pads the BIN chunk with
 *   zero bytes (`0x00`).
 */
object RoomGltfExporter {

    private const val GLB_MAGIC = 0x46546C67       // "glTF" little-endian
    private const val GLB_VERSION = 2
    private const val CHUNK_TYPE_JSON = 0x4E4F534A // "JSON" little-endian
    private const val CHUNK_TYPE_BIN = 0x004E4942  // "BIN\0" little-endian

    private const val TARGET_ARRAY_BUFFER = 34962
    private const val TARGET_ELEMENT_ARRAY_BUFFER = 34963
    private const val COMPONENT_UNSIGNED_SHORT = 5123
    private const val COMPONENT_UNSIGNED_INT = 5125
    private const val COMPONENT_FLOAT = 5126
    private const val MODE_LINE_STRIP = 3
    private const val MODE_TRIANGLES = 4

    fun export(
        snapshot: RoomMapSnapshot,
        roomName: String,
        output: OutputStream,
        format: GltfFormat = GltfFormat.GLB,
        options: ExportOptions = ExportOptions(),
        exportedAtEpochMillis: Long = System.currentTimeMillis(),
    ): Result<GltfExportStats> = runCatching {
        val roomFromGrid = snapshot.originAlignment.roomFromArCore
        val doc = GltfDocumentBuilder(roomName, snapshot, exportedAtEpochMillis)

        // 1. Greedy-meshed voxel geometry grouped by elevation/modality bucket.
        if (options.includeVoxels) {
            val grouped = EnumMap<VoxelVisualBucket, ArrayList<ChunkMeshData>>(VoxelVisualBucket::class.java)
            for (mesh in snapshot.chunkMeshes) {
                if (!mesh.isEmpty) grouped.getOrPut(mesh.bucket) { ArrayList() }.add(mesh)
            }
            for ((bucket, chunks) in grouped) {
                val tri = TriMeshAccumulator()
                for (c in chunks) tri.appendChunk(c, roomFromGrid)
                if (tri.isNotEmpty) {
                    doc.addTriangleNode(
                        name = bucketNodeName(bucket),
                        mesh = tri,
                        material = bucketMaterial(bucket),
                    )
                }
            }
        }

        // 2. Dynamic Diff overlay (ADDED green, REMOVED red ghost).
        if (options.includeDiff && snapshot.hasBaseline) {
            snapshot.diffMeshes.addedMesh?.takeIf { !it.isEmpty }?.let { m ->
                val tri = TriMeshAccumulator().apply { appendChunk(m, roomFromGrid) }
                doc.addTriangleNode(
                    name = "Diff_Added",
                    mesh = tri,
                    material = MaterialSpec("DiffAddedMat", 0.204f, 0.827f, 0.600f, 0.90f, 0.08f, 0.42f, blend = true),
                )
            }
            snapshot.diffMeshes.removedMesh?.takeIf { !it.isEmpty }?.let { m ->
                val tri = TriMeshAccumulator().apply { appendChunk(m, roomFromGrid) }
                doc.addTriangleNode(
                    name = "Diff_Removed",
                    mesh = tri,
                    material = MaterialSpec("DiffRemovedMat", 0.973f, 0.443f, 0.443f, 0.44f, 0.0f, 0.65f, blend = true),
                )
            }
        }

        // 3. Detected ARCore planes (thin double-sided quads or convex polygon fans).
        if (options.includePlanes && snapshot.planes.isNotEmpty()) {
            val byCat = EnumMap<PlaneCategory, ArrayList<DetectedPlane>>(PlaneCategory::class.java)
            for (p in snapshot.planes) byCat.getOrPut(p.category) { ArrayList() }.add(p)
            for ((cat, list) in byCat) {
                val tri = TriMeshAccumulator()
                for (plane in list) appendPlane(tri, plane, roomFromGrid)
                if (tri.isNotEmpty) {
                    doc.addTriangleNode(
                        name = "Planes_${cat.name}",
                        mesh = tri,
                        material = planeMaterial(cat),
                    )
                }
            }
        }

        // 4. Camera trajectory breadcrumb as glTF LINE_STRIP.
        if (options.includeTrajectory && snapshot.trajectoryGrid.size >= 2) {
            val pts = snapshot.trajectoryGrid.map(roomFromGrid::transformPoint)
            doc.addLineStripNode(
                name = "Camera_Trajectory",
                points = pts,
                material = MaterialSpec("TrajectoryMat", 0.133f, 0.827f, 0.933f, 1.0f, 0.0f, 0.5f),
            )
        }

        // 5. RF emitter nodes (compact octahedra with metadata extras).
        if (options.includeRf && snapshot.rfNodes.isNotEmpty()) {
            for (node in snapshot.rfNodes) {
                appendRfNode(doc, node, roomFromGrid)
            }
        }

        // 6. Acoustic echo / NLOS disturbance markers.
        if (options.includeAcoustic && snapshot.acousticMarkers.isNotEmpty()) {
            for ((idx, marker) in snapshot.acousticMarkers.withIndex()) {
                appendAcousticMarker(doc, marker, idx, roomFromGrid)
            }
        }

        // 7. Non-intrusive generic humanoid mannequins (featureless geometry only).
        if (options.includeHumans && snapshot.humans.isNotEmpty()) {
            for (human in snapshot.humans) {
                appendHumanMannequin(doc, human, roomFromGrid)
            }
        }

        check(doc.nodeCount > 0) {
            "Nothing to export — scan a room or load the demo room first"
        }

        val (written, stats) = when (format) {
            GltfFormat.GLB -> doc.writeGlb(output)
            GltfFormat.GLTF_EMBEDDED -> doc.writeGltfEmbedded(output)
        }
        stats.copy(bytesWritten = written)
    }

    private fun bucketNodeName(bucket: VoxelVisualBucket): String = when (bucket) {
        VoxelVisualBucket.FLOOR_LOW -> "Voxels_FloorLow"
        VoxelVisualBucket.MID_STRUCTURE -> "Voxels_MidStructure"
        VoxelVisualBucket.UPPER_WALL -> "Voxels_UpperWall"
        VoxelVisualBucket.ACOUSTIC_FILL -> "Voxels_AcousticFill"
        VoxelVisualBucket.DIFF_ADDED -> "Voxels_DiffAdded"
        VoxelVisualBucket.DIFF_REMOVED -> "Voxels_DiffRemoved"
        VoxelVisualBucket.BASELINE -> "Voxels_Baseline"
    }

    private fun bucketMaterial(bucket: VoxelVisualBucket): MaterialSpec = when (bucket) {
        VoxelVisualBucket.FLOOR_LOW -> MaterialSpec("FloorLowMat", 0.118f, 0.227f, 0.373f, 1.0f, 0.04f, 0.82f)
        VoxelVisualBucket.MID_STRUCTURE -> MaterialSpec("MidStructMat", 0.220f, 0.741f, 0.973f, 1.0f, 0.06f, 0.58f)
        VoxelVisualBucket.UPPER_WALL -> MaterialSpec("UpperWallMat", 0.506f, 0.549f, 0.973f, 1.0f, 0.05f, 0.68f)
        VoxelVisualBucket.ACOUSTIC_FILL -> MaterialSpec("AcousticFillMat", 0.176f, 0.831f, 0.749f, 1.0f, 0.08f, 0.50f)
        VoxelVisualBucket.DIFF_ADDED -> MaterialSpec("DiffAddedMat", 0.204f, 0.827f, 0.600f, 0.90f, 0.08f, 0.42f, blend = true)
        VoxelVisualBucket.DIFF_REMOVED -> MaterialSpec("DiffRemovedMat", 0.973f, 0.443f, 0.443f, 0.44f, 0.0f, 0.65f, blend = true)
        VoxelVisualBucket.BASELINE -> MaterialSpec("BaselineMat", 0.357f, 0.561f, 0.659f, 1.0f, 0.05f, 0.72f)
    }

    private fun planeMaterial(cat: PlaneCategory): MaterialSpec = when (cat) {
        PlaneCategory.FLOOR -> MaterialSpec("PlaneFloorMat", 0.220f, 0.741f, 0.973f, 0.18f, 0.0f, 0.9f, blend = true, doubleSided = true)
        PlaneCategory.WALL -> MaterialSpec("PlaneWallMat", 0.506f, 0.549f, 0.973f, 0.16f, 0.0f, 0.9f, blend = true, doubleSided = true)
        PlaneCategory.CEILING -> MaterialSpec("PlaneCeilingMat", 0.392f, 0.455f, 0.545f, 0.14f, 0.0f, 0.9f, blend = true, doubleSided = true)
        PlaneCategory.HORIZONTAL_SURFACE -> MaterialSpec("PlaneSurfaceMat", 0.055f, 0.647f, 0.914f, 0.25f, 0.0f, 0.7f, blend = true, doubleSided = true)
    }

    private fun appendPlane(tri: TriMeshAccumulator, plane: DetectedPlane, roomFromGrid: Pose3D) {
        val poseRoom = roomFromGrid.compose(plane.centerPose)
        val normal = poseRoom.transformDirection(Vec3.UP).normalized()
        val poly = plane.polygonXZ
        val localPts: List<Vec3> = if (poly.size >= 6) {
            val n = poly.size / 2
            List(n) { i -> Vec3(poly[i * 2], 0f, poly[i * 2 + 1]) }
        } else {
            val hx = plane.extentX * 0.5f
            val hz = plane.extentZ * 0.5f
            if (hx <= 0.01f || hz <= 0.01f) return
            // CCW when viewed from +Y
            listOf(Vec3(-hx, 0f, -hz), Vec3(-hx, 0f, hz), Vec3(hx, 0f, hz), Vec3(hx, 0f, -hz))
        }
        val base = tri.vertexCount
        for (lp in localPts) {
            tri.addVertex(poseRoom.transformPoint(lp), normal)
        }
        // Check signed XZ polygon area so the triangle fan always faces +Y (even if initial edges are collinear).
        var signedArea2 = 0f
        for (i in localPts.indices) {
            val a = localPts[i]
            val b = localPts[(i + 1) % localPts.size]
            signedArea2 += a.z * b.x - a.x * b.z
        }
        val flip = signedArea2 < 0f
        for (i in 1 until localPts.size - 1) {
            if (flip) {
                tri.addTriangle(base, base + i + 1, base + i)
            } else {
                tri.addTriangle(base, base + i, base + i + 1)
            }
        }
    }

    private fun appendRfNode(doc: GltfDocumentBuilder, node: RfNodeModel, roomFromGrid: Pose3D) {
        val center = roomFromGrid.transformPoint(node.estimatedPosition)
        val radius = if (node.kind == RfNodeKind.WIFI_RTT) 0.09f else 0.07f
        val tri = TriMeshAccumulator().apply { addOctahedron(center, radius) }
        val mat = when {
            node.kind == RfNodeKind.WIFI_RTT -> MaterialSpec("RfRttMat", 0.655f, 0.545f, 0.980f, 1.0f, 0.15f, 0.25f)
            node.kind == RfNodeKind.UWB -> MaterialSpec("RfUwbMat", 0.204f, 0.827f, 0.600f, 1.0f, 0.15f, 0.25f)
            node.isPersonalDeviceHint -> MaterialSpec("RfPersonalMat", 0.984f, 0.443f, 0.522f, 1.0f, 0.10f, 0.25f)
            else -> MaterialSpec("RfBleMat", 0.220f, 0.741f, 0.973f, 1.0f, 0.10f, 0.25f)
        }
        val extras = buildJsonObject {
            put("type", "rf_node")
            put("kind", node.kind.name)
            put("id", node.id)
            put("label", node.label)
            put("filteredRssiDbm", node.filteredRssiDbm.toDouble())
            put("uncertaintyRadiusMeters", node.uncertaintyRadiusMeters.toDouble())
            put("isConverged", node.isConverged)
            put("sampleCount", node.sampleCount)
        }
        doc.addTriangleNode(
            name = "RF_${sanitizeFileStem(node.label, node.kind.name)}",
            mesh = tri,
            material = mat,
            extras = extras,
        )
    }

    private fun appendAcousticMarker(
        doc: GltfDocumentBuilder,
        marker: AcousticEchoMarker,
        index: Int,
        roomFromGrid: Pose3D,
    ) {
        val center = roomFromGrid.transformPoint(marker.position)
        val radius = if (marker.isDisturbance) 0.085f else 0.055f
        val tri = TriMeshAccumulator().apply { addOctahedron(center, radius) }
        val mat = if (marker.isDisturbance) {
            MaterialSpec("AcousticDisturbMat", 0.984f, 0.749f, 0.141f, 0.92f, 0.15f, 0.25f, blend = true)
        } else {
            MaterialSpec("AcousticEchoMat", 0.176f, 0.831f, 0.749f, 0.92f, 0.12f, 0.25f, blend = true)
        }
        val extras = buildJsonObject {
            put("type", if (marker.isDisturbance) "acoustic_disturbance" else "acoustic_echo")
            put("rangeMeters", marker.rangeMeters.toDouble())
            put("snrDb", marker.snrDb.toDouble())
            put("variance", marker.variance.toDouble())
        }
        doc.addTriangleNode(
            name = if (marker.isDisturbance) "Sonar_Disturbance_$index" else "Sonar_Echo_$index",
            mesh = tri,
            material = mat,
            extras = extras,
        )
    }

    private fun appendHumanMannequin(
        doc: GltfDocumentBuilder,
        human: HumanPresenceModel,
        roomFromGrid: Pose3D,
    ) {
        val isNlos = human.kind == HumanPresenceKind.INFERRED_NLOS_SILHOUETTE
        val scale = (human.estimatedHeightMeters / 1.70f).coerceIn(0.75f, 1.22f)
        val tri = TriMeshAccumulator()
        val lm = if (human.landmarksRoom.size >= 33) {
            human.landmarksRoom
        } else if (human.landmarksGrid.size >= 33) {
            human.landmarksGrid.map(roomFromGrid::transformPoint)
        } else {
            emptyList()
        }

        if (lm.size >= 33 && !isNlos) {
            // Articulated generic mannequin from 33 MediaPipe room-space landmarks.
            val shoulderMid = (lm[11] + lm[12]) * 0.5f
            val hipMid = (lm[23] + lm[24]) * 0.5f
            val nose = lm[0]
            val headCenter = nose.lerp((lm[7] + lm[8]) * 0.5f, 0.45f)
            tri.addSphere(headCenter, 0.095f * scale, rings = 6, sectors = 10)
            tri.addOrientedBoxSegment(shoulderMid, headCenter - Vec3(0f, 0.07f * scale, 0f), 0.048f * scale, 0.048f * scale)
            tri.addOrientedBoxSegment(hipMid, shoulderMid, 0.14f * scale, 0.085f * scale)
            tri.addOrientedBoxSegment(lm[11], lm[13], 0.045f * scale, 0.045f * scale)
            tri.addOrientedBoxSegment(lm[13], lm[15], 0.036f * scale, 0.036f * scale)
            tri.addOrientedBoxSegment(lm[12], lm[14], 0.045f * scale, 0.045f * scale)
            tri.addOrientedBoxSegment(lm[14], lm[16], 0.036f * scale, 0.036f * scale)
            tri.addOrientedBoxSegment(lm[23], lm[25], 0.062f * scale, 0.062f * scale)
            tri.addOrientedBoxSegment(lm[25], lm[27], 0.045f * scale, 0.045f * scale)
            tri.addOrientedBoxSegment(lm[24], lm[26], 0.062f * scale, 0.062f * scale)
            tri.addOrientedBoxSegment(lm[26], lm[28], 0.045f * scale, 0.045f * scale)
        } else {
            // Stylized featureless standing mannequin anchored at rootPose (feet at Y, facing -Z).
            val rootRoom = roomFromGrid.compose(human.rootPose)
            fun p(x: Float, y: Float, z: Float): Vec3 = rootRoom.transformPoint(Vec3(x * scale, y * scale, z * scale))
            tri.addSphere(p(0f, 1.59f, 0f), 0.10f * scale, rings = 6, sectors = 10)
            tri.addBoxInFrame(rootRoom, Vec3(0f, 1.16f * scale, 0f), Vec3(0.155f * scale, 0.26f * scale, 0.092f * scale))
            tri.addBoxInFrame(rootRoom, Vec3(-0.10f * scale, 0.46f * scale, 0f), Vec3(0.062f * scale, 0.44f * scale, 0.062f * scale))
            tri.addBoxInFrame(rootRoom, Vec3(0.10f * scale, 0.46f * scale, 0f), Vec3(0.062f * scale, 0.44f * scale, 0.062f * scale))
            tri.addBoxInFrame(rootRoom, Vec3(-0.205f * scale, 1.09f * scale, 0f), Vec3(0.045f * scale, 0.29f * scale, 0.045f * scale))
            tri.addBoxInFrame(rootRoom, Vec3(0.205f * scale, 1.09f * scale, 0f), Vec3(0.045f * scale, 0.29f * scale, 0.045f * scale))
        }

        val mat = if (isNlos) {
            MaterialSpec("HumanNlosMat", 0.984f, 0.749f, 0.141f, 0.44f, 0.0f, 0.60f, blend = true)
        } else {
            MaterialSpec("HumanLosMat", 0.800f, 0.890f, 0.973f, 0.92f, 0.04f, 0.42f, blend = true)
        }
        val extras = buildJsonObject {
            put("type", "generic_human_presence")
            put("trackId", human.trackId)
            put("kind", human.kind.name)
            put("posture", human.postureLabel)
            put("confidence", human.confidence.toDouble())
            put("estimatedHeightMeters", human.estimatedHeightMeters.toDouble())
            put("isOccluded", human.isOccluded)
        }
        doc.addTriangleNode(
            name = "Human_${sanitizeFileStem(human.trackId, "P")}",
            mesh = tri,
            material = mat,
            extras = extras,
        )
    }

    private data class MaterialSpec(
        val name: String,
        val r: Float,
        val g: Float,
        val b: Float,
        val a: Float,
        val metallic: Float,
        val roughness: Float,
        val blend: Boolean = false,
        val doubleSided: Boolean = false,
    )

    private data class BufferViewDef(val offset: Int, val length: Int, val target: Int)

    private data class AccessorDef(
        val bufferView: Int,
        val componentType: Int,
        val count: Int,
        val type: String,
        val min: FloatArray? = null,
        val max: FloatArray? = null,
    )

    private data class MeshDef(
        val name: String,
        val positionAccessor: Int,
        val normalAccessor: Int?,
        val indexAccessor: Int?,
        val materialIndex: Int,
        val mode: Int,
    )

    private data class NodeDef(val name: String, val meshIndex: Int, val extras: JsonObject?)

    private class GltfDocumentBuilder(
        private val roomName: String,
        private val snapshot: RoomMapSnapshot,
        private val exportedAtEpochMillis: Long,
    ) {
        private val bin = ByteArrayOutputStream(64 * 1024)
        private val bufferViews = ArrayList<BufferViewDef>()
        private val accessors = ArrayList<AccessorDef>()
        private val materials = ArrayList<MaterialSpec>()
        private val materialIndexByName = LinkedHashMap<String, Int>()
        private val meshes = ArrayList<MeshDef>()
        private val nodes = ArrayList<NodeDef>()

        var totalTriangles = 0
            private set
        var totalVertices = 0
            private set
        val nodeCount: Int get() = nodes.size

        private fun internMaterial(spec: MaterialSpec): Int =
            materialIndexByName.getOrPut(spec.name) {
                materials.add(spec)
                materials.size - 1
            }

        private fun padBin4() {
            while ((bin.size() and 3) != 0) bin.write(0)
        }

        private fun appendBytes(bytes: ByteArray, target: Int): Int {
            padBin4()
            val offset = bin.size()
            bin.write(bytes)
            bufferViews.add(BufferViewDef(offset, bytes.size, target))
            return bufferViews.size - 1
        }

        fun addTriangleNode(
            name: String,
            mesh: TriMeshAccumulator,
            material: MaterialSpec,
            extras: JsonObject? = null,
        ) {
            if (!mesh.isNotEmpty) return
            val vCount = mesh.vertexCount
            val posArr = mesh.positionsArray()
            val normArr = mesh.normalsArray()
            val idxArr = mesh.indicesArray()

            val min = floatArrayOf(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY)
            val max = floatArrayOf(Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY)
            val posBuf = ByteBuffer.allocate(posArr.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            var i = 0
            while (i + 2 < posArr.size) {
                val x = finiteOrZero(posArr[i])
                val y = finiteOrZero(posArr[i + 1])
                val z = finiteOrZero(posArr[i + 2])
                if (x < min[0]) min[0] = x; if (x > max[0]) max[0] = x
                if (y < min[1]) min[1] = y; if (y > max[1]) max[1] = y
                if (z < min[2]) min[2] = z; if (z > max[2]) max[2] = z
                posBuf.putFloat(x); posBuf.putFloat(y); posBuf.putFloat(z)
                i += 3
            }

            val normBuf = ByteBuffer.allocate(normArr.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            i = 0
            while (i + 2 < normArr.size) {
                val nx = finiteOrZero(normArr[i])
                val ny = finiteOrZero(normArr[i + 1])
                val nz = finiteOrZero(normArr[i + 2])
                val len = sqrt(nx * nx + ny * ny + nz * nz)
                if (len > 1e-6f) {
                    normBuf.putFloat(nx / len); normBuf.putFloat(ny / len); normBuf.putFloat(nz / len)
                } else {
                    normBuf.putFloat(0f); normBuf.putFloat(1f); normBuf.putFloat(0f)
                }
                i += 3
            }

            val posBv = appendBytes(posBuf.array(), TARGET_ARRAY_BUFFER)
            val posAcc = addAccessor(AccessorDef(posBv, COMPONENT_FLOAT, vCount, "VEC3", min, max))

            val normBv = appendBytes(normBuf.array(), TARGET_ARRAY_BUFFER)
            val normAcc = addAccessor(AccessorDef(normBv, COMPONENT_FLOAT, vCount, "VEC3"))

            // glTF 2.0 reserves 0xFFFF (65535) as the primitive restart index for UNSIGNED_SHORT.
            val useU32 = vCount >= 65_535
            val idxBv: Int
            val idxComp: Int
            if (useU32) {
                val idxBuf = ByteBuffer.allocate(idxArr.size * 4).order(ByteOrder.LITTLE_ENDIAN)
                for (idx in idxArr) idxBuf.putInt(idx)
                idxBv = appendBytes(idxBuf.array(), TARGET_ELEMENT_ARRAY_BUFFER)
                idxComp = COMPONENT_UNSIGNED_INT
            } else {
                val idxBuf = ByteBuffer.allocate(idxArr.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                for (idx in idxArr) idxBuf.putShort(idx.toShort())
                idxBv = appendBytes(idxBuf.array(), TARGET_ELEMENT_ARRAY_BUFFER)
                idxComp = COMPONENT_UNSIGNED_SHORT
            }
            val idxAcc = addAccessor(AccessorDef(idxBv, idxComp, idxArr.size, "SCALAR"))

            val matIdx = internMaterial(material)
            meshes.add(MeshDef(name, posAcc, normAcc, idxAcc, matIdx, MODE_TRIANGLES))
            nodes.add(NodeDef(name, meshes.size - 1, extras))
            totalVertices += vCount
            totalTriangles += idxArr.size / 3
        }

        fun addLineStripNode(name: String, points: List<Vec3>, material: MaterialSpec) {
            if (points.size < 2) return
            val min = floatArrayOf(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY)
            val max = floatArrayOf(Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY)
            val posBuf = ByteBuffer.allocate(points.size * 12).order(ByteOrder.LITTLE_ENDIAN)
            for (pt in points) {
                val x = finiteOrZero(pt.x); val y = finiteOrZero(pt.y); val z = finiteOrZero(pt.z)
                if (x < min[0]) min[0] = x; if (x > max[0]) max[0] = x
                if (y < min[1]) min[1] = y; if (y > max[1]) max[1] = y
                if (z < min[2]) min[2] = z; if (z > max[2]) max[2] = z
                posBuf.putFloat(x); posBuf.putFloat(y); posBuf.putFloat(z)
            }
            val posBv = appendBytes(posBuf.array(), TARGET_ARRAY_BUFFER)
            val posAcc = addAccessor(AccessorDef(posBv, COMPONENT_FLOAT, points.size, "VEC3", min, max))
            val matIdx = internMaterial(material)
            meshes.add(MeshDef(name, posAcc, null, null, matIdx, MODE_LINE_STRIP))
            nodes.add(NodeDef(name, meshes.size - 1, null))
            totalVertices += points.size
        }

        private fun addAccessor(def: AccessorDef): Int {
            accessors.add(def)
            return accessors.size - 1
        }

        private fun buildJson(embeddedBinBytes: ByteArray?): String {
            val metrics = RoomJsonExporter.computeMetrics(snapshot)
            val root = buildJsonObject {
                putJsonObject("asset") {
                    put("version", "2.0")
                    put("generator", "RoomSense $ROOMSENSE_EXPORT_APP_VERSION")
                }
                put("scene", 0)
                putJsonArray("scenes") {
                    add(
                        buildJsonObject {
                            put("name", roomName)
                            putJsonArray("nodes") {
                                for (i in nodes.indices) add(i)
                            }
                            putJsonObject("extras") {
                                put("roomName", roomName)
                                put("exportedAtEpochMillis", exportedAtEpochMillis)
                                put("coordinateSystem", "ROOM_WORLD right-handed Y-up meters (-Z forward)")
                                put("voxelSizeMeters", snapshot.stats.voxelSizeMeters.toDouble())
                                put("occupiedVoxels", snapshot.stats.occupiedVoxels)
                                put("baselineVoxels", snapshot.stats.baselineVoxels)
                                put("estimatedFloorAreaM2", metrics.estimatedFloorAreaM2.toDouble())
                                putJsonArray("dimensionsMeters") {
                                    add(metrics.dimensionsMeters.x.toDouble())
                                    add(metrics.dimensionsMeters.y.toDouble())
                                    add(metrics.dimensionsMeters.z.toDouble())
                                }
                            }
                        },
                    )
                }
                putJsonArray("nodes") {
                    for (n in nodes) {
                        add(
                            buildJsonObject {
                                put("name", n.name)
                                put("mesh", n.meshIndex)
                                if (n.extras != null) put("extras", n.extras)
                            },
                        )
                    }
                }
                putJsonArray("materials") {
                    for (m in materials) {
                        add(
                            buildJsonObject {
                                put("name", m.name)
                                putJsonObject("pbrMetallicRoughness") {
                                    putJsonArray("baseColorFactor") {
                                        add(m.r.toDouble()); add(m.g.toDouble())
                                        add(m.b.toDouble()); add(m.a.toDouble())
                                    }
                                    put("metallicFactor", m.metallic.toDouble())
                                    put("roughnessFactor", m.roughness.toDouble())
                                }
                                if (m.blend) put("alphaMode", "BLEND")
                                if (m.doubleSided) put("doubleSided", true)
                            },
                        )
                    }
                }
                putJsonArray("meshes") {
                    for (m in meshes) {
                        add(
                            buildJsonObject {
                                put("name", m.name)
                                putJsonArray("primitives") {
                                    add(
                                        buildJsonObject {
                                            putJsonObject("attributes") {
                                                put("POSITION", m.positionAccessor)
                                                if (m.normalAccessor != null) put("NORMAL", m.normalAccessor)
                                            }
                                            if (m.indexAccessor != null) put("indices", m.indexAccessor)
                                            put("material", m.materialIndex)
                                            if (m.mode != MODE_TRIANGLES) put("mode", m.mode)
                                        },
                                    )
                                }
                            },
                        )
                    }
                }
                putJsonArray("accessors") {
                    for (a in accessors) {
                        add(
                            buildJsonObject {
                                put("bufferView", a.bufferView)
                                put("componentType", a.componentType)
                                put("count", a.count)
                                put("type", a.type)
                                if (a.min != null) {
                                    putJsonArray("min") { a.min.forEach { add(it.toDouble()) } }
                                }
                                if (a.max != null) {
                                    putJsonArray("max") { a.max.forEach { add(it.toDouble()) } }
                                }
                            },
                        )
                    }
                }
                putJsonArray("bufferViews") {
                    for (bv in bufferViews) {
                        add(
                            buildJsonObject {
                                put("buffer", 0)
                                put("byteOffset", bv.offset)
                                put("byteLength", bv.length)
                                put("target", bv.target)
                            },
                        )
                    }
                }
                putJsonArray("buffers") {
                    add(
                        buildJsonObject {
                            put("byteLength", bin.size())
                            if (embeddedBinBytes != null) {
                                val b64 = Base64.getEncoder().encodeToString(embeddedBinBytes)
                                put("uri", "data:application/octet-stream;base64,$b64")
                            }
                        },
                    )
                }
            }
            return root.toString()
        }

        fun writeGlb(output: OutputStream): Pair<Long, GltfExportStats> {
            padBin4()
            val binBytes = bin.toByteArray()
            val jsonRaw = buildJson(embeddedBinBytes = null).toByteArray(StandardCharsets.UTF_8)
            val jsonPad = (4 - (jsonRaw.size and 3)) and 3
            val jsonChunkLen = jsonRaw.size + jsonPad
            val totalLen = 12 + 8 + jsonChunkLen + 8 + binBytes.size

            val header = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(GLB_MAGIC)
                putInt(GLB_VERSION)
                putInt(totalLen)
                putInt(jsonChunkLen)
                putInt(CHUNK_TYPE_JSON)
            }.array()
            output.write(header)
            output.write(jsonRaw)
            for (k in 0 until jsonPad) output.write(0x20) // ASCII space padding per glTF 2.0 spec

            val binHeader = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(binBytes.size)
                putInt(CHUNK_TYPE_BIN)
            }.array()
            output.write(binHeader)
            output.write(binBytes)
            output.flush()

            return totalLen.toLong() to GltfExportStats(
                format = GltfFormat.GLB,
                bytesWritten = totalLen.toLong(),
                nodeCount = nodeCount,
                triangleCount = totalTriangles,
                vertexCount = totalVertices,
            )
        }

        fun writeGltfEmbedded(output: OutputStream): Pair<Long, GltfExportStats> {
            val binBytes = bin.toByteArray()
            val jsonBytes = buildJson(embeddedBinBytes = binBytes).toByteArray(StandardCharsets.UTF_8)
            output.write(jsonBytes)
            output.flush()
            return jsonBytes.size.toLong() to GltfExportStats(
                format = GltfFormat.GLTF_EMBEDDED,
                bytesWritten = jsonBytes.size.toLong(),
                nodeCount = nodeCount,
                triangleCount = totalTriangles,
                vertexCount = totalVertices,
            )
        }

        private fun finiteOrZero(v: Float): Float = if (v.isFinite()) v else 0f
    }

    private class TriMeshAccumulator {
        private var pos = FloatArray(192)
        private var posLen = 0
        private var norm = FloatArray(192)
        private var normLen = 0
        private var idx = IntArray(192)
        private var idxLen = 0

        val vertexCount: Int get() = posLen / 3
        val isNotEmpty: Boolean get() = idxLen >= 3

        fun positionsArray(): FloatArray = pos.copyOf(posLen)
        fun normalsArray(): FloatArray = norm.copyOf(normLen)
        fun indicesArray(): IntArray = idx.copyOf(idxLen)

        private fun ensurePos(extra: Int) {
            if (posLen + extra <= pos.size) return
            var cap = pos.size * 2
            while (cap < posLen + extra) cap *= 2
            pos = pos.copyOf(cap)
            norm = norm.copyOf(cap)
        }

        private fun ensureIdx(extra: Int) {
            if (idxLen + extra <= idx.size) return
            var cap = idx.size * 2
            while (cap < idxLen + extra) cap *= 2
            idx = idx.copyOf(cap)
        }

        fun addVertex(p: Vec3, n: Vec3): Int {
            val id = vertexCount
            ensurePos(3)
            pos[posLen] = p.x; pos[posLen + 1] = p.y; pos[posLen + 2] = p.z
            posLen += 3
            norm[normLen] = n.x; norm[normLen + 1] = n.y; norm[normLen + 2] = n.z
            normLen += 3
            return id
        }

        fun addTriangle(a: Int, b: Int, c: Int) {
            ensureIdx(3)
            idx[idxLen] = a; idx[idxLen + 1] = b; idx[idxLen + 2] = c
            idxLen += 3
        }

        fun appendChunk(chunk: ChunkMeshData, roomFromGrid: Pose3D) {
            val base = vertexCount
            val cp = chunk.positions
            val cn = chunk.normals
            val vc = chunk.vertexCount
            ensurePos(vc * 3)
            var i = 0
            while (i < vc * 3) {
                val p = roomFromGrid.transformPoint(Vec3(cp[i], cp[i + 1], cp[i + 2]))
                val n = roomFromGrid.transformDirection(Vec3(cn[i], cn[i + 1], cn[i + 2])).normalized()
                pos[posLen] = p.x; pos[posLen + 1] = p.y; pos[posLen + 2] = p.z
                posLen += 3
                norm[normLen] = n.x; norm[normLen + 1] = n.y; norm[normLen + 2] = n.z
                normLen += 3
                i += 3
            }
            val ci = chunk.indices
            ensureIdx(ci.size)
            for (k in ci.indices) {
                idx[idxLen++] = base + ci[k]
            }
        }

        fun addFlatTri(a: Vec3, b: Vec3, c: Vec3) {
            val n = (b - a).cross(c - a).normalized()
            val ia = addVertex(a, n)
            val ib = addVertex(b, n)
            val ic = addVertex(c, n)
            addTriangle(ia, ib, ic)
        }

        fun addFlatQuad(a: Vec3, b: Vec3, c: Vec3, d: Vec3) {
            val n = (b - a).cross(c - a).normalized()
            val ia = addVertex(a, n)
            val ib = addVertex(b, n)
            val ic = addVertex(c, n)
            val id = addVertex(d, n)
            addTriangle(ia, ib, ic)
            addTriangle(ia, ic, id)
        }

        fun addOctahedron(center: Vec3, r: Float) {
            val px = center + Vec3(r, 0f, 0f)
            val nx = center + Vec3(-r, 0f, 0f)
            val py = center + Vec3(0f, r, 0f)
            val ny = center + Vec3(0f, -r, 0f)
            val pz = center + Vec3(0f, 0f, r)
            val nz = center + Vec3(0f, 0f, -r)
            addFlatTri(py, pz, px)
            addFlatTri(py, px, nz)
            addFlatTri(py, nz, nx)
            addFlatTri(py, nx, pz)
            addFlatTri(ny, px, pz)
            addFlatTri(ny, nz, px)
            addFlatTri(ny, nx, nz)
            addFlatTri(ny, pz, nx)
        }

        fun addBoxInFrame(frame: Pose3D, localCenter: Vec3, halfExtents: Vec3) {
            val hx = halfExtents.x; val hy = halfExtents.y; val hz = halfExtents.z
            fun v(x: Float, y: Float, z: Float): Vec3 = frame.transformPoint(localCenter + Vec3(x, y, z))
            val c000 = v(-hx, -hy, -hz); val c100 = v(hx, -hy, -hz)
            val c110 = v(hx, hy, -hz); val c010 = v(-hx, hy, -hz)
            val c001 = v(-hx, -hy, hz); val c101 = v(hx, -hy, hz)
            val c111 = v(hx, hy, hz); val c011 = v(-hx, hy, hz)
            addFlatQuad(c001, c101, c111, c011) // +Z
            addFlatQuad(c100, c000, c010, c110) // -Z
            addFlatQuad(c101, c100, c110, c111) // +X
            addFlatQuad(c000, c001, c011, c010) // -X
            addFlatQuad(c011, c111, c110, c010) // +Y
            addFlatQuad(c000, c100, c101, c001) // -Y
        }

        fun addOrientedBoxSegment(a: Vec3, b: Vec3, rx: Float, rz: Float) {
            val diff = b - a
            val len = diff.length()
            if (len < 1e-3f) return
            val mid = (a + b) * 0.5f
            val hy = len * 0.5f
            val rot = quatFromUpTo(diff / len)
            fun v(x: Float, y: Float, z: Float): Vec3 = mid + rot.rotate(Vec3(x, y, z))
            val c000 = v(-rx, -hy, -rz); val c100 = v(rx, -hy, -rz)
            val c110 = v(rx, hy, -rz); val c010 = v(-rx, hy, -rz)
            val c001 = v(-rx, -hy, rz); val c101 = v(rx, -hy, rz)
            val c111 = v(rx, hy, rz); val c011 = v(-rx, hy, rz)
            // 6 outward CCW faces
            addFlatQuad(c001, c101, c111, c011) // +Z
            addFlatQuad(c100, c000, c010, c110) // -Z
            addFlatQuad(c101, c100, c110, c111) // +X
            addFlatQuad(c000, c001, c011, c010) // -X
            addFlatQuad(c011, c111, c110, c010) // +Y
            addFlatQuad(c000, c100, c101, c001) // -Y
        }

        fun addSphere(center: Vec3, radius: Float, rings: Int, sectors: Int) {
            val base = vertexCount
            for (r in 0..rings) {
                val phi = PI * r.toDouble() / rings.toDouble()
                val sinPhi = sin(phi).toFloat()
                val cosPhi = cos(phi).toFloat()
                for (s in 0..sectors) {
                    val theta = 2.0 * PI * s.toDouble() / sectors.toDouble()
                    val nx = sinPhi * cos(theta).toFloat()
                    val ny = cosPhi
                    val nz = sinPhi * sin(theta).toFloat()
                    addVertex(center + Vec3(nx * radius, ny * radius, nz * radius), Vec3(nx, ny, nz))
                }
            }
            val stride = sectors + 1
            for (r in 0 until rings) {
                for (s in 0 until sectors) {
                    val i0 = base + r * stride + s
                    val i1 = i0 + stride
                    val i2 = i1 + 1
                    val i3 = i0 + 1
                    // CCW outward winding for (sinPhi*cosTheta, cosPhi, sinPhi*sinTheta)
                    if (r != 0) addTriangle(i0, i3, i1)
                    if (r != rings - 1) addTriangle(i3, i2, i1)
                }
            }
        }

        private fun quatFromUpTo(unitDir: Vec3): Quat {
            val dot = unitDir.y.coerceIn(-1f, 1f)
            if (dot > 0.9999f) return Quat.IDENTITY
            if (dot < -0.9999f) return Quat(1f, 0f, 0f, 0f)
            val axis = Vec3.UP.cross(unitDir)
            return Quat(axis.x, axis.y, axis.z, 1f + dot).normalized()
        }
    }
}
