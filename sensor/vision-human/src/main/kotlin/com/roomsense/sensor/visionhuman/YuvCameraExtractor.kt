package com.roomsense.sensor.visionhuman

import android.graphics.Bitmap
import android.media.Image
import com.google.ar.core.Frame
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.NotYetAvailableException
import com.google.ar.core.exceptions.ResourceExhaustedException
import com.roomsense.core.spatial.FrameId
import com.roomsense.core.spatial.Pose3D
import com.roomsense.core.spatial.Quat
import com.roomsense.core.spatial.TrackingQuality
import com.roomsense.core.spatial.Vec3
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Compact, immutable, downsampled copy of an ARCore or Camera2 `YUV_420_888` CPU camera image
 * (still in physical sensor orientation) paired with the exact poses & rotated intrinsics.
 *
 * Raw bytes are immediately discarded after inference and never persisted or displayed.
 */
class CapturedYuvFrame(
    val timestampNanos: Long,
    val sensorWidth: Int,
    val sensorHeight: Int,
    val yPlane: ByteArray,
    val uPlane: ByteArray,
    val vPlane: ByteArray,
    val rotCwDeg: Int,
    val sensorPoseGrid: Pose3D,
    val displayPoseGrid: Pose3D,
    val uprightIntrinsics: UprightIntrinsics,
)

/**
 * Ultra-fast CPU subsampler for ARCore `Frame.acquireCameraImage()` or Camera2 `ImageReader`
 * (`YUV_420_888`).
 *
 * Copies only a small downsampled `~256 px` long-edge buffer on the callback thread (`< 0.3 ms`)
 * and closes the underlying [Image] immediately so image pools are never starved. YUV→ARGB
 * conversion and CW upright rotation happen later on `@VisionInferenceExecutor`.
 */
object YuvCameraExtractor {

    private const val TARGET_LONG_EDGE = 256

    fun extractSubsampled(
        frame: Frame,
        lastTimestampNanos: Long,
        targetLongEdge: Int = TARGET_LONG_EDGE,
    ): CapturedYuvFrame? {
        val camera = frame.camera
        if (camera.trackingState != TrackingState.TRACKING) return null

        val ts = frame.timestamp
        if (ts == 0L || ts == lastTimestampNanos) return null

        val intrinsics = camera.imageIntrinsics
        val dims = intrinsics.imageDimensions
        if (dims.size < 2 || dims[0] <= 0 || dims[1] <= 0) return null
        val focal = intrinsics.focalLength
        val principal = intrinsics.principalPoint

        val sPoseRaw = camera.pose
        val dPoseRaw = camera.displayOrientedPose
        val sensorPose = Pose3D(
            position = Vec3(sPoseRaw.tx(), sPoseRaw.ty(), sPoseRaw.tz()),
            rotation = Quat(sPoseRaw.qx(), sPoseRaw.qy(), sPoseRaw.qz(), sPoseRaw.qw()),
            timestampNanos = ts,
            frameId = FrameId.ARCORE_WORLD,
            trackingQuality = TrackingQuality.TRACKING,
        )
        val displayPose = Pose3D(
            position = Vec3(dPoseRaw.tx(), dPoseRaw.ty(), dPoseRaw.tz()),
            rotation = Quat(dPoseRaw.qx(), dPoseRaw.qy(), dPoseRaw.qz(), dPoseRaw.qw()),
            timestampNanos = ts,
            frameId = FrameId.ARCORE_WORLD,
            trackingQuality = TrackingQuality.TRACKING,
        )
        val rotCw = CameraRotationMath.computeSensorToDisplayCwDegrees(sensorPose, displayPose)

        val image: Image = try {
            frame.acquireCameraImage()
        } catch (_: NotYetAvailableException) {
            return null
        } catch (_: ResourceExhaustedException) {
            return null
        } catch (_: Exception) {
            return null
        }

        return image.use { img ->
            extractFromYuvImage(
                img = img,
                timestampNanos = ts,
                intrinsicsWidth = dims[0],
                intrinsicsHeight = dims[1],
                fx = focal[0],
                fy = focal[1],
                cx = principal[0],
                cy = principal[1],
                rotCwDeg = rotCw,
                sensorPoseGrid = sensorPose,
                displayPoseGrid = displayPose,
                targetLongEdge = targetLongEdge,
            )
        }
    }

    /**
     * Extracts a subsampled [CapturedYuvFrame] from a Camera2 `YUV_420_888` [Image] without
     * closing [image] (caller owns [image] lifecycle). Used by non-ARCore Sensor-Fusion mode.
     */
    fun extractSubsampledFromCamera2(
        image: Image,
        timestampNanos: Long,
        fx: Float,
        fy: Float,
        cx: Float,
        cy: Float,
        rotCwDeg: Int,
        sensorPoseGrid: Pose3D,
        displayPoseGrid: Pose3D,
        targetLongEdge: Int = TARGET_LONG_EDGE,
    ): CapturedYuvFrame? = extractFromYuvImage(
        img = image,
        timestampNanos = timestampNanos,
        intrinsicsWidth = image.width,
        intrinsicsHeight = image.height,
        fx = fx,
        fy = fy,
        cx = cx,
        cy = cy,
        rotCwDeg = CameraRotationMath.normalizeQuarterTurn(rotCwDeg),
        sensorPoseGrid = sensorPoseGrid,
        displayPoseGrid = displayPoseGrid,
        targetLongEdge = targetLongEdge,
    )

    private fun extractFromYuvImage(
        img: Image,
        timestampNanos: Long,
        intrinsicsWidth: Int,
        intrinsicsHeight: Int,
        fx: Float,
        fy: Float,
        cx: Float,
        cy: Float,
        rotCwDeg: Int,
        sensorPoseGrid: Pose3D,
        displayPoseGrid: Pose3D,
        targetLongEdge: Int,
    ): CapturedYuvFrame? {
        val srcW = img.width
        val srcH = img.height
        val planes = img.planes
        if (srcW <= 0 || srcH <= 0 || intrinsicsWidth <= 0 || intrinsicsHeight <= 0 || planes.size < 3) {
            return null
        }

        val longEdge = targetLongEdge.coerceIn(128, 384)
        val (dstW, dstH) = if (srcW >= srcH) {
            longEdge to max(64, (longEdge * srcH.toFloat() / srcW).roundToInt())
        } else {
            max(64, (longEdge * srcW.toFloat() / srcH).roundToInt()) to longEdge
        }

        val yBuf = planes[0].buffer.duplicate()
        val uBuf = planes[1].buffer.duplicate()
        val vBuf = planes[2].buffer.duplicate()
        val yRowStride = planes[0].rowStride
        val yPixStride = planes[0].pixelStride
        val uRowStride = planes[1].rowStride
        val uPixStride = planes[1].pixelStride
        val vRowStride = planes[2].rowStride
        val vPixStride = planes[2].pixelStride

        val count = dstW * dstH
        val yOut = ByteArray(count)
        val uOut = ByteArray(count)
        val vOut = ByteArray(count)
        val maxUvX = (srcW - 1) / 2
        val maxUvY = (srcH - 1) / 2
        val yMaxIdx = (yBuf.limit() - 1).coerceAtLeast(0)
        val uMaxIdx = (uBuf.limit() - 1).coerceAtLeast(0)
        val vMaxIdx = (vBuf.limit() - 1).coerceAtLeast(0)

        var dstIdx = 0
        for (dy in 0 until dstH) {
            val sy = ((dy * srcH) / dstH).coerceIn(0, srcH - 1)
            val uvY = (sy shr 1).coerceIn(0, maxUvY)
            val yRow = sy * yRowStride
            val uRow = uvY * uRowStride
            val vRow = uvY * vRowStride
            for (dx in 0 until dstW) {
                val sx = ((dx * srcW) / dstW).coerceIn(0, srcW - 1)
                val uvX = (sx shr 1).coerceIn(0, maxUvX)
                yOut[dstIdx] = yBuf.get((yRow + sx * yPixStride).coerceAtMost(yMaxIdx))
                uOut[dstIdx] = uBuf.get((uRow + uvX * uPixStride).coerceAtMost(uMaxIdx))
                vOut[dstIdx] = vBuf.get((vRow + uvX * vPixStride).coerceAtMost(vMaxIdx))
                dstIdx++
            }
        }

        val scaleX = dstW.toFloat() / intrinsicsWidth.toFloat()
        val scaleY = dstH.toFloat() / intrinsicsHeight.toFloat()
        val uprightIntr = CameraRotationMath.rotateIntrinsicsCw(
            sensorWidth = dstW,
            sensorHeight = dstH,
            fx = fx * scaleX,
            fy = fy * scaleY,
            cx = cx * scaleX,
            cy = cy * scaleY,
            rotCwDeg = rotCwDeg,
        )

        return CapturedYuvFrame(
            timestampNanos = timestampNanos,
            sensorWidth = dstW,
            sensorHeight = dstH,
            yPlane = yOut,
            uPlane = uOut,
            vPlane = vOut,
            rotCwDeg = rotCwDeg,
            sensorPoseGrid = sensorPoseGrid,
            displayPoseGrid = displayPoseGrid,
            uprightIntrinsics = uprightIntr,
        )
    }

    /**
     * Converts [frame] from BT.601 YUV into an upright, CW-rotated `ARGB_8888` pixel buffer on
     * `@VisionInferenceExecutor`. Reuses [recyclePixels] / [recycleBitmap] when dimensions match.
     */
    fun decodeUprightBitmap(
        frame: CapturedYuvFrame,
        recyclePixels: IntArray?,
        recycleBitmap: Bitmap?,
    ): Pair<IntArray, Bitmap> {
        val srcW = frame.sensorWidth
        val srcH = frame.sensorHeight
        val rot = CameraRotationMath.normalizeQuarterTurn(frame.rotCwDeg)
        val dstW = if (rot == 90 || rot == 270) srcH else srcW
        val dstH = if (rot == 90 || rot == 270) srcW else srcH
        val total = dstW * dstH

        val pixels = if (recyclePixels != null && recyclePixels.size == total) {
            recyclePixels
        } else {
            IntArray(total)
        }
        val bitmap = if (recycleBitmap != null &&
            !recycleBitmap.isRecycled &&
            recycleBitmap.width == dstW &&
            recycleBitmap.height == dstH
        ) {
            recycleBitmap
        } else {
            Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888)
        }

        val yArr = frame.yPlane
        val uArr = frame.uPlane
        val vArr = frame.vPlane
        var srcIdx = 0
        for (sy in 0 until srcH) {
            for (sx in 0 until srcW) {
                val y = yArr[srcIdx].toInt() and 0xFF
                val u = (uArr[srcIdx].toInt() and 0xFF) - 128
                val v = (vArr[srcIdx].toInt() and 0xFF) - 128
                srcIdx++

                val r = (y + ((1436 * v) shr 10)).coerceIn(0, 255)
                val g = (y - ((352 * u + 731 * v) shr 10)).coerceIn(0, 255)
                val b = (y + ((1815 * u) shr 10)).coerceIn(0, 255)
                val argb = (0xFF shl 24) or (r shl 16) or (g shl 8) or b

                val dstIdx = when (rot) {
                    90 -> sx * dstW + (srcH - 1 - sy)
                    180 -> (srcH - 1 - sy) * dstW + (srcW - 1 - sx)
                    270 -> (srcW - 1 - sx) * dstW + sy
                    else -> sy * dstW + sx
                }
                pixels[dstIdx] = argb
            }
        }
        bitmap.setPixels(pixels, 0, dstW, 0, 0, dstW, dstH)
        return pixels to bitmap
    }
}
