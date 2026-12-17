package com.roomsense.sensor.rf

import com.roomsense.core.spatial.FrameId
import com.roomsense.core.spatial.Pose3D
import com.roomsense.core.spatial.Quat
import com.roomsense.core.spatial.TrackingQuality
import com.roomsense.core.spatial.Vec3
import kotlin.math.abs
import kotlin.math.pow

/**
 * Short-term **Pedestrian Dead Reckoning (PDR)** with barometric elevation stabilization.
 *
 * Bridges brief ARCore tracking drops (`PAUSED` / `LOST`, e.g., sweeping across a blank white wall
 * or dark corner) up to [maxFallbackDurationSec]:
 * - Continuously anchors pose, stationary gyro bias, gravity magnitude, and barometric altitude
 *   offset while ARCore is `TRACKING`.
 * - During drops, integrates bias-corrected gyroscope angular velocity around world axes,
 *   advances horizontally using a Weinberg peak-valley step detector (`L = K * (a_max - a_min)^0.25`),
 *   and stabilizes `Y` via EMA-smoothed barometric pressure delta (or holds `Y` if no barometer).
 */
class ImuBarometerPdr(
    private val stepThresholdMps2: Float = 1.15f,
    private val minStepIntervalNanos: Long = 320_000_000L,
    private val weinbergK: Float = 0.48f,
    private val maxFallbackDurationSec: Float = 15.0f,
) {
    private var anchorPose: Pose3D? = null
    private var currentPose: Pose3D? = null
    private var visualLostSinceNanos: Long = 0L
    private var isVisualTracking: Boolean = false

    private var lastImuTimestampNanos: Long = 0L
    private var gravityMag: Float = 9.80665f
    private var gyroBias: Vec3 = Vec3.ZERO
    private var smoothedDynAccel: Float = 0f

    // Weinberg peak-valley step state
    private var inStepPeak: Boolean = false
    private var windowPeak: Float = 0f
    private var windowValley: Float = 0f
    private var lastStepNanos: Long = 0L
    var stepCount: Int = 0
        private set

    // Barometer elevation stabilization
    private var smoothedAltitudeM: Float? = null
    private var anchorBaroAltitudeM: Float? = null

    val isFallbackActive: Boolean
        get() = !isVisualTracking && currentPose != null && visualLostSinceNanos > 0L

    /** Called on every ARCore pose update. Re-anchors PDR whenever tracking is healthy. */
    fun onVisualPose(arCorePose: Pose3D) {
        if (arCorePose.trackingQuality == TrackingQuality.TRACKING) {
            isVisualTracking = true
            visualLostSinceNanos = 0L
            anchorPose = arCorePose
            currentPose = arCorePose
            anchorBaroAltitudeM = smoothedAltitudeM
            inStepPeak = false
            windowPeak = 0f
            windowValley = 0f
        } else if (isVisualTracking) {
            isVisualTracking = false
            visualLostSinceNanos = arCorePose.timestampNanos
            anchorBaroAltitudeM = smoothedAltitudeM
        }
    }

    /** Updates EMA-smoothed barometric altitude in meters (hypsometric formula). */
    fun onBarometer(pressureHpa: Float) {
        if (pressureHpa !in 300f..1100f) return
        val alt = pressureToAltitudeMeters(pressureHpa)
        val prev = smoothedAltitudeM
        val next = if (prev == null) alt else prev + 0.18f * (alt - prev)
        smoothedAltitudeM = next
        if (isVisualTracking) {
            anchorBaroAltitudeM = next
        } else if (anchorBaroAltitudeM == null) {
            anchorBaroAltitudeM = next
        }
    }

    /**
     * Processes one calibrated IMU sample (`accel` in m/s², `gyro` in rad/s, device frame).
     * Returns an updated [Pose3D] tagged [TrackingQuality.PDR_FALLBACK] while ARCore is lost and
     * within [maxFallbackDurationSec]; returns `null` when visual tracking is active or expired.
     */
    fun onImu(timestampNanos: Long, accelMps2: Vec3, gyroRadPerSec: Vec3): Pose3D? {
        val dt = if (lastImuTimestampNanos > 0L && timestampNanos > lastImuTimestampNanos) {
            ((timestampNanos - lastImuTimestampNanos) * 1e-9f).coerceIn(0f, 0.12f)
        } else {
            0f
        }
        lastImuTimestampNanos = timestampNanos

        val accMag = accelMps2.length()
        val gyroMag = gyroRadPerSec.length()

        // Slowly refine gravity magnitude & gyro bias whenever the phone is held steady.
        if (abs(accMag - gravityMag) < 0.25f && gyroMag < 0.08f) {
            gravityMag += 0.01f * (accMag - gravityMag)
            gyroBias = gyroBias + (gyroRadPerSec - gyroBias) * 0.015f
        }

        val dyn = accMag - gravityMag
        smoothedDynAccel += 0.30f * (dyn - smoothedDynAccel)

        if (isVisualTracking) return null
        val pose = currentPose ?: return null
        val lostStart = if (visualLostSinceNanos > 0L) visualLostSinceNanos else timestampNanos
        if (visualLostSinceNanos == 0L) visualLostSinceNanos = lostStart

        val elapsedSec = (timestampNanos - lostStart) * 1e-9f
        if (elapsedSec > maxFallbackDurationSec) {
            return null
        }

        // 1. Integrate bias-corrected gyroscope angular velocity (small-angle quaternion update).
        var nextRot = pose.rotation
        if (dt > 0f) {
            val omega = gyroRadPerSec - gyroBias
            val angle = omega.length() * dt
            if (angle > 1e-6f) {
                val dq = Quat.fromAxisAngle(omega / omega.length(), angle)
                nextRot = (pose.rotation * dq).normalized()
            }
        }

        // 2. Weinberg peak-valley step detection on low-pass dynamic acceleration.
        var nextPos = pose.position
        var stepped = false
        if (smoothedDynAccel > stepThresholdMps2) {
            if (!inStepPeak) {
                inStepPeak = true
                windowPeak = smoothedDynAccel
            } else if (smoothedDynAccel > windowPeak) {
                windowPeak = smoothedDynAccel
            }
        } else if (inStepPeak) {
            if (smoothedDynAccel < windowValley) windowValley = smoothedDynAccel
            if (smoothedDynAccel < -0.25f * stepThresholdMps2) {
                if (timestampNanos - lastStepNanos >= minStepIntervalNanos) {
                    val amplitude = (windowPeak - windowValley).coerceAtLeast(0.2f)
                    val stepLen = (weinbergK * amplitude.toDouble().pow(0.25).toFloat()).coerceIn(0.35f, 0.85f)
                    val fwd = nextRot.rotate(Vec3.FORWARD)
                    val horiz = Vec3(fwd.x, 0f, fwd.z)
                    val dir = if (horiz.lengthSquared() > 1e-4f) horiz.normalized() else Vec3(0f, 0f, -1f)
                    nextPos += dir * stepLen
                    lastStepNanos = timestampNanos
                    stepCount++
                    stepped = true
                }
                inStepPeak = false
                windowPeak = 0f
                windowValley = 0f
            }
        }

        // 3. Stabilize elevation Y using barometric delta relative to the ARCore loss anchor.
        val baseY = anchorPose?.position?.y ?: pose.position.y
        val curAlt = smoothedAltitudeM
        val refAlt = anchorBaroAltitudeM
        val stabilizedY = if (curAlt != null && refAlt != null) {
            baseY + (curAlt - refAlt).coerceIn(-6.0f, 6.0f)
        } else {
            baseY
        }
        nextPos = Vec3(nextPos.x, stabilizedY, nextPos.z)

        val updated = Pose3D(
            position = nextPos,
            rotation = nextRot,
            timestampNanos = timestampNanos,
            frameId = FrameId.ARCORE_WORLD,
            trackingQuality = TrackingQuality.PDR_FALLBACK,
        )
        currentPose = updated
        // Return updated pose (callers throttle publication to ~15–20 Hz or emit immediately on step).
        return if (stepped || dt > 0f) updated else null
    }

    fun reset() {
        anchorPose = null
        currentPose = null
        visualLostSinceNanos = 0L
        isVisualTracking = false
        lastImuTimestampNanos = 0L
        smoothedDynAccel = 0f
        inStepPeak = false
        windowPeak = 0f
        windowValley = 0f
        lastStepNanos = 0L
        stepCount = 0
        smoothedAltitudeM = null
        anchorBaroAltitudeM = null
    }

    companion object {
        fun pressureToAltitudeMeters(pressureHpa: Float): Float =
            (44_330.0 * (1.0 - (pressureHpa.toDouble() / 1013.25).pow(0.19029495))).toFloat()
    }
}
