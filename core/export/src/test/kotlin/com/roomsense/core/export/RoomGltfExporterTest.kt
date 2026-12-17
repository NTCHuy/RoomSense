package com.roomsense.core.export

import com.roomsense.core.spatial.ChunkMeshData
import com.roomsense.core.spatial.FrameId
import com.roomsense.core.spatial.Pose3D
import com.roomsense.core.spatial.Quat
import com.roomsense.core.spatial.RoomMapEngine
import com.roomsense.core.spatial.RoomMapSnapshot
import com.roomsense.core.spatial.Vec3
import com.roomsense.core.spatial.VoxelGridConfig
import com.roomsense.core.spatial.VoxelVisualBucket
import com.roomsense.core.spatial.WorldOriginAlignment
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import kotlin.math.abs

class RoomGltfExporterTest {

    @Test
    fun exportsValidSpecCompliantGlbWithAlignmentAndPadding() {
        val engine = RoomMapEngine(VoxelGridConfig.BALANCED_8CM)
        engine.loadDemoRoom(nowNanos = 1_000_000L, epochMillis = 2_000_000L)
        engine.recenterOrigin(2_000_100L) // verify non-identity ROOM_WORLD transform
        val snap = engine.snapshot.value

        val baos = ByteArrayOutputStream()
        val stats = RoomGltfExporter.export(
            snapshot = snap,
            roomName = "Studio-GLB",
            output = baos,
            format = GltfFormat.GLB,
            options = ExportOptions(),
            exportedAtEpochMillis = 2_000_200L,
        ).getOrThrow()

        val bytes = baos.toByteArray()
        assertEquals(bytes.size.toLong(), stats.bytesWritten)
        assertEquals(0, bytes.size % 4)
        assertTrue(stats.triangleCount > 500)
        assertTrue(stats.nodeCount >= 8)

        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0x46546C67, buf.int) // "glTF"
        assertEquals(2, buf.int)
        assertEquals(bytes.size, buf.int)

        val jsonLen = buf.int
        assertEquals(0x4E4F534A, buf.int) // "JSON"
        assertEquals(0, jsonLen % 4)
        val jsonBytes = ByteArray(jsonLen)
        buf.get(jsonBytes)

        val binLen = buf.int
        assertEquals(0x004E4942, buf.int) // "BIN\0"
        assertEquals(0, binLen % 4)
        assertEquals(bytes.size, 12 + 8 + jsonLen + 8 + binLen)

        val root = Json.parseToJsonElement(String(jsonBytes, StandardCharsets.UTF_8).trimEnd()).jsonObject
        assertEquals("2.0", root["asset"]!!.jsonObject["version"]!!.jsonPrimitive.content)
        assertEquals(binLen, root["buffers"]!!.jsonArray[0].jsonObject["byteLength"]!!.jsonPrimitive.int)

        val bvs = root["bufferViews"]!!.jsonArray
        for (bv in bvs) {
            val o = bv.jsonObject
            assertEquals("bufferView byteOffset must be 4-byte aligned", 0, o["byteOffset"]!!.jsonPrimitive.int % 4)
            assertTrue(o["byteOffset"]!!.jsonPrimitive.int + o["byteLength"]!!.jsonPrimitive.int <= binLen)
        }

        // Verify at least one LINE_STRIP (trajectory) and at least one Human & RF node exist
        val nodeNames = root["nodes"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
        assertTrue(nodeNames.any { it.startsWith("Voxels_") })
        assertTrue(nodeNames.any { it == "Camera_Trajectory" })
        assertTrue(nodeNames.any { it.startsWith("RF_") })
        assertTrue(nodeNames.any { it.startsWith("Human_") })
    }

    @Test
    fun exportsEmbeddedGltfAndRejectsEmptyRoom() {
        val empty = RoomMapSnapshot()
        val fail = RoomGltfExporter.export(empty, "empty", ByteArrayOutputStream())
        assertTrue(fail.isFailure)

        val quad = ChunkMeshData(
            chunkPackedKey = 1L,
            bucket = VoxelVisualBucket.MID_STRUCTURE,
            dirtyVersion = 1L,
            positions = floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 1f, 0f, -1f, 0f, 0f, -1f),
            normals = floatArrayOf(0f, 1f, 0f, 0f, 1f, 0f, 0f, 1f, 0f, 0f, 1f, 0f),
            indices = intArrayOf(0, 1, 2, 0, 2, 3),
        )
        val shifted = RoomMapSnapshot(
            originAlignment = WorldOriginAlignment(Pose3D(Vec3(10f, 2f, -3f), Quat.IDENTITY, frameId = FrameId.ROOM_WORLD)),
            chunkMeshes = listOf(quad),
        )
        val baos = ByteArrayOutputStream()
        RoomGltfExporter.export(shifted, "shifted", baos, format = GltfFormat.GLTF_EMBEDDED).getOrThrow()
        val root = Json.parseToJsonElement(baos.toString(StandardCharsets.UTF_8.name())).jsonObject
        val uri = root["buffers"]!!.jsonArray[0].jsonObject["uri"]!!.jsonPrimitive.content
        assertTrue(uri.startsWith("data:application/octet-stream;base64,"))

        val posAcc = root["accessors"]!!.jsonArray[0].jsonObject
        val min = posAcc["min"]!!.jsonArray.map { it.jsonPrimitive.double }
        val max = posAcc["max"]!!.jsonArray.map { it.jsonPrimitive.double }
        assertTrue(abs(min[0] - 10.0) < 1e-4 && abs(max[0] - 11.0) < 1e-4)
        assertTrue(abs(min[1] - 2.0) < 1e-4 && abs(max[1] - 2.0) < 1e-4)
        assertTrue(abs(min[2] - (-4.0)) < 1e-4 && abs(max[2] - (-3.0)) < 1e-4)
    }

    @Test
    fun promotesIndexAccessorToUnsignedIntAt65535VertexBoundary() {
        val vCount = 65_535
        val positions = FloatArray(vCount * 3) { i -> (i % 3) * 0.01f }
        val normals = FloatArray(vCount * 3) { i -> if (i % 3 == 1) 1f else 0f }
        val indices = intArrayOf(0, 1, 2)
        val huge = RoomMapSnapshot(
            chunkMeshes = listOf(ChunkMeshData(1L, VoxelVisualBucket.FLOOR_LOW, 1L, positions, normals, indices)),
        )
        val baos = ByteArrayOutputStream()
        RoomGltfExporter.export(huge, "huge", baos, format = GltfFormat.GLTF_EMBEDDED).getOrThrow()
        val root = Json.parseToJsonElement(baos.toString(StandardCharsets.UTF_8.name())).jsonObject
        val idxAcc = root["accessors"]!!.jsonArray[2].jsonObject
        assertEquals(5125, idxAcc["componentType"]!!.jsonPrimitive.int) // UNSIGNED_INT
    }
}
