package com.roomsense.sensor.rf

import com.roomsense.core.spatial.Vec3
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

data class RangeObservation(
    val observerPosition: Vec3,
    val observerForward: Vec3,
    val rangeMeters: Float,
    val weight: Float,
    val timestampNanos: Long,
)

data class TrilaterationEstimate(
    val position: Vec3,
    val uncertaintyRadiusMeters: Float,
    val sampleCount: Int,
    val apertureMeters: Float,
    val rmsResidualMeters: Float,
    val isConverged: Boolean,
)

/**
 * Estimates the 3D position of a stationary or slow-moving RF emitter from a single phone walking
 * along a trajectory (**synthetic-aperture trilateration**) using damped Levenberg-Marquardt
 * weighted nonlinear least-squares (WNLS).
 *
 * Minimizes:
 * `E(p) = Σ w_i * (||p - a_i|| - d_i)^2 + λ_y * (p_y - mean_y)^2`
 *
 * The gentle vertical Tikhonov regularizer `λ_y` suppresses the classic planar-aperture mirror
 * flip when a user walks holding the phone at roughly chest height, while still allowing true
 * elevation displacement whenever vertical baseline is observed.
 */
class SyntheticApertureTrilaterator(
    private val maxSamples: Int = 48,
    private val minObserverStepMeters: Float = 0.22f,
    private val minTimeStepNanos: Long = 3_000_000_000L,
    private val maxSampleAgeNanos: Long = 90_000_000_000L,
    private val minApertureMeters: Float = 0.35f,
    private val verticalRegularization: Float = 0.08f,
    private val minUncertaintyMeters: Float = 0.35f,
    private val maxUncertaintyMeters: Float = 4.50f,
) {
    private val observations = ArrayDeque<RangeObservation>(maxSamples)
    private var lastEstimate: TrilaterationEstimate? = null

    val sampleCount: Int get() = observations.size
    val currentEstimate: TrilaterationEstimate? get() = lastEstimate

    /**
     * Admits a new `(phonePose, range)` observation when the user has moved sufficiently to widen
     * the synthetic aperture (or after [minTimeStepNanos] to keep stationary emitters fresh), then
     * re-solves the 3D position.
     */
    fun addObservation(
        observerPosition: Vec3,
        observerForward: Vec3,
        rangeMeters: Float,
        weight: Float,
        timestampNanos: Long,
        forceSolve: Boolean = false,
    ): TrilaterationEstimate {
        pruneOld(timestampNanos)

        val clampedRange = rangeMeters.coerceIn(0.15f, 25.0f)
        val clampedWeight = weight.coerceIn(0.01f, 50.0f)
        val last = observations.lastOrNull()
        val movedEnough = last == null || observerPosition.distanceTo(last.observerPosition) >= minObserverStepMeters
        val agedEnough = last == null || (timestampNanos - last.timestampNanos) >= minTimeStepNanos

        if (movedEnough || agedEnough) {
            if (observations.size >= maxSamples) observations.removeFirst()
            observations.addLast(
                RangeObservation(
                    observerPosition = observerPosition,
                    observerForward = observerForward,
                    rangeMeters = clampedRange,
                    weight = clampedWeight,
                    timestampNanos = timestampNanos,
                ),
            )
            lastEstimate = solve()
        } else if (forceSolve || lastEstimate == null) {
            lastEstimate = solve()
        }

        return lastEstimate!!
    }

    fun pruneOld(nowNanos: Long) {
        while (observations.size > 1) {
            val oldest = observations.first()
            if (nowNanos - oldest.timestampNanos > maxSampleAgeNanos) {
                observations.removeFirst()
            } else {
                break
            }
        }
    }

    fun reset() {
        observations.clear()
        lastEstimate = null
    }

    private fun solve(): TrilaterationEstimate {
        val n = observations.size
        if (n == 0) {
            return TrilaterationEstimate(Vec3.ZERO, maxUncertaintyMeters, 0, 0f, 0f, false)
        }

        val aperture = computeAperture()
        var meanY = 0.0
        var bestObs = observations.first()
        var minRange = bestObs.rangeMeters
        var wSum = 0.0
        var wx = 0.0
        var wy = 0.0
        var wz = 0.0
        for (obs in observations) {
            val w = obs.weight.toDouble()
            wSum += w
            wx += w * obs.observerPosition.x
            wy += w * obs.observerPosition.y
            wz += w * obs.observerPosition.z
            meanY += obs.observerPosition.y
            if (obs.rangeMeters < minRange) {
                minRange = obs.rangeMeters
                bestObs = obs
            }
        }
        meanY /= n
        val centroid = Vec3((wx / wSum).toFloat(), (wy / wSum).toFloat(), (wz / wSum).toFloat())

        // Insufficient baseline to disambiguate direction: emit high-uncertainty prior ahead of closest point.
        if (n < 3 || aperture < minApertureMeters) {
            val fwd = Vec3(bestObs.observerForward.x, 0f, bestObs.observerForward.z)
            val dir = if (fwd.lengthSquared() > 1e-4f) fwd.normalized() else Vec3(0f, 0f, -1f)
            val priorPos = bestObs.observerPosition + dir * (minRange * 0.45f).coerceAtMost(1.8f)
            val unc = (minRange * 0.85f).coerceIn(1.1f, maxUncertaintyMeters)
            return TrilaterationEstimate(
                position = priorPos,
                uncertaintyRadiusMeters = unc,
                sampleCount = n,
                apertureMeters = aperture,
                rmsResidualMeters = minRange * 0.5f,
                isConverged = false,
            )
        }

        // Warm-start from prior converged estimate when available, else weighted observer centroid offset slightly
        // away from the zero-gradient singular point.
        var px = (lastEstimate?.position?.x ?: (centroid.x + 0.07f)).toDouble()
        var py = (lastEstimate?.position?.y ?: meanY.toFloat()).toDouble()
        var pz = (lastEstimate?.position?.z ?: (centroid.z - 0.07f)).toDouble()

        val regY = verticalRegularization.toDouble() * (wSum / n)
        var lambda = 0.25
        var currentCost = evaluateCost(px, py, pz, meanY, regY)

        for (iter in 0 until MAX_ITERATIONS) {
            // Normal equations (J^T W J + λ I) Δp = -J^T W r
            var h00 = 0.0; var h01 = 0.0; var h02 = 0.0
            var h11 = regY; var h12 = 0.0; var h22 = 0.0
            var g0 = 0.0; var g1 = regY * (py - meanY); var g2 = 0.0

            for (obs in observations) {
                val dx = px - obs.observerPosition.x
                val dy = py - obs.observerPosition.y
                val dz = pz - obs.observerPosition.z
                val dist = sqrt(dx * dx + dy * dy + dz * dz).coerceAtLeast(1e-4)
                val r = dist - obs.rangeMeters
                // Soft Huber-like robust down-weighting for residual outliers > 1.5 m.
                val huber = if (abs(r) <= 1.5) 1.0 else 1.5 / abs(r)
                val w = obs.weight.toDouble() * huber

                val jx = dx / dist
                val jy = dy / dist
                val jz = dz / dist

                h00 += w * jx * jx
                h01 += w * jx * jy
                h02 += w * jx * jz
                h11 += w * jy * jy
                h12 += w * jy * jz
                h22 += w * jz * jz

                g0 += w * jx * r
                g1 += w * jy * r
                g2 += w * jz * r
            }

            val damp = lambda * max(1.0, (h00 + h11 + h22) / 3.0)
            val delta = solve3x3(
                h00 + damp, h01, h02, -g0,
                h01, h11 + damp, h12, -g1,
                h02, h12, h22 + damp, -g2,
            ) ?: break

            val stepNorm = sqrt(delta[0] * delta[0] + delta[1] * delta[1] + delta[2] * delta[2])
            if (stepNorm < 1e-4) break

            val candX = px + delta[0]
            val candY = py + delta[1]
            val candZ = pz + delta[2]
            val candCost = evaluateCost(candX, candY, candZ, meanY, regY)

            if (candCost < currentCost) {
                px = candX; py = candY; pz = candZ
                currentCost = candCost
                lambda = (lambda * 0.4).coerceAtLeast(1e-4)
                if (stepNorm < 5e-4) break
            } else {
                lambda = (lambda * 4.0).coerceAtMost(1e4)
            }
        }

        // Compute weighted RMS range residual (excluding vertical regularizer).
        var wrSq = 0.0
        for (obs in observations) {
            val dx = px - obs.observerPosition.x
            val dy = py - obs.observerPosition.y
            val dz = pz - obs.observerPosition.z
            val r = sqrt(dx * dx + dy * dy + dz * dz) - obs.rangeMeters
            wrSq += obs.weight.toDouble() * r * r
        }
        val rms = sqrt(wrSq / wSum.coerceAtLeast(1e-6)).toFloat()
        val apertureFactor = (1.0f / (aperture.coerceIn(0.35f, 2.5f) / 1.2f)).coerceIn(0.75f, 2.6f)
        val countFactor = (1.0f + 2.5f / n.toFloat()).coerceIn(1.0f, 1.85f)
        val unc = (sqrt(rms * rms + 0.14f * 0.14f) * apertureFactor * countFactor)
            .coerceIn(minUncertaintyMeters, maxUncertaintyMeters)
        val converged = n >= 4 && aperture >= 0.75f && unc <= 2.2f

        return TrilaterationEstimate(
            position = Vec3(px.toFloat(), py.toFloat(), pz.toFloat()),
            uncertaintyRadiusMeters = unc,
            sampleCount = n,
            apertureMeters = aperture,
            rmsResidualMeters = rms,
            isConverged = converged,
        )
    }

    private fun evaluateCost(px: Double, py: Double, pz: Double, meanY: Double, regY: Double): Double {
        var cost = 0.0
        for (obs in observations) {
            val dx = px - obs.observerPosition.x
            val dy = py - obs.observerPosition.y
            val dz = pz - obs.observerPosition.z
            val r = sqrt(dx * dx + dy * dy + dz * dz) - obs.rangeMeters
            cost += obs.weight.toDouble() * r * r
        }
        val dyReg = py - meanY
        return cost + regY * dyReg * dyReg
    }

    private fun computeAperture(): Float {
        if (observations.size < 2) return 0f
        var minX = Float.POSITIVE_INFINITY; var maxX = Float.NEGATIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY; var maxY = Float.NEGATIVE_INFINITY
        var minZ = Float.POSITIVE_INFINITY; var maxZ = Float.NEGATIVE_INFINITY
        for (obs in observations) {
            val p = obs.observerPosition
            if (p.x < minX) minX = p.x; if (p.x > maxX) maxX = p.x
            if (p.y < minY) minY = p.y; if (p.y > maxY) maxY = p.y
            if (p.z < minZ) minZ = p.z; if (p.z > maxZ) maxZ = p.z
        }
        val dx = maxX - minX; val dy = maxY - minY; val dz = maxZ - minZ
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    companion object {
        private const val MAX_ITERATIONS = 18

        /** Gaussian elimination with partial pivoting for a 3×3 linear system `A x = b`. */
        internal fun solve3x3(
            a00: Double, a01: Double, a02: Double, b0: Double,
            a10: Double, a11: Double, a12: Double, b1: Double,
            a20: Double, a21: Double, a22: Double, b2: Double,
        ): DoubleArray? {
            val m = arrayOf(
                doubleArrayOf(a00, a01, a02, b0),
                doubleArrayOf(a10, a11, a12, b1),
                doubleArrayOf(a20, a21, a22, b2),
            )
            for (col in 0 until 3) {
                var pivot = col
                var maxAbs = abs(m[col][col])
                for (row in col + 1 until 3) {
                    val v = abs(m[row][col])
                    if (v > maxAbs) {
                        maxAbs = v
                        pivot = row
                    }
                }
                if (maxAbs < 1e-12) return null
                if (pivot != col) {
                    val tmp = m[col]; m[col] = m[pivot]; m[pivot] = tmp
                }
                val diag = m[col][col]
                for (row in col + 1 until 3) {
                    val factor = m[row][col] / diag
                    for (c in col + 1 until 4) {
                        m[row][c] -= factor * m[col][c]
                    }
                }
            }
            val x = DoubleArray(3)
            for (row in 2 downTo 0) {
                var rhs = m[row][3]
                for (c in row + 1 until 3) rhs -= m[row][c] * x[c]
                x[row] = rhs / m[row][row]
                if (!x[row].isFinite()) return null
            }
            return x
        }
    }
}
