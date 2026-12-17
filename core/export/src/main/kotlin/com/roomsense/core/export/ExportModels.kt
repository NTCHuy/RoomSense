package com.roomsense.core.export

import com.roomsense.core.sensors.SensorFrame
import com.roomsense.core.spatial.Vec3
import kotlinx.serialization.Serializable
import java.util.Locale

const val ROOMSENSE_EXPORT_APP_VERSION = "0.6.0-phase6"
const val ROOMSENSE_ARCHIVE_SCHEMA_VERSION = 1
const val ROOMSENSE_LOG_FORMAT_VERSION = 1

enum class GltfFormat(
    val extension: String,
    val mimeType: String,
    val shortLabel: String,
) {
    GLB("glb", "model/gltf-binary", "GLB"),
    GLTF_EMBEDDED("gltf", "model/gltf+json", "glTF"),
}

data class ExportOptions(
    val includeVoxels: Boolean = true,
    val includePlanes: Boolean = true,
    val includeDiff: Boolean = true,
    val includeTrajectory: Boolean = true,
    val includeRf: Boolean = true,
    val includeAcoustic: Boolean = true,
    val includeHumans: Boolean = true,
    val prettyPrintJson: Boolean = false,
)

@Serializable
data class RoomExportMetrics(
    val boundsMinRoom: Vec3 = Vec3.ZERO,
    val boundsMaxRoom: Vec3 = Vec3.ZERO,
    val dimensionsMeters: Vec3 = Vec3.ZERO,
    val estimatedFloorAreaM2: Float = 0f,
    val estimatedVolumeM3: Float = 0f,
    val occupiedVoxelCount: Int = 0,
    val baselineVoxelCount: Int = 0,
    val triangleCount: Int = 0,
    val planeCount: Int = 0,
    val rfNodeCount: Int = 0,
    val acousticMarkerCount: Int = 0,
    val humanCount: Int = 0,
) {
    val hasBounds: Boolean
        get() = dimensionsMeters.x > 0.01f || dimensionsMeters.y > 0.01f || dimensionsMeters.z > 0.01f
}

enum class SavedFileKind(
    val badge: String,
    val mimeType: String,
    val extension: String,
) {
    GLB("GLB", "model/gltf-binary", "glb"),
    GLTF("glTF", "model/gltf+json", "gltf"),
    JSON_ARCHIVE("JSON", "application/json", "roomsense.json"),
    SENSOR_LOG("RSLG", "application/octet-stream", "rslg"),
}

data class SavedFileEntry(
    val name: String,
    val path: String,
    val sizeBytes: Long,
    val lastModifiedMillis: Long,
    val kind: SavedFileKind,
)

data class ExportArtifact(
    val entry: SavedFileEntry,
    val summary: String,
)

/** Tag byte identifying each [SensorFrame] subtype inside a `.rslg` binary container. */
enum class SensorFrameType(val tag: Int, val shortLabel: String) {
    VISUAL_POSE(1, "Pose"),
    PLANE_BATCH(2, "Planes"),
    RAW_DEPTH(3, "Depth"),
    IMU(4, "IMU"),
    ENVIRONMENT(5, "Env"),
    BLE_ADVERTISEMENT(6, "BLE"),
    WIFI_RSSI_BATCH(7, "Wi-Fi"),
    WIFI_RTT_RANGE(8, "RTT"),
    UWB_RANGE(9, "UWB"),
    ACOUSTIC_ECHO_PROFILE(10, "Sonar"),
    HUMAN_DETECTIONS(11, "Humans"),
    ;

    companion object {
        private val byTag = IntArray(16) { -1 }.also { arr ->
            entries.forEach { arr[it.tag] = it.ordinal }
        }

        fun fromTag(tag: Int): SensorFrameType? {
            if (tag !in byTag.indices) return null
            val ord = byTag[tag]
            return if (ord >= 0) entries[ord] else null
        }

        fun of(frame: SensorFrame): SensorFrameType = when (frame) {
            is SensorFrame.VisualPose -> VISUAL_POSE
            is SensorFrame.PlaneBatch -> PLANE_BATCH
            is SensorFrame.RawDepth -> RAW_DEPTH
            is SensorFrame.Imu -> IMU
            is SensorFrame.Environment -> ENVIRONMENT
            is SensorFrame.BleAdvertisement -> BLE_ADVERTISEMENT
            is SensorFrame.WifiRssiBatch -> WIFI_RSSI_BATCH
            is SensorFrame.WifiRttRange -> WIFI_RTT_RANGE
            is SensorFrame.UwbRange -> UWB_RANGE
            is SensorFrame.AcousticEchoProfile -> ACOUSTIC_ECHO_PROFILE
            is SensorFrame.HumanDetections -> HUMAN_DETECTIONS
        }
    }
}

data class SensorLogHeader(
    val version: Int = ROOMSENSE_LOG_FORMAT_VERSION,
    val flags: Int = 0,
    val createdEpochMillis: Long,
    val appVersion: String = ROOMSENSE_EXPORT_APP_VERSION,
    val sessionName: String,
    val deviceLabel: String = "Android",
)

data class SensorLogSummary(
    val header: SensorLogHeader,
    val filePath: String,
    val fileName: String,
    val fileSizeBytes: Long,
    val frameCount: Int,
    val firstTimestampNanos: Long,
    val lastTimestampNanos: Long,
    val countsByType: Map<SensorFrameType, Int>,
    val isTruncated: Boolean,
) {
    val durationMillis: Long
        get() = if (frameCount >= 2 && lastTimestampNanos >= firstTimestampNanos) {
            (lastTimestampNanos - firstTimestampNanos) / 1_000_000L
        } else {
            0L
        }
}

data class RecordingStatus(
    val isRecording: Boolean = false,
    val sessionName: String = "",
    val filePath: String? = null,
    val framesWritten: Long = 0L,
    val framesDropped: Long = 0L,
    val bytesWritten: Long = 0L,
    val elapsedMillis: Long = 0L,
    val lastError: String? = null,
)

data class ReplayPlaybackState(
    val isReplaying: Boolean = false,
    val isPaused: Boolean = false,
    val sessionName: String = "",
    val filePath: String? = null,
    val speedMultiplier: Float = 1f,
    val currentFrameIndex: Int = 0,
    val totalFrames: Int = 0,
    val elapsedMillis: Long = 0L,
    val durationMillis: Long = 0L,
    val isLooping: Boolean = false,
) {
    val progress: Float
        get() = when {
            durationMillis > 0L -> (elapsedMillis.toFloat() / durationMillis.toFloat()).coerceIn(0f, 1f)
            totalFrames > 1 -> (currentFrameIndex.toFloat() / (totalFrames - 1).toFloat()).coerceIn(0f, 1f)
            else -> 0f
        }
}

data class ReplayPacket(
    val frame: SensorFrame,
    val frameIndex: Int,
    val totalFrames: Int,
    val elapsedMillis: Long,
    val isFastForward: Boolean,
)

fun sanitizeFileStem(raw: String, fallback: String): String {
    val cleaned = raw.trim()
        .replace(Regex("[^A-Za-z0-9._-]+"), "-")
        .trim('-', '.')
        .take(48)
    return if (cleaned.isEmpty()) fallback else cleaned
}

fun formatByteSize(bytes: Long): String {
    val b = bytes.coerceAtLeast(0L)
    return when {
        b < 1024L -> "$b B"
        b < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", b / 1024.0)
        b < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f MB", b / (1024.0 * 1024.0))
        else -> String.format(Locale.US, "%.2f GB", b / (1024.0 * 1024.0 * 1024.0))
    }
}

fun formatDurationMmSs(millis: Long): String {
    val totalSec = (millis.coerceAtLeast(0L) / 1_000L)
    val min = totalSec / 60L
    val sec = totalSec % 60L
    return String.format(Locale.US, "%02d:%02d", min, sec)
}
