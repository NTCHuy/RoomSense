package com.roomsense.sensor.rf

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.roomsense.core.sensors.SensorFrame
import com.roomsense.core.sensors.SensorHealth
import com.roomsense.core.sensors.SensorModality
import com.roomsense.core.sensors.SensorModule
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Continuous low-latency BLE advertisement scanner (`SCAN_MODE_LOW_LATENCY`).
 *
 * Extracts randomized-MAC-resilient identity keys, manufacturer IDs + 4-byte payload signatures,
 * TX power (when advertised), and service UUIDs without storing raw PII. Enforces Android 12+
 * `BLUETOOTH_SCAN` / `BLUETOOTH_CONNECT` runtime checks and drops oldest packets on overflow so
 * UI/render threads are never blocked.
 */
@Singleton
class BleRadarScanner @Inject constructor(
    @ApplicationContext private val context: Context,
) : SensorModule {

    override val modality: SensorModality = SensorModality.BLE_RADAR

    private val _health = MutableStateFlow<SensorHealth>(SensorHealth.Idle)
    override val health: StateFlow<SensorHealth> = _health.asStateFlow()

    private val _frames = MutableSharedFlow<SensorFrame.BleAdvertisement>(
        replay = 0,
        extraBufferCapacity = 128,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val frames: SharedFlow<SensorFrame.BleAdvertisement> = _frames.asSharedFlow()

    private var isScanning = false
    private val lock = Any()

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            emitResult(result)
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            for (r in results) emitResult(r)
        }

        override fun onScanFailed(errorCode: Int) {
            synchronized(lock) { isScanning = false }
            val msg = when (errorCode) {
                SCAN_FAILED_ALREADY_STARTED -> "BLE scan already active"
                SCAN_FAILED_APPLICATION_REGISTRATION_FAILED -> "BLE registration failed"
                SCAN_FAILED_FEATURE_UNSUPPORTED -> "BLE hardware scan unsupported"
                SCAN_FAILED_INTERNAL_ERROR -> "BLE stack internal error"
                else -> "BLE scan failed (code $errorCode)"
            }
            _health.value = SensorHealth.Error(msg)
        }
    }

    @SuppressLint("MissingPermission")
    override fun start() {
        synchronized(lock) {
            if (isScanning) return
            if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) {
                _health.value = SensorHealth.Unavailable
                return
            }
            if (!hasScanPermissions()) {
                _health.value = SensorHealth.Idle
                return
            }
            val manager = context.getSystemService(BluetoothManager::class.java)
            val adapter = manager?.adapter
            if (adapter == null || !adapter.isEnabled) {
                _health.value = SensorHealth.Degraded("Bluetooth off")
                return
            }
            val scanner = adapter.bluetoothLeScanner
            if (scanner == null) {
                _health.value = SensorHealth.Degraded("Scanner unavailable")
                return
            }

            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
                .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
                .setNumOfMatches(ScanSettings.MATCH_NUM_MAX_ADVERTISEMENT)
                .setReportDelay(0L)
                .build()

            runCatching {
                scanner.startScan(null, settings, scanCallback)
                isScanning = true
                _health.value = SensorHealth.Active
            }.onFailure { err ->
                isScanning = false
                _health.value = SensorHealth.Error(err.message ?: "Unable to start BLE scan")
            }
        }
    }

    @SuppressLint("MissingPermission")
    override fun stop() {
        synchronized(lock) {
            if (!isScanning) return
            isScanning = false
            runCatching {
                if (hasScanPermissions()) {
                    val manager = context.getSystemService(BluetoothManager::class.java)
                    manager?.adapter?.bluetoothLeScanner?.stopScan(scanCallback)
                }
            }
            if (_health.value is SensorHealth.Active) {
                _health.value = SensorHealth.Idle
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun emitResult(result: ScanResult) {
        val address = result.device?.address ?: return
        val record = result.scanRecord

        val mfgArray = record?.manufacturerSpecificData
        var mfgId: Int? = null
        var mfgSigHex: String? = null
        if (mfgArray != null && mfgArray.size() > 0) {
            mfgId = mfgArray.keyAt(0)
            val payload = mfgArray.valueAt(0)
            if (payload != null && payload.size >= 2) {
                val len = payload.size.coerceAtMost(4)
                val sb = StringBuilder(len * 2)
                for (i in 0 until len) {
                    sb.append("%02x".format(payload[i].toInt() and 0xFF))
                }
                mfgSigHex = sb.toString()
            }
        }

        val serviceUuids = record?.serviceUuids?.map { it.uuid.toString() } ?: emptyList()

        // Prefer advertised ScanRecord name (no BLUETOOTH_CONNECT needed); fall back to cached device name.
        val nameFromRecord = record?.deviceName
        val deviceName = when {
            !nameFromRecord.isNullOrBlank() -> nameFromRecord
            hasConnectPermission() -> runCatching { result.device?.name }.getOrNull()
            else -> null
        }

        val txPower = when {
            result.txPower != ScanResult.TX_POWER_NOT_PRESENT -> result.txPower
            record != null && record.txPowerLevel != Int.MIN_VALUE -> record.txPowerLevel
            else -> null
        }

        val stableKey = BleDeviceIdentity.stableDeviceKey(
            address = address,
            deviceName = deviceName,
            manufacturerId = mfgId,
            manufacturerSignatureHex = mfgSigHex,
            serviceUuids = serviceUuids,
        )

        _frames.tryEmit(
            SensorFrame.BleAdvertisement(
                timestampNanos = result.timestampNanos,
                deviceKey = stableKey,
                address = address,
                rssiDbm = result.rssi,
                txPowerDbm = txPower,
                manufacturerId = mfgId,
                serviceUuids = serviceUuids,
                deviceName = deviceName,
            ),
        )
    }

    private fun hasScanPermissions(): Boolean {
        val fine = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val scan = ContextCompat.checkSelfPermission(
                context, Manifest.permission.BLUETOOTH_SCAN,
            ) == PackageManager.PERMISSION_GRANTED
            return scan && fine
        }
        return fine
    }

    private fun hasConnectPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return ContextCompat.checkSelfPermission(
            context, Manifest.permission.BLUETOOTH_CONNECT,
        ) == PackageManager.PERMISSION_GRANTED
    }
}
