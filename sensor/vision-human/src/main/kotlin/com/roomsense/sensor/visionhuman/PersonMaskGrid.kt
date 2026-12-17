package com.roomsense.sensor.visionhuman

import com.roomsense.core.sensors.PersonMask
import com.roomsense.core.spatial.Pose3D
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Compact, immutable, O(1)-lookup binary [PersonMask] stored in **upright** image space with
 * pre-baked morphological dilation so `DepthVoxelIntegrator` can reject human pixels in a single
 * array read without allocations.
 *
 * Incoming `(uNormalized, vNormalized)` coordinates from `DepthVoxelIntegrator` live in the
 * **physical sensor** orientation (matching ARCore `acquireRawDepthImage16Bits()`) and are mapped
 * into upright space via [CameraRotationMath.sensorToUprightUv] using [rotCwDeg].
 */
class PersonMaskGrid(
    val width: Int,
    val height: Int,
    /** Row-major `[y * width + x]`, `1` = human pixel (dilated), `0` = background. */
    private val mask: ByteArray,
    val rotCwDeg: Int,
    val timestampNanos: Long,
    val cameraPoseGrid: Pose3D,
    val coverageFraction: Float,
    val fromSegmentation: Boolean,
) : PersonMask {

    val hasAnyHumanPixel: Boolean get() = coverageFraction > 0f

    override fun isHumanPixel(uNormalized: Float, vNormalized: Float): Boolean {
        if (!hasAnyHumanPixel || width <= 0 || height <= 0) return false
        val (uUp, vUp) = CameraRotationMath.sensorToUprightUv(uNormalized, vNormalized, rotCwDeg)
        val x = (uUp * width).toInt()
        val y = (vUp * height).toInt()
        if (x !in 0 until width || y !in 0 until height) return false
        return mask[y * width + x].toInt() != 0
    }

    /**
     * Returns `true` while this mask is temporally fresh and the camera has not swung or
     * translated far enough to misalign the 2D silhouette against the incoming depth image.
     */
    fun isFreshFor(
        depthTimestampNanos: Long,
        currentSensorPoseGrid: Pose3D,
        maxAgeNanos: Long,
        maxTranslationMeters: Float = 0.35f,
        maxRotationDegrees: Float = 18f,
    ): Boolean {
        if (!hasAnyHumanPixel) return false
        val ageNs = abs(depthTimestampNanos - timestampNanos)
        if (ageNs > maxAgeNanos) return false
        if (cameraPoseGrid.position.distanceSquaredTo(currentSensorPoseGrid.position) >
            maxTranslationMeters * maxTranslationMeters
        ) return false
        val dotFwd = cameraPoseGrid.forward().dot(currentSensorPoseGrid.forward())
        return dotFwd >= CameraRotationMath.cosDegrees(maxRotationDegrees)
    }

    companion object {
        fun empty(timestampNanos: Long, poseGrid: Pose3D): PersonMaskGrid = PersonMaskGrid(
            width = 0,
            height = 0,
            mask = ByteArray(0),
            rotCwDeg = 0,
            timestampNanos = timestampNanos,
            cameraPoseGrid = poseGrid,
            coverageFraction = 0f,
            fromSegmentation = false,
        )

        /**
         * Builds a dilated mask by combining MediaPipe per-pose float32 segmentation masks
         * (row-major `[0, 1]`, size `srcW × srcH`) and optionally falling back to (or unioning
         * with) a dilated capsule skeleton rasterization when masks are absent.
         */
        fun build(
            floatMasks: List<FloatArray>,
            srcWidth: Int,
            srcHeight: Int,
            poses: List<List<NormalizedJoint>>,
            uprightAspectW: Int,
            uprightAspectH: Int,
            longEdge: Int,
            threshold: Float,
            dilationRadius: Int,
            rotCwDeg: Int,
            timestampNanos: Long,
            cameraPoseGrid: Pose3D,
        ): PersonMaskGrid {
            val safeLong = longEdge.coerceIn(16, 128)
            val safeW = uprightAspectW.coerceAtLeast(1)
            val safeH = uprightAspectH.coerceAtLeast(1)
            val (dstW, dstH) = if (safeW >= safeH) {
                safeLong to max(12, (safeLong * safeH.toFloat() / safeW).roundToInt())
            } else {
                max(12, (safeLong * safeW.toFloat() / safeH).roundToInt()) to safeLong
            }

            val raw = ByteArray(dstW * dstH)
            var usedSeg = false

            if (floatMasks.isNotEmpty() && srcWidth > 0 && srcHeight > 0) {
                val expected = srcWidth * srcHeight
                for (fm in floatMasks) {
                    if (fm.size < expected) continue
                    usedSeg = true
                    for (dy in 0 until dstH) {
                        val sy = ((dy + 0.5f) * srcHeight / dstH).toInt().coerceIn(0, srcHeight - 1)
                        val sRow = sy * srcWidth
                        val dRow = dy * dstW
                        for (dx in 0 until dstW) {
                            val sx = ((dx + 0.5f) * srcWidth / dstW).toInt().coerceIn(0, srcWidth - 1)
                            if (fm[sRow + sx] >= threshold) {
                                raw[dRow + dx] = 1
                            }
                        }
                    }
                }
            }

            // Always rasterize a conservative skeleton capsule fallback when segmentation is disabled/unavailable.
            if (!usedSeg && poses.isNotEmpty()) {
                for (pose in poses) {
                    if (pose.size < PoseLandmarkIndex.COUNT) continue
                    rasterizePoseCapsules(raw, dstW, dstH, pose)
                }
            }

            val finalMask = if (dilationRadius > 0) dilate(raw, dstW, dstH, dilationRadius) else raw
            var count = 0
            for (b in finalMask) if (b.toInt() != 0) count++
            val coverage = if (finalMask.isEmpty()) 0f else count.toFloat() / finalMask.size.toFloat()

            return PersonMaskGrid(
                width = dstW,
                height = dstH,
                mask = finalMask,
                rotCwDeg = CameraRotationMath.normalizeQuarterTurn(rotCwDeg),
                timestampNanos = timestampNanos,
                cameraPoseGrid = cameraPoseGrid,
                coverageFraction = coverage,
                fromSegmentation = usedSeg,
            )
        }

        private fun rasterizePoseCapsules(dst: ByteArray, w: Int, h: Int, pose: List<NormalizedJoint>) {
            val lSh = pose[PoseLandmarkIndex.LEFT_SHOULDER]
            val rSh = pose[PoseLandmarkIndex.RIGHT_SHOULDER]
            val lHip = pose[PoseLandmarkIndex.LEFT_HIP]
            val rHip = pose[PoseLandmarkIndex.RIGHT_HIP]
            val scalePx = sqrt(
                ((rSh.x - lSh.x) * w).let { it * it } +
                    ((rSh.y - lSh.y) * h).let { it * it },
            ).coerceIn(3f, min(w, h) * 0.45f)

            // Filled torso quad via thick midline capsule
            if (min(min(lSh.visibility, rSh.visibility), min(lHip.visibility, rHip.visibility)) > 0.25f) {
                val midShX = (lSh.x + rSh.x) * 0.5f * w
                val midShY = (lSh.y + rSh.y) * 0.5f * h
                val midHipX = (lHip.x + rHip.x) * 0.5f * w
                val midHipY = (lHip.y + rHip.y) * 0.5f * h
                drawCapsule(dst, w, h, midShX, midShY, midHipX, midHipY, (scalePx * 0.62f).coerceAtLeast(2.5f))
            }

            // Head disc around nose
            val nose = pose[PoseLandmarkIndex.NOSE]
            if (nose.visibility > 0.25f) {
                val headR = (scalePx * 0.36f).coerceAtLeast(2f)
                drawCapsule(dst, w, h, nose.x * w, nose.y * h, nose.x * w, nose.y * h, headR)
            }

            // Limb capsules
            val limbR = (scalePx * 0.22f).coerceAtLeast(1.6f)
            for ((aIdx, bIdx) in PoseLandmarkIndex.SKELETON_EDGES) {
                val a = pose[aIdx]
                val b = pose[bIdx]
                if (a.visibility > 0.25f && b.visibility > 0.25f) {
                    drawCapsule(dst, w, h, a.x * w, a.y * h, b.x * w, b.y * h, limbR)
                }
            }
        }

        private fun drawCapsule(
            dst: ByteArray,
            w: Int,
            h: Int,
            x0: Float,
            y0: Float,
            x1: Float,
            y1: Float,
            radius: Float,
        ) {
            val r2 = radius * radius
            val minX = (min(x0, x1) - radius).toInt().coerceIn(0, w - 1)
            val maxX = (max(x0, x1) + radius + 1f).toInt().coerceIn(0, w - 1)
            val minY = (min(y0, y1) - radius).toInt().coerceIn(0, h - 1)
            val maxY = (max(y0, y1) + radius + 1f).toInt().coerceIn(0, h - 1)
            val dx = x1 - x0
            val dy = y1 - y0
            val len2 = dx * dx + dy * dy
            for (y in minY..maxY) {
                val py = y + 0.5f
                val row = y * w
                for (x in minX..maxX) {
                    val px = x + 0.5f
                    val t = if (len2 > 1e-4f) (((px - x0) * dx + (py - y0) * dy) / len2).coerceIn(0f, 1f) else 0f
                    val cx = x0 + t * dx
                    val cy = y0 + t * dy
                    val d2 = (px - cx) * (px - cx) + (py - cy) * (py - cy)
                    if (d2 <= r2) dst[row + x] = 1
                }
            }
        }

        private fun dilate(src: ByteArray, w: Int, h: Int, radius: Int): ByteArray {
            val r = radius.coerceIn(1, 4)
            // Separable box dilation (O(w * h * r))
            val tmp = ByteArray(src.size)
            for (y in 0 until h) {
                val row = y * w
                for (x in 0 until w) {
                    if (src[row + x].toInt() != 0) {
                        val lo = (x - r).coerceAtLeast(0)
                        val hi = (x + r).coerceAtMost(w - 1)
                        for (k in lo..hi) tmp[row + k] = 1
                    }
                }
            }
            val out = ByteArray(src.size)
            for (y in 0 until h) {
                val lo = (y - r).coerceAtLeast(0)
                val hi = (y + r).coerceAtMost(h - 1)
                val row = y * w
                for (x in 0 until w) {
                    if (tmp[row + x].toInt() != 0) {
                        for (k in lo..hi) out[k * w + x] = 1
                    }
                }
            }
            return out
        }
    }
}
