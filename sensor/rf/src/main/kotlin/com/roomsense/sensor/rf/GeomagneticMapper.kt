package com.roomsense.sensor.rf

import com.roomsense.core.spatial.MagneticFieldSample
import com.roomsense.core.spatial.Pose3D
import com.roomsense.core.spatial.Vec3
import com.roomsense.core.spatial.VoxelKey
import kotlin.math.abs

/**
 * Maps calibrated 3-axis geomagnetic field vectors into grid-root world coordinates, quantized
 * onto a coarse [cellSizeMeters] grid for 3D quiver-vector visualization and anomaly flagging
 * (e.g., structural rebar, speakers, motors, steel desks — valuable for indoor relocalization).
 */
class GeomagneticMapper(
    private val cellSizeMeters: Float = 0.50f,
    private val maxVisualSamples: Int = 250,
    private val anomalyThresholdMicroTesla: Float = 18.0f,
) {
    private class Accumulator(
        val center: Vec3,
        var sx: Float = 0f,
        var sy: Float = 0f,
        var sz: Float = 0f,
        var count: Int = 0,
    )

    private val cells = LinkedHashMap<Long, Accumulator>(128)
    private var baselineMagnitudeUt: Float = 45.0f
    private var baselineInitialized: Boolean = false
    private var lastSamplePos: Vec3? = null
    private var lastSampleNanos: Long = 0L

    var latestWorldFieldUt: Vec3 = Vec3.ZERO
        private set

    var latestMagnitudeUt: Float = 0f
        private set

    val cellCount: Int get() = cells.size

    /**
     * Rotates [fieldDeviceUt] into grid-root frame using [poseGrid]. Returns the world vector when
     * the sample is admitted into the spatial map (rate-limited by spatial step or interval), or
     * `null` if only the live HUD readout was refreshed.
     */
    fun ingest(
        poseGrid: Pose3D,
        fieldDeviceUt: Vec3,
        timestampNanos: Long,
        minStepMeters: Float = 0.25f,
        minIntervalNanos: Long = 1_500_000_000L,
    ): Vec3? {
        val mag = fieldDeviceUt.length()
        if (mag < 5f || mag > 400f) return null

        val worldField = poseGrid.rotation.rotate(fieldDeviceUt)
        latestWorldFieldUt = worldField
        latestMagnitudeUt = mag

        if (!baselineInitialized) {
            baselineMagnitudeUt = mag
            baselineInitialized = true
        } else if (abs(mag - baselineMagnitudeUt) < anomalyThresholdMicroTesla) {
            baselineMagnitudeUt += 0.02f * (mag - baselineMagnitudeUt)
        }

        val prev = lastSamplePos
        val moved = prev == null || prev.distanceTo(poseGrid.position) >= minStepMeters
        val aged = timestampNanos - lastSampleNanos >= minIntervalNanos
        if (!moved && !aged) return null

        lastSamplePos = poseGrid.position
        lastSampleNanos = timestampNanos

        val key = VoxelKey.fromWorld(poseGrid.position, cellSizeMeters)
        val acc = cells.getOrPut(key.packed) {
            if (cells.size >= maxVisualSamples) {
                val eldest = cells.keys.firstOrNull()
                if (eldest != null) cells.remove(eldest)
            }
            Accumulator(key.toWorldCenter(cellSizeMeters))
        }
        acc.sx += worldField.x
        acc.sy += worldField.y
        acc.sz += worldField.z
        acc.count++
        return worldField
    }

    fun snapshotSamples(): List<MagneticFieldSample> {
        if (cells.isEmpty()) return emptyList()
        val out = ArrayList<MagneticFieldSample>(cells.size)
        for ((packed, acc) in cells) {
            val inv = 1f / acc.count.coerceAtLeast(1)
            val v = Vec3(acc.sx * inv, acc.sy * inv, acc.sz * inv)
            val mag = v.length()
            out.add(
                MagneticFieldSample(
                    packedKey = packed,
                    centerGrid = acc.center,
                    fieldMicroTesla = v,
                    magnitudeMicroTesla = mag,
                    isAnomaly = abs(mag - baselineMagnitudeUt) >= anomalyThresholdMicroTesla,
                ),
            )
        }
        return out
    }

    fun reset() {
        cells.clear()
        baselineInitialized = false
        baselineMagnitudeUt = 45.0f
        lastSamplePos = null
        lastSampleNanos = 0L
        latestWorldFieldUt = Vec3.ZERO
        latestMagnitudeUt = 0f
    }
}
