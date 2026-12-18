package com.roomsense.sensor.rf

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.ScanResult
import android.net.wifi.WifiManager
import android.net.wifi.rtt.RangingRequest
import android.net.wifi.rtt.RangingResult
import android.net.wifi.rtt.RangingResultCallback
import android.net.wifi.rtt.WifiRttManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.roomsense.core.common.ApplicationScope
import com.roomsense.core.common.MonotonicClock
import com.roomsense.core.common.RfFusionDispatcher
import com.roomsense.core.sensors.SensorFrame
import com.roomsense.core.sensors.SensorHealth
import com.roomsense.core.sensors.SensorModality
import com.roomsense.core.sensors.SensorModule
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Collects Wi-Fi RSSI scan batches (respecting Android 9+ 4-scans-per-2-minutes foreground
 * throttling while also reading OS-cached scans every 6 s) and triggers IEEE 802.11mc Wi-Fi RTT
 * FTM ranging when `FEATURE_WIFI_RTT` is supported and responder APs are visible.
 */
@Singleton
class WifiRfScanner @Inject constructor(
    @ApplicationContext private val context: Context,
    private val clock: MonotonicClock,
    @param:ApplicationScope private val appScope: CoroutineScope,
    @param:RfFusionDispatcher private val rfDispatcher: CoroutineDispatcher,
) : SensorModule {

    override val modality: SensorModality = SensorModality.WIFI_RSSI

    private val _health = MutableStateFlow<SensorHealth>(SensorHealth.Idle)
    override val health: StateFlow<SensorHealth> = _health.asStateFlow()

    private val _rttHealth = MutableStateFlow<SensorHealth>(SensorHealth.Idle)
    val rttHealth: StateFlow<SensorHealth> = _rttHealth.asStateFlow()

    private val _rssiBatches = MutableSharedFlow<Pair<SensorFrame.WifiRssiBatch, Map<String, WifiApMetadata>>>(
        replay = 0,
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val rssiBatches: SharedFlow<Pair<SensorFrame.WifiRssiBatch, Map<String, WifiApMetadata>>> =
        _rssiBatches.asSharedFlow()

    private val _rttRanges = MutableSharedFlow<SensorFrame.WifiRttRange>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val rttRanges: SharedFlow<SensorFrame.WifiRttRange> = _rttRanges.asSharedFlow()

    private var isStarted = false
    private var receiverRegistered = false
    private var pollJob: Job? = null
    private var rttJob: Job? = null
    private var lastActiveScanNanos = 0L
    @Volatile
    private var cachedRttResponders: List<ScanResult> = emptyList()
    private val lock = Any()

    private val scanReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action == WifiManager.SCAN_RESULTS_AVAILABLE_ACTION) {
                appScope.launch(rfDispatcher) { readCachedScanResults() }
            }
        }
    }

    override fun start() {
        synchronized(lock) {
            if (isStarted) return
            val pm = context.packageManager
            if (!pm.hasSystemFeature(PackageManager.FEATURE_WIFI)) {
                _health.value = SensorHealth.Unavailable
                _rttHealth.value = SensorHealth.Unavailable
                return
            }
            if (!hasWifiPermissions()) {
                _health.value = SensorHealth.Idle
                _rttHealth.value = SensorHealth.Idle
                return
            }
            val wifiManager = context.applicationContext.getSystemService(WifiManager::class.java)
            if (wifiManager == null) {
                _health.value = SensorHealth.Unavailable
                return
            }
            if (!wifiManager.isWifiEnabled) {
                _health.value = SensorHealth.Degraded("Wi-Fi off")
            } else {
                _health.value = SensorHealth.Active
            }

            isStarted = true
            runCatching {
                ContextCompat.registerReceiver(
                    context,
                    scanReceiver,
                    IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION),
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
                receiverRegistered = true
            }

            pollJob = appScope.launch(rfDispatcher) {
                readCachedScanResults()
                while (isActive) {
                    val now = clock.elapsedNanos()
                    if (now - lastActiveScanNanos >= ACTIVE_SCAN_INTERVAL_NANOS) {
                        lastActiveScanNanos = now
                        requestActiveScan(wifiManager)
                    }
                    delay(CACHE_POLL_INTERVAL_MS)
                    readCachedScanResults()
                }
            }

            if (pm.hasSystemFeature(PackageManager.FEATURE_WIFI_RTT)) {
                startRttLoop()
            } else {
                _rttHealth.value = SensorHealth.Unavailable
            }
        }
    }

    override fun stop() {
        synchronized(lock) {
            if (!isStarted) return
            isStarted = false
            pollJob?.cancel()
            pollJob = null
            rttJob?.cancel()
            rttJob = null
            if (receiverRegistered) {
                runCatching { context.unregisterReceiver(scanReceiver) }
                receiverRegistered = false
            }
            if (_health.value is SensorHealth.Active) _health.value = SensorHealth.Idle
            if (_rttHealth.value is SensorHealth.Active || _rttHealth.value is SensorHealth.Starting) {
                _rttHealth.value = SensorHealth.Idle
            }
        }
    }

    /** Triggers an immediate Wi-Fi scan + cached results read (safe to call from UI). */
    fun triggerScanNow() {
        appScope.launch(rfDispatcher) {
            if (!hasWifiPermissions()) {
                _health.value = SensorHealth.Idle
                return@launch
            }
            val wifiManager = context.applicationContext.getSystemService(WifiManager::class.java)
            if (wifiManager == null) {
                _health.value = SensorHealth.Unavailable
                return@launch
            }
            if (!wifiManager.isWifiEnabled) {
                _health.value = SensorHealth.Degraded("Wi-Fi off")
                return@launch
            }
            lastActiveScanNanos = clock.elapsedNanos()
            requestActiveScan(wifiManager)
            readCachedScanResults()
        }
    }

    @Suppress("DEPRECATION")
    private fun requestActiveScan(wifiManager: WifiManager) {
        if (!wifiManager.isWifiEnabled) {
            _health.value = SensorHealth.Degraded("Wi-Fi off")
            return
        }
        runCatching { wifiManager.startScan() }
    }

    @SuppressLint("MissingPermission")
    private fun readCachedScanResults() {
        if (!hasWifiPermissions()) return
        val wifiManager = context.applicationContext.getSystemService(WifiManager::class.java) ?: return
        if (!wifiManager.isWifiEnabled) {
            _health.value = SensorHealth.Degraded("Wi-Fi off")
            return
        }
        val results = runCatching { wifiManager.scanResults }.getOrNull() ?: return
        _health.value = SensorHealth.Active

        val now = clock.elapsedNanos()
        val readings = ArrayList<Pair<String, Int>>(results.size)
        val meta = HashMap<String, WifiApMetadata>(results.size)
        val responders = ArrayList<ScanResult>()

        for (sr in results) {
            val bssid = sr.BSSID?.lowercase() ?: continue
            if (bssid == "00:00:00:00:00:00") continue
            readings.add(bssid to sr.level)
            val isRtt = sr.is80211mcResponder
            meta[bssid] = WifiApMetadata(
                bssid = bssid,
                ssid = extractSsid(sr),
                frequencyMhz = sr.frequency,
                isRttResponder = isRtt,
            )
            if (isRtt) responders.add(sr)
        }

        cachedRttResponders = responders.sortedByDescending { it.level }.take(RangingRequest.getMaxPeers())
        if (readings.isNotEmpty()) {
            _rssiBatches.tryEmit(SensorFrame.WifiRssiBatch(now, readings) to meta)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startRttLoop() {
        val rttManager = context.getSystemService(WifiRttManager::class.java)
        if (rttManager == null) {
            _rttHealth.value = SensorHealth.Unavailable
            return
        }
        val executor = rfDispatcher.asExecutor()
        rttJob = appScope.launch(rfDispatcher) {
            while (isActive) {
                if (!hasWifiPermissions()) {
                    _rttHealth.value = SensorHealth.Idle
                    delay(RTT_POLL_INTERVAL_MS)
                    continue
                }
                if (!rttManager.isAvailable) {
                    _rttHealth.value = SensorHealth.Degraded("RTT unavailable")
                    delay(RTT_POLL_INTERVAL_MS)
                    continue
                }
                val peers = cachedRttResponders
                if (peers.isEmpty()) {
                    _rttHealth.value = SensorHealth.Idle
                    delay(RTT_POLL_INTERVAL_MS)
                    continue
                }
                runCatching {
                    val req = RangingRequest.Builder().addAccessPoints(peers).build()
                    rttManager.startRanging(
                        req,
                        executor,
                        object : RangingResultCallback() {
                            override fun onRangingFailure(code: Int) {
                                _rttHealth.value = SensorHealth.Degraded("RTT busy ($code)")
                            }

                            override fun onRangingResults(results: List<RangingResult>) {
                                val ts = clock.elapsedNanos()
                                var anySuccess = false
                                for (res in results) {
                                    if (res.status == RangingResult.STATUS_SUCCESS) {
                                        val bssid = res.macAddress?.toString()?.lowercase() ?: continue
                                        anySuccess = true
                                        _rttRanges.tryEmit(
                                            SensorFrame.WifiRttRange(
                                                timestampNanos = ts,
                                                bssid = bssid,
                                                distanceMeters = res.distanceMm * 0.001f,
                                                distanceStdDevMeters = res.distanceStdDevMm * 0.001f,
                                                rssiDbm = res.rssi,
                                            ),
                                        )
                                    }
                                }
                                if (anySuccess) _rttHealth.value = SensorHealth.Active
                            }
                        },
                    )
                }.onFailure { err ->
                    _rttHealth.value = SensorHealth.Degraded(err.message ?: "RTT error")
                }
                delay(RTT_POLL_INTERVAL_MS)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun extractSsid(sr: ScanResult): String {
        val raw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            sr.wifiSsid?.toString()
        } else {
            sr.SSID
        }
        return raw?.trim()?.removePrefix("\"")?.removeSuffix("\"").orEmpty()
    }

    private fun hasWifiPermissions(): Boolean {
        val fine = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val nearby = ContextCompat.checkSelfPermission(
                context, Manifest.permission.NEARBY_WIFI_DEVICES,
            ) == PackageManager.PERMISSION_GRANTED
            return fine && nearby
        }
        return fine
    }

    companion object {
        // Android 9+ allows at most 4 foreground startScan() calls per 2 minutes (~1 per 31 s).
        private const val ACTIVE_SCAN_INTERVAL_NANOS = 31_000_000_000L
        private const val CACHE_POLL_INTERVAL_MS = 6_000L
        private const val RTT_POLL_INTERVAL_MS = 2_500L
    }
}
