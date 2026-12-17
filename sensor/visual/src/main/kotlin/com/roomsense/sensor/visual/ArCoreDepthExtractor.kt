package com.roomsense.sensor.visual

import android.media.Image
import com.google.ar.core.Frame
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.NotYetAvailableException
import com.roomsense.core.sensors.DepthSourceMode
import com.roomsense.core.sensors.SensorFrame
import com.roomsense.core.spatial.FrameId
import com.roomsense.core.spatial.Pose3D
import com.roomsense.core.spatial.Quat
import com.roomsense.core.spatial.TrackingQuality
import com.roomsense.core.spatial.Vec3
import java.nio.ByteOrder

/**
 * Extracts ARCore Raw Depth (16-bit unsigned mm) + linear 8-bit confidence maps (with fallback
 * to Automatic full depth when `RAW_DEPTH_ONLY` is unavailable) into immutable CPU arrays.
 *
 * Call directly from the ARCore frame callback — closes both [Image] handles immediately before
 * returning so ARCore's internal image pool is never starved.
 *
 * Important orientation detail: ARCore CPU depth images and `camera.imageIntrinsics` are expressed
 * in the **physical sensor orientation**, matching `camera.pose` — NOT `camera.displayOrientedPose`.
 */
object ArCoreDepthExtractor {

    /** Synthetic confidence assigned to dense Automatic Depth pixels (~70%, lower than peak raw hits). */
    private const val AUTO_DEPTH_CONFIDENCE_BYTE: Byte = 180.toByte()

    fun extractLatest(
        frame: Frame,
        preferRawDepth: Boolean,
        supportsAutomaticDepth: Boolean,
        lastDepthTimestampNanos: Long,
    ): SensorFrame.RawDepth? {
        val camera = frame.camera
        if (camera.trackingState != TrackingState.TRACKING) return null

        val intrinsics = camera.imageIntrinsics
        val dims = intrinsics.imageDimensions
        if (dims.size < 2 || dims[0] <= 0 || dims[1] <= 0) return null
        val focal = intrinsics.focalLength
        val principal = intrinsics.principalPoint

        val sensorPose = camera.pose
        val arPose = Pose3D(
            position = Vec3(sensorPose.tx(), sensorPose.ty(), sensorPose.tz()),
            rotation = Quat(sensorPose.qx(), sensorPose.qy(), sensorPose.qz(), sensorPose.qw()),
            timestampNanos = frame.timestamp,
            frameId = FrameId.ARCORE_WORLD,
            trackingQuality = TrackingQuality.TRACKING,
        )

        if (preferRawDepth) {
            val raw = tryAcquireRaw(frame, arPose, focal, principal, dims, lastDepthTimestampNanos)
            if (raw != null) return raw
        }

        if (supportsAutomaticDepth) {
            return tryAcquireAutomatic(frame, arPose, focal, principal, dims, lastDepthTimestampNanos)
        }
        return null
    }

    private fun tryAcquireRaw(
        frame: Frame,
        arPose: Pose3D,
        focal: FloatArray,
        principal: FloatArray,
        dims: IntArray,
        lastDepthTimestampNanos: Long,
    ): SensorFrame.RawDepth? {
        val depthImg: Image
        val confImg: Image
        try {
            depthImg = frame.acquireRawDepthImage16Bits()
        } catch (_: NotYetAvailableException) {
            return null
        } catch (_: Exception) {
            return null
        }

        try {
            confImg = frame.acquireRawDepthConfidenceImage()
        } catch (_: Exception) {
            depthImg.close()
            return null
        }

        depthImg.use { dImg ->
            confImg.use { cImg ->
                val ts = dImg.timestamp
                if (ts == 0L || ts == lastDepthTimestampNanos) return null
                val w = dImg.width
                val h = dImg.height
                if (w <= 0 || h <= 0 || cImg.width != w || cImg.height != h) return null

                val depthOut = copyDepth16(dImg, w, h)
                val confOut = copyConfidence8(cImg, w, h)
                val scaleX = w.toFloat() / dims[0].toFloat()
                val scaleY = h.toFloat() / dims[1].toFloat()

                return SensorFrame.RawDepth(
                    timestampNanos = ts,
                    arCorePose = arPose,
                    width = w,
                    height = h,
                    fx = focal[0] * scaleX,
                    fy = focal[1] * scaleY,
                    cx = principal[0] * scaleX,
                    cy = principal[1] * scaleY,
                    depthMillimeters = depthOut,
                    confidence = confOut,
                    sourceMode = DepthSourceMode.RAW_DEPTH,
                )
            }
        }
    }

    private fun tryAcquireAutomatic(
        frame: Frame,
        arPose: Pose3D,
        focal: FloatArray,
        principal: FloatArray,
        dims: IntArray,
        lastDepthTimestampNanos: Long,
    ): SensorFrame.RawDepth? {
        val depthImg: Image = try {
            frame.acquireDepthImage16Bits()
        } catch (_: NotYetAvailableException) {
            return null
        } catch (_: Exception) {
            return null
        }

        depthImg.use { dImg ->
            val ts = dImg.timestamp
            if (ts == 0L || ts == lastDepthTimestampNanos) return null
            val w = dImg.width
            val h = dImg.height
            if (w <= 0 || h <= 0) return null

            val depthOut = copyDepth16(dImg, w, h)
            val confOut = ByteArray(w * h) { idx ->
                if (depthOut[idx].toInt() != 0) AUTO_DEPTH_CONFIDENCE_BYTE else 0
            }
            val scaleX = w.toFloat() / dims[0].toFloat()
            val scaleY = h.toFloat() / dims[1].toFloat()

            return SensorFrame.RawDepth(
                timestampNanos = ts,
                arCorePose = arPose,
                width = w,
                height = h,
                fx = focal[0] * scaleX,
                fy = focal[1] * scaleY,
                cx = principal[0] * scaleX,
                cy = principal[1] * scaleY,
                depthMillimeters = depthOut,
                confidence = confOut,
                sourceMode = DepthSourceMode.AUTOMATIC_DEPTH,
            )
        }
    }

    private fun copyDepth16(image: Image, width: Int, height: Int): ShortArray {
        val plane = image.planes[0]
        val buf = plane.buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val out = ShortArray(width * height)
        var dst = 0
        for (y in 0 until height) {
            val rowBase = y * rowStride
            for (x in 0 until width) {
                out[dst++] = buf.getShort(rowBase + x * pixelStride)
            }
        }
        return out
    }

    private fun copyConfidence8(image: Image, width: Int, height: Int): ByteArray {
        val plane = image.planes[0]
        val buf = plane.buffer.duplicate()
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val out = ByteArray(width * height)
        var dst = 0
        for (y in 0 until height) {
            val rowBase = y * rowStride
            for (x in 0 until width) {
                out[dst++] = buf.get(rowBase + x * pixelStride)
            }
        }
        return out
    }
}
