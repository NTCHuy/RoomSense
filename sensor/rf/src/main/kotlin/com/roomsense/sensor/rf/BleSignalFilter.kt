package com.roomsense.sensor.rf

import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Scalar 1D Kalman filter smoothing noisy RSSI observations (in dBm) for a single RF emitter.
 *
 * State transition is a random walk (`x_k = x_{k-1} + w_k`, variance [processNoiseQ]);
 * measurement noise variance is [measurementNoiseR] (typical indoor BLE ≈ 6–9 dBm²).
 */
class KalmanFilter1D(
    private val processNoiseQ: Float = 0.08f,
    private val measurementNoiseR: Float = 6.5f,
) {
    var isInitialized: Boolean = false
        private set

    var estimate: Float = 0f
        private set

    var variance: Float = 25f
        private set

    fun update(measurement: Float, dtSeconds: Float = 1f): Float {
        if (!isInitialized) {
            estimate = measurement
            variance = measurementNoiseR
            isInitialized = true
            return estimate
        }
        val dtClamped = dtSeconds.coerceIn(0.05f, 15f)
        // Predict
        val predictedVar = variance + processNoiseQ * dtClamped
        // Update
        val gain = predictedVar / (predictedVar + measurementNoiseR)
        estimate += gain * (measurement - estimate)
        variance = (1f - gain) * predictedVar
        return estimate
    }

    fun reset() {
        isInitialized = false
        estimate = 0f
        variance = 25f
    }
}

data class BleFilterOutput(
    val accepted: Boolean,
    val filteredRssiDbm: Float,
    val posteriorVariance: Float,
    val windowVarianceDbm2: Float,
    val estimatedRangeMeters: Float,
    val rejectedOutliers: Int,
)

/**
 * Per-device BLE RSSI conditioner combining:
 * 1. **Single-direction outlier rejection**: computes rolling `(mean, σ)` over the last [windowSize]
 *    raw RSSI readings and drops sudden deep multipath fades (`rssi < mean - outlierSigma * σ`)
 *    while preserving upward proximity surges.
 * 2. **1D Kalman filter**: smooths residual quantization and fading noise.
 * 3. **Log-distance path-loss inversion**: maps filtered RSSI + calibrated TX power at 1 m to meters.
 */
class BleSignalFilter(
    private val windowSize: Int = 12,
    private val minSamplesBeforeRejection: Int = 5,
    private val outlierSigma: Float = 2.0f,
    private val pathLossExponent: Float = 2.6f,
    processNoiseQ: Float = 0.35f,
    measurementNoiseR: Float = 6.5f,
    private val maxConsecutiveRejections: Int = 2,
) {
    private val window = FloatArray(windowSize.coerceAtLeast(4))
    private var windowCount = 0
    private var windowHead = 0
    private var lastTimestampNanos = 0L
    private var rejectedCount = 0
    private var consecutiveRejections = 0
    private val kalman = KalmanFilter1D(processNoiseQ, measurementNoiseR)

    val filteredRssiDbm: Float get() = kalman.estimate
    val rejectedOutliers: Int get() = rejectedCount
    val hasEstimate: Boolean get() = kalman.isInitialized

    fun ingest(
        rawRssiDbm: Int,
        timestampNanos: Long,
        txPowerAt1mDbm: Int = DEFAULT_TX_POWER_AT_1M_DBM,
    ): BleFilterOutput {
        val raw = rawRssiDbm.toFloat().coerceIn(-120f, -5f)
        val (mean, variance) = computeWindowStats()
        val stdDev = sqrt(variance).coerceAtLeast(1.2f)

        // Single-direction rejection: discard transient downward multipath fades (< mean - 2σ),
        // but allow sustained lower readings after maxConsecutiveRejections so walking away from
        // a beacon never locks out the filter.
        if (windowCount >= minSamplesBeforeRejection &&
            raw < mean - outlierSigma * stdDev &&
            consecutiveRejections < maxConsecutiveRejections
        ) {
            rejectedCount++
            consecutiveRejections++
            val current = kalman.estimate
            return BleFilterOutput(
                accepted = false,
                filteredRssiDbm = current,
                posteriorVariance = kalman.variance,
                windowVarianceDbm2 = variance,
                estimatedRangeMeters = rssiToDistanceMeters(current, txPowerAt1mDbm, pathLossExponent),
                rejectedOutliers = rejectedCount,
            )
        }
        if (consecutiveRejections >= maxConsecutiveRejections) {
            // Sustained lower RSSI confirmed: re-center the rolling window at the new distance.
            window[0] = raw
            windowCount = 1
            windowHead = 1
        }
        consecutiveRejections = 0

        // Append accepted sample into circular buffer.
        window[windowHead] = raw
        windowHead = (windowHead + 1) % window.size
        if (windowCount < window.size) windowCount++

        val dtSec = if (lastTimestampNanos > 0L && timestampNanos > lastTimestampNanos) {
            (timestampNanos - lastTimestampNanos) * 1e-9f
        } else {
            0.5f
        }
        lastTimestampNanos = timestampNanos

        val smoothed = kalman.update(raw, dtSec)
        val (_, updatedVar) = computeWindowStats()

        return BleFilterOutput(
            accepted = true,
            filteredRssiDbm = smoothed,
            posteriorVariance = kalman.variance,
            windowVarianceDbm2 = updatedVar,
            estimatedRangeMeters = rssiToDistanceMeters(smoothed, txPowerAt1mDbm, pathLossExponent),
            rejectedOutliers = rejectedCount,
        )
    }

    private fun computeWindowStats(): Pair<Float, Float> {
        if (windowCount == 0) return 0f to 0f
        var sum = 0f
        for (i in 0 until windowCount) sum += window[i]
        val mean = sum / windowCount
        if (windowCount < 2) return mean to 0f
        var sq = 0f
        for (i in 0 until windowCount) {
            val d = window[i] - mean
            sq += d * d
        }
        return mean to (sq / (windowCount - 1))
    }

    companion object {
        const val DEFAULT_TX_POWER_AT_1M_DBM: Int = -59

        /**
         * Log-distance path-loss model: `d = 10^((txPowerAt1m - rssi) / (10 * n))`.
         * Clamped to `[0.25, 18.0]` meters so outliers never blow up WNLS trilateration.
         */
        fun rssiToDistanceMeters(
            rssiDbm: Float,
            txPowerAt1mDbm: Int = DEFAULT_TX_POWER_AT_1M_DBM,
            pathLossExponent: Float = 2.6f,
        ): Float {
            val exponent = ((txPowerAt1mDbm - rssiDbm) / (10f * pathLossExponent)).toDouble()
            return 10.0.pow(exponent).toFloat().coerceIn(0.25f, 18.0f)
        }
    }
}

/**
 * Resolves a stable tracking key (mitigating Android/iOS RPA randomized MAC rotation),
 * vendor display label, and personal-wearable hint (for Phase 5 NLOS presence inference)
 * from raw BLE advertising metadata.
 */
object BleDeviceIdentity {

    private val MANUFACTURER_NAMES = mapOf(
        0x004C to "Apple",
        0x0075 to "Samsung",
        0x00E0 to "Google",
        0x0006 to "Microsoft",
        0x0087 to "Garmin",
        0x009E to "Bose",
        0x012D to "Sony",
        0x038F to "Xiaomi",
        0x0059 to "Nordic",
        0x02E5 to "Espressif",
        0x0171 to "Amazon",
        0x00D2 to "Dialog",
        0x010F to "Logitech",
        0x012B to "Fitbit",
        0x0131 to "Huawei",
        0x0078 to "Nike",
        0x067C to "Tile",
        0x05A7 to "Sonos",
        0x000F to "Broadcom",
    )

    private val PERSONAL_MANUFACTURER_IDS = setOf(
        0x004C, // Apple (iPhone / Watch / AirPods)
        0x0075, // Samsung (Galaxy / Watch / Buds)
        0x00E0, // Google (Pixel / Watch / Fast Pair)
        0x0087, // Garmin
        0x012B, // Fitbit
        0x012D, // Sony (audio wearables)
        0x009E, // Bose
        0x0131, // Huawei
    )

    // Standard 16-bit SIG UUID prefixes commonly exposed by wearables/audio/HID devices.
    private val PERSONAL_SERVICE_PREFIXES = setOf(
        "0000180d", // Heart Rate
        "00001844", // Volume Control (LE Audio)
        "0000184e", // Audio Stream Control
        "00001850", // Published Audio Capabilities
        "0000fe2c", // Google Fast Pair
        "0000fd6f", // Exposure / wearable beacon
        "0000fee0", // Huami / Amazfit
    )

    private val FIXED_BEACON_SERVICE_PREFIXES = setOf(
        "0000feaa", // Eddystone
        "0000181a", // Environmental Sensing
    )

    fun manufacturerName(manufacturerId: Int?): String? =
        manufacturerId?.let { MANUFACTURER_NAMES[it] }

    /**
     * Builds a resilient device identity key. When an advertiser uses a Resolvable/Non-Resolvable
     * Private Address (RPA/NRPA), pairs the manufacturer ID + sanitized name (or 4-byte stable
     * signature / sorted service UUIDs) so brief MAC rotations preserve the Kalman filter state.
     */
    fun stableDeviceKey(
        address: String,
        deviceName: String?,
        manufacturerId: Int?,
        manufacturerSignatureHex: String?,
        serviceUuids: List<String>,
    ): String {
        val cleanName = sanitizeName(deviceName)
        val isRandomizedMac = isLocallyAdministeredMac(address)
        val mfgHex = manufacturerId?.let { "%04x".format(it and 0xFFFF) }

        if (isRandomizedMac) {
            if (cleanName != null) {
                return "ble:name:${mfgHex ?: "0000"}:${cleanName.lowercase()}"
            }
            if (mfgHex != null && !manufacturerSignatureHex.isNullOrBlank()) {
                return "ble:mfg:$mfgHex:$manufacturerSignatureHex"
            }
            if (serviceUuids.isNotEmpty()) {
                val sig = serviceUuids.map { it.take(8).lowercase() }.sorted().take(3).joinToString(",")
                // Include last 2 hex chars of address when only generic UUID is present to avoid merging everyone.
                val suffix = address.filter { it.isLetterOrDigit() }.takeLast(4).lowercase()
                return "ble:svc:${mfgHex ?: "0000"}:$sig:$suffix"
            }
        }
        return "ble:mac:${address.lowercase()}"
    }

    fun displayLabel(
        address: String,
        deviceName: String?,
        manufacturerId: Int?,
    ): String {
        sanitizeName(deviceName)?.let { return it }
        val suffix = address.filter { it.isLetterOrDigit() }.takeLast(4).uppercase()
        val vendor = manufacturerName(manufacturerId)
        return if (vendor != null) "$vendor · $suffix" else "BLE · $suffix"
    }

    fun isPersonalDeviceHint(
        manufacturerId: Int?,
        serviceUuids: List<String>,
        deviceName: String?,
    ): Boolean {
        val prefixes = serviceUuids.map { it.take(8).lowercase() }
        if (prefixes.any { it in FIXED_BEACON_SERVICE_PREFIXES }) return false
        if (prefixes.any { it in PERSONAL_SERVICE_PREFIXES }) return true
        val lowerName = deviceName?.lowercase().orEmpty()
        if (listOf("watch", "buds", "pods", "phone", "band", "ring", "headphone", "airpod", "fitbit", "garmin")
                .any { it in lowerName }
        ) {
            return true
        }
        if (listOf("tv", "lamp", "bulb", "speaker", "plug", "printer", "thermostat", "fridge", "sensor", "lock")
                .any { it in lowerName }
        ) {
            return false
        }
        return manufacturerId in PERSONAL_MANUFACTURER_IDS
    }

    /**
     * Checks the IEEE 802 locally-administered bit (LSB+1 of first octet, `0x02`) which BLE random
     * addresses set in Android/iOS scanners.
     */
    fun isLocallyAdministeredMac(address: String): Boolean {
        val firstOctet = address.substringBefore(':').toIntOrNull(16) ?: return false
        return (firstOctet and 0x02) != 0
    }

    private fun sanitizeName(name: String?): String? {
        val trimmed = name?.trim()?.replace(Regex("[\\r\\n\\t]+"), " ") ?: return null
        if (trimmed.isEmpty()) return null
        return trimmed.take(24)
    }
}
