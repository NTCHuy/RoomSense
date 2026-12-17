package com.roomsense.sensor.visionhuman

import com.roomsense.core.sensors.SensorHealth
import com.roomsense.core.spatial.HumanPresenceModel
import com.roomsense.core.spatial.Pose3D
import com.roomsense.core.spatial.Vec3
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

enum class PoseModelVariant(
    val shortLabel: String,
    val assetFileName: String,
    val description: String,
) {
    LITE(
        shortLabel = "Lite",
        assetFileName = "pose_landmarker_lite.task",
        description = "Fast · ~5.8 MB · ideal for real-time masking",
    ),
    FULL(
        shortLabel = "Full",
        assetFileName = "pose_landmarker_full.task",
        description = "Balanced · ~9.4 MB · sharper limb joints",
    ),
}

enum class VisionDelegatePreference(val shortLabel: String) {
    /** Default: zero EGL contention with ARCore/Filament and guaranteed CPU ByteBuffer masks. */
    CPU_XNNPACK("CPU"),

    /** Opt-in: attempts MediaPipe GPU delegate on the vision thread, falling back to CPU on error. */
    GPU_AUTO_FALLBACK("GPU"),
}

enum class HumanAvatarStyle(val shortLabel: String) {
    /** Sculpted anatomical capsule rig driven directly by all 33 real-time 3D landmarks. */
    ARTICULATED_RIG("Rigged 33-pt"),

    /** Bundled generic glTF 2.0 mannequin (`models/generic_humanoid.glb`) oriented to root yaw. */
    GLTF_MANNEQUIN("glTF Mannequin"),
}

enum class ModelAssetStatus(val shortLabel: String) {
    UNCHECKED("Checking"),
    LOADED_FROM_ASSETS("Bundled"),
    LOADED_FROM_STORAGE("Side-loaded"),
    MISSING_MODEL("Missing .task"),
    LOAD_ERROR("Load error"),
}

/** Immutable runtime configuration for the Phase 5 human vision & NLOS presence pipeline. */
data class HumanVisionConfig(
    val enabled: Boolean = true,
    val modelVariant: PoseModelVariant = PoseModelVariant.LITE,
    val delegate: VisionDelegatePreference = VisionDelegatePreference.CPU_XNNPACK,
    val avatarStyle: HumanAvatarStyle = HumanAvatarStyle.ARTICULATED_RIG,
    val maxPoses: Int = 3,
    val minDetectionConfidence: Float = 0.55f,
    val minPresenceConfidence: Float = 0.55f,
    val minTrackingConfidence: Float = 0.50f,
    val enableSegmentationMask: Boolean = true,
    val maskThreshold: Float = 0.45f,
    /** Morphological dilation radius (cells on the compact `64×48` mask grid) to prevent edge bleed. */
    val maskDilationRadius: Int = 1,
    /** Maximum age (ms) a cached `PersonMask` remains trusted for depth voxel exclusion. */
    val maxMaskAgeMs: Long = 450L,
    /** Correlates BLE personal devices, Wi-Fi shadowing drops, and acoustic variance for NLOS silhouettes. */
    val enableNlosInference: Boolean = true,
    /** Compact upright mask grid width (long edge is kept ≤ 64 for O(1) lookup and tiny footprint). */
    val maskGridLongEdge: Int = 64,
)

data class HumanVisionTelemetry(
    val framesProcessed: Long = 0L,
    val framesDropped: Long = 0L,
    val lastInferenceMs: Float = 0f,
    val activeDelegateLabel: String = "CPU",
    val losTrackCount: Int = 0,
    val nlosTrackCount: Int = 0,
    val maskedPixelCoveragePct: Float = 0f,
    val usedSegmentationMask: Boolean = false,
    val modelStatus: ModelAssetStatus = ModelAssetStatus.UNCHECKED,
    val modelFileName: String = PoseModelVariant.LITE.assetFileName,
    val storageHintPath: String = "Android/data/com.roomsense/files/models/",
    val detailMessage: String = "Initializing MediaPipe pose landmarker…",
    val lastUpdateNanos: Long = 0L,
)

/** Compact normalized upright 2D landmark (`[0, 1]`) retained for privacy-safe stick-figure previews. */
data class NormalizedJoint(
    val x: Float,
    val y: Float,
    val z: Float,
    val visibility: Float = 1f,
)

/** Compact hip-centered 3D metric landmark (meters, MediaPipe `+X` right, `+Y` down, `+Z` away). */
data class WorldJoint(
    val x: Float,
    val y: Float,
    val z: Float,
    val visibility: Float = 1f,
)

/** Lightweight read-only view of the latest ARCore depth image (in physical sensor orientation). */
class DepthSampleGrid(
    val timestampNanos: Long,
    val width: Int,
    val height: Int,
    val depthMillimeters: ShortArray,
    val confidence: ByteArray,
)

/** Immutable state emitted by `HumanVisionCoordinator.state`. */
data class HumanVisionState(
    val health: SensorHealth = SensorHealth.Idle,
    val config: HumanVisionConfig = HumanVisionConfig(),
    val telemetry: HumanVisionTelemetry = HumanVisionTelemetry(),
    val humans: List<HumanPresenceModel> = emptyList(),
    /** Anonymized upright 2D stick-figure joints (no raw camera pixels are ever retained). */
    val previewPoses: List<List<NormalizedJoint>> = emptyList(),
    val hasLiveData: Boolean = false,
)

/** Canonical MediaPipe BlazePose 33-landmark indices. */
object PoseLandmarkIndex {
    const val COUNT = 33
    const val NOSE = 0
    const val LEFT_EYE = 2
    const val RIGHT_EYE = 5
    const val LEFT_EAR = 7
    const val RIGHT_EAR = 8
    const val MOUTH_LEFT = 9
    const val MOUTH_RIGHT = 10
    const val LEFT_SHOULDER = 11
    const val RIGHT_SHOULDER = 12
    const val LEFT_ELBOW = 13
    const val RIGHT_ELBOW = 14
    const val LEFT_WRIST = 15
    const val RIGHT_WRIST = 16
    const val LEFT_INDEX = 19
    const val RIGHT_INDEX = 20
    const val LEFT_HIP = 23
    const val RIGHT_HIP = 24
    const val LEFT_KNEE = 25
    const val RIGHT_KNEE = 26
    const val LEFT_ANKLE = 27
    const val RIGHT_ANKLE = 28
    const val LEFT_HEEL = 29
    const val RIGHT_HEEL = 30
    const val LEFT_FOOT_INDEX = 31
    const val RIGHT_FOOT_INDEX = 32

    /** Clean structural skeleton pairs used for 2D inspector previews and fallback mask rasterization. */
    val SKELETON_EDGES: List<Pair<Int, Int>> = listOf(
        LEFT_SHOULDER to RIGHT_SHOULDER,
        LEFT_SHOULDER to LEFT_HIP,
        RIGHT_SHOULDER to RIGHT_HIP,
        LEFT_HIP to RIGHT_HIP,
        LEFT_SHOULDER to LEFT_ELBOW,
        LEFT_ELBOW to LEFT_WRIST,
        RIGHT_SHOULDER to RIGHT_ELBOW,
        RIGHT_ELBOW to RIGHT_WRIST,
        LEFT_HIP to LEFT_KNEE,
        LEFT_KNEE to LEFT_ANKLE,
        RIGHT_HIP to RIGHT_KNEE,
        RIGHT_KNEE to RIGHT_ANKLE,
        LEFT_ANKLE to LEFT_FOOT_INDEX,
        RIGHT_ANKLE to RIGHT_FOOT_INDEX,
        LEFT_EAR to RIGHT_EAR,
    )

    /** Synthesizes a friendly anonymized standing-wave 2D pose for the offline Demo Room preview. */
    fun demoPreviewPose(): List<NormalizedJoint> {
        val pts = MutableList(COUNT) { NormalizedJoint(0.5f, 0.2f, 0f, 1f) }
        pts[NOSE] = NormalizedJoint(0.50f, 0.19f, -0.05f)
        pts[LEFT_EAR] = NormalizedJoint(0.45f, 0.19f, 0f)
        pts[RIGHT_EAR] = NormalizedJoint(0.55f, 0.19f, 0f)
        pts[LEFT_SHOULDER] = NormalizedJoint(0.40f, 0.30f, 0f)
        pts[RIGHT_SHOULDER] = NormalizedJoint(0.60f, 0.30f, 0f)
        pts[LEFT_ELBOW] = NormalizedJoint(0.35f, 0.45f, -0.04f)
        pts[RIGHT_ELBOW] = NormalizedJoint(0.65f, 0.45f, -0.04f)
        pts[LEFT_WRIST] = NormalizedJoint(0.43f, 0.46f, -0.14f)
        pts[RIGHT_WRIST] = NormalizedJoint(0.57f, 0.46f, -0.14f)
        pts[LEFT_HIP] = NormalizedJoint(0.43f, 0.56f, 0f)
        pts[RIGHT_HIP] = NormalizedJoint(0.57f, 0.56f, 0f)
        pts[LEFT_KNEE] = NormalizedJoint(0.42f, 0.68f, -0.18f)
        pts[RIGHT_KNEE] = NormalizedJoint(0.58f, 0.68f, -0.18f)
        pts[LEFT_ANKLE] = NormalizedJoint(0.42f, 0.87f, -0.16f)
        pts[RIGHT_ANKLE] = NormalizedJoint(0.58f, 0.87f, -0.16f)
        pts[LEFT_FOOT_INDEX] = NormalizedJoint(0.42f, 0.90f, -0.22f)
        pts[RIGHT_FOOT_INDEX] = NormalizedJoint(0.58f, 0.90f, -0.22f)
        return pts
    }
}

/** Pinhole intrinsics expressed in the upright (post-CW-rotation) subsampled camera image. */
data class UprightIntrinsics(
    val width: Int,
    val height: Int,
    val fx: Float,
    val fy: Float,
    val cx: Float,
    val cy: Float,
)

/**
 * Exact 90°-multiple rotation mapping between ARCore's physical camera sensor image
 * (paired with `camera.pose` and Raw Depth) and the upright display-oriented image
 * (paired with `camera.displayOrientedPose` and MediaPipe `PoseLandmarker`).
 */
object CameraRotationMath {

    fun normalizeQuarterTurn(deg: Int): Int = (((deg % 360) + 360) % 360).let { r ->
        when {
            r < 45 || r >= 315 -> 0
            r < 135 -> 90
            r < 225 -> 180
            else -> 270
        }
    }

    /**
     * Infers the clockwise image rotation (in `{0, 90, 180, 270}`) transforming the physical sensor
     * buffer (`sensorPose`) into the upright display frame (`displayPose`), without needing a
     * `CameraManager` lookup.
     */
    fun computeSensorToDisplayCwDegrees(sensorPose: Pose3D, displayPose: Pose3D): Int {
        val rel = sensorPose.rotation.inverse() * displayPose.rotation
        val upDisplayInSensor = rel.rotate(Vec3.UP)
        val ax = abs(upDisplayInSensor.x)
        val ay = abs(upDisplayInSensor.y)
        return if (ay >= ax) {
            if (upDisplayInSensor.y >= 0f) 0 else 180
        } else {
            if (upDisplayInSensor.x < 0f) 90 else 270
        }
    }

    /** Maps normalized sensor `(u, v)` in `[0, 1]` to normalized upright `(u, v)` after CW rotation. */
    fun sensorToUprightUv(uSensor: Float, vSensor: Float, rotCwDeg: Int): Pair<Float, Float> =
        when (normalizeQuarterTurn(rotCwDeg)) {
            90 -> (1f - vSensor) to uSensor
            180 -> (1f - uSensor) to (1f - vSensor)
            270 -> vSensor to (1f - uSensor)
            else -> uSensor to vSensor
        }

    /** Maps normalized upright `(u, v)` in `[0, 1]` back to normalized physical sensor `(u, v)`. */
    fun uprightToSensorUv(uUpright: Float, vUpright: Float, rotCwDeg: Int): Pair<Float, Float> =
        when (normalizeQuarterTurn(rotCwDeg)) {
            90 -> vUpright to (1f - uUpright)
            180 -> (1f - uUpright) to (1f - vUpright)
            270 -> (1f - vUpright) to uUpright
            else -> uUpright to vUpright
        }

    /** Rotates sensor-space pinhole intrinsics `(fx, fy, cx, cy)` into the CW-rotated upright image. */
    fun rotateIntrinsicsCw(
        sensorWidth: Int,
        sensorHeight: Int,
        fx: Float,
        fy: Float,
        cx: Float,
        cy: Float,
        rotCwDeg: Int,
    ): UprightIntrinsics = when (normalizeQuarterTurn(rotCwDeg)) {
        90 -> UprightIntrinsics(
            width = sensorHeight,
            height = sensorWidth,
            fx = fy,
            fy = fx,
            cx = (sensorHeight - 1).coerceAtLeast(1) - cy,
            cy = cx,
        )
        180 -> UprightIntrinsics(
            width = sensorWidth,
            height = sensorHeight,
            fx = fx,
            fy = fy,
            cx = (sensorWidth - 1).coerceAtLeast(1) - cx,
            cy = (sensorHeight - 1).coerceAtLeast(1) - cy,
        )
        270 -> UprightIntrinsics(
            width = sensorHeight,
            height = sensorWidth,
            fx = fy,
            fy = fx,
            cx = cy,
            cy = (sensorWidth - 1).coerceAtLeast(1) - cx,
        )
        else -> UprightIntrinsics(sensorWidth, sensorHeight, fx, fy, cx, cy)
    }

    /** Returns the upright subsampled pixel coordinates `(dstX, dstY)` for `(srcX, srcY)`. */
    fun rotatePixelCw(srcX: Int, srcY: Int, srcW: Int, srcH: Int, rotCwDeg: Int): Pair<Int, Int> =
        when (normalizeQuarterTurn(rotCwDeg)) {
            90 -> (srcH - 1 - srcY) to srcX
            180 -> (srcW - 1 - srcX) to (srcH - 1 - srcY)
            270 -> srcY to (srcW - 1 - srcX)
            else -> srcX to srcY
        }

    /** Convenience cosine of an angle threshold in degrees. */
    fun cosDegrees(deg: Float): Float = cos(deg * PI / 180.0).toFloat()

    /** Convenience sine of an angle threshold in degrees. */
    fun sinDegrees(deg: Float): Float = sin(deg * PI / 180.0).toFloat()
}
