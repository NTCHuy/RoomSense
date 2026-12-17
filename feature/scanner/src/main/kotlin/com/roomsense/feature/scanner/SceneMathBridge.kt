package com.roomsense.feature.scanner

import com.google.ar.core.Plane
import com.google.ar.core.Pose
import com.google.ar.core.TrackingFailureReason
import com.google.ar.core.TrackingState
import com.roomsense.core.spatial.DetectedPlane
import com.roomsense.core.spatial.FrameId
import com.roomsense.core.spatial.PlaneCategory
import com.roomsense.core.spatial.Pose3D
import com.roomsense.core.spatial.Quat
import com.roomsense.core.spatial.TrackingQuality
import com.roomsense.core.spatial.Vec3
import dev.romainguy.kotlin.math.Quaternion
import io.github.sceneview.math.Position
import io.github.sceneview.math.Rotation
import io.github.sceneview.math.toRotation

internal fun Vec3.toScenePosition(): Position = Position(x, y, z)

internal fun Quat.toSceneRotation(): Rotation = Quaternion(x, y, z, w).toRotation()

internal fun Pose.toPose3D(
    timestampNanos: Long,
    trackingQuality: TrackingQuality,
    frameId: FrameId = FrameId.ARCORE_WORLD,
): Pose3D = Pose3D(
    position = Vec3(tx(), ty(), tz()),
    rotation = Quat(qx(), qy(), qz(), qw()),
    timestampNanos = timestampNanos,
    frameId = frameId,
    trackingQuality = trackingQuality,
)

internal fun TrackingState.toTrackingQuality(failureReason: TrackingFailureReason?): TrackingQuality =
    when (this) {
        TrackingState.TRACKING -> TrackingQuality.TRACKING
        TrackingState.PAUSED -> when (failureReason) {
            TrackingFailureReason.INSUFFICIENT_FEATURES,
            TrackingFailureReason.EXCESSIVE_MOTION,
            TrackingFailureReason.INSUFFICIENT_LIGHT -> TrackingQuality.LIMITED_INITIALIZING
            else -> TrackingQuality.LIMITED_RELOCALIZING
        }
        TrackingState.STOPPED -> TrackingQuality.LOST
    }

internal fun TrackingFailureReason?.toUserGuidance(): String? = when (this) {
    null, TrackingFailureReason.NONE -> null
    TrackingFailureReason.INSUFFICIENT_LIGHT -> "Low light — move to a brighter area or enable FMCW acoustic sonar"
    TrackingFailureReason.EXCESSIVE_MOTION -> "Moving too fast — pan the phone smoothly"
    TrackingFailureReason.INSUFFICIENT_FEATURES -> "Low surface texture — point toward corners or furniture"
    TrackingFailureReason.CAMERA_UNAVAILABLE -> "Camera is in use by another app"
    TrackingFailureReason.BAD_STATE -> "AR tracking paused — wait a moment to recover"
    else -> "AR tracking limited — pan slowly toward textured surfaces"
}

/**
 * Copies an ARCore [Plane] into an immutable [DetectedPlane] in [FrameId.ARCORE_WORLD].
 * Uses `duplicate()` on the polygon `FloatBuffer` so ARCore's internal buffer cursor is untouched.
 */
internal fun Plane.toDetectedPlaneOrNull(
    timestampNanos: Long,
    cameraY: Float,
): DetectedPlane? {
    if (trackingState != TrackingState.TRACKING || subsumedBy != null) return null
    if (extentX <= 0.02f || extentZ <= 0.02f) return null

    val center = centerPose
    val category = when (type) {
        Plane.Type.VERTICAL -> PlaneCategory.WALL
        Plane.Type.HORIZONTAL_DOWNWARD_FACING -> PlaneCategory.CEILING
        Plane.Type.HORIZONTAL_UPWARD_FACING ->
            if (center.ty() < cameraY - 0.55f) PlaneCategory.FLOOR else PlaneCategory.HORIZONTAL_SURFACE
    }

    val polyBuf = polygon.duplicate()
    polyBuf.rewind()
    val count = polyBuf.remaining()
    val vertices = ArrayList<Float>(count)
    repeat(count) { vertices.add(polyBuf.get()) }

    return DetectedPlane(
        id = System.identityHashCode(this),
        category = category,
        centerPose = center.toPose3D(timestampNanos, TrackingQuality.TRACKING),
        extentX = extentX,
        extentZ = extentZ,
        polygonXZ = vertices,
        lastUpdatedNanos = timestampNanos,
    )
}
