package com.roomsense.core.sensors

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.media.AudioManager
import android.os.Build
import com.google.ar.core.ArCoreApk
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Probes all required and optional smartphone hardware features at startup without blocking
 * the main thread, enabling graceful degradation and live sensor-pill diagnostics in the HUD.
 */
@Singleton
class HardwareCapabilityChecker @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val _capabilities = MutableStateFlow(probeStaticHardware())
    val capabilities: StateFlow<DeviceCapabilities> = _capabilities.asStateFlow()

    init {
        refreshArCoreAvailability()
    }

    fun refreshArCoreAvailability() {
        runCatching {
            ArCoreApk.getInstance().checkAvailabilityAsync(context) { availability ->
                val mapped = when (availability) {
                    ArCoreApk.Availability.SUPPORTED_INSTALLED ->
                        ArCoreInstallState.SUPPORTED_INSTALLED
                    ArCoreApk.Availability.SUPPORTED_APK_TOO_OLD,
                    ArCoreApk.Availability.SUPPORTED_NOT_INSTALLED ->
                        ArCoreInstallState.SUPPORTED_NEEDS_INSTALL_OR_UPDATE
                    ArCoreApk.Availability.UNSUPPORTED_DEVICE_NOT_CAPABLE ->
                        ArCoreInstallState.UNSUPPORTED_DEVICE
                    ArCoreApk.Availability.UNKNOWN_CHECKING ->
                        ArCoreInstallState.CHECKING
                    else -> ArCoreInstallState.UNKNOWN_ERROR
                }
                _capabilities.update { it.copy(arCoreInstallState = mapped) }
            }
        }.onFailure {
            _capabilities.update { it.copy(arCoreInstallState = ArCoreInstallState.UNSUPPORTED_DEVICE) }
        }
    }

    /** Called once an ARCore `Session` is constructed to report Depth / Raw Depth API support. */
    fun updateDepthSupport(rawDepthSupported: Boolean, automaticDepthSupported: Boolean) {
        _capabilities.update {
            it.copy(
                supportsRawDepth = rawDepthSupported,
                supportsAutomaticDepth = automaticDepthSupported,
            )
        }
    }

    private fun probeStaticHardware(): DeviceCapabilities {
        val pm = context.packageManager
        val sensorManager = context.getSystemService(SensorManager::class.java)
        val audioManager = context.getSystemService(AudioManager::class.java)

        val micCount = runCatching { audioManager?.microphones?.size ?: 0 }.getOrDefault(0)
        val unprocessed = runCatching {
            audioManager?.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
        }.getOrDefault(false)
        val sampleRate = runCatching {
            audioManager?.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull()
        }.getOrNull() ?: 48_000

        val hasUwb = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            pm.hasSystemFeature(PackageManager.FEATURE_UWB)
        val hasRotationVector = sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) != null ||
            sensorManager?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) != null

        return DeviceCapabilities(
            hasCamera = pm.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY),
            hasArCoreFeature = pm.hasSystemFeature(PackageManager.FEATURE_CAMERA_AR),
            arCoreInstallState = ArCoreInstallState.CHECKING,
            hasBluetoothLe = pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE),
            hasWifi = pm.hasSystemFeature(PackageManager.FEATURE_WIFI),
            hasWifiRtt = pm.hasSystemFeature(PackageManager.FEATURE_WIFI_RTT),
            hasUwb = hasUwb,
            hasMicrophone = pm.hasSystemFeature(PackageManager.FEATURE_MICROPHONE),
            microphoneCount = micCount,
            supportsUnprocessedAudio = unprocessed,
            nativeAudioSampleRateHz = sampleRate,
            hasAccelerometer = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null,
            hasGyroscope = sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null,
            hasRotationVector = hasRotationVector,
            hasMagnetometer = sensorManager?.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD) != null,
            hasBarometer = sensorManager?.getDefaultSensor(Sensor.TYPE_PRESSURE) != null,
            hasLightSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_LIGHT) != null,
        )
    }
}
