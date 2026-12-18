package com.roomsense.sensor.rf

import com.roomsense.core.spatial.FrameId
import com.roomsense.core.spatial.Pose3D
import com.roomsense.core.spatial.Quat
import com.roomsense.core.spatial.TrackingQuality
import com.roomsense.core.spatial.Vec3
import kotlin.math.abs
import kotlin.math.pow

/**
 * **Pedestrian Dead Reckoning (PDR)** with barometric elevation stabilization and optional
 * continuous standalone sensor-fusion mode for devices without ARCore support.
 *
 * - On ARCore devices, bridges brief tracking drops (`PAUSED` / `LOST`) up to [maxFallbackDurationSec].
 * - In standalone mode ([setStandaloneMode]), initializes at handheld eye height (`1.35 m`),
 *   fuses drift-free hardware rotation-vector orientation when available, runs continuously
 *   without timeout, and supports both automatic Weinberg step detection and manual step nudges.
 */
class ImuBarometerPdr(
    private val stepThresholdMps2: Float = 1.15f,
    private val minStepIntervalNanos: Long = 320_000_000L,
    private val weinbergK: Float = 0.48f,
    private val maxFallbackDurationSec: Float = 15.0f,
) {
    private var standaloneMode: Boolean = false
    private var standaloneInitialHeightM: Float = DEFAULT_HANDHELD_HEIGHT_M
    private var latestWorldOrientation: Quat? = null
    private var standaloneYawOffset: Quat? = null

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
        get() = !isVisualTracking && currentPose != null && (standaloneMode || visualLostSinceNanos > 0L)

    /** Latest known 6-DoF pose (ARCore or standalone PDR), if initialized. */
    fun currentPose(): Pose3D? = currentPose

    /** Enables or disables continuous non-ARCore standalone 6-DoF tracking mode. */
    fun setStandaloneMode(enabled: Boolean, initialHeightMeters: Float = DEFAULT_HANDHELD_HEIGHT_M) {
        standaloneMode = enabled
        standaloneInitialHeightM = initialHeightMeters.coerceIn(0.4f, 2.2f)
        if (enabled && currentPose == null) {
            val initRot = alignedStandaloneOrientation() ?: Quat.IDENTITY
            val seed = Pose3D(
                position = Vec3(0f, standaloneInitialHeightM, 0f),
                rotation = initRot,
                timestampNanos = lastImuTimestampNanos,
                frameId = FrameId.ARCORE_WORLD,
                trackingQuality = TrackingQuality.PDR_FALLBACK,
            )
            anchorPose = seed
            currentPose = seed
            anchorBaroAltitudeM = smoothedAltitudeM
        }
    }

    /** Supplies drift-free hardware rotation-vector orientation in Y-up world coordinates. */
    fun onOrientation(worldOrientation: Quat?) {
        if (worldOrientation == null) return
        if (standaloneMode && standaloneYawOffset == null) {
            standaloneYawOffset = Quat.fromYawRadians(-worldOrientation.toYawRadians())
        }
        latestWorldOrientation = worldOrientation
    }

    /** Manually advances the standalone pose forward along the current horizontal heading. */
    fun nudgeStep(distanceMeters: Float = 0.55f, timestampNanos: Long = lastImuTimestampNanos): Pose3D? {
        if (isVisualTracking) return null
        val base = currentPose ?: if (standaloneMode) {
            Pose3D(
                position = Vec3(0f, standaloneInitialHeightM, 0f),
                rotation = alignedStandaloneOrientation() ?: Quat.IDENTITY,
                timestampNanos = timestampNanos,
                frameId = FrameId.ARCORE_WORLD,
                trackingQuality = TrackingQuality.PDR_FALLBACK,
            ).also {
                anchorPose = it
                currentPose = it
            }
        } else {
            return null
        }

        val rot = alignedStandaloneOrientation() ?: base.rotation
        val fwd = rot.rotate(Vec3.FORWARD)
        val horiz = Vec3(fwd.x, 0f, fwd.z)
        val dir = if (horiz.lengthSquared() > 1e-4f) horiz.normalized() else Vec3(0f, 0f, -1f)
        val nextPos = base.position + dir * distanceMeters.coerceIn(0.10f, 1.25f)
        stepCount++
        val updated = Pose3D(
            position = nextPos,
            rotation = rot,
            timestampNanos = if (timestampNanos > 0L) timestampNanos else base.timestampNanos,
            frameId = FrameId.ARCORE_WORLD,
            trackingQuality = TrackingQuality.PDR_FALLBACK,
        )
        currentPose = updated
        return updated
    }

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
     * Returns an updated [Pose3D] tagged [TrackingQuality.PDR_FALLBACK] while ARCore is lost
     * (within [maxFallbackDurationSec]) or continuously while [standaloneMode] is active.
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

        var pose = currentPose
        if (pose == null) {
            if (!standaloneMode) return null
            val seed = Pose3D(
                position = Vec3(0f, standaloneInitialHeightM, 0f),
                rotation = alignedStandaloneOrientation() ?: Quat.IDENTITY,
                timestampNanos = timestampNanos,
                frameId = FrameId.ARCORE_WORLD,
                trackingQuality = TrackingQuality.PDR_FALLBACK,
            )
            anchorPose = seed
            currentPose = seed
            anchorBaroAltitudeM = smoothedAltitudeM
            pose = seed
        }

        if (!standaloneMode) {
            val lostStart = if (visualLostSinceNanos > 0L) visualLostSinceNanos else timestampNanos
            if (visualLostSinceNanos == 0L) visualLostSinceNanos = lostStart
            val elapsedSec = (timestampNanos - lostStart) * 1e-9f
            if (elapsedSec > maxFallbackDurationSec) {
                return null
            }
        }

        // 1. Prefer drift-free hardware rotation-vector orientation in standalone mode, else integrate gyro.
        var nextRot = if (standaloneMode) {
            alignedStandaloneOrientation() ?: pose.rotation
        } else {
            pose.rotation
        }
        if ((!standaloneMode || latestWorldOrientation == null) && dt > 0f) {
            val omega = gyroRadPerSec - gyroBias
            val angle = omega.length() * dt
            if (angle > 1e-6f) {
                val dq = Quat.fromAxisAngle(omega / omega.length(), angle)
                nextRot = (pose.rotation * dq).normalized()
            }
        }

        // 2. Weinberg peak-valley step detection on low-pass dynamic acceleration.
        val activeThreshold = if (standaloneMode) (stepThresholdMps2 * 0.78f) else stepThresholdMps2
        var nextPos = pose.position
        var stepped = false
        if (smoothedDynAccel > activeThreshold) {
            if (!inStepPeak) {
                inStepPeak = true
                windowPeak = smoothedDynAccel
            } else if (smoothedDynAccel > windowPeak) {
                windowPeak = smoothedDynAccel
            }
        } else if (inStepPeak) {
            if (smoothedDynAccel < windowValley) windowValley = smoothedDynAccel
            if (smoothedDynAccel < -0.25f * activeThreshold) {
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

        // 3. Stabilize elevation Y using barometric delta relative to the anchor.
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
        return if (stepped || dt > 0f || standaloneMode) updated else null
    }

    private fun alignedStandaloneOrientation(): Quat? {
        val raw = latestWorldOrientation ?: return null
        val yawOff = standaloneYawOffset ?: return raw
        return (yawOff * raw).normalized()
    }

    fun reset() {
        anchorPose = null
        currentPose = null
        standaloneYawOffset = null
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
        if (standaloneMode) {
            setStandaloneMode(true, standaloneInitialHeightM)
        }
    }

    companion object {
        const val DEFAULT_HANDHELD_HEIGHT_M = 1.35f

        fun pressureToAltitudeMeters(pressureHpa: Float): Float =
            (44_330.0 * (1.0 - (pressureHpa.toDouble() / 1013.25).pow(0.19029495))).toFloat()
    }
}
