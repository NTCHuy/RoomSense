package com.roomsense.core.spatial

import kotlinx.serialization.Serializable
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Identifies the coordinate frame in which a [Pose3D] or [Vec3] is expressed.
 *
 * RoomSense uses a single **right-handed, gravity-aligned, metric (1 unit = 1 m), Y-up**
 * world convention matching ARCore, Google Filament, SceneView, and glTF 2.0 with zero axis swizzle:
 * - `+X`: Right
 * - `+Y`: Up (anti-gravity)
 * - `-Z`: Forward (local camera viewing axis)
 */
@Serializable
enum class FrameId {
    /** Raw ARCore Visual-Inertial SLAM session world frame (origin at first tracked pose). */
    ARCORE_WORLD,

    /** Gravity-aligned room frame offset by [WorldOriginAlignment] (e.g. snapped floor anchor or relocalized map root). */
    ROOM_WORLD,

    /** Device display-oriented camera frame (`-Z` optical viewing direction, `+Y` top of display). */
    DEVICE_CAMERA,

    /** Android `SensorManager` hardware frame (portrait natural orientation: `+X` right, `+Y` up, `+Z` out of screen). */
    DEVICE_IMU,
}

@Serializable
enum class TrackingQuality {
    TRACKING,
    LIMITED_INITIALIZING,
    LIMITED_RELOCALIZING,
    PDR_FALLBACK,
    LOST,
}

@Serializable
data class Vec3(
    val x: Float,
    val y: Float,
    val z: Float,
) {
    operator fun plus(other: Vec3): Vec3 = Vec3(x + other.x, y + other.y, z + other.z)
    operator fun minus(other: Vec3): Vec3 = Vec3(x - other.x, y - other.y, z - other.z)
    operator fun unaryMinus(): Vec3 = Vec3(-x, -y, -z)
    operator fun times(scalar: Float): Vec3 = Vec3(x * scalar, y * scalar, z * scalar)
    operator fun div(scalar: Float): Vec3 = Vec3(x / scalar, y / scalar, z / scalar)

    fun dot(other: Vec3): Float = x * other.x + y * other.y + z * other.z

    fun cross(other: Vec3): Vec3 = Vec3(
        x = y * other.z - z * other.y,
        y = z * other.x - x * other.z,
        z = x * other.y - y * other.x,
    )

    fun lengthSquared(): Float = x * x + y * y + z * z
    fun length(): Float = sqrt(lengthSquared())

    fun normalized(): Vec3 {
        val len = length()
        return if (len > EPSILON) this / len else ZERO
    }

    fun distanceTo(other: Vec3): Float = (this - other).length()
    fun distanceSquaredTo(other: Vec3): Float = (this - other).lengthSquared()

    fun lerp(target: Vec3, t: Float): Vec3 = Vec3(
        x = x + (target.x - x) * t,
        y = y + (target.y - y) * t,
        z = z + (target.z - z) * t,
    )

    companion object {
        private const val EPSILON = 1e-6f
        val ZERO = Vec3(0f, 0f, 0f)
        val RIGHT = Vec3(1f, 0f, 0f)
        val UP = Vec3(0f, 1f, 0f)
        val FORWARD = Vec3(0f, 0f, -1f)
    }
}

/**
 * Unit quaternion `(x, y, z, w)` matching ARCore `Pose.getRotationQuaternion` and `kotlin-math`.
 */
@Serializable
data class Quat(
    val x: Float,
    val y: Float,
    val z: Float,
    val w: Float,
) {
    fun normalized(): Quat {
        val len = sqrt(x * x + y * y + z * z + w * w)
        return if (len > EPSILON) Quat(x / len, y / len, z / len, w / len) else IDENTITY
    }

    fun conjugate(): Quat = Quat(-x, -y, -z, w)

    fun inverse(): Quat = normalized().conjugate()

    /** Hamilton product `this * other`. */
    operator fun times(other: Quat): Quat = Quat(
        x = w * other.x + x * other.w + y * other.z - z * other.y,
        y = w * other.y - x * other.z + y * other.w + z * other.x,
        z = w * other.z + x * other.y - y * other.x + z * other.w,
        w = w * other.w - x * other.x - y * other.y - z * other.z,
    )

    /** Rotates a 3D vector assuming `this` is unit-length. */
    fun rotate(v: Vec3): Vec3 {
        val qx = x
        val qy = y
        val qz = z
        val qw = w
        val tx = 2f * (qy * v.z - qz * v.y)
        val ty = 2f * (qz * v.x - qx * v.z)
        val tz = 2f * (qx * v.y - qy * v.x)
        return Vec3(
            x = v.x + qw * tx + (qy * tz - qz * ty),
            y = v.y + qw * ty + (qz * tx - qx * tz),
            z = v.z + qw * tz + (qx * ty - qy * tx),
        )
    }

    /**
     * Right-handed heading angle in radians around `+Y` (`0` = facing `-Z`, `+pi/2` = facing `-X`).
     */
    fun toYawRadians(): Float {
        val fwd = rotate(Vec3.FORWARD)
        return atan2(-fwd.x, -fwd.z)
    }

    fun toYawDegrees(): Float = (toYawRadians() * RAD_TO_DEG).toFloat()

    /** Spherical linear interpolation following the shortest arc. */
    fun slerp(target: Quat, t: Float): Quat {
        val a = normalized()
        var b = target.normalized()
        var dot = a.x * b.x + a.y * b.y + a.z * b.z + a.w * b.w
        if (dot < 0f) {
            dot = -dot
            b = Quat(-b.x, -b.y, -b.z, -b.w)
        }
        if (dot > 0.9995f) {
            return Quat(
                x = a.x + (b.x - a.x) * t,
                y = a.y + (b.y - a.y) * t,
                z = a.z + (b.z - a.z) * t,
                w = a.w + (b.w - a.w) * t,
            ).normalized()
        }
        val theta0 = acos(dot.coerceIn(-1f, 1f))
        val sinTheta0 = sin(theta0)
        val s0 = sin((1f - t) * theta0) / sinTheta0
        val s1 = sin(t * theta0) / sinTheta0
        return Quat(
            x = a.x * s0 + b.x * s1,
            y = a.y * s0 + b.y * s1,
            z = a.z * s0 + b.z * s1,
            w = a.w * s0 + b.w * s1,
        )
    }

    companion object {
        private const val EPSILON = 1e-6f
        private const val RAD_TO_DEG = 180.0 / PI
        private const val DEG_TO_RAD = PI / 180.0

        val IDENTITY = Quat(0f, 0f, 0f, 1f)

        fun fromAxisAngle(axis: Vec3, angleRadians: Float): Quat {
            val norm = axis.normalized()
            val half = angleRadians * 0.5f
            val s = sin(half)
            return Quat(norm.x * s, norm.y * s, norm.z * s, cos(half)).normalized()
        }

        fun fromYawRadians(yawRadians: Float): Quat {
            val half = yawRadians * 0.5f
            return Quat(0f, sin(half), 0f, cos(half))
        }

        fun fromYawDegrees(yawDegrees: Float): Quat =
            fromYawRadians((yawDegrees * DEG_TO_RAD).toFloat())

        fun fromEulerZyxDegrees(pitchXDeg: Float, yawYDeg: Float, rollZDeg: Float): Quat {
            val rx = fromAxisAngle(Vec3.RIGHT, (pitchXDeg * DEG_TO_RAD).toFloat())
            val ry = fromAxisAngle(Vec3.UP, (yawYDeg * DEG_TO_RAD).toFloat())
            val rz = fromAxisAngle(Vec3(0f, 0f, 1f), (rollZDeg * DEG_TO_RAD).toFloat())
            return (rz * ry * rx).normalized()
        }
    }
}

/**
 * Rigid-body 6-DoF SE(3) pose expressing a child frame inside [frameId].
 *
 * A point `p_local` maps to the parent frame via `position + rotation.rotate(p_local)`.
 */
@Serializable
data class Pose3D(
    val position: Vec3 = Vec3.ZERO,
    val rotation: Quat = Quat.IDENTITY,
    val timestampNanos: Long = 0L,
    val frameId: FrameId = FrameId.ROOM_WORLD,
    val trackingQuality: TrackingQuality = TrackingQuality.TRACKING,
) {
    fun transformPoint(localPoint: Vec3): Vec3 = position + rotation.rotate(localPoint)

    fun inverseTransformPoint(parentPoint: Vec3): Vec3 =
        rotation.inverse().rotate(parentPoint - position)

    fun transformDirection(localDirection: Vec3): Vec3 = rotation.rotate(localDirection)

    fun inverse(newTimestampNanos: Long = timestampNanos): Pose3D {
        val invRot = rotation.inverse()
        return Pose3D(
            position = -invRot.rotate(position),
            rotation = invRot,
            timestampNanos = newTimestampNanos,
            frameId = frameId,
            trackingQuality = trackingQuality,
        )
    }

    /** Composes `this` (A_T_B) with [other] (B_T_C) to yield A_T_C. */
    fun compose(other: Pose3D): Pose3D = Pose3D(
        position = transformPoint(other.position),
        rotation = (rotation * other.rotation).normalized(),
        timestampNanos = maxOf(timestampNanos, other.timestampNanos),
        frameId = frameId,
        trackingQuality = other.trackingQuality,
    )

    fun forward(): Vec3 = rotation.rotate(Vec3.FORWARD)
    fun right(): Vec3 = rotation.rotate(Vec3.RIGHT)
    fun up(): Vec3 = rotation.rotate(Vec3.UP)

    companion object {
        val IDENTITY = Pose3D()
    }
}

/**
 * Maps poses and points between ARCore's ephemeral session frame ([FrameId.ARCORE_WORLD])
 * and the persistent, user-aligned [FrameId.ROOM_WORLD] frame.
 *
 * Re-centering the floor origin or applying loop-closure correction from Wi-Fi RTT / geomagnetic
 * relocalization updates [roomFromArCore] without rebuilding the ARCore session.
 */
@Serializable
data class WorldOriginAlignment(
    val roomFromArCore: Pose3D = Pose3D.IDENTITY.copy(frameId = FrameId.ROOM_WORLD),
) {
    fun toRoomPose(arCorePose: Pose3D): Pose3D =
        roomFromArCore.compose(arCorePose).copy(frameId = FrameId.ROOM_WORLD)

    fun toRoomPoint(arCorePoint: Vec3): Vec3 = roomFromArCore.transformPoint(arCorePoint)

    fun toArCorePoint(roomPoint: Vec3): Vec3 = roomFromArCore.inverseTransformPoint(roomPoint)

    companion object {
        val IDENTITY = WorldOriginAlignment()

        /**
         * Builds a gravity-preserving (4-DoF: XYZ + yaw) alignment placing the given ARCore
         * camera/anchor pose at the room origin `(0, 0, 0)` facing `-Z`.
         *
         * Preserving pitch/roll avoids tilting the gravity-aligned voxel grid if the phone is held
         * at an angle when the user taps "Set Origin".
         */
        fun fromGravityAlignedAnchor(
            arCorePose: Pose3D,
            floorElevationY: Float = arCorePose.position.y,
        ): WorldOriginAlignment {
            val yawOnly = Quat.fromYawRadians(arCorePose.rotation.toYawRadians())
            val anchorInAr = Pose3D(
                position = Vec3(arCorePose.position.x, floorElevationY, arCorePose.position.z),
                rotation = yawOnly,
                timestampNanos = arCorePose.timestampNanos,
                frameId = FrameId.ARCORE_WORLD,
            )
            return WorldOriginAlignment(
                roomFromArCore = anchorInAr.inverse().copy(frameId = FrameId.ROOM_WORLD),
            )
        }
    }
}

/**
 * Shared geometric transforms used across visual depth (Phase 2), IMU/PDR (Phase 3),
 * and MediaPipe pose projection (Phase 5).
 */
object CoordinateFrame {

    /**
     * Unprojects a depth image pixel `(u, v)` with pinhole intrinsics `(fx, fy, cx, cy)` and
     * metric depth `depthMeters` (along camera forward `-Z`) into [FrameId.DEVICE_CAMERA].
     *
     * Image pixel origin `(0, 0)` is top-left (`+v` down), while camera `+Y` points up.
     */
    fun unprojectDepthPixel(
        u: Float,
        v: Float,
        fx: Float,
        fy: Float,
        cx: Float,
        cy: Float,
        depthMeters: Float,
    ): Vec3 = Vec3(
        x = (u - cx) * depthMeters / fx,
        y = -(v - cy) * depthMeters / fy,
        z = -depthMeters,
    )

    /**
     * Remaps a 3-axis vector from Android's natural portrait hardware frame ([FrameId.DEVICE_IMU])
     * into the current display-oriented axes for `displayRotationDegrees` in `{0, 90, 180, 270}`
     * (counter-clockwise display rotation matching `Surface.ROTATION_*`).
     */
    fun remapImuForDisplayRotation(raw: Vec3, displayRotationDegrees: Int): Vec3 =
        when (((displayRotationDegrees % 360) + 360) % 360) {
            0 -> raw
            90 -> Vec3(-raw.y, raw.x, raw.z)
            180 -> Vec3(-raw.x, -raw.y, raw.z)
            270 -> Vec3(raw.y, -raw.x, raw.z)
            else -> throw IllegalArgumentException(
                "displayRotationDegrees must be a multiple of 90, got $displayRotationDegrees",
            )
        }

    /**
     * Converts a MediaPipe PoseLandmarker 3D world-landmark offset (meters, hip-centered,
     * `+X` right, `+Y` down, `+Z` away from camera) into [FrameId.DEVICE_CAMERA] (`+Y` up, `-Z` forward).
     */
    fun mediaPipeWorldOffsetToCamera(x: Float, y: Float, z: Float): Vec3 =
        Vec3(x = x, y = -y, z = -z)
}
