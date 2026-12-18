package com.roomsense.core.sensors

import com.roomsense.core.spatial.DetectedPlane
import com.roomsense.core.spatial.HumanPresenceModel
import com.roomsense.core.spatial.Pose3D
import com.roomsense.core.spatial.Vec3
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow

enum class SensorModality(
    val shortLabel: String,
    val displayName: String,
    val implementedInPhase: Int,
) {
    ARCORE_SLAM("SLAM", "ARCore Visual-Inertial SLAM", 1),
    RAW_DEPTH("Depth", "Visual Depth / Parallax MVS", 2),
    BLE_RADAR("BLE", "BLE Low-Latency Radar", 3),
    WIFI_RSSI("Wi-Fi", "Wi-Fi RSSI Heatmap", 3),
    WIFI_RTT("RTT", "Wi-Fi RTT (802.11mc FTM)", 3),
    MAGNETOMETER("Mag", "3-Axis Magnetometer", 3),
    IMU_BAROMETER("IMU", "IMU + Barometer PDR", 3),
    UWB("UWB", "Ultra-Wideband (Passive)", 3),
    ACOUSTIC_SONAR("Sonar", "FMCW Acoustic Sonar (17–22 kHz)", 4),
    HUMAN_VISION("Pose", "MediaPipe 3D Human Masking", 5),
}

enum class ArCoreInstallState {
    CHECKING,
    SUPPORTED_INSTALLED,
    SUPPORTED_NEEDS_INSTALL_OR_UPDATE,
    UNSUPPORTED_DEVICE,
    UNKNOWN_ERROR,
}

enum class SensorAvailability {
    AVAILABLE,
    UNSUPPORTED_HARDWARE,
    MISSING_PERMISSION,
    ARCORE_UPDATE_REQUIRED,
    PENDING_PHASE,
    REPLAY_MODE,
}

sealed interface SensorHealth {
    data object Idle : SensorHealth
    data object Starting : SensorHealth
    data object Active : SensorHealth
    data class Degraded(val reason: String) : SensorHealth
    data class Error(val message: String) : SensorHealth
    data object Unavailable : SensorHealth
}

data class SensorPillState(
    val modality: SensorModality,
    val availability: SensorAvailability,
    val health: SensorHealth,
    val detail: String,
)

/**
 * Snapshot of physical hardware & platform capabilities probed at startup for graceful degradation.
 */
data class DeviceCapabilities(
    val hasCamera: Boolean = false,
    val hasArCoreFeature: Boolean = false,
    val arCoreInstallState: ArCoreInstallState = ArCoreInstallState.CHECKING,
    /** Populated once an ARCore `Session` is instantiated (`null` until probed). */
    val supportsRawDepth: Boolean? = null,
    val supportsAutomaticDepth: Boolean? = null,
    val hasBluetoothLe: Boolean = false,
    val hasWifi: Boolean = false,
    val hasWifiRtt: Boolean = false,
    val hasUwb: Boolean = false,
    val hasMicrophone: Boolean = false,
    val microphoneCount: Int = 0,
    val supportsUnprocessedAudio: Boolean = false,
    val nativeAudioSampleRateHz: Int = 48_000,
    val hasAccelerometer: Boolean = false,
    val hasGyroscope: Boolean = false,
    val hasRotationVector: Boolean = false,
    val hasMagnetometer: Boolean = false,
    val hasBarometer: Boolean = false,
    val hasLightSensor: Boolean = false,
) {
    val hasDualMicrophones: Boolean get() = microphoneCount >= 2
    val isArReady: Boolean get() =
        hasCamera && arCoreInstallState == ArCoreInstallState.SUPPORTED_INSTALLED
    val supportsSensorFusionFallback: Boolean get() =
        hasCamera && (hasRotationVector || (hasAccelerometer && hasGyroscope))
}

/**
 * Common lifecycle contract implemented by every sensor module added in Phases 2–5.
 */
interface SensorModule {
    val modality: SensorModality
    val health: StateFlow<SensorHealth>
    fun start()
    fun stop()
}

/**
 * Unified timestamped sensor packet envelope consumed by the fusion pipeline and persisted by
 * the offline Sensor Recording & Replay subsystem (Phase 6 codec).
 */
sealed interface SensorFrame {
    val timestampNanos: Long

    data class VisualPose(
        override val timestampNanos: Long,
        val arCorePose: Pose3D,
    ) : SensorFrame

    data class PlaneBatch(
        override val timestampNanos: Long,
        val planes: List<DetectedPlane>,
    ) : SensorFrame

    data class RawDepth(
        override val timestampNanos: Long,
        val arCorePose: Pose3D,
        val width: Int,
        val height: Int,
        val fx: Float,
        val fy: Float,
        val cx: Float,
        val cy: Float,
        val depthMillimeters: ShortArray,
        val confidence: ByteArray,
        val sourceMode: DepthSourceMode = DepthSourceMode.RAW_DEPTH,
    ) : SensorFrame

    data class Imu(
        override val timestampNanos: Long,
        val accelMps2: Vec3,
        val gyroRadPerSec: Vec3,
        val magneticMicroTesla: Vec3?,
    ) : SensorFrame

    data class Environment(
        override val timestampNanos: Long,
        val pressureHpa: Float?,
        val illuminanceLux: Float?,
    ) : SensorFrame

    data class BleAdvertisement(
        override val timestampNanos: Long,
        val deviceKey: String,
        val address: String,
        val rssiDbm: Int,
        val txPowerDbm: Int?,
        val manufacturerId: Int?,
        val serviceUuids: List<String>,
        val deviceName: String?,
    ) : SensorFrame

    data class WifiRssiBatch(
        override val timestampNanos: Long,
        val readings: List<Pair<String, Int>>, // BSSID -> RSSI dBm
    ) : SensorFrame

    data class WifiRttRange(
        override val timestampNanos: Long,
        val bssid: String,
        val distanceMeters: Float,
        val distanceStdDevMeters: Float,
        val rssiDbm: Int,
    ) : SensorFrame

    data class UwbRange(
        override val timestampNanos: Long,
        val peerAddressHex: String,
        val distanceMeters: Float,
        val azimuthDegrees: Float? = null,
        val elevationDegrees: Float? = null,
    ) : SensorFrame

    data class AcousticEchoProfile(
        override val timestampNanos: Long,
        val sampleRateHz: Int,
        val rangeBinsMeters: FloatArray,
        val correlationEnvelope: FloatArray,
        val dopplerVariance: Float,
    ) : SensorFrame

    data class HumanDetections(
        override val timestampNanos: Long,
        val detections: List<HumanPresenceModel>,
    ) : SensorFrame
}

enum class DepthSourceMode(val shortLabel: String) {
    RAW_DEPTH("Raw Depth"),
    AUTOMATIC_DEPTH("Auto Depth"),
    MONOCULAR_PARALLAX("Parallax MVS"),
}

/**
 * Per-frame person-pixel mask contract populated by MediaPipe in Phase 5 so human pixels are
 * excluded from static voxel reconstruction before integration.
 */
fun interface PersonMask {
    /** Returns `true` if normalized image coordinate `(u, v)` in `[0, 1]` belongs to a person. */
    fun isHumanPixel(uNormalized: Float, vNormalized: Float): Boolean
}

enum class ReplayModeState {
    LIVE,
    DEMO_SYNTHETIC,
    RECORDING,
    REPLAYING,
}

interface SensorRecorder {
    fun startSession(sessionName: String): Result<Unit>
    fun record(frame: SensorFrame)
    fun stopSession(): Result<String>
}

interface SensorReplayer {
    fun openSession(sessionPath: String): Flow<SensorFrame>
    fun stop()
}

class NoOpSensorRecorder : SensorRecorder {
    override fun startSession(sessionName: String): Result<Unit> = Result.success(Unit)
    override fun record(frame: SensorFrame) = Unit
    override fun stopSession(): Result<String> = Result.success("")
}

class NoOpSensorReplayer : SensorReplayer {
    override fun openSession(sessionPath: String): Flow<SensorFrame> = emptyFlow()
    override fun stop() = Unit
}
