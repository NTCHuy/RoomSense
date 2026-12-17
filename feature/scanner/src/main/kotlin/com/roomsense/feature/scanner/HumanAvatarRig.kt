package com.roomsense.feature.scanner

import com.roomsense.core.spatial.HumanPresenceModel
import com.roomsense.core.spatial.Pose3D
import com.roomsense.core.spatial.Quat
import com.roomsense.core.spatial.Vec3
import com.roomsense.sensor.visionhuman.PoseLandmarkIndex
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

internal const val HUMANOID_GLB_LOS = "models/generic_humanoid.glb"
internal const val HUMANOID_GLB_NLOS = "models/generic_humanoid_nlos.glb"

/**
 * Oriented elliptical cylinder segment aligned along its local `+Y` axis, rendered using a fixed
 * unit `CylinderNode(radius = 1f, height = 1f, sideCount = 12)` transformed via `position`,
 * `rotation`, and `Scale(radiusX, length, radiusZ)` (avoids SceneView 4.x tessellation mutation).
 */
internal data class BoneSegment(
    val id: String,
    val midpoint: Vec3,
    val rotation: Quat,
    val radiusX: Float,
    val length: Float,
    val radiusZ: Float = radiusX,
)

/**
 * Ovoid/spherical joint or sculpted cap rendered using a fixed unit `SphereNode(radius = 1f)`
 * transformed via `position`, `rotation`, and `Scale(radiusX, radiusY, radiusZ)`.
 */
internal data class JointSphere(
    val id: String,
    val center: Vec3,
    val radiusX: Float,
    val radiusY: Float = radiusX,
    val radiusZ: Float = radiusX,
    val rotation: Quat = Quat.IDENTITY,
)

internal data class HumanRigGeometry(
    val bones: List<BoneSegment>,
    val joints: List<JointSphere>,
)

/**
 * Pure-Kotlin procedural avatar geometry builder producing non-intrusive, frosted-mannequin-style
 * articulated 33-landmark rigs (and an upright standing silhouette fallback while `.glb` instances
 * load asynchronously). Keeps zero SceneView `NodeScope` imports so it stays trivially testable.
 */
internal object HumanAvatarRig {

    /**
     * Shortest-arc unit quaternion rotating `+Y` onto [targetDirection] (handles near-parallel and
     * antiparallel `-Y` directions cleanly without `NaN` or gimbal flip).
     */
    fun quaternionFromUpTo(targetDirection: Vec3): Quat {
        val len = targetDirection.length()
        if (len < 1e-6f) return Quat.IDENTITY
        val dir = targetDirection / len
        val dot = dir.y.coerceIn(-1f, 1f)
        if (dot > 0.9999f) return Quat.IDENTITY
        if (dot < -0.9999f) return Quat(1f, 0f, 0f, 0f) // 180° rotation around +X
        val axis = Vec3.UP.cross(dir)
        val w = 1f + dot
        return Quat(axis.x, axis.y, axis.z, w).normalized()
    }

    /**
     * Converts a right-handed orthonormal column basis (`right = +X`, `up = +Y`, `back = +Z`,
     * where `-Z` is forward) into a unit quaternion using Shepperd's branchless-trace method.
     */
    fun quatFromBasis(right: Vec3, up: Vec3, back: Vec3): Quat {
        val m00 = right.x; val m01 = up.x; val m02 = back.x
        val m10 = right.y; val m11 = up.y; val m12 = back.y
        val m20 = right.z; val m21 = up.z; val m22 = back.z
        val trace = m00 + m11 + m22
        return when {
            trace > 0f -> {
                val s = sqrt(trace + 1f) * 2f
                Quat((m21 - m12) / s, (m02 - m20) / s, (m10 - m01) / s, 0.25f * s)
            }
            m00 > m11 && m00 > m22 -> {
                val s = sqrt((1f + m00 - m11 - m22).coerceAtLeast(1e-8f)) * 2f
                Quat(0.25f * s, (m01 + m10) / s, (m02 + m20) / s, (m21 - m12) / s)
            }
            m11 > m22 -> {
                val s = sqrt((1f + m11 - m00 - m22).coerceAtLeast(1e-8f)) * 2f
                Quat((m01 + m10) / s, 0.25f * s, (m12 + m21) / s, (m02 - m20) / s)
            }
            else -> {
                val s = sqrt((1f + m22 - m00 - m11).coerceAtLeast(1e-8f)) * 2f
                Quat((m02 + m20) / s, (m12 + m21) / s, 0.25f * s, (m10 - m01) / s)
            }
        }.normalized()
    }

    /** Generates a closed horizontal ring of `LineNode` segments lying just above the floor plane. */
    fun floorRingSegments(
        center: Vec3,
        radius: Float,
        segments: Int = 24,
        yLift: Float = 0.015f,
    ): List<Pair<Vec3, Vec3>> {
        val n = segments.coerceAtLeast(8)
        val r = radius.coerceAtLeast(0.10f)
        val y = center.y + yLift
        val step = (2.0 * PI) / n
        return List(n) { i ->
            val a0 = i * step
            val a1 = ((i + 1) % n) * step
            val p0 = Vec3(center.x + (cos(a0) * r).toFloat(), y, center.z + (sin(a0) * r).toFloat())
            val p1 = Vec3(center.x + (cos(a1) * r).toFloat(), y, center.z + (sin(a1) * r).toFloat())
            p0 to p1
        }
    }

    /**
     * Builds a sculpted, anonymized anatomical mannequin rig from a 33-landmark grid-root pose.
     */
    fun buildFromLandmarks(landmarks: List<Vec3>, scaleHint: Float = 1f): HumanRigGeometry {
        val s = scaleHint.coerceIn(0.75f, 1.25f)
        val bones = ArrayList<BoneSegment>(16)
        val joints = ArrayList<JointSphere>(14)

        val lSh = landmarks[PoseLandmarkIndex.LEFT_SHOULDER]
        val rSh = landmarks[PoseLandmarkIndex.RIGHT_SHOULDER]
        val lEl = landmarks[PoseLandmarkIndex.LEFT_ELBOW]
        val rEl = landmarks[PoseLandmarkIndex.RIGHT_ELBOW]
        val lWr = landmarks[PoseLandmarkIndex.LEFT_WRIST]
        val rWr = landmarks[PoseLandmarkIndex.RIGHT_WRIST]
        val lHip = landmarks[PoseLandmarkIndex.LEFT_HIP]
        val rHip = landmarks[PoseLandmarkIndex.RIGHT_HIP]
        val lKn = landmarks[PoseLandmarkIndex.LEFT_KNEE]
        val rKn = landmarks[PoseLandmarkIndex.RIGHT_KNEE]
        val lAn = landmarks[PoseLandmarkIndex.LEFT_ANKLE]
        val rAn = landmarks[PoseLandmarkIndex.RIGHT_ANKLE]
        val lFt = landmarks[PoseLandmarkIndex.LEFT_FOOT_INDEX]
        val rFt = landmarks[PoseLandmarkIndex.RIGHT_FOOT_INDEX]
        val nose = landmarks[PoseLandmarkIndex.NOSE]

        val midSh = (lSh + rSh) * 0.5f
        val midHip = (lHip + rHip) * 0.5f
        val midTorso = midHip.lerp(midSh, 0.45f)

        // Torso anatomical basis: +X left->right, +Y hip->shoulder, +Z back (right x up)
        val upAxis = (midSh - midHip).normalized().let { if (it.lengthSquared() < 0.5f) Vec3.UP else it }
        val rawRight = (rSh - lSh).let { it - upAxis * it.dot(upAxis) }
        val rightAxis = rawRight.normalized().let {
            if (it.lengthSquared() < 0.5f) Vec3.RIGHT else it
        }
        val backAxis = rightAxis.cross(upAxis).normalized()
        val torsoRot = quatFromBasis(rightAxis, upAxis, backAxis)

        val shHalfW = (lSh.distanceTo(rSh) * 0.5f).coerceIn(0.14f, 0.24f)
        val hipHalfW = (lHip.distanceTo(rHip) * 0.5f).coerceIn(0.10f, 0.18f)
        val torsoLen = midSh.distanceTo(midHip).coerceIn(0.32f, 0.68f)

        // Chest + waist + pelvis sculpted ovoids/cylinders (wider along X than Z)
        bones.add(
            BoneSegment(
                id = "chest",
                midpoint = midTorso.lerp(midSh, 0.55f),
                rotation = torsoRot,
                radiusX = shHalfW * 0.88f,
                length = torsoLen * 0.54f,
                radiusZ = 0.098f * s,
            ),
        )
        bones.add(
            BoneSegment(
                id = "waist",
                midpoint = midHip.lerp(midTorso, 0.52f),
                rotation = torsoRot,
                radiusX = (hipHalfW + shHalfW) * 0.42f,
                length = torsoLen * 0.44f,
                radiusZ = 0.086f * s,
            ),
        )
        joints.add(
            JointSphere(
                id = "chest_cap",
                center = midSh - upAxis * (0.04f * s),
                radiusX = shHalfW * 0.90f,
                radiusY = 0.075f * s,
                radiusZ = 0.100f * s,
                rotation = torsoRot,
            ),
        )
        joints.add(
            JointSphere(
                id = "pelvis",
                center = midHip,
                radiusX = hipHalfW * 1.05f,
                radiusY = 0.082f * s,
                radiusZ = 0.095f * s,
                rotation = torsoRot,
            ),
        )

        // Neck & generic featureless ovoid head (privacy-safe: no facial geometry)
        val headCenter = midSh + upAxis * (0.20f * s) + (nose - (midSh + upAxis * (0.20f * s))) * 0.30f
        addLimb(bones, "neck", midSh, headCenter - upAxis * (0.06f * s), 0.052f * s)
        joints.add(
            JointSphere(
                id = "head",
                center = headCenter,
                radiusX = 0.088f * s,
                radiusY = 0.112f * s,
                radiusZ = 0.098f * s,
                rotation = torsoRot,
            ),
        )

        // Arms & legs
        addLimb(bones, "l_uarm", lSh, lEl, 0.044f * s)
        addLimb(bones, "l_farm", lEl, lWr, 0.036f * s)
        addLimb(bones, "r_uarm", rSh, rEl, 0.044f * s)
        addLimb(bones, "r_farm", rEl, rWr, 0.036f * s)

        addLimb(bones, "l_thigh", lHip, lKn, 0.066f * s)
        addLimb(bones, "l_shin", lKn, lAn, 0.050f * s)
        addLimb(bones, "r_thigh", rHip, rKn, 0.066f * s)
        addLimb(bones, "r_shin", rKn, rAn, 0.050f * s)
        addLimb(bones, "l_foot", lAn, lFt, 0.034f * s)
        addLimb(bones, "r_foot", rAn, rFt, 0.034f * s)

        // Smooth joint spheres to seal every limb articulation
        joints.add(JointSphere("l_sh", lSh, 0.052f * s))
        joints.add(JointSphere("r_sh", rSh, 0.052f * s))
        joints.add(JointSphere("l_el", lEl, 0.041f * s))
        joints.add(JointSphere("r_el", rEl, 0.041f * s))
        joints.add(JointSphere("l_wr", lWr, 0.036f * s))
        joints.add(JointSphere("r_wr", rWr, 0.036f * s))
        joints.add(JointSphere("l_kn", lKn, 0.056f * s))
        joints.add(JointSphere("r_kn", rKn, 0.056f * s))
        joints.add(JointSphere("l_an", lAn, 0.042f * s))
        joints.add(JointSphere("r_an", rAn, 0.042f * s))

        return HumanRigGeometry(bones, joints)
    }

    /**
     * Compact standing capsule silhouette anchored at [rootPose] (feet at `rootPose.position.y`,
     * facing `rootPose.forward()`). Used briefly while a `.glb` `ModelInstance` is loading or if
     * the bundled mannequin asset is unavailable.
     */
    fun buildStandingSilhouette(rootPose: Pose3D, heightMeters: Float = 1.70f): HumanRigGeometry {
        val h = heightMeters.coerceIn(1.25f, 2.02f)
        val s = h / 1.70f
        fun pt(x: Float, y: Float, z: Float = 0f): Vec3 = rootPose.transformPoint(Vec3(x * s, y * s, z * s))
        val rot = rootPose.rotation
        val bones = listOf(
            BoneSegment("s_torso", pt(0f, 1.15f), rot, 0.175f * s, 0.48f * s, 0.095f * s),
            BoneSegment("s_lleg", pt(-0.10f, 0.44f), rot, 0.058f * s, 0.84f * s, 0.062f * s),
            BoneSegment("s_rleg", pt(0.10f, 0.44f), rot, 0.058f * s, 0.84f * s, 0.062f * s),
            BoneSegment("s_larm", pt(-0.23f, 1.12f), rot, 0.038f * s, 0.56f * s, 0.038f * s),
            BoneSegment("s_rarm", pt(0.23f, 1.12f), rot, 0.038f * s, 0.56f * s, 0.038f * s),
        )
        val joints = listOf(
            JointSphere("s_head", pt(0f, 1.56f), 0.092f * s, 0.115f * s, 0.102f * s, rot),
            JointSphere("s_chest", pt(0f, 1.35f), 0.190f * s, 0.075f * s, 0.100f * s, rot),
            JointSphere("s_pelvis", pt(0f, 0.88f), 0.145f * s, 0.082f * s, 0.095f * s, rot),
        )
        return HumanRigGeometry(bones, joints)
    }

    /** Computes a clean world-space label height right above the avatar's head (handles sitting). */
    fun labelAnchorY(human: HumanPresenceModel): Float {
        if (human.landmarksGrid.size >= PoseLandmarkIndex.COUNT) {
            val noseY = human.landmarksGrid[PoseLandmarkIndex.NOSE].y
            return noseY + 0.30f
        }
        return human.rootPose.position.y + human.estimatedHeightMeters.coerceIn(1.25f, 2.02f) + 0.22f
    }

    private fun addLimb(out: MutableList<BoneSegment>, id: String, a: Vec3, b: Vec3, radius: Float) {
        val diff = b - a
        val len = diff.length()
        if (len < 0.015f) return
        out.add(
            BoneSegment(
                id = id,
                midpoint = (a + b) * 0.5f,
                rotation = quaternionFromUpTo(diff),
                radiusX = radius,
                length = len,
                radiusZ = radius,
            ),
        )
    }
}
