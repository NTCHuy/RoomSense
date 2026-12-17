package com.roomsense.core.export

import com.roomsense.core.spatial.DiffMode
import com.roomsense.core.spatial.RoomMapEngine
import com.roomsense.core.spatial.VoxelGridConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class RoomJsonExporterTest {

    @Test
    fun roundTripDemoRoomArchivePreservesVoxelsDiffAndLayersWithoutDuplicateLog() {
        val src = RoomMapEngine(VoxelGridConfig.BALANCED_8CM)
        src.loadDemoRoom(nowNanos = 5_000_000_000L, epochMillis = 1_760_000_000_000L)
        val snap = src.snapshot.value
        val (voxels, baseline) = src.exportGridAndBaseline()
        assertNotNull(baseline)
        assertTrue(voxels.size > 100)

        val archive = RoomJsonExporter.buildArchive(
            roomName = "studio-roundtrip",
            snapshot = snap,
            voxelData = voxels,
            baseline = baseline,
            options = ExportOptions(prettyPrintJson = false),
            exportedAtEpochMillis = 1_760_000_050_000L,
        )
        assertEquals(ROOMSENSE_ARCHIVE_SCHEMA_VERSION, archive.schemaVersion)
        assertTrue(archive.metrics.dimensionsMeters.x > 3.5f)
        assertTrue(archive.metrics.dimensionsMeters.z > 2.8f)
        assertTrue(archive.metrics.estimatedFloorAreaM2 > 10f)

        val baos = ByteArrayOutputStream()
        val byteLen = RoomJsonExporter.writeToStream(archive, baos, prettyPrint = false)
        assertTrue(byteLen > 1_000L)

        val restored = RoomJsonExporter.readFromStream(ByteArrayInputStream(baos.toByteArray())).getOrThrow()
        val dst = RoomMapEngine(VoxelGridConfig.COARSE_10CM) // intentionally different initial resolution
        dst.restoreRoom(
            voxelData = restored.voxelData,
            baselineSnapshot = restored.baseline,
            originAlignment = restored.archive.originAlignment,
            diffMode = restored.archive.diffMode,
            devicePoseGrid = restored.archive.devicePoseGrid,
            planes = restored.archive.planes,
            trajectoryGrid = restored.archive.trajectoryGrid,
            rfNodes = restored.archive.rfNodes,
            wifiHeatmapCells = restored.archive.wifiHeatmapCells,
            magneticSamples = restored.archive.magneticSamples,
            acousticMarkers = restored.archive.acousticMarkers,
            humansGrid = restored.archive.humans,
            changeLogNewestFirst = restored.archive.changeLog,
            nowNanos = 9_000_000_000L,
            epochMillis = 1_760_000_090_000L,
        )

        val dstSnap = dst.snapshot.value
        assertEquals(0.08f, dstSnap.stats.voxelSizeMeters, 1e-5f)
        assertEquals(snap.stats.occupiedVoxels, dstSnap.stats.occupiedVoxels)
        assertEquals(snap.stats.baselineVoxels, dstSnap.stats.baselineVoxels)
        assertEquals(snap.stats.addedVoxels, dstSnap.stats.addedVoxels)
        assertEquals(snap.stats.removedVoxels, dstSnap.stats.removedVoxels)
        assertEquals(DiffMode.COMPARE_DIFF, dstSnap.diffMode)
        assertEquals(snap.planes.size, dstSnap.planes.size)
        assertEquals(snap.rfNodes.size, dstSnap.rfNodes.size)
        assertEquals(snap.acousticMarkers.size, dstSnap.acousticMarkers.size)
        assertEquals(snap.humans.size, dstSnap.humans.size)
        assertEquals(snap.changeLog.size, dstSnap.changeLog.size)
    }

    @Test
    fun respectsPrivacyExclusionTogglesAndRejectsBadSchema() {
        val engine = RoomMapEngine(VoxelGridConfig.BALANCED_8CM)
        engine.loadDemoRoom(nowNanos = 1_000L, epochMillis = 2_000L)
        val (voxels, baseline) = engine.exportGridAndBaseline()

        val geomOnly = RoomJsonExporter.buildArchive(
            roomName = "geom-only",
            snapshot = engine.snapshot.value,
            voxelData = voxels,
            baseline = baseline,
            options = ExportOptions(
                includeVoxels = true,
                includeHumans = false,
                includeRf = false,
                includeAcoustic = false,
                includeTrajectory = false,
            ),
        )
        assertTrue(geomOnly.humans.isEmpty())
        assertTrue(geomOnly.rfNodes.isEmpty())
        assertTrue(geomOnly.acousticMarkers.isEmpty())
        assertTrue(geomOnly.trajectoryGrid.isEmpty())
        assertTrue(geomOnly.voxelKeysPacked.isNotEmpty())

        val bad = RoomJsonExporter.decode("""{"schemaVersion":99,"exportedAtEpochMillis":1,"roomName":"x"}""")
        assertTrue(bad.isFailure)
    }
}
