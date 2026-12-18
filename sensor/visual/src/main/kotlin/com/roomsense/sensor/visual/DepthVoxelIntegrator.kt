package com.roomsense.sensor.visual

import com.roomsense.core.sensors.DepthSourceMode
import com.roomsense.core.sensors.PersonMask
import com.roomsense.core.sensors.SensorFrame
import com.roomsense.core.spatial.CoordinateFrame
import com.roomsense.core.spatial.DetectedPlane
import com.roomsense.core.spatial.SparseVoxelGrid
import com.roomsense.core.spatial.Vec3
import com.roomsense.core.spatial.VoxelSourceBits
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.ceil

data class DepthIntegratorConfig(
    /** Spatial subsampling stride for depth hits (2 = every 2nd pixel in X & Y -> ~25% of pixels). */
    val pixelStride: Int = 2,
    /** Additional stride multiplier for 3D DDA free-space ray-carving (keeps budget ~2–5 ms/frame). */
    val rayCarveStride: Int = 3,
    /** Reject near-field stereo/ToF blind-zone artifacts below this depth. */
    val minDepthMeters: Float = 0.28f,
    /** Reject far noisy monocular ARCore depth estimates beyond this depth. */
    val maxDepthMeters: Float = 4.2f,
    /** Maximum free-space distance carved along each ray. */
    val maxCarveMeters: Float = 3.8f,
    /** Minimum normalized confidence `[0, 1]` required for a raw depth pixel to fuse into the grid. */
    val minConfidence: Float = 0.35f,
    /** Stop carving this far in front of the measured hit surface so thin walls are never eroded. */
    val carveStopMarginMeters: Float = 0.14f,
    /** Down-weights smoothed Automatic Depth relative to Raw Depth so sharp walls stay crisp. */
    val automaticDepthWeightScale: Float = 0.55f,
    /** Weight scale for non-ARCore monocular parallax MVS hits (favors multi-frame consensus). */
    val monocularParallaxWeightScale: Float = 0.52f,
    /** Hard per-frame hit cap to guarantee predictable latency on high-res ToF sensors. */
    val maxHitsPerFrame: Int = 4_800,
)

data class DepthIntegrationStats(
    val pointsFused: Long,
    val raysCarved: Long,
    val maskedPixels: Long,
    val durationMs: Float,
    val sourceMode: DepthSourceMode,
)

/**
 * Unprojects [SensorFrame.RawDepth] images into [SparseVoxelGrid] using confidence- and
 * range-weighted log-odds updates, Amanatides & Woo 3D DDA free-space ray-carving, and optional
 * [PersonMask] exclusion (plugged into MediaPipe in Phase 5).
 *
 * Also offers a gentle plane-prior voxelizer fallback for ARCore phones without Depth API support.
 */
@Singleton
class DepthVoxelIntegrator @Inject constructor() {

    var config: DepthIntegratorConfig = DepthIntegratorConfig()

    fun integrate(
        frame: SensorFrame.RawDepth,
        grid: SparseVoxelGrid,
        personMask: PersonMask? = null,
        cfg: DepthIntegratorConfig = config,
    ): DepthIntegrationStats {
        val startNs = System.nanoTime()
        val w = frame.width
        val h = frame.height
        if (w <= 0 || h <= 0 || frame.depthMillimeters.size < w * h || frame.confidence.size < w * h) {
            return DepthIntegrationStats(0L, 0L, 0L, 0f, frame.sourceMode)
        }

        val minMm = (cfg.minDepthMeters * 1_000f).toInt().coerceAtLeast(1)
        val maxMm = (cfg.maxDepthMeters * 1_000f).toInt().coerceAtMost(65_535)
        val minConfByte = (cfg.minConfidence * 255f).toInt().coerceIn(0, 255)
        val modeScale = when (frame.sourceMode) {
            DepthSourceMode.RAW_DEPTH -> 1f
            DepthSourceMode.AUTOMATIC_DEPTH -> cfg.automaticDepthWeightScale
            DepthSourceMode.MONOCULAR_PARALLAX -> cfg.monocularParallaxWeightScale
        }
        // Monocular parallax grids are already subsampled (e.g. 26×20), so fuse every cell.
        val stride = if (frame.sourceMode == DepthSourceMode.MONOCULAR_PARALLAX) 1 else cfg.pixelStride.coerceAtLeast(1)
        val carveEvery = if (frame.sourceMode == DepthSourceMode.MONOCULAR_PARALLAX) 2 else cfg.rayCarveStride.coerceAtLeast(1)
        val invW = 1f / w.toFloat()
        val invH = 1f / h.toFloat()
        val inv255 = 1f / 255f
        val cameraOrigin = frame.arCorePose.position
        val pose = frame.arCorePose
        val ts = frame.timestampNanos

        var fused = 0L
        var carved = 0L
        var masked = 0L
        var rowSampleIdx = 0

        grid.integrateBatch { scope ->
            var v = 0
            while (v < h && fused < cfg.maxHitsPerFrame) {
                val rowBase = v * w
                val vNorm = (v + 0.5f) * invH
                var colSampleIdx = 0
                var u = 0
                while (u < w && fused < cfg.maxHitsPerFrame) {
                    val idx = rowBase + u
                    val depthMm = frame.depthMillimeters[idx].toInt() and 0xFFFF
                    if (depthMm in minMm..maxMm) {
                        val confByte = frame.confidence[idx].toInt() and 0xFF
                        if (confByte >= minConfByte) {
                            val depthM = depthMm * 0.001f
                            val camPt = CoordinateFrame.unprojectDepthPixel(
                                u = u.toFloat(),
                                v = v.toFloat(),
                                fx = frame.fx,
                                fy = frame.fy,
                                cx = frame.cx,
                                cy = frame.cy,
                                depthMeters = depthM,
                            )
                            val worldPt = pose.transformPoint(camPt)
                            val isHuman = personMask != null && personMask.isHumanPixel((u + 0.5f) * invW, vNorm)

                            if (isHuman) {
                                // Never bake humans into occupancy and do not carve behind them.
                                scope.integrateHit(
                                    worldPoint = worldPt,
                                    timestampNanos = ts,
                                    sourceBit = VoxelSourceBits.VISUAL_DEPTH,
                                    weight = 1f,
                                    humanMasked = true,
                                )
                                masked++
                            } else {
                                val confNorm = confByte * inv255
                                val distFalloff = (1f - depthM / (cfg.maxDepthMeters * 1.45f)).coerceIn(0.35f, 1f)
                                val weight = (confNorm * distFalloff * modeScale).coerceIn(0.10f, 1.5f)

                                scope.integrateHit(
                                    worldPoint = worldPt,
                                    timestampNanos = ts,
                                    sourceBit = VoxelSourceBits.VISUAL_DEPTH,
                                    weight = weight,
                                )
                                fused++

                                if (rowSampleIdx % carveEvery == 0 && colSampleIdx % carveEvery == 0) {
                                    scope.carveRay(
                                        origin = cameraOrigin,
                                        hitPoint = worldPt,
                                        timestampNanos = ts,
                                        maxCarveMeters = cfg.maxCarveMeters,
                                        stopMarginMeters = cfg.carveStopMarginMeters,
                                        missWeight = (confNorm * modeScale).coerceIn(0.15f, 1f),
                                    )
                                    carved++
                                }
                            }
                        }
                    }
                    u += stride
                    colSampleIdx++
                }
                v += stride
                rowSampleIdx++
            }
        }

        val elapsedMs = (System.nanoTime() - startNs) * 1e-6f
        return DepthIntegrationStats(
            pointsFused = fused,
            raysCarved = carved,
            maskedPixels = masked,
            durationMs = elapsedMs,
            sourceMode = frame.sourceMode,
        )
    }

    /**
     * Graceful fallback for devices lacking both Raw Depth and Automatic Depth: rasterizes
     * detected ARCore plane extents into coarse, gently weighted `PLANE_PRIOR` voxels.
     */
    fun seedPlanePriors(
        planes: List<DetectedPlane>,
        grid: SparseVoxelGrid,
        timestampNanos: Long,
        maxPointsTotal: Int = 1_500,
    ): Long {
        if (planes.isEmpty()) return 0L
        val step = (grid.config.voxelSizeMeters * 1.5f).coerceAtLeast(0.10f)
        var written = 0L
        grid.integrateBatch { scope ->
            for (plane in planes) {
                if (written >= maxPointsTotal) break
                val halfX = (plane.extentX * 0.5f).coerceAtMost(3.0f)
                val halfZ = (plane.extentZ * 0.5f).coerceAtMost(3.0f)
                val nx = ceil((halfX * 2f) / step).toInt().coerceIn(1, 24)
                val nz = ceil((halfZ * 2f) / step).toInt().coerceIn(1, 24)
                for (ix in 0..nx) {
                    val lx = -halfX + ix * (halfX * 2f / nx)
                    for (iz in 0..nz) {
                        if (written >= maxPointsTotal) break
                        val lz = -halfZ + iz * (halfZ * 2f / nz)
                        val worldPt = plane.centerPose.transformPoint(Vec3(lx, 0f, lz))
                        scope.integrateHit(
                            worldPoint = worldPt,
                            timestampNanos = timestampNanos,
                            sourceBit = VoxelSourceBits.PLANE_PRIOR,
                            weight = 0.35f,
                        )
                        written++
                    }
                }
            }
        }
        return written
    }
}
