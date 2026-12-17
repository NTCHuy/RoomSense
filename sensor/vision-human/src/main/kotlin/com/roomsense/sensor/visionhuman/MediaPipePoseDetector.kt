package com.roomsense.sensor.visionhuman

import android.content.Context
import android.graphics.Bitmap
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.ByteBufferExtractor
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker
import java.io.File
import java.io.FileInputStream
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

internal data class PoseInitReport(
    val isReady: Boolean,
    val status: ModelAssetStatus,
    val activeDelegateLabel: String,
    val modelFileName: String,
    val detailMessage: String,
)

internal data class RawPoseDetection(
    val normalizedPoses: List<List<NormalizedJoint>>,
    val worldPoses: List<List<WorldJoint>>,
    val floatMasks: List<FloatArray>,
    val maskWidth: Int,
    val maskHeight: Int,
    val inferenceMs: Float,
)

/**
 * Single-threaded wrapper around MediaPipe `PoseLandmarker` (`RunningMode.VIDEO`).
 *
 * **Thread affinity:** All methods ([ensureInitialized], [detect], [close]) must be invoked
 * exclusively on the single-threaded `@VisionInferenceExecutor` so optional GPU delegate EGL
 * contexts stay bound to one thread.
 *
 * Loads `.task` bundles strictly offline — first from APK `assets/`, then from
 * `filesDir/models/` or `getExternalFilesDir("models")/` via read-only `MappedByteBuffer`.
 */
internal class MediaPipePoseDetector(
    private val context: Context,
) {
    private var landmarker: PoseLandmarker? = null
    private var loadedSignature: String? = null
    private var lastTimestampMs: Long = 0L
    private var pixelScratch: IntArray? = null
    private var bitmapScratch: Bitmap? = null
    private var cachedReport: PoseInitReport = PoseInitReport(
        isReady = false,
        status = ModelAssetStatus.UNCHECKED,
        activeDelegateLabel = "CPU",
        modelFileName = PoseModelVariant.LITE.assetFileName,
        detailMessage = "Not initialized",
    )

    fun storageHintPath(): String {
        val ext = context.getExternalFilesDir("models")
        return ext?.absolutePath ?: File(context.filesDir, "models").absolutePath
    }

    fun ensureInitialized(config: HumanVisionConfig, forceReload: Boolean = false): PoseInitReport {
        val sig = buildString {
            append(config.modelVariant.name).append('|')
            append(config.delegate.name).append('|')
            append(config.maxPoses).append('|')
            append(config.minDetectionConfidence).append('|')
            append(config.minPresenceConfidence).append('|')
            append(config.minTrackingConfidence).append('|')
            append(config.enableSegmentationMask)
        }
        if (!forceReload && landmarker != null && loadedSignature == sig) {
            return cachedReport
        }
        closeLandmarkerOnly()

        val fileName = config.modelVariant.assetFileName
        val hasAsset = assetExists(fileName)
        val externalFile = if (!hasAsset) findSideLoadedModel(fileName) else null

        if (!hasAsset && externalFile == null) {
            cachedReport = PoseInitReport(
                isReady = false,
                status = ModelAssetStatus.MISSING_MODEL,
                activeDelegateLabel = "—",
                modelFileName = fileName,
                detailMessage = "Place $fileName in app/src/main/assets/ or ${storageHintPath()}",
            )
            return cachedReport
        }

        val sourceStatus = if (hasAsset) ModelAssetStatus.LOADED_FROM_ASSETS else ModelAssetStatus.LOADED_FROM_STORAGE
        val delegatesToTry = when (config.delegate) {
            VisionDelegatePreference.CPU_XNNPACK -> listOf(Delegate.CPU to "CPU")
            VisionDelegatePreference.GPU_AUTO_FALLBACK -> listOf(Delegate.GPU to "GPU", Delegate.CPU to "CPU (fallback)")
        }

        var lastError: String? = null
        for ((delegate, label) in delegatesToTry) {
            val created = runCatching {
                val baseBuilder = BaseOptions.builder().setDelegate(delegate)
                if (hasAsset) {
                    baseBuilder.setModelAssetPath(fileName)
                } else {
                    val mapped = mapReadOnly(externalFile!!)
                    baseBuilder.setModelAssetBuffer(mapped)
                }
                val options = PoseLandmarker.PoseLandmarkerOptions.builder()
                    .setBaseOptions(baseBuilder.build())
                    .setRunningMode(RunningMode.VIDEO)
                    .setNumPoses(config.maxPoses.coerceIn(1, 5))
                    .setMinPoseDetectionConfidence(config.minDetectionConfidence)
                    .setMinPosePresenceConfidence(config.minPresenceConfidence)
                    .setMinTrackingConfidence(config.minTrackingConfidence)
                    .setOutputSegmentationMasks(config.enableSegmentationMask)
                    .build()
                PoseLandmarker.createFromOptions(context, options)
            }
            if (created.isSuccess) {
                landmarker = created.getOrNull()
                loadedSignature = sig
                cachedReport = PoseInitReport(
                    isReady = true,
                    status = sourceStatus,
                    activeDelegateLabel = label,
                    modelFileName = fileName,
                    detailMessage = "${config.modelVariant.shortLabel} (${sourceStatus.shortLabel}) · $label",
                )
                return cachedReport
            } else {
                lastError = created.exceptionOrNull()?.message ?: "MediaPipe init failed"
            }
        }

        cachedReport = PoseInitReport(
            isReady = false,
            status = ModelAssetStatus.LOAD_ERROR,
            activeDelegateLabel = "—",
            modelFileName = fileName,
            detailMessage = lastError ?: "Failed to load $fileName",
        )
        return cachedReport
    }

    fun detect(frame: CapturedYuvFrame, config: HumanVisionConfig): RawPoseDetection? {
        val report = ensureInitialized(config)
        val detector = landmarker
        if (!report.isReady || detector == null) return null

        val startNs = System.nanoTime()
        val (pix, bmp) = YuvCameraExtractor.decodeUprightBitmap(frame, pixelScratch, bitmapScratch)
        pixelScratch = pix
        bitmapScratch = bmp

        val rawTsMs = (frame.timestampNanos / 1_000_000L).coerceAtLeast(1L)
        val tsMs = if (rawTsMs > lastTimestampMs) rawTsMs else lastTimestampMs + 1L
        lastTimestampMs = tsMs

        val mpImage = BitmapImageBuilder(bmp).build()
        return try {
            val result = detector.detectForVideo(mpImage, tsMs)
            val normPoses = result.landmarks().map { pose ->
                pose.map { lm ->
                    NormalizedJoint(
                        x = lm.x(),
                        y = lm.y(),
                        z = lm.z(),
                        visibility = lm.visibility().orElse(1f),
                    )
                }
            }
            val worldPoses = result.worldLandmarks().map { pose ->
                pose.map { wl ->
                    WorldJoint(
                        x = wl.x(),
                        y = wl.y(),
                        z = wl.z(),
                        visibility = wl.visibility().orElse(1f),
                    )
                }
            }

            val masksOut = ArrayList<FloatArray>(normPoses.size)
            var maskW = 0
            var maskH = 0
            if (config.enableSegmentationMask) {
                val mpMasks = result.segmentationMasks().orElse(emptyList())
                for (maskImg in mpMasks) {
                    try {
                        val extracted = runCatching {
                            val w = maskImg.width
                            val h = maskImg.height
                            if (w > 0 && h > 0) {
                                val buf = ByteBufferExtractor.extract(maskImg)
                                    .duplicate()
                                    .order(ByteOrder.nativeOrder())
                                    .asFloatBuffer()
                                val arr = FloatArray(w * h)
                                if (buf.remaining() >= arr.size) {
                                    buf.get(arr)
                                    maskW = w
                                    maskH = h
                                    arr
                                } else {
                                    null
                                }
                            } else {
                                null
                            }
                        }.getOrNull()
                        if (extracted != null) masksOut.add(extracted)
                    } finally {
                        runCatching { maskImg.close() }
                    }
                }
            }

            val elapsedMs = (System.nanoTime() - startNs) * 1e-6f
            RawPoseDetection(
                normalizedPoses = normPoses,
                worldPoses = worldPoses,
                floatMasks = masksOut,
                maskWidth = maskW,
                maskHeight = maskH,
                inferenceMs = elapsedMs,
            )
        } catch (_: Exception) {
            null
        } finally {
            runCatching { mpImage.close() }
        }
    }

    fun close() {
        closeLandmarkerOnly()
        bitmapScratch?.let { if (!it.isRecycled) it.recycle() }
        bitmapScratch = null
        pixelScratch = null
    }

    private fun closeLandmarkerOnly() {
        runCatching { landmarker?.close() }
        landmarker = null
        loadedSignature = null
    }

    private fun assetExists(fileName: String): Boolean = runCatching {
        context.assets.open(fileName).use { it.available() >= 0 }
    }.getOrDefault(false)

    private fun findSideLoadedModel(fileName: String): File? {
        val candidates = listOfNotNull(
            File(context.filesDir, "models/$fileName"),
            context.getExternalFilesDir("models")?.let { File(it, fileName) },
            context.getExternalFilesDir(null)?.let { File(it, fileName) },
        )
        return candidates.firstOrNull { it.isFile && it.length() > 1024L && it.canRead() }
    }

    private fun mapReadOnly(file: File): MappedByteBuffer =
        FileInputStream(file).use { fis ->
            fis.channel.map(FileChannel.MapMode.READ_ONLY, 0L, file.length())
        }
}
