package com.roomsense.sensor.rf

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.uwb.UwbManager
import com.roomsense.core.common.ApplicationScope
import com.roomsense.core.common.RfFusionDispatcher
import com.roomsense.core.sensors.SensorHealth
import com.roomsense.core.sensors.SensorModality
import com.roomsense.core.sensors.SensorModule
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

data class UwbStatusInfo(
    val isHardwareSupported: Boolean = false,
    val isDistanceSupported: Boolean = false,
    val isAzimuthSupported: Boolean = false,
    val isElevationSupported: Boolean = false,
    val localAddressHex: String? = null,
    val statusDetail: String = "No UWB radio (optional)",
)

/**
 * Optional passive Ultra-Wideband (UWB) fallback gated by API 31+, `FEATURE_UWB`, and
 * `UWB_RANGING`.
 *
 * Per FiRa / AndroidX Core UWB design, active UWB ranging requires out-of-band session exchange
 * (peer address, complex channel, and session key) with a paired responder. To preserve RoomSense's
 * zero-external-hardware baseline, this module probes local UWB capabilities safely and holds a
 * clean standby state until an external peer joins in a future paired-session flow.
 */
@Singleton
class UwbPassiveFallback @Inject constructor(
    @ApplicationContext private val context: Context,
    @param:ApplicationScope private val appScope: CoroutineScope,
    @param:RfFusionDispatcher private val rfDispatcher: CoroutineDispatcher,
) : SensorModule {

    override val modality: SensorModality = SensorModality.UWB

    private val _health = MutableStateFlow<SensorHealth>(SensorHealth.Idle)
    override val health: StateFlow<SensorHealth> = _health.asStateFlow()

    private val _status = MutableStateFlow(UwbStatusInfo())
    val status: StateFlow<UwbStatusInfo> = _status.asStateFlow()

    private var probeJob: Job? = null
    private var hasProbed = false

    override fun start() {
        val supported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_UWB)
        if (!supported) {
            _health.value = SensorHealth.Unavailable
            _status.value = UwbStatusInfo(isHardwareSupported = false, statusDetail = "No UWB chip (optional)")
            return
        }
        if (!hasPermission()) {
            _health.value = SensorHealth.Idle
            _status.value = UwbStatusInfo(isHardwareSupported = true, statusDetail = "Grant UWB permission to probe")
            return
        }
        if (hasProbed || probeJob?.isActive == true) return

        _health.value = SensorHealth.Starting
        probeJob = appScope.launch(rfDispatcher) {
            try {
                val manager = UwbManager.createInstance(context)
                val scope = manager.controleeSessionScope()
                val caps = scope.rangingCapabilities
                val addrBytes = scope.localAddress.address
                val addrHex = addrBytes.joinToString(":") { "%02X".format(it.toInt() and 0xFF) }
                val capsSummary = buildList {
                    if (caps.isDistanceSupported) add("dist")
                    if (caps.isAzimuthalAngleSupported) add("az")
                    if (caps.isElevationAngleSupported) add("el")
                }.joinToString("/").ifEmpty { "basic" }

                hasProbed = true
                _health.value = SensorHealth.Idle
                _status.value = UwbStatusInfo(
                    isHardwareSupported = true,
                    isDistanceSupported = caps.isDistanceSupported,
                    isAzimuthSupported = caps.isAzimuthalAngleSupported,
                    isElevationSupported = caps.isElevationAngleSupported,
                    localAddressHex = addrHex,
                    statusDetail = "Standby ($capsSummary · awaiting paired peer)",
                )
            } catch (t: Throwable) {
                hasProbed = true
                _health.value = SensorHealth.Degraded("UWB backend unavailable")
                _status.value = UwbStatusInfo(
                    isHardwareSupported = true,
                    statusDetail = t.message?.take(60) ?: "UWB backend unavailable on this ROM",
                )
            }
        }
    }

    override fun stop() {
        probeJob?.cancel()
        probeJob = null
        if (_health.value is SensorHealth.Starting) {
            _health.value = SensorHealth.Idle
        }
    }

    private fun hasPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        return ContextCompat.checkSelfPermission(
            context, Manifest.permission.UWB_RANGING,
        ) == PackageManager.PERMISSION_GRANTED
    }
}
