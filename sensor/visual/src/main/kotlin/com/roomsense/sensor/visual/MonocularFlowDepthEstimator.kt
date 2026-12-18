package com.roomsense.sensor.visual

import com.roomsense.core.sensors.DepthSourceMode
import com.roomsense.core.sensors.SensorFrame
import com.roomsense.core.spatial.CoordinateFrame
import com.roomsense.core.spatial.DetectedPlane
import com.roomsense.core.spatial.FrameId
import com.roomsense.core.spatial.PlaneCategory
import com.roomsense.core.spatial.Pose3D
import com.roomsense.core.spatial.Quat
import com.roomsense.core.spatial.Vec3
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class MonocularParallaxConfig(
    val gridStridePx: Int = 6,
    val patchHalfSize: Int = 2,
    val depthHypotheses: Int = 18,
    val minDepthMeters: Float = 0.45f,
    val maxDepthMeters: Float = 4.2f,
    val minBaselineMeters: Float = 0.06f,
    val keyframeRefreshMeters: Float = 0.24f,
    val maxBaselineMeters: Float = 1.8f,
    val maxRotationWithoutTranslationDeg: Float = 32f,
    val minPatchStdDev: Float = 10f,
    val maxZsad: Float = 20f,
    val minUniquenessRatio: Float = 0.12f,
)

data class ParallaxKeyFrame(
    val timestampNanos: Long,
    val width: Int,
    val height: Int,
    val luma: ByteArray,
    val pose: Pose3D,
    val fx: Float,
    val fy: Float,
    val cx: Float,
    val cy: Float,
)

/**
 * Pure-Kotlin Multi-View Stereo (MVS) epipolar plane-sweep depth estimator for non-ARCore phones.
 *
 * Pairs consecutive downsampled Camera2 luma (`Y`) frames with IMU + RotationVector + Step-PDR
 * 6-DoF poses. Because relative rotation `R_rel` and translation `t_rel` are known from sensor
 * fusion, each textured patch in the keyframe is searched strictly along its 1D epipolar line in
 * inverse-depth space using illumination-invariant zero-mean SAD (ZSAD) + uniqueness filtering.
 */
class MonocularFlowDepthEstimator(
    private val config: MonocularParallaxConfig = MonocularParallaxConfig(),
) {
    private var keyFrame: ParallaxKeyFrame? = null
    private val invDepths: FloatArray = FloatArray(config.depthHypotheses.coerceAtLeast(4)) { i ->
        val t = i.toFloat() / (config.depthHypotheses.coerceAtLeast(4) - 1).toFloat()
        val invFar = 1f / config.maxDepthMeters
        val invNear = 1f / config.minDepthMeters
        invFar + t * (invNear - invFar)
    }

    fun reset() {
        keyFrame = null
    }

    /**
     * Ingests one upright or sensor-aligned grayscale frame with matching pinhole intrinsics and
     * camera-to-world [pose]. Returns a sparse-grid [SensorFrame.RawDepth] tagged
     * [DepthSourceMode.MONOCULAR_PARALLAX] whenever baseline parallax is sufficient, or `null`
     * while accumulating baseline.
     */
    fun processFrame(
        timestampNanos: Long,
        width: Int,
        height: Int,
        luma: ByteArray,
        pose: Pose3D,
        fx: Float,
        fy: Float,
        cx: Float,
        cy: Float,
    ): SensorFrame.RawDepth? {
        if (width < 24 || height < 24 || luma.size < width * height || fx <= 1f || fy <= 1f) {
            return null
        }

        val prev = keyFrame
        if (prev == null || prev.width != width || prev.height != height) {
            keyFrame = ParallaxKeyFrame(timestampNanos, width, height, luma.copyOf(), pose, fx, fy, cx, cy)
            return null
        }

        val baseline = prev.pose.position.distanceTo(pose.position)
        val fwdDot = prev.pose.forward().dot(pose.forward()).coerceIn(-1f, 1f)
        val rotTooLarge = fwdDot < cos(Math.toRadians(config.maxRotationWithoutTranslationDeg.toDouble())).toFloat()

        if (baseline > config.maxBaselineMeters || (baseline < config.minBaselineMeters && rotTooLarge)) {
            keyFrame = ParallaxKeyFrame(timestampNanos, width, height, luma.copyOf(), pose, fx, fy, cx, cy)
            return null
        }
        if (baseline < config.minBaselineMeters) {
            return null
        }

        val stride = config.gridStridePx.coerceAtLeast(2)
        val half = config.patchHalfSize.coerceAtLeast(1)
        val margin = half + 1
        val gridW = ((width - 2 * margin) / stride).coerceAtLeast(1)
        val gridH = ((height - 2 * margin) / stride).coerceAtLeast(1)
        val outDepth = ShortArray(gridW * gridH)
        val outConf = ByteArray(gridW * gridH)

        // Transform points from keyframe camera space into current camera space.
        val currFromPrev = pose.inverse().compose(prev.pose)
        val patchLen = (2 * half + 1) * (2 * half + 1)
        val patch0 = FloatArray(patchLen)
        val costs = FloatArray(invDepths.size)

        var validCount = 0
        for (gy in 0 until gridH) {
            val v0 = margin + gy * stride
            for (gx in 0 until gridW) {
                val u0 = margin + gx * stride
                val mean0 = extractPatchAndStdDev(prev.luma, width, u0, v0, half, patch0)
                if (mean0 < 0f) continue // rejected as low-texture

                val rayX = (u0 - prev.cx) / prev.fx
                val rayY = -(v0 - prev.cy) / prev.fy

                var bestIdx = -1
                var bestCost = Float.MAX_VALUE
                for (k in invDepths.indices) {
                    val d = 1f / invDepths[k]
                    val pCam0 = Vec3(rayX * d, rayY * d, -d)
                    val pCam1 = currFromPrev.transformPoint(pCam0)
                    val z1 = -pCam1.z
                    if (z1 < 0.25f) {
                        costs[k] = Float.MAX_VALUE
                        continue
                    }
                    val u1 = (pCam1.x * fx / z1 + cx).roundToInt()
                    val v1 = (-pCam1.y * fy / z1 + cy).roundToInt()
                    if (u1 < half || u1 >= width - half || v1 < half || v1 >= height - half) {
                        costs[k] = Float.MAX_VALUE
                        continue
                    }
                    val zsad = computeZsad(luma, width, u1, v1, half, patch0)
                    costs[k] = zsad
                    if (zsad < bestCost) {
                        bestCost = zsad
                        bestIdx = k
                    }
                }

                if (bestIdx < 0 || bestCost > config.maxZsad) continue

                var secondBest = Float.MAX_VALUE
                for (k in costs.indices) {
                    if (abs(k - bestIdx) <= 1) continue
                    if (costs[k] < secondBest) secondBest = costs[k]
                }
                if (secondBest == Float.MAX_VALUE) continue

                val uniqueness = (secondBest - bestCost) / (secondBest + 1e-3f)
                if (uniqueness < config.minUniquenessRatio) continue

                // Sub-step parabolic refinement in inverse-depth space.
                var refinedInvD = invDepths[bestIdx]
                if (bestIdx in 1 until invDepths.size - 1) {
                    val cL = costs[bestIdx - 1]
                    val cC = costs[bestIdx]
                    val cR = costs[bestIdx + 1]
                    if (cL < Float.MAX_VALUE * 0.5f && cR < Float.MAX_VALUE * 0.5f) {
                        val denom = 2f * (cL - 2f * cC + cR)
                        if (abs(denom) > 1e-4f) {
                            val delta = ((cL - cR) / denom).coerceIn(-0.5f, 0.5f)
                            val step = invDepths[1] - invDepths[0]
                            refinedInvD = (refinedInvD + delta * step).coerceIn(
                                1f / config.maxDepthMeters,
                                1f / config.minDepthMeters,
                            )
                        }
                    }
                }

                val depthM = (1f / refinedInvD).coerceIn(config.minDepthMeters, config.maxDepthMeters)
                val outIdx = gy * gridW + gx
                outDepth[outIdx] = (depthM * 1_000f).roundToInt().coerceIn(1, 65_535).toShort()

                val costScore = (1f - bestCost / config.maxZsad).coerceIn(0f, 1f)
                val uniqScore = (uniqueness / 0.45f).coerceIn(0f, 1f)
                val confNorm = (0.35f + 0.65f * (0.55f * costScore + 0.45f * uniqScore)).coerceIn(0.35f, 0.96f)
                outConf[outIdx] = (confNorm * 255f).roundToInt().coerceIn(1, 255).toByte()
                validCount++
            }
        }

        if (baseline >= config.keyframeRefreshMeters) {
            keyFrame = ParallaxKeyFrame(timestampNanos, width, height, luma.copyOf(), pose, fx, fy, cx, cy)
        }

        if (validCount < 6) return null

        // Map grid cell (gx, gy) back to keyframe pixel u0 = margin + gx * stride, v0 = margin + gy * stride:
        // (u0 - prev.cx) / prev.fx = (gx - (prev.cx - margin)/stride) / (prev.fx / stride)
        val invStride = 1f / stride.toFloat()
        return SensorFrame.RawDepth(
            timestampNanos = timestampNanos,
            arCorePose = prev.pose,
            width = gridW,
            height = gridH,
            fx = prev.fx * invStride,
            fy = prev.fy * invStride,
            cx = (prev.cx - margin) * invStride,
            cy = (prev.cy - margin) * invStride,
            depthMillimeters = outDepth,
            confidence = outConf,
            sourceMode = DepthSourceMode.MONOCULAR_PARALLAX,
        )
    }

    /**
     * Copies a `(2*half+1)^2` zero-mean patch into [outZeroMean]. Returns the patch mean when
     * texture standard deviation passes [MonocularParallaxConfig.minPatchStdDev], else `-1f`.
     */
    private fun extractPatchAndStdDev(
        luma: ByteArray,
        width: Int,
        cx: Int,
        cy: Int,
        half: Int,
        outZeroMean: FloatArray,
    ): Float {
        var sum = 0f
        var idx = 0
        for (dy in -half..half) {
            val row = (cy + dy) * width
            for (dx in -half..half) {
                val v = (luma[row + cx + dx].toInt() and 0xFF).toFloat()
                outZeroMean[idx++] = v
                sum += v
            }
        }
        val mean = sum / outZeroMean.size.toFloat()
        var varSum = 0f
        for (i in outZeroMean.indices) {
            val d = outZeroMean[i] - mean
            outZeroMean[i] = d
            varSum += d * d
        }
        val std = sqrt(varSum / outZeroMean.size.toFloat())
        return if (std >= config.minPatchStdDev) mean else -1f
    }

    private fun computeZsad(
        luma: ByteArray,
        width: Int,
        cx: Int,
        cy: Int,
        half: Int,
        refZeroMean: FloatArray,
    ): Float {
        var sum = 0f
        for (dy in -half..half) {
            val row = (cy + dy) * width
            for (dx in -half..half) {
                sum += (luma[row + cx + dx].toInt() and 0xFF).toFloat()
            }
        }
        val mean1 = sum / refZeroMean.size.toFloat()
        var sad = 0f
        var idx = 0
        for (dy in -half..half) {
            val row = (cy + dy) * width
            for (dx in -half..half) {
                val v1 = (luma[row + cx + dx].toInt() and 0xFF).toFloat() - mean1
                sad += abs(refZeroMean[idx++] - v1)
            }
        }
        return sad / refZeroMean.size.toFloat()
    }

    companion object {
        /** Builds a lightweight synthetic ground-floor plane beneath the current sensor-fusion pose. */
        fun buildSyntheticFloorPlane(
            pose: Pose3D,
            floorElevationY: Float = 0f,
            extentMeters: Float = 3.2f,
        ): DetectedPlane = DetectedPlane(
            id = SYNTHETIC_FLOOR_PLANE_ID,
            category = PlaneCategory.FLOOR,
            centerPose = Pose3D(
                position = Vec3(pose.position.x, floorElevationY, pose.position.z),
                rotation = Quat.IDENTITY,
                timestampNanos = pose.timestampNanos,
                frameId = FrameId.ARCORE_WORLD,
                trackingQuality = pose.trackingQuality,
            ),
            extentX = extentMeters,
            extentZ = extentMeters,
            polygonXZ = listOf(
                -extentMeters * 0.5f, -extentMeters * 0.5f,
                extentMeters * 0.5f, -extentMeters * 0.5f,
                extentMeters * 0.5f, extentMeters * 0.5f,
                -extentMeters * 0.5f, extentMeters * 0.5f,
            ),
            lastUpdatedNanos = pose.timestampNanos,
        )

        private const val SYNTHETIC_FLOOR_PLANE_ID = -1001
    }
}
