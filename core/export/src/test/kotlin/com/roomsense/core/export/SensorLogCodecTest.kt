package com.roomsense.core.export

import com.roomsense.core.sensors.DepthSourceMode
import com.roomsense.core.sensors.SensorFrame
import com.roomsense.core.spatial.DetectedPlane
import com.roomsense.core.spatial.FrameId
import com.roomsense.core.spatial.HumanPresenceKind
import com.roomsense.core.spatial.HumanPresenceModel
import com.roomsense.core.spatial.PlaneCategory
import com.roomsense.core.spatial.Pose3D
import com.roomsense.core.spatial.Quat
import com.roomsense.core.spatial.TrackingQuality
import com.roomsense.core.spatial.Vec3
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream

class SensorLogCodecTest {

    private val samplePose = Pose3D(
        position = Vec3(1.25f, 1.42f, -0.80f),
        rotation = Quat.fromYawDegrees(37.5f),
        timestampNanos = 1_000_000_000L,
        frameId = FrameId.ARCORE_WORLD,
        trackingQuality = TrackingQuality.TRACKING,
    )

    private fun allElevenFrames(): List<SensorFrame> {
        val depthW = 32
        val depthH = 24
        val depthMm = ShortArray(depthW * depthH) { ((it % 10) * 120 + 900).toShort() }
        val conf = ByteArray(depthW * depthH) { (200 + (it % 50)).toByte() }
        val landmarks = List(33) { i -> Vec3(i * 0.01f, 0.5f + i * 0.02f, -1.0f) }

        return listOf(
            SensorFrame.VisualPose(1_000_000_000L, samplePose),
            SensorFrame.PlaneBatch(
                1_050_000_000L,
                listOf(
                    DetectedPlane(
                        id = 7,
                        category = PlaneCategory.FLOOR,
                        centerPose = samplePose.copy(timestampNanos = 1_050_000_000L),
                        extentX = 4.2f,
                        extentZ = 3.4f,
                        polygonXZ = listOf(-2f, -1f, 2f, -1f, 2f, 1f, -2f, 1f),
                        lastUpdatedNanos = 1_050_000_000L,
                    ),
                ),
            ),
            SensorFrame.RawDepth(
                timestampNanos = 1_100_000_000L,
                arCorePose = samplePose,
                width = depthW,
                height = depthH,
                fx = 120f,
                fy = 121f,
                cx = 16f,
                cy = 12f,
                depthMillimeters = depthMm,
                confidence = conf,
                sourceMode = DepthSourceMode.AUTOMATIC_DEPTH,
            ),
            SensorFrame.Imu(1_120_000_000L, Vec3(0.1f, 9.81f, -0.2f), Vec3(0f, 0.05f, 0f), Vec3(18f, -42f, -11f)),
            SensorFrame.Environment(1_150_000_000L, pressureHpa = 1012.4f, illuminanceLux = null),
            SensorFrame.BleAdvertisement(
                timestampNanos = 1_200_000_000L,
                deviceKey = "k1",
                address = "AA:BB:CC:DD:EE:FF",
                rssiDbm = -64,
                txPowerDbm = -59,
                manufacturerId = null,
                serviceUuids = listOf("0000180d-0000-1000-8000-00805f9b34fb"),
                deviceName = "SensorTag",
            ),
            SensorFrame.WifiRssiBatch(1_250_000_000L, listOf("00:11:22:33:44:55" to -52, "66:77:88:99:aa:bb" to -71)),
            SensorFrame.WifiRttRange(1_300_000_000L, "00:11:22:33:44:55", 2.85f, 0.19f, -51),
            SensorFrame.UwbRange(1_350_000_000L, "1A2B", 1.45f, azimuthDegrees = -14.2f, elevationDegrees = null),
            SensorFrame.AcousticEchoProfile(
                timestampNanos = 1_400_000_000L,
                sampleRateHz = 48_000,
                rangeBinsMeters = FloatArray(8) { 0.4f + it * 0.5f },
                correlationEnvelope = FloatArray(8) { it * 0.12f },
                dopplerVariance = 0.77f,
            ),
            SensorFrame.HumanDetections(
                timestampNanos = 1_450_000_000L,
                detections = listOf(
                    HumanPresenceModel(
                        trackId = "P1",
                        kind = HumanPresenceKind.LINE_OF_SIGHT_POSE,
                        rootPose = samplePose,
                        postureLabel = "Sitting",
                        confidence = 0.91f,
                        haloRadiusMeters = 0.40f,
                        landmarksGrid = landmarks,
                        landmarksRoom = landmarks,
                        estimatedHeightMeters = 1.68f,
                        sourceSummary = "MediaPipe + Depth",
                        isOccluded = false,
                        lastSeenNanos = 1_450_000_000L,
                    ),
                ),
            ),
        )
    }

    @Test
    fun roundTripAllElevenFrameTypesWithCleanFooter() {
        val input = allElevenFrames()
        val header = SensorLogHeader(
            createdEpochMillis = 1_760_000_000_000L,
            sessionName = "office-test",
            deviceLabel = "UnitTestPhone",
        )
        val baos = ByteArrayOutputStream()
        SensorLogWriter(baos, header).use { writer ->
            input.forEach(writer::writeFrame)
            assertEquals(11L, writer.framesWritten)
        }
        val bytes = baos.toByteArray()
        assertTrue("Expected zlib compression on RawDepth payload", bytes.size < 4_500)

        SensorLogReader(ByteArrayInputStream(bytes)).use { reader ->
            assertEquals(header, reader.header)
            val decoded = mutableListOf<SensorFrame>()
            while (true) {
                decoded += reader.readNextFrame() ?: break
            }
            assertTrue("Expected valid EOF footer", reader.sawCleanFooter)
            assertEquals(11, decoded.size)

            assertEquals(input[0], decoded[0])
            assertEquals(input[1], decoded[1])

            val origD = input[2] as SensorFrame.RawDepth
            val decD = decoded[2] as SensorFrame.RawDepth
            assertEquals(origD.timestampNanos, decD.timestampNanos)
            assertEquals(origD.arCorePose, decD.arCorePose)
            assertEquals(origD.width, decD.width)
            assertEquals(origD.height, decD.height)
            assertEquals(origD.sourceMode, decD.sourceMode)
            assertArrayEquals(origD.depthMillimeters, decD.depthMillimeters)
            assertArrayEquals(origD.confidence, decD.confidence)

            assertEquals(input[3], decoded[3])
            assertEquals(input[4], decoded[4])
            assertEquals(input[5], decoded[5])
            assertEquals(input[6], decoded[6])
            assertEquals(input[7], decoded[7])
            assertEquals(input[8], decoded[8])

            val origA = input[9] as SensorFrame.AcousticEchoProfile
            val decA = decoded[9] as SensorFrame.AcousticEchoProfile
            assertEquals(origA.sampleRateHz, decA.sampleRateHz)
            assertEquals(origA.dopplerVariance, decA.dopplerVariance, 1e-6f)
            assertArrayEquals(origA.rangeBinsMeters, decA.rangeBinsMeters, 1e-6f)
            assertArrayEquals(origA.correlationEnvelope, decA.correlationEnvelope, 1e-6f)

            assertEquals(input[10], decoded[10])
        }
    }

    @Test
    fun recoversCompleteFramesWhenTailTruncatedOrCorrupted() {
        val header = SensorLogHeader(createdEpochMillis = 123L, sessionName = "crash")
        val baos = ByteArrayOutputStream()
        SensorLogWriter(baos, header).use { writer ->
            writer.writeFrame(SensorFrame.Environment(100L, 1013f, 200f))
            writer.writeFrame(SensorFrame.Environment(200L, 1014f, 210f))
            writer.writeFrame(SensorFrame.Environment(300L, 1015f, 220f))
        }
        val full = baos.toByteArray()

        // Truncate inside the 3rd record (before footer)
        val truncated = full.copyOf(full.size - 34)
        SensorLogReader(ByteArrayInputStream(truncated)).use { reader ->
            assertNotNull(reader.readNextFrame())
            assertNotNull(reader.readNextFrame())
            assertNull(reader.readNextFrame())
            assertFalse(reader.sawCleanFooter)
        }

        // Flip a byte inside the last record's payload so CRC-32 fails
        val corrupted = full.copyOf()
        corrupted[corrupted.size - 32] = (corrupted[corrupted.size - 32].toInt() xor 0xFF).toByte()
        SensorLogReader(ByteArrayInputStream(corrupted)).use { reader ->
            assertNotNull(reader.readNextFrame())
            assertNotNull(reader.readNextFrame())
            assertNull(reader.readNextFrame())
            assertFalse(reader.sawCleanFooter)
        }
    }

    @Test
    fun generatesInspectableSyntheticSampleLog() {
        val tmp = File.createTempFile("rs-sample-", ".rslg")
        try {
            val written = FileOutputStream(tmp).use {
                SensorLogCodec.generateSyntheticSampleLog(it, sessionName = "demo-walk", createdEpochMillis = 999L)
            }
            assertTrue(written > 200)
            val summary = SensorLogCodec.inspectFile(tmp).getOrThrow()
            assertEquals("demo-walk", summary.header.sessionName)
            assertEquals(written, summary.frameCount)
            assertFalse(summary.isTruncated)
            assertTrue(summary.durationMillis in 5_500L..6_500L)
            assertTrue((summary.countsByType[SensorFrameType.VISUAL_POSE] ?: 0) == 48)
            assertTrue((summary.countsByType[SensorFrameType.RAW_DEPTH] ?: 0) == 12)
            assertTrue((summary.countsByType[SensorFrameType.BLE_ADVERTISEMENT] ?: 0) > 50)
            assertTrue((summary.countsByType[SensorFrameType.ACOUSTIC_ECHO_PROFILE] ?: 0) > 10)
            assertTrue((summary.countsByType[SensorFrameType.HUMAN_DETECTIONS] ?: 0) > 10)
        } finally {
            tmp.delete()
        }
    }
}
