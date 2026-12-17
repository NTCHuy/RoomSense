package com.roomsense.sensor.visionhuman

import com.roomsense.core.spatial.CoordinateFrame
import com.roomsense.core.spatial.FrameId
import com.roomsense.core.spatial.Pose3D
import com.roomsense.core.spatial.Quat
import com.roomsense.core.spatial.TrackingQuality
import com.roomsense.core.spatial.Vec3
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Raw single-frame lifted 3D human observation in canonical grid-root (`ARCORE_WORLD`) space. */
data class LiftedPoseObservation(
    val rootPoseGrid: Pose3D,
    val landmarksGrid: List<Vec3>,
    val postureLabel: String,
    val confidence: Float,
    val estimatedHeightMeters: Float,
    val usedMetricDepth: Boolean,
    val timestampNanos: Long,
)

/**
 * Pure-JVM 2D+3D Pose Lifter that converts MediaPipe's hip-centered metric `worldLandmarks` and
 * upright normalized image `landmarks` into a fully anchored 33-joint 3D skeleton in
 * `FrameId.ARCORE_WORLD` (grid-root space).
 *
 * Uses **ARCore Raw/Automatic Depth** (robust median across torso landmarks compensated for
 * MediaPipe's per-joint `z` offset relative to hips) whenever available, falling back smoothly
 * to monocular anatomical-torso pinhole scaling when depth is absent or out of range.
 */
object Pose3DLifter {

    private const val MIN_DEPTH_M = 0.45f
    private const val MAX_DEPTH_M = 4.80f
    private const val MIN_DEPTH_CONF = 60
    private const val CANONICAL_TORSO_HEIGHT_M = 0.50f
    private const val CANONICAL_SHOULDER_WIDTH_M = 0.39f
    private const val FLOOR_SNAP_MARGIN_M = 0.28f
    private const val RAD_TO_DEG = (180.0 / PI).toFloat()

    fun lift(
        norm: List<NormalizedJoint>,
        world: List<WorldJoint>,
        displayPoseGrid: Pose3D,
        uprightIntrinsics: UprightIntrinsics,
        rotCwDeg: Int,
        depthGrid: DepthSampleGrid?,
        floorElevationYGrid: Float?,
        timestampNanos: Long,
    ): LiftedPoseObservation? {
        if (norm.size < PoseLandmarkIndex.COUNT || world.size < PoseLandmarkIndex.COUNT) return null
        if (uprightIntrinsics.fx <= 1f || uprightIntrinsics.fy <= 1f) return null

        val lHipN = norm[PoseLandmarkIndex.LEFT_HIP]
        val rHipN = norm[PoseLandmarkIndex.RIGHT_HIP]
        val lShN = norm[PoseLandmarkIndex.LEFT_SHOULDER]
        val rShN = norm[PoseLandmarkIndex.RIGHT_SHOULDER]

        val torsoVis = listOf(lHipN.visibility, rHipN.visibility, lShN.visibility, rShN.visibility)
        val avgTorsoVis = torsoVis.average().toFloat()
        if (avgTorsoVis < 0.30f) return null

        val lHipW = world[PoseLandmarkIndex.LEFT_HIP]
        val rHipW = world[PoseLandmarkIndex.RIGHT_HIP]
        val hipOriginW = Vec3(
            (lHipW.x + rHipW.x) * 0.5f,
            (lHipW.y + rHipW.y) * 0.5f,
            (lHipW.z + rHipW.z) * 0.5f,
        )

        // 1. Estimate metric hip-center depth Z_hip along display camera -Z axis.
        val depthHip = estimateHipDepthFromDepthMap(
            norm = norm,
            world = world,
            hipOriginW = hipOriginW,
            rotCwDeg = rotCwDeg,
            depthGrid = depthGrid,
        )
        val usedDepth = depthHip != null
        val zHip = (depthHip ?: estimateHipDepthMonocular(lShN, rShN, lHipN, rHipN, uprightIntrinsics))
            ?.coerceIn(MIN_DEPTH_M, MAX_DEPTH_M)
            ?: return null

        // 2. Unproject hip midpoint in upright display camera space into ARCORE_WORLD.
        val hipU = ((lHipN.x + rHipN.x) * 0.5f).coerceIn(0.02f, 0.98f) * uprightIntrinsics.width
        val hipV = ((lHipN.y + rHipN.y) * 0.5f).coerceIn(0.02f, 0.98f) * uprightIntrinsics.height
        val hipCam = CoordinateFrame.unprojectDepthPixel(
            u = hipU,
            v = hipV,
            fx = uprightIntrinsics.fx,
            fy = uprightIntrinsics.fy,
            cx = uprightIntrinsics.cx,
            cy = uprightIntrinsics.cy,
            depthMeters = zHip,
        )
        var hipGrid = displayPoseGrid.transformPoint(hipCam)

        // 3. Reconstruct all 33 metric landmarks in ARCORE_WORLD relative to hipGrid.
        val rawLandmarks = List(PoseLandmarkIndex.COUNT) { idx ->
            val wj = world[idx]
            val offsetCam = CoordinateFrame.mediaPipeWorldOffsetToCamera(
                x = wj.x - hipOriginW.x,
                y = wj.y - hipOriginW.y,
                z = wj.z - hipOriginW.z,
            )
            hipGrid + displayPoseGrid.transformDirection(offsetCam)
        }

        // 4. Determine facing yaw, height, and posture.
        val posture = classifyPosture(rawLandmarks, norm, horizontalSpeedMps = 0f)
        val lowestAnkleY = minLowestFootY(rawLandmarks, norm, hipGrid.y)
        val noseY = rawLandmarks[PoseLandmarkIndex.NOSE].y

        // Optional gentle floor snap so standing/sitting avatars never hover slightly above the floor.
        var floorOffsetY = 0f
        if (floorElevationYGrid != null && posture != "Lying") {
            val delta = floorElevationYGrid - lowestAnkleY
            if (abs(delta) <= FLOOR_SNAP_MARGIN_M) {
                floorOffsetY = delta
            }
        }
        val landmarksGrid = if (abs(floorOffsetY) > 1e-4f) {
            hipGrid = hipGrid.copy(y = hipGrid.y + floorOffsetY)
            rawLandmarks.map { it.copy(y = it.y + floorOffsetY) }
        } else {
            rawLandmarks
        }

        val groundY = (lowestAnkleY + floorOffsetY)
        val yawRad = estimateFacingYawRadians(landmarksGrid)
        val heightM = estimateHeightMeters(landmarksGrid, noseY + floorOffsetY, groundY, posture)

        val rootPose = Pose3D(
            position = Vec3(hipGrid.x, groundY, hipGrid.z),
            rotation = Quat.fromYawRadians(yawRad),
            timestampNanos = timestampNanos,
            frameId = FrameId.ARCORE_WORLD,
            trackingQuality = TrackingQuality.TRACKING,
        )

        val depthBoost = if (usedDepth) 0.12f else -0.06f
        val confidence = (avgTorsoVis * 0.90f + depthBoost).coerceIn(0.25f, 0.99f)

        return LiftedPoseObservation(
            rootPoseGrid = rootPose,
            landmarksGrid = landmarksGrid,
            postureLabel = posture,
            confidence = confidence,
            estimatedHeightMeters = heightM,
            usedMetricDepth = usedDepth,
            timestampNanos = timestampNanos,
        )
    }

    private fun estimateHipDepthFromDepthMap(
        norm: List<NormalizedJoint>,
        world: List<WorldJoint>,
        hipOriginW: Vec3,
        rotCwDeg: Int,
        depthGrid: DepthSampleGrid?,
    ): Float? {
        if (depthGrid == null || depthGrid.width <= 0 || depthGrid.height <= 0) return null
        val anchorIndices = intArrayOf(
            PoseLandmarkIndex.LEFT_SHOULDER,
            PoseLandmarkIndex.RIGHT_SHOULDER,
            PoseLandmarkIndex.LEFT_HIP,
            PoseLandmarkIndex.RIGHT_HIP,
        )
        val estimates = ArrayList<Float>(16)
        for (idx in anchorIndices) {
            val nj = norm[idx]
            if (nj.visibility < 0.35f) continue
            val patchDepth = sampleMedianPatchDepth(depthGrid, nj.x, nj.y, rotCwDeg) ?: continue
            // MediaPipe +Z points away from camera: Z_joint = Z_hip + (wj.z - hipOriginW.z)
            val relZ = world[idx].z - hipOriginW.z
            val zHip = patchDepth - relZ
            if (zHip in MIN_DEPTH_M..MAX_DEPTH_M) {
                estimates.add(zHip)
            }
        }
        // Also sample mid-chest/mid-torso point (average of shoulders and hips) for robustness.
        val midU = (norm[PoseLandmarkIndex.LEFT_SHOULDER].x + norm[PoseLandmarkIndex.RIGHT_SHOULDER].x +
            norm[PoseLandmarkIndex.LEFT_HIP].x + norm[PoseLandmarkIndex.RIGHT_HIP].x) * 0.25f
        val midV = (norm[PoseLandmarkIndex.LEFT_SHOULDER].y + norm[PoseLandmarkIndex.RIGHT_SHOULDER].y +
            norm[PoseLandmarkIndex.LEFT_HIP].y + norm[PoseLandmarkIndex.RIGHT_HIP].y) * 0.25f
        val midRelZ = ((world[PoseLandmarkIndex.LEFT_SHOULDER].z + world[PoseLandmarkIndex.RIGHT_SHOULDER].z) * 0.5f -
            hipOriginW.z) * 0.5f
        sampleMedianPatchDepth(depthGrid, midU, midV, rotCwDeg)?.let { d ->
            val zHip = d - midRelZ
            if (zHip in MIN_DEPTH_M..MAX_DEPTH_M) {
                estimates.add(zHip)
                estimates.add(zHip) // slight extra weight on central torso patch
            }
        }
        if (estimates.isEmpty()) return null
        estimates.sort()
        return estimates[estimates.size / 2]
    }

    private fun sampleMedianPatchDepth(
        grid: DepthSampleGrid,
        uUpright: Float,
        vUpright: Float,
        rotCwDeg: Int,
        radius: Int = 2,
    ): Float? {
        val (uS, vS) = CameraRotationMath.uprightToSensorUv(uUpright, vUpright, rotCwDeg)
        val cx = (uS * grid.width).toInt()
        val cy = (vS * grid.height).toInt()
        if (cx !in 0 until grid.width || cy !in 0 until grid.height) return null
        val samples = ArrayList<Float>((2 * radius + 1) * (2 * radius + 1))
        for (dy in -radius..radius) {
            val y = (cy + dy).coerceIn(0, grid.height - 1)
            val row = y * grid.width
            for (dx in -radius..radius) {
                val x = (cx + dx).coerceIn(0, grid.width - 1)
                val idx = row + x
                val conf = grid.confidence[idx].toInt() and 0xFF
                if (conf < MIN_DEPTH_CONF) continue
                val mm = grid.depthMillimeters[idx].toInt() and 0xFFFF
                if (mm > 0) {
                    val m = mm * 0.001f
                    if (m in MIN_DEPTH_M..MAX_DEPTH_M) samples.add(m)
                }
            }
        }
        if (samples.isEmpty()) return null
        samples.sort()
        return samples[samples.size / 2]
    }

    private fun estimateHipDepthMonocular(
        lSh: NormalizedJoint,
        rSh: NormalizedJoint,
        lHip: NormalizedJoint,
        rHip: NormalizedJoint,
        intr: UprightIntrinsics,
    ): Float? {
        val midShX = (lSh.x + rSh.x) * 0.5f * intr.width
        val midShY = (lSh.y + rSh.y) * 0.5f * intr.height
        val midHipX = (lHip.x + rHip.x) * 0.5f * intr.width
        val midHipY = (lHip.y + rHip.y) * 0.5f * intr.height
        val torsoPx = sqrt((midShX - midHipX) * (midShX - midHipX) + (midShY - midHipY) * (midShY - midHipY))
        if (torsoPx > intr.height * 0.05f) {
            return CANONICAL_TORSO_HEIGHT_M * intr.fy / torsoPx
        }
        val shPx = sqrt(((rSh.x - lSh.x) * intr.width).let { it * it } + ((rSh.y - lSh.y) * intr.height).let { it * it })
        if (shPx > intr.width * 0.05f) {
            return CANONICAL_SHOULDER_WIDTH_M * intr.fx / shPx
        }
        return null
    }

    /**
     * Right-handed heading yaw (`0` = facing `-Z`) derived from the cross product of world `UP`
     * and the vector from the person's anatomical left shoulder/hip to right shoulder/hip.
     */
    fun estimateFacingYawRadians(landmarks: List<Vec3>): Float {
        if (landmarks.size < PoseLandmarkIndex.COUNT) return 0f
        val shVec = landmarks[PoseLandmarkIndex.RIGHT_SHOULDER] - landmarks[PoseLandmarkIndex.LEFT_SHOULDER]
        val hipVec = landmarks[PoseLandmarkIndex.RIGHT_HIP] - landmarks[PoseLandmarkIndex.LEFT_HIP]
        val leftToRight = (shVec + hipVec * 0.5f)
        val fwd = Vec3.UP.cross(leftToRight)
        val horizLen2 = fwd.x * fwd.x + fwd.z * fwd.z
        if (horizLen2 < 1e-6f) return 0f
        val inv = 1f / sqrt(horizLen2)
        return atan2(-(fwd.x * inv), -(fwd.z * inv))
    }

    /** Classifies coarse posture purely from 3D world-space joint geometry (privacy-safe). */
    fun classifyPosture(
        landmarks: List<Vec3>,
        norm: List<NormalizedJoint>? = null,
        horizontalSpeedMps: Float = 0f,
    ): String {
        if (landmarks.size < PoseLandmarkIndex.COUNT) return "Standing"
        val midSh = (landmarks[PoseLandmarkIndex.LEFT_SHOULDER] + landmarks[PoseLandmarkIndex.RIGHT_SHOULDER]) * 0.5f
        val midHip = (landmarks[PoseLandmarkIndex.LEFT_HIP] + landmarks[PoseLandmarkIndex.RIGHT_HIP]) * 0.5f
        val torso = midSh - midHip
        val torsoLen = torso.length()
        if (torsoLen > 0.1f) {
            val tiltFromVerticalDeg = acos((torso.y / torsoLen).coerceIn(-1f, 1f)) * RAD_TO_DEG
            if (tiltFromVerticalDeg > 58f) return "Lying"
        }

        val legsVisible = norm == null || (
            max(norm[PoseLandmarkIndex.LEFT_KNEE].visibility, norm[PoseLandmarkIndex.RIGHT_KNEE].visibility) > 0.30f &&
                max(norm[PoseLandmarkIndex.LEFT_ANKLE].visibility, norm[PoseLandmarkIndex.RIGHT_ANKLE].visibility) > 0.30f
            )

        if (legsVisible) {
            val lKneeAngle = jointAngleDeg(
                landmarks[PoseLandmarkIndex.LEFT_HIP],
                landmarks[PoseLandmarkIndex.LEFT_KNEE],
                landmarks[PoseLandmarkIndex.LEFT_ANKLE],
            )
            val rKneeAngle = jointAngleDeg(
                landmarks[PoseLandmarkIndex.RIGHT_HIP],
                landmarks[PoseLandmarkIndex.RIGHT_KNEE],
                landmarks[PoseLandmarkIndex.RIGHT_ANKLE],
            )
            val avgKnee = (lKneeAngle + rKneeAngle) * 0.5f
            val lThighDrop = landmarks[PoseLandmarkIndex.LEFT_HIP].y - landmarks[PoseLandmarkIndex.LEFT_KNEE].y
            val rThighDrop = landmarks[PoseLandmarkIndex.RIGHT_HIP].y - landmarks[PoseLandmarkIndex.RIGHT_KNEE].y
            val avgThighDrop = (lThighDrop + rThighDrop) * 0.5f
            val hipToAnkleY = midHip.y - min(landmarks[PoseLandmarkIndex.LEFT_ANKLE].y, landmarks[PoseLandmarkIndex.RIGHT_ANKLE].y)

            if (avgKnee < 128f && avgThighDrop < 0.22f) {
                return if (hipToAnkleY < 0.34f && avgKnee < 92f) "Crouching" else "Sitting"
            }
            if (avgKnee < 105f && hipToAnkleY < 0.52f) {
                return "Crouching"
            }

            val lAnkle = landmarks[PoseLandmarkIndex.LEFT_ANKLE]
            val rAnkle = landmarks[PoseLandmarkIndex.RIGHT_ANKLE]
            val stride = sqrt((lAnkle.x - rAnkle.x).let { it * it } + (lAnkle.z - rAnkle.z).let { it * it })
            if (horizontalSpeedMps > 0.35f || stride > 0.38f) return "Walking"
        } else if (horizontalSpeedMps > 0.35f) {
            return "Walking"
        }

        val noseY = landmarks[PoseLandmarkIndex.NOSE].y
        val lWristY = landmarks[PoseLandmarkIndex.LEFT_WRIST].y
        val rWristY = landmarks[PoseLandmarkIndex.RIGHT_WRIST].y
        val wristVisOk = norm == null ||
            norm[PoseLandmarkIndex.LEFT_WRIST].visibility > 0.35f ||
            norm[PoseLandmarkIndex.RIGHT_WRIST].visibility > 0.35f
        if (wristVisOk && (lWristY > noseY + 0.04f || rWristY > noseY + 0.04f)) {
            return "Reaching"
        }
        return "Standing"
    }

    private fun jointAngleDeg(a: Vec3, b: Vec3, c: Vec3): Float {
        val ba = (a - b).normalized()
        val bc = (c - b).normalized()
        return acos(ba.dot(bc).coerceIn(-1f, 1f)) * RAD_TO_DEG
    }

    private fun minLowestFootY(landmarks: List<Vec3>, norm: List<NormalizedJoint>, hipY: Float): Float {
        val candidates = intArrayOf(
            PoseLandmarkIndex.LEFT_ANKLE,
            PoseLandmarkIndex.RIGHT_ANKLE,
            PoseLandmarkIndex.LEFT_HEEL,
            PoseLandmarkIndex.RIGHT_HEEL,
            PoseLandmarkIndex.LEFT_FOOT_INDEX,
            PoseLandmarkIndex.RIGHT_FOOT_INDEX,
        )
        var minY = Float.POSITIVE_INFINITY
        for (idx in candidates) {
            if (norm[idx].visibility > 0.25f) {
                minY = min(minY, landmarks[idx].y)
            }
        }
        return if (minY.isFinite()) minY - 0.03f else hipY - 0.90f
    }

    private fun estimateHeightMeters(landmarks: List<Vec3>, noseY: Float, groundY: Float, posture: String): Float {
        if (posture == "Sitting" || posture == "Crouching" || posture == "Lying") {
            // Sum anatomical bone chain lengths so sitting/crouching keeps realistic stature for glTF mode.
            val midSh = (landmarks[PoseLandmarkIndex.LEFT_SHOULDER] + landmarks[PoseLandmarkIndex.RIGHT_SHOULDER]) * 0.5f
            val midHip = (landmarks[PoseLandmarkIndex.LEFT_HIP] + landmarks[PoseLandmarkIndex.RIGHT_HIP]) * 0.5f
            val torso = midSh.distanceTo(midHip)
            val thigh = (landmarks[PoseLandmarkIndex.LEFT_HIP].distanceTo(landmarks[PoseLandmarkIndex.LEFT_KNEE]) +
                landmarks[PoseLandmarkIndex.RIGHT_HIP].distanceTo(landmarks[PoseLandmarkIndex.RIGHT_KNEE])) * 0.5f
            val shin = (landmarks[PoseLandmarkIndex.LEFT_KNEE].distanceTo(landmarks[PoseLandmarkIndex.LEFT_ANKLE]) +
                landmarks[PoseLandmarkIndex.RIGHT_KNEE].distanceTo(landmarks[PoseLandmarkIndex.RIGHT_ANKLE])) * 0.5f
            return (torso + thigh + shin + 0.34f).coerceIn(1.30f, 2.02f)
        }
        return ((noseY + 0.12f) - groundY).coerceIn(1.25f, 2.02f)
    }
}
