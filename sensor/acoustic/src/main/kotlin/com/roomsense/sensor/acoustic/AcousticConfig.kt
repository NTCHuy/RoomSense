package com.roomsense.sensor.acoustic

import com.roomsense.core.spatial.AcousticEchoMarker
import com.roomsense.core.spatial.Pose3D
import com.roomsense.core.spatial.Vec3
import com.roomsense.core.sensors.SensorHealth
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

/**
 * Near-ultrasound FMCW sweep presets balancing inaudibility against theoretical range resolution
 * `ΔR = c / (2 * B)` (at 20 °C, `c ≈ 343.4 m/s`).
 */
enum class AcousticBandPreset(
    val shortLabel: String,
    val startHz: Float,
    val endHz: Float,
    val description: String,
) {
    STANDARD_18_21_5(
        shortLabel = "18–21.5 kHz",
        startHz = 18_000f,
        endHz = 21_500f,
        description = "Balanced · ~4.9 cm res · inaudible to most adults",
    ),
    WIDE_17_22(
        shortLabel = "17–22 kHz",
        startHz = 17_000f,
        endHz = 22_000f,
        description = "Wideband · ~3.4 cm res · best wall separation",
    ),
    QUIET_19_22(
        shortLabel = "19–22 kHz",
        startHz = 19_000f,
        endHz = 22_000f,
        description = "Ultra-quiet · ~5.7 cm res · higher pitch",
    ),
}

enum class AcousticBackendKind(val label: String) {
    ANDROID_AUDIO_DUPLEX("AudioTrack/Record"),
    OBOE_NATIVE("Oboe NDK (AAudio)"),
}

/**
 * Immutable runtime configuration for the Phase 4 FMCW acoustic sonar pipeline.
 */
data class AcousticConfig(
    val sampleRateHz: Int = 48_000,
    val bandPreset: AcousticBandPreset = AcousticBandPreset.STANDARD_18_21_5,
    /** Linear up-chirp active duration in milliseconds (20–30 ms). */
    val chirpDurationMs: Float = 24f,
    /** Pulse repetition interval (chirp + silence listening window). 100 ms = 10 Hz ping rate. */
    val framePeriodMs: Float = 100f,
    /**
     * Tukey cosine-taper fraction `α ∈ [0, 1]` (`1.0` = full Hann window).
     * Full Hann suppresses direct speaker-to-mic range sidelobes below −59 dB past 0.25 m and
     * removes audible chirp edge clicks on smartphone speakers.
     */
    val tukeyAlpha: Float = 1.0f,
    /** Normalized linear TX amplitude in `[0.10, 0.80]`. */
    val txGain: Float = 0.35f,
    /** Minimum echo range (blanks direct speaker-to-mic mainlobe and immediate chassis ringing). */
    val minRangeMeters: Float = 0.30f,
    /** Maximum echo range processed (must fit well inside the PRI guard window). */
    val maxRangeMeters: Float = 5.50f,
    /** Approximate half speaker-to-mic chassis path offset added to relative echo distance. */
    val directPathOffsetMeters: Float = 0.06f,
    /** Ambient room air temperature (°C) controlling speed of sound `c = 331.3 + 0.606 * T`. */
    val temperatureCelsius: Float = 20f,
    /** Number of uniform range bins exported for the A-scan UI & `SensorFrame.AcousticEchoProfile`. */
    val profileBinCount: Int = 128,
    /** Opt-in stereo dual-mic TDOA azimuth estimate when the device exposes >= 2 microphones. */
    val useDualMicAzimuth: Boolean = false,
    /** Nominal inter-microphone baseline (meters) used for dual-mic TDOA azimuth hints. */
    val dualMicBaselineMeters: Float = 0.12f,
    /** Minimum direct-path peak SNR (dB) required to trust timing lock (detects muted speaker). */
    val minDirectSnrDb: Float = 12f,
    /** Minimum echo peak SNR (dB) above the robust median range-window noise floor. */
    val minEchoSnrDb: Float = 12f,
    /** 1D CA-CFAR threshold multiplier applied over local training-cell mean. */
    val cfarMultiplier: Float = 2.8f,
    /** Maximum number of strongest echo peaks extracted per ping. */
    val maxPeaksPerPing: Int = 6,
) {
    /** Speed of sound in dry indoor air (m/s). */
    val speedOfSoundMps: Float
        get() = AcousticGeometry.speedOfSoundMps(temperatureCelsius)

    /** Effective sweep end clamped safely below Nyquist (`0.46 * sampleRateHz`). */
    val effectiveEndHz: Float
        get() = bandPreset.endHz.coerceAtMost(sampleRateHz * 0.46f)

    /** Effective sweep start guaranteed at least 1.5 kHz below [effectiveEndHz]. */
    val effectiveStartHz: Float
        get() = bandPreset.startHz.coerceAtMost((effectiveEndHz - 1_500f).coerceAtLeast(10_000f))

    val effectiveBandwidthHz: Float
        get() = (effectiveEndHz - effectiveStartHz).coerceAtLeast(1f)

    /** Theoretical Rayleigh range resolution `c / (2B)` in meters. */
    val theoreticalResolutionMeters: Float
        get() = speedOfSoundMps / (2f * effectiveBandwidthHz)
}

/** Single resolved echo return from one pulse-compressed FMCW ping. */
data class AcousticEchoPeak(
    val rangeMeters: Float,
    /** Peak envelope amplitude relative to the direct speaker-to-mic arrival (`0..1`). */
    val relativeAmplitude: Float,
    val snrDb: Float,
    /** Fractional sample lag relative to the synchronized direct-path peak. */
    val relativeLagSamples: Float,
    /** Phase-aligned complex echo phase (radians, referenced to direct-path arrival). */
    val alignedPhaseRad: Float,
    /** Optional horizontal azimuth angle (radians; `+` = device right `+X`) from dual-mic TDOA. */
    val azimuthRad: Float? = null,
)

/**
 * Output of [FmcwPulseCompressor] for one synchronized ping (avoid structural `==` on arrays).
 */
class CompressedEchoFrame(
    val timestampNanos: Long,
    val sampleRateHz: Int,
    val directPeakLagSamples: Float,
    val directPeakAmplitude: Float,
    val directSnrDb: Float,
    val noiseFloor: Float,
    val rangeBinsMeters: FloatArray,
    /** Uniformly resampled magnitude envelope normalized by [noiseFloor] (in dB above floor, `>= 0`). */
    val envelopeSnrDb: FloatArray,
    /** Uniformly resampled linear magnitude envelope normalized to `[0, 1]` peak for visualization. */
    val normalizedEnvelope: FloatArray,
    /** Raw linear magnitudes matching [rangeBinsMeters] (used by [MicroDopplerTracker]). */
    val rawBinMagnitude: FloatArray,
    /** Direct-path phase-aligned complex envelope (real part) at [rangeBinsMeters]. */
    val alignedBinReal: FloatArray,
    /** Direct-path phase-aligned complex envelope (imag part) at [rangeBinsMeters]. */
    val alignedBinImag: FloatArray,
    val peaks: List<AcousticEchoPeak>,
    val usedDualMic: Boolean,
    val processingTimeMs: Float,
)

data class AcousticTelemetry(
    val pingsProcessed: Long = 0L,
    val sampleRateHz: Int = 48_000,
    val actualAudioSourceLabel: String = "UNPROCESSED",
    val dualMicActive: Boolean = false,
    val directSnrDb: Float = 0f,
    val lastProcessingMs: Float = 0f,
    val dopplerVariance: Float = 0f,
    val peakDisturbanceRangeMeters: Float? = null,
    val isMotionAttenuated: Boolean = false,
    val strongestRangeMeters: Float? = null,
    val strongestSnrDb: Float = 0f,
    val disturbanceEventsEmitted: Int = 0,
    val headphonesConnected: Boolean = false,
    val mediaVolumeMuted: Boolean = false,
    val backend: AcousticBackendKind = AcousticBackendKind.ANDROID_AUDIO_DUPLEX,
)

/** Immutable UI/coordinator snapshot exposed by [AcousticSonarCoordinator.state]. */
data class AcousticSonarState(
    val health: SensorHealth = SensorHealth.Idle,
    /** User opt-in emission switch (defaults `false` so sonar stays silent until requested). */
    val isEnabledByUser: Boolean = false,
    /** `true` while audio streams are actively emitting near-ultrasound chirps. */
    val isEmitting: Boolean = false,
    val config: AcousticConfig = AcousticConfig(),
    val telemetry: AcousticTelemetry = AcousticTelemetry(),
    val rangeBinsMeters: List<Float> = emptyList(),
    val envelopeNormalized: List<Float> = emptyList(),
    val disturbanceCurve: List<Float> = emptyList(),
    val latestPeaks: List<AcousticEchoPeak> = emptyList(),
    val markers: List<AcousticEchoMarker> = emptyList(),
    val oboeNativeAvailable: Boolean = false,
    val hasLiveData: Boolean = false,
)

/**
 * Spatial writes emitted by [AcousticSonarCoordinator] and executed exclusively on
 * `@SpatialFusionDispatcher` inside `ScannerViewModel` (keeps `:sensor:acoustic` decoupled from
 * direct `SparseVoxelGrid` mutation).
 */
sealed interface AcousticSpatialWrite {
    data class EchoArcHit(
        val originGrid: Vec3,
        val forwardGrid: Vec3,
        val rightGrid: Vec3,
        val upGrid: Vec3,
        val rangeMeters: Float,
        val snrDb: Float,
        val weight: Float,
        val azimuthRad: Float?,
        val timestampNanos: Long,
    ) : AcousticSpatialWrite

    data class DisturbanceSpike(
        val positionGrid: Vec3,
        val variance: Float,
        val timestampNanos: Long,
    ) : AcousticSpatialWrite
}

/** Pure-JVM geometric helpers shared across sonar integration, tests, and demo previews. */
object AcousticGeometry {

    fun speedOfSoundMps(temperatureCelsius: Float): Float =
        (331.3f + 0.606f * temperatureCelsius.coerceIn(-10f, 50f))

    /**
     * Computes a compact 3D point set lying on the spherical wavefront arc at [rangeMeters] ahead
     * of the device (centered on [azimuthRad] when dual-mic TDOA locked, else forward `-Z`).
     *
     * Returns `(pointGrid, relativeWeight)` pairs so center-of-beam voxels accumulate stronger
     * evidence than edge-of-beam voxels.
     */
    fun echoArcPoints(
        originGrid: Vec3,
        forwardGrid: Vec3,
        rightGrid: Vec3,
        upGrid: Vec3,
        rangeMeters: Float,
        azimuthRad: Float? = null,
    ): List<Pair<Vec3, Float>> {
        val fwd = forwardGrid.normalized()
        val rgt = rightGrid.normalized()
        val up = upGrid.normalized()
        val centerAz = (azimuthRad ?: 0f).coerceIn(-1.15f, 1.15f)
        val halfSpreadDeg = if (azimuthRad != null) 6.5f else 12.0f
        val degToRad = (PI / 180.0).toFloat()

        val azOffsetsDeg = floatArrayOf(-halfSpreadDeg, -halfSpreadDeg * 0.5f, 0f, halfSpreadDeg * 0.5f, halfSpreadDeg)
        val elOffsetsDeg = floatArrayOf(-5.0f, 0f, 5.0f)

        val out = ArrayList<Pair<Vec3, Float>>(7)
        // Horizontal fan along beam center elevation (5 samples)
        for (azDeg in azOffsetsDeg) {
            val az = centerAz + azDeg * degToRad
            val dir = (fwd * cos(az) + rgt * sin(az)).normalized()
            val falloff = if (azDeg == 0f) 1.0f else if (kotlin.math.abs(azDeg) < halfSpreadDeg * 0.8f) 0.72f else 0.45f
            out.add((originGrid + dir * rangeMeters) to falloff)
        }
        // Subtle vertical cross-points above/below center of beam (2 samples)
        val centerDir = (fwd * cos(centerAz) + rgt * sin(centerAz)).normalized()
        for (elDeg in elOffsetsDeg) {
            if (elDeg == 0f) continue
            val el = elDeg * degToRad
            val dir = (centerDir * cos(el) + up * sin(el)).normalized()
            out.add((originGrid + dir * rangeMeters) to 0.55f)
        }
        return out
    }

    /** Generates a single steered 3D point for a marker along `(forward, right)` at [rangeMeters]. */
    fun echoPoint(pose: Pose3D, rangeMeters: Float, azimuthRad: Float? = null): Vec3 {
        val az = (azimuthRad ?: 0f).coerceIn(-1.15f, 1.15f)
        val dir = (pose.forward() * cos(az) + pose.right() * sin(az)).normalized()
        return pose.position + dir * rangeMeters
    }

    /**
     * Produces a realistic synthetic A-scan echo profile matching `SampleRoomGenerator` so users
     * inspecting the Sonar panel in offline Demo Room mode see representative FMCW returns.
     */
    fun syntheticDemoState(config: AcousticConfig = AcousticConfig()): AcousticSonarState {
        val n = config.profileBinCount
        val minR = config.minRangeMeters
        val maxR = config.maxRangeMeters
        val bins = ArrayList<Float>(n)
        val env = ArrayList<Float>(n)
        val dist = ArrayList<Float>(n)

        val peaksSpec = listOf(
            Triple(1.62f, 0.88f, 24.2f), // Right glass panel
            Triple(1.94f, 0.76f, 21.6f), // Right glass panel (far edge)
            Triple(2.18f, 0.62f, 17.8f), // Doorway NLOS disturbance
            Triple(2.74f, 0.70f, 19.4f), // Back wall
            Triple(3.42f, 0.48f, 15.9f), // Bookshelf
        )

        for (i in 0 until n) {
            val r = minR + (maxR - minR) * (i.toFloat() / (n - 1).coerceAtLeast(1))
            bins.add(r)
            var v = 0.055f + 0.025f * sin(i * 1.7f) * cos(i * 0.43f)
            if (v < 0.02f) v = 0.02f
            for ((pr, pa, _) in peaksSpec) {
                val dr = (r - pr) / 0.065f
                v += pa * exp(-0.5 * dr * dr).toFloat()
            }
            env.add(v.coerceIn(0f, 1f))

            val dd = (r - 2.18f) / 0.14f
            val dv = (0.08f + 0.80f * exp(-0.5 * dd * dd).toFloat()).coerceIn(0f, 1f)
            dist.add(dv)
        }

        val peaks = listOf(
            AcousticEchoPeak(1.62f, 0.085f, 24.2f, 453f, 0.4f, -0.078f),
            AcousticEchoPeak(1.94f, 0.068f, 21.6f, 542f, -1.1f, 0.105f),
            AcousticEchoPeak(2.18f, 0.052f, 17.8f, 609f, 2.0f, null),
            AcousticEchoPeak(2.74f, 0.061f, 19.4f, 766f, -0.3f, 0.031f),
            AcousticEchoPeak(3.42f, 0.034f, 15.9f, 956f, 1.4f, -0.143f),
        )

        return AcousticSonarState(
            health = SensorHealth.Active,
            isEnabledByUser = false,
            isEmitting = false,
            config = config,
            telemetry = AcousticTelemetry(
                pingsProcessed = 128L,
                sampleRateHz = 48_000,
                actualAudioSourceLabel = "DEMO_SYNTH",
                dualMicActive = true,
                directSnrDb = 36.4f,
                lastProcessingMs = 0.6f,
                dopplerVariance = 0.88f,
                peakDisturbanceRangeMeters = 2.18f,
                strongestRangeMeters = 1.62f,
                strongestSnrDb = 24.2f,
                disturbanceEventsEmitted = 1,
            ),
            rangeBinsMeters = bins,
            envelopeNormalized = env,
            disturbanceCurve = dist,
            latestPeaks = peaks,
            hasLiveData = false,
        )
    }
}
