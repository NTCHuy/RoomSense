package com.roomsense.feature.scanner

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.roomsense.core.sensors.SensorFrame
import com.roomsense.core.spatial.MapLayer
import com.roomsense.core.spatial.Pose3D
import com.roomsense.core.spatial.Vec3
import com.roomsense.sensor.visionhuman.CameraRotationMath
import com.roomsense.sensor.visionhuman.CapturedYuvFrame
import com.roomsense.sensor.visionhuman.UprightIntrinsics
import com.roomsense.sensor.visionhuman.YuvCameraExtractor
import com.roomsense.sensor.visual.MonocularFlowDepthEstimator
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private const val FUSION_DEPTH_INTERVAL_NANOS = 120_000_000L // ~8 Hz MVS parallax check
private const val FUSION_VISION_INTERVAL_NANOS = 140_000_000L // ~7 Hz MediaPipe human pose
private const val MVS_TARGET_LONG_EDGE = 160

/**
 * Non-ARCore live camera viewport powered by Android Camera2 + IMU/RotationVector/PDR sensor
 * fusion + [MonocularFlowDepthEstimator] (epipolar plane-sweep MVS) + MediaPipe human tracking.
 *
 * Renders the live rear camera feed inside a [TextureView] with a lightweight 2D projected HUD
 * overlay showing the 3D room origin triad, acoustic echo returns, RF beacons, and a compact
 * manual `+Step` trigger for smooth walking without heavy step peaks.
 */
@Composable
internal fun Camera2SensorViewport(
    state: ScannerUiState,
    canAcceptDepthFrame: () -> Boolean,
    canAcceptCameraFrame: () -> Boolean,
    onDepthFrameExtracted: (SensorFrame.RawDepth) -> Unit,
    onCameraFrameExtracted: (CapturedYuvFrame) -> Unit,
    onNudgeStep: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (LocalInspectionMode.current) {
        Box(modifier = modifier.fillMaxSize().background(Color(0xFF0A0F16)))
        return
    }

    val context = LocalContext.current
    val latestPose by rememberUpdatedState(state.mapSnapshot.devicePoseGrid)
    val latestPaused by rememberUpdatedState(state.isScanningPaused)
    val latestCanAcceptDepth by rememberUpdatedState(canAcceptDepthFrame)
    val latestCanAcceptCamera by rememberUpdatedState(canAcceptCameraFrame)
    val latestOnDepth by rememberUpdatedState(onDepthFrameExtracted)
    val latestOnCamera by rememberUpdatedState(onCameraFrameExtracted)

    val depthEstimator = remember { MonocularFlowDepthEstimator() }
    var uprightIntrinsics by remember { mutableStateOf<UprightIntrinsics?>(null) }
    var cameraError by remember { mutableStateOf<String?>(null) }

    val controller = remember(context) {
        Camera2SessionController(
            context = context,
            depthEstimator = depthEstimator,
            poseProvider = { latestPose },
            isPausedProvider = { latestPaused },
            canAcceptDepthProvider = { latestCanAcceptDepth() },
            canAcceptCameraProvider = { latestCanAcceptCamera() },
            onDepthFrame = { latestOnDepth(it) },
            onCameraFrame = { latestOnCamera(it) },
            onIntrinsicsReady = { uprightIntrinsics = it },
            onError = { cameraError = it },
        )
    }

    DisposableEffect(controller) {
        onDispose {
            controller.release()
            depthEstimator.reset()
        }
    }

    Box(modifier = modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                TextureView(ctx).apply {
                    surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                            controller.attachSurface(this@apply, surface, width, height)
                        }

                        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                            controller.updateViewSize(this@apply, width, height)
                        }

                        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                            controller.detachSurface()
                            return true
                        }

                        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
                    }
                }
            },
        )

        // Minimalist projected 3D sensor-fusion overlay over the live camera feed.
        val snap = state.mapSnapshot
        val intr = uprightIntrinsics
        if (!snap.isDemoRoomLoaded && !state.replayState.isReplaying && !state.isImportedArchiveLoaded) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                val cxScreen = w * 0.5f
                val cyScreen = h * 0.5f

                // Subtle center rangefinder reticle
                drawCircle(
                    color = Color(0x6638BDF8),
                    radius = 16.dp.toPx(),
                    center = Offset(cxScreen, cyScreen),
                    style = Stroke(width = 1.2.dp.toPx()),
                )
                drawLine(
                    color = Color(0x6638BDF8),
                    start = Offset(cxScreen - 6.dp.toPx(), cyScreen),
                    end = Offset(cxScreen + 6.dp.toPx(), cyScreen),
                    strokeWidth = 1.2.dp.toPx(),
                )
                drawLine(
                    color = Color(0x6638BDF8),
                    start = Offset(cxScreen, cyScreen - 6.dp.toPx()),
                    end = Offset(cxScreen, cyScreen + 6.dp.toPx()),
                    strokeWidth = 1.2.dp.toPx(),
                )

                if (intr != null) {
                    val pose = snap.devicePoseGrid
                    val scaleX = w / intr.width.toFloat()
                    val scaleY = h / intr.height.toFloat()

                    fun projectToScreen(worldPt: Vec3): Offset? {
                        val cam = pose.inverseTransformPoint(worldPt)
                        val z = -cam.z
                        if (z < 0.20f) return null
                        val u = (cam.x * intr.fx / z + intr.cx) * scaleX
                        val v = (-cam.y * intr.fy / z + intr.cy) * scaleY
                        if (u < -w * 0.5f || u > w * 1.5f || v < -h * 0.5f || v > h * 1.5f) return null
                        return Offset(u, v)
                    }

                    if (MapLayer.WORLD_AXES in state.enabledLayers) {
                        val origin = snap.originAlignment.toArCorePoint(Vec3.ZERO)
                        val o2d = projectToScreen(origin)
                        if (o2d != null) {
                            projectToScreen(snap.originAlignment.toArCorePoint(Vec3(0.45f, 0f, 0f)))?.let {
                                drawLine(Color(0xCCF87171), o2d, it, strokeWidth = 2.5.dp.toPx())
                            }
                            projectToScreen(snap.originAlignment.toArCorePoint(Vec3(0f, 0.45f, 0f)))?.let {
                                drawLine(Color(0xCC34D399), o2d, it, strokeWidth = 2.5.dp.toPx())
                            }
                            projectToScreen(snap.originAlignment.toArCorePoint(Vec3(0f, 0f, 0.45f)))?.let {
                                drawLine(Color(0xCC38BDF8), o2d, it, strokeWidth = 2.5.dp.toPx())
                            }
                            drawCircle(Color(0xE6FFFFFF), radius = 4.dp.toPx(), center = o2d)
                        }
                    }

                    if (MapLayer.ACOUSTIC_WAVES in state.enabledLayers) {
                        for (marker in snap.acousticMarkers) {
                            val pt = projectToScreen(marker.position) ?: continue
                            val color = if (marker.isDisturbance) Color(0xDDFBBF24) else Color(0xCC2DD4BF)
                            drawCircle(color, radius = 6.dp.toPx(), center = pt)
                            drawCircle(
                                color.copy(alpha = 0.4f),
                                radius = 14.dp.toPx(),
                                center = pt,
                                style = Stroke(width = 1.4.dp.toPx()),
                            )
                        }
                    }

                    if (MapLayer.BLE_RADAR in state.enabledLayers) {
                        for (node in snap.rfNodes) {
                            val pt = projectToScreen(node.estimatedPosition) ?: continue
                            drawCircle(Color(0xCC38BDF8), radius = 5.dp.toPx(), center = pt)
                            drawCircle(
                                Color(0x5538BDF8),
                                radius = 16.dp.toPx(),
                                center = pt,
                                style = Stroke(width = 1.2.dp.toPx()),
                            )
                        }
                    }
                }
            }
        }

        // Compact manual step trigger on right edge so users can advance baseline while gliding smoothly.
        if (!state.isHudHidden) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = Color(0xCC0D1520),
                border = BorderStroke(1.dp, Color(0x44A78BFA)),
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 12.dp)
                    .clickable(onClick = onNudgeStep),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "+STEP",
                        color = Color(0xFFC4B5FD),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }

        cameraError?.let { err ->
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = Color(0xDD0F1722),
                border = BorderStroke(1.dp, Color(0x66F87171)),
                modifier = Modifier.align(Alignment.Center).padding(24.dp),
            ) {
                Text(
                    text = err,
                    color = Color(0xFFFCA5A5),
                    fontSize = 12.sp,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                )
            }
        }
    }
}

private class Camera2SessionController(
    private val context: Context,
    private val depthEstimator: MonocularFlowDepthEstimator,
    private val poseProvider: () -> Pose3D,
    private val isPausedProvider: () -> Boolean,
    private val canAcceptDepthProvider: () -> Boolean,
    private val canAcceptCameraProvider: () -> Boolean,
    private val onDepthFrame: (SensorFrame.RawDepth) -> Unit,
    private val onCameraFrame: (CapturedYuvFrame) -> Unit,
    private val onIntrinsicsReady: (UprightIntrinsics) -> Unit,
    private val onError: (String) -> Unit,
) {
    private val lock = Any()
    private val isReleased = AtomicBoolean(false)
    private val lastDepthNs = AtomicLong(0L)
    private val lastVisionNs = AtomicLong(0L)

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var previewSurface: Surface? = null

    private var previewSize: Size = Size(1280, 720)
    private var analysisSize: Size = Size(320, 240)
    private var sensorOrientationDeg: Int = 90
    private var rotCwDeg: Int = 90
    private var sensorFx: Float = 280f
    private var sensorFy: Float = 280f
    private var sensorCx: Float = 160f
    private var sensorCy: Float = 120f

    fun attachSurface(textureView: TextureView, surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        synchronized(lock) {
            if (isReleased.get()) return
            closeSessionLocked()
            val bg = HandlerThread("rs-camera2").apply { start() }
            thread = bg
            handler = Handler(bg.looper)
            openCameraLocked(textureView, surfaceTexture, width, height)
        }
    }

    fun updateViewSize(textureView: TextureView, width: Int, height: Int) {
        configureTransform(textureView, width, height)
    }

    fun detachSurface() {
        synchronized(lock) {
            closeSessionLocked()
            stopThreadLocked()
        }
    }

    fun release() {
        isReleased.set(true)
        synchronized(lock) {
            closeSessionLocked()
            stopThreadLocked()
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCameraLocked(
        textureView: TextureView,
        surfaceTexture: SurfaceTexture,
        viewWidth: Int,
        viewHeight: Int,
    ) {
        val manager = context.getSystemService(CameraManager::class.java)
        if (manager == null) {
            onError("Camera service unavailable")
            return
        }
        val cameraId = selectBackCameraId(manager)
        if (cameraId == null) {
            onError("No rear camera available")
            return
        }

        val chars = runCatching { manager.getCameraCharacteristics(cameraId) }.getOrNull() ?: return
        sensorOrientationDeg = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val displayRotDeg = currentDisplayRotationDegrees(textureView)
        rotCwDeg = CameraRotationMath.normalizeQuarterTurn(sensorOrientationDeg - displayRotDeg)

        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        if (map != null) {
            val previewChoices = map.getOutputSizes(SurfaceTexture::class.java).orEmpty()
            previewSize = chooseBestSize(previewChoices, targetLongEdge = 1280)
            val yuvChoices = map.getOutputSizes(ImageFormat.YUV_420_888).orEmpty()
            analysisSize = chooseBestSize(yuvChoices, targetLongEdge = 320)
        }

        computeIntrinsics(chars, analysisSize)
        val uprightIntr = CameraRotationMath.rotateIntrinsicsCw(
            sensorWidth = analysisSize.width,
            sensorHeight = analysisSize.height,
            fx = sensorFx,
            fy = sensorFy,
            cx = sensorCx,
            cy = sensorCy,
            rotCwDeg = rotCwDeg,
        )
        onIntrinsicsReady(uprightIntr)

        surfaceTexture.setDefaultBufferSize(previewSize.width, previewSize.height)
        configureTransform(textureView, viewWidth, viewHeight)
        previewSurface = Surface(surfaceTexture)

        val reader = ImageReader.newInstance(
            analysisSize.width,
            analysisSize.height,
            ImageFormat.YUV_420_888,
            3,
        ).apply {
            setOnImageAvailableListener({ r ->
                val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                try {
                    processImage(img)
                } finally {
                    img.close()
                }
            }, handler)
        }
        imageReader = reader

        runCatching {
            manager.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        synchronized(lock) {
                            if (isReleased.get()) {
                                camera.close()
                                return
                            }
                            cameraDevice = camera
                            startCaptureSessionLocked(camera)
                        }
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        camera.close()
                        synchronized(lock) { cameraDevice = null }
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        camera.close()
                        synchronized(lock) { cameraDevice = null }
                        onError("Camera2 error ($error)")
                    }
                },
                handler,
            )
        }.onFailure { err ->
            onError(err.message ?: "Failed to open Camera2")
        }
    }

    @Suppress("DEPRECATION")
    private fun startCaptureSessionLocked(camera: CameraDevice) {
        val prevSurf = previewSurface ?: return
        val readerSurf = imageReader?.surface ?: return
        val targets = listOf(prevSurf, readerSurf)
        runCatching {
            camera.createCaptureSession(
                targets,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        synchronized(lock) {
                            if (isReleased.get() || cameraDevice == null) {
                                session.close()
                                return
                            }
                            captureSession = session
                            val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                addTarget(prevSurf)
                                addTarget(readerSurf)
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                            }
                            session.setRepeatingRequest(req.build(), null, handler)
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        onError("Camera2 capture session configuration failed")
                    }
                },
                handler,
            )
        }.onFailure { err ->
            onError(err.message ?: "Failed to start Camera2 session")
        }
    }

    private fun processImage(img: Image) {
        val ts = img.timestamp.takeIf { it > 0L } ?: System.nanoTime()
        val pose = poseProvider()

        if (!isPausedProvider() &&
            ts - lastDepthNs.get() >= FUSION_DEPTH_INTERVAL_NANOS &&
            canAcceptDepthProvider()
        ) {
            lastDepthNs.set(ts)
            val uprightLuma = extractUprightLuma(img, rotCwDeg, MVS_TARGET_LONG_EDGE)
            if (uprightLuma != null) {
                val (uW, uH, lumaBytes) = uprightLuma
                val baseUpright = CameraRotationMath.rotateIntrinsicsCw(
                    sensorWidth = img.width,
                    sensorHeight = img.height,
                    fx = sensorFx,
                    fy = sensorFy,
                    cx = sensorCx,
                    cy = sensorCy,
                    rotCwDeg = rotCwDeg,
                )
                val sx = uW.toFloat() / baseUpright.width.toFloat()
                val sy = uH.toFloat() / baseUpright.height.toFloat()
                val depthFrame = depthEstimator.processFrame(
                    timestampNanos = ts,
                    width = uW,
                    height = uH,
                    luma = lumaBytes,
                    pose = pose,
                    fx = baseUpright.fx * sx,
                    fy = baseUpright.fy * sy,
                    cx = baseUpright.cx * sx,
                    cy = baseUpright.cy * sy,
                )
                if (depthFrame != null) {
                    onDepthFrame(depthFrame)
                }
            }
        }

        if (ts - lastVisionNs.get() >= FUSION_VISION_INTERVAL_NANOS && canAcceptCameraProvider()) {
            lastVisionNs.set(ts)
            val yuv = YuvCameraExtractor.extractSubsampledFromCamera2(
                image = img,
                timestampNanos = ts,
                fx = sensorFx,
                fy = sensorFy,
                cx = sensorCx,
                cy = sensorCy,
                rotCwDeg = rotCwDeg,
                sensorPoseGrid = pose,
                displayPoseGrid = pose,
            )
            if (yuv != null) {
                onCameraFrame(yuv)
            }
        }
    }

    private fun computeIntrinsics(chars: CameraCharacteristics, targetSize: Size) {
        val w = targetSize.width.toFloat()
        val h = targetSize.height.toFloat()
        val intrinsic = chars.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)
        val activeRect = chars.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE)
            ?: chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        if (intrinsic != null && intrinsic.size >= 4 && intrinsic[0] > 10f && intrinsic[1] > 10f && activeRect != null && activeRect.width() > 0 && activeRect.height() > 0) {
            val sx = w / activeRect.width().toFloat()
            val sy = h / activeRect.height().toFloat()
            sensorFx = intrinsic[0] * sx
            sensorFy = intrinsic[1] * sy
            sensorCx = intrinsic[2] * sx
            sensorCy = intrinsic[3] * sy
            return
        }

        val physSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val focals = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
        if (physSize != null && focals != null && focals.isNotEmpty() && physSize.width > 0.5f && physSize.height > 0.5f) {
            val fMm = focals[0]
            sensorFx = fMm * (w / physSize.width)
            sensorFy = fMm * (h / physSize.height)
            sensorCx = w * 0.5f
            sensorCy = h * 0.5f
            return
        }

        // Conservative ~65° horizontal FOV fallback
        val fallbackF = w * 0.78f
        sensorFx = fallbackF
        sensorFy = fallbackF
        sensorCx = w * 0.5f
        sensorCy = h * 0.5f
    }

    private fun configureTransform(textureView: TextureView, viewWidth: Int, viewHeight: Int) {
        if (viewWidth <= 0 || viewHeight <= 0) return
        val matrix = Matrix()
        val rot = currentDisplayRotationDegrees(textureView)
        val rotated = rot == 90 || rot == 270
        val bufW = if (rotated) previewSize.width.toFloat() else previewSize.height.toFloat()
        val bufH = if (rotated) previewSize.height.toFloat() else previewSize.width.toFloat()
        val scale = max(viewWidth / bufW, viewHeight / bufH)
        val scaledW = bufW * scale
        val scaledH = bufH * scale
        val dx = (viewWidth - scaledW) * 0.5f
        val dy = (viewHeight - scaledH) * 0.5f
        matrix.setScale(scaledW / viewWidth, scaledH / viewHeight)
        matrix.postTranslate(dx, dy)
        if (rot != 0) {
            matrix.postRotate(-rot.toFloat(), viewWidth * 0.5f, viewHeight * 0.5f)
        }
        textureView.post { textureView.setTransform(matrix) }
    }

    private fun selectBackCameraId(manager: CameraManager): String? {
        val ids = runCatching { manager.cameraIdList }.getOrNull().orEmpty()
        for (id in ids) {
            val facing = runCatching {
                manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)
            }.getOrNull()
            if (facing == CameraCharacteristics.LENS_FACING_BACK) return id
        }
        return ids.firstOrNull()
    }

    private fun chooseBestSize(choices: Array<out Size>, targetLongEdge: Int): Size {
        if (choices.isEmpty()) return Size(targetLongEdge, (targetLongEdge * 3) / 4)
        return choices.minByOrNull { s ->
            val longEdge = max(s.width, s.height)
            val aspectPenalty = abs((s.width.toFloat() / max(1, s.height)) - 1.333f) * 200f
            abs(longEdge - targetLongEdge) + aspectPenalty.toInt()
        } ?: choices.first()
    }

    @Suppress("DEPRECATION")
    private fun currentDisplayRotationDegrees(view: TextureView): Int {
        val rot = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            view.display?.rotation
        } else {
            view.display?.rotation
        }
        return when (rot) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    private fun closeSessionLocked() {
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { previewSurface?.release() }
        previewSurface = null
    }

    private fun stopThreadLocked() {
        thread?.quitSafely()
        thread = null
        handler = null
    }
}

private fun extractUprightLuma(
    img: Image,
    rotCwDeg: Int,
    targetLongEdge: Int,
): Triple<Int, Int, ByteArray>? {
    val srcW = img.width
    val srcH = img.height
    if (srcW <= 0 || srcH <= 0 || img.planes.isEmpty()) return null

    val longEdge = targetLongEdge.coerceIn(96, 256)
    val (subW, subH) = if (srcW >= srcH) {
        longEdge to max(64, (longEdge * srcH.toFloat() / srcW).roundToInt())
    } else {
        max(64, (longEdge * srcW.toFloat() / srcH).roundToInt()) to longEdge
    }

    val yPlane = img.planes[0]
    val yBuf = yPlane.buffer.duplicate()
    val rowStride = yPlane.rowStride
    val pixStride = yPlane.pixelStride
    val maxIdx = (yBuf.limit() - 1).coerceAtLeast(0)

    val rot = CameraRotationMath.normalizeQuarterTurn(rotCwDeg)
    val outW = if (rot == 90 || rot == 270) subH else subW
    val outH = if (rot == 90 || rot == 270) subW else subH
    val out = ByteArray(outW * outH)

    for (dy in 0 until subH) {
        val sy = min(srcH - 1, (dy * srcH) / subH)
        val rowBase = sy * rowStride
        for (dx in 0 until subW) {
            val sx = min(srcW - 1, (dx * srcW) / subW)
            val luma = yBuf.get(min(maxIdx, rowBase + sx * pixStride))
            val dstIdx = when (rot) {
                90 -> dx * outW + (subH - 1 - dy)
                180 -> (subH - 1 - dy) * outW + (subW - 1 - dx)
                270 -> (subW - 1 - dx) * outW + dy
                else -> dy * outW + dx
            }
            out[dstIdx] = luma
        }
    }
    return Triple(outW, outH, out)
}
