package com.roomsense.feature.scanner

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import com.roomsense.core.sensors.SensorHealth
import com.roomsense.core.spatial.RfNodeKind
import com.roomsense.core.spatial.RfNodeModel
import com.roomsense.core.spatial.RoomMapSnapshot
import com.roomsense.sensor.rf.RfFusionState
import com.roomsense.sensor.rf.WifiApSummary
import java.util.Locale

private val RfBg = Color(0xFF0F1722)
private val RfCard = Color(0xFF152030)
private val RfBorder = Color(0x3864748B)
private val RfCyan = Color(0xFF38BDF8)
private val RfViolet = Color(0xFFA78BFA)
private val RfEmerald = Color(0xFF34D399)
private val RfRose = Color(0xFFFB7185)
private val RfAmber = Color(0xFFFBBF24)
private val RfMuted = Color(0xFF94A3B8)

/**
 * Phase 3 RF, Wi-Fi RSSI/RTT, Geomagnetic, IMU-PDR, and UWB Inspector dialog.
 */
@Composable
internal fun RfInspectorDialog(
    snapshot: RoomMapSnapshot,
    rfState: RfFusionState,
    initialTab: Int = 0,
    hasBlePermission: Boolean = true,
    hasWifiPermission: Boolean = true,
    onRequestBlePermission: () -> Unit = {},
    onRequestWifiPermission: () -> Unit = {},
    onTriggerWifiScan: () -> Unit = {},
    onSelectWifiBssid: (String?) -> Unit,
    onResetRf: () -> Unit,
    onDismiss: () -> Unit,
) {
    var selectedTab by remember(initialTab) { mutableIntStateOf(initialTab) }
    val nodes = snapshot.rfNodes
    val alignment = snapshot.originAlignment
    val env = rfState.environment
    val isDemo = snapshot.isDemoRoomLoaded

    val aps: List<WifiApSummary> = remember(rfState.availableAps, isDemo, snapshot.wifiHeatmapCells) {
        if (isDemo && rfState.availableAps.isEmpty()) {
            listOf(
                WifiApSummary(
                    bssid = "24:5a:4c:10:8f:01",
                    ssid = "Studio-5G (Demo)",
                    frequencyMhz = 5180,
                    lastRssiDbm = -44,
                    isRttResponder = true,
                    cellCount = snapshot.wifiHeatmapCells.size,
                    rttSampleCount = 19,
                    lastRttMeters = 2.04f,
                ),
            )
        } else {
            rfState.availableAps
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 24.dp),
            shape = RoundedCornerShape(20.dp),
            color = RfBg,
            border = BorderStroke(1.dp, RfBorder),
        ) {
            Column(modifier = Modifier.padding(18.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (isDemo) "RF & Inertial Inspector (Demo)" else "RF & Inertial Inspector",
                        style = MaterialTheme.typography.titleMedium,
                        color = Color.White,
                        fontWeight = FontWeight.SemiBold,
                    )
                    TextButton(onClick = onDismiss) {
                        Text("Close", color = RfCyan)
                    }
                }

                // 3-tab selector
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = RfCard,
                    border = BorderStroke(1.dp, RfBorder),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(modifier = Modifier.padding(3.dp)) {
                        RfTab("BLE/RTT (${nodes.size})", selectedTab == 0, { selectedTab = 0 }, Modifier.weight(1f))
                        RfTab("Wi-Fi (${aps.size})", selectedTab == 1, { selectedTab = 1 }, Modifier.weight(1f))
                        RfTab("Mag / IMU", selectedTab == 2, { selectedTab = 2 }, Modifier.weight(1f))
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 390.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    when (selectedTab) {
                        0 -> {
                            if (!isDemo && !hasBlePermission) {
                                RfActionBanner(
                                    status = "Bluetooth & Location permission required",
                                    accent = RfAmber,
                                    actionLabel = "Grant",
                                    onAction = onRequestBlePermission,
                                )
                            } else if (!isDemo && rfState.bleHealth is SensorHealth.Degraded) {
                                val bleDegraded = rfState.bleHealth as SensorHealth.Degraded
                                RfActionBanner(
                                    status = "BLE: ${bleDegraded.reason}",
                                    accent = RfAmber,
                                    actionLabel = null,
                                    onAction = {},
                                )
                            }
                            if (nodes.isEmpty()) {
                                val hint = when {
                                    !isDemo && !hasBlePermission -> "Tap Grant above to start BLE radar."
                                    rfState.bleDetectedCount > 0 -> "${rfState.bleDetectedCount} BLE signals heard — sampling RSSI…"
                                    else -> "Listening for nearby BLE devices…"
                                }
                                Text(hint, color = RfMuted, fontSize = 12.sp)
                            } else {
                                nodes.forEach { node ->
                                    val roomPos = alignment.toRoomPoint(node.estimatedPosition)
                                    RfNodeCard(node = node, roomPos = roomPos)
                                }
                            }
                        }

                        1 -> {
                            if (!isDemo && !hasWifiPermission) {
                                RfActionBanner(
                                    status = "Location & Nearby Wi-Fi permission required",
                                    accent = RfAmber,
                                    actionLabel = "Grant",
                                    onAction = onRequestWifiPermission,
                                )
                            } else if (!isDemo && rfState.wifiHealth is SensorHealth.Degraded) {
                                val wifiDegraded = rfState.wifiHealth as SensorHealth.Degraded
                                RfActionBanner(
                                    status = "Wi-Fi: ${wifiDegraded.reason}",
                                    accent = RfAmber,
                                    actionLabel = "Retry",
                                    onAction = onTriggerWifiScan,
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "ACCESS POINTS",
                                    color = RfMuted,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                                if (!isDemo && hasWifiPermission) {
                                    TextButton(onClick = onTriggerWifiScan) {
                                        Text("Scan Now", color = RfCyan, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                                    }
                                }
                            }
                            val selected = snapshot.selectedWifiBssid
                            ApFilterRow(
                                title = "All APs (strongest per cell)",
                                subtitle = "${snapshot.wifiHeatmapCells.size} cells · ${snapshot.wifiHeatmapCells.count { it.isShadowAnomaly }} shadow anomalies",
                                badge = null,
                                selected = selected == null,
                                onClick = { onSelectWifiBssid(null) },
                            )
                            aps.forEach { ap ->
                                val band = when {
                                    ap.frequencyMhz >= 5925 -> "6 GHz"
                                    ap.frequencyMhz >= 4900 -> "5 GHz"
                                    ap.frequencyMhz > 0 -> "2.4 GHz"
                                    else -> ""
                                }
                                val rttNote = ap.lastRttMeters?.let {
                                    String.format(Locale.US, " · RTT %.2fm", it)
                                } ?: ""
                                ApFilterRow(
                                    title = "${ap.ssid}  (${ap.lastRssiDbm} dBm)",
                                    subtitle = "${ap.bssid.uppercase()} · $band · ${ap.cellCount} cells$rttNote",
                                    badge = if (ap.isRttResponder) "802.11mc" else null,
                                    selected = selected == ap.bssid,
                                    onClick = { onSelectWifiBssid(if (selected == ap.bssid) null else ap.bssid) },
                                )
                            }
                            if (aps.isEmpty()) {
                                Text(
                                    text = if (!isDemo && !hasWifiPermission) {
                                        "Tap Grant above to scan nearby Wi-Fi networks."
                                    } else {
                                        "No Wi-Fi access points yet — tap Scan Now."
                                    },
                                    color = RfMuted,
                                    fontSize = 12.sp,
                                )
                            }
                        }

                        else -> {
                            val anomCount = snapshot.magneticSamples.count { it.isAnomaly }
                            TelemetryRow(
                                label = "Geomagnetic Field",
                                value = if (env.magneticMagnitudeUt > 0f) {
                                    String.format(
                                        Locale.US,
                                        "%.1f µT  (%+.1f, %+.1f, %+.1f)",
                                        env.magneticMagnitudeUt,
                                        env.magneticWorldUt.x,
                                        env.magneticWorldUt.y,
                                        env.magneticWorldUt.z,
                                    )
                                } else {
                                    "${snapshot.magneticSamples.size} vectors ($anomCount anomalies)"
                                },
                                accent = if (anomCount > 0) RfRose else RfCyan,
                            )
                            TelemetryRow(
                                label = "Mapped Mag Cells",
                                value = "${snapshot.magneticSamples.size} samples · $anomCount anomalous",
                                accent = RfCyan,
                            )
                            TelemetryRow(
                                label = "IMU + Barometer PDR",
                                value = if (env.pdrActive) {
                                    "ACTIVE fallback · ${env.pdrStepCount} steps"
                                } else {
                                    "Standby (SLAM locked) · ${env.pdrStepCount} steps"
                                },
                                accent = if (env.pdrActive) RfAmber else RfEmerald,
                            )
                            TelemetryRow(
                                label = "Barometric Pressure",
                                value = env.pressureHpa?.let { String.format(Locale.US, "%.2f hPa", it) } ?: "Unavailable",
                                accent = RfCyan,
                            )
                            TelemetryRow(
                                label = "Ambient Light",
                                value = env.illuminanceLux?.let { String.format(Locale.US, "%.0f lux", it) } ?: "Unavailable",
                                accent = RfAmber,
                            )
                            TelemetryRow(
                                label = "BLE Multipath Rejects",
                                value = "${env.bleOutliersRejected} fades dropped (< mean − 2σ)",
                                accent = RfEmerald,
                            )
                            TelemetryRow(
                                label = "Wi-Fi RTT Drift Clamps",
                                value = "${env.rttDriftCorrectionsApplied} corrections · ${env.wifiShadowAnomalies} shadow alerts",
                                accent = RfViolet,
                            )
                            TelemetryRow(
                                label = "UWB Passive Fallback",
                                value = env.uwbStatus.localAddressHex?.let {
                                    "${env.uwbStatus.statusDetail} · $it"
                                } ?: env.uwbStatus.statusDetail,
                                accent = if (env.uwbStatus.isHardwareSupported) RfEmerald else RfMuted,
                            )
                        }
                    }
                }

                if (!isDemo && (nodes.isNotEmpty() || snapshot.wifiHeatmapCells.isNotEmpty() || snapshot.magneticSamples.isNotEmpty())) {
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = onResetRf) {
                            Text("Reset RF History", color = RfRose, fontSize = 12.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RfTab(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(9.dp))
            .background(if (selected) RfCyan.copy(alpha = 0.22f) else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (selected) RfCyan else RfMuted,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

@Composable
private fun RfNodeCard(
    node: RfNodeModel,
    roomPos: com.roomsense.core.spatial.Vec3,
) {
    val accent = when {
        node.kind == RfNodeKind.WIFI_RTT -> RfViolet
        node.kind == RfNodeKind.UWB -> RfEmerald
        node.isPersonalDeviceHint -> RfRose
        else -> RfCyan
    }
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = RfCard,
        border = BorderStroke(1.dp, accent.copy(alpha = if (node.isConverged) 0.55f else 0.25f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(11.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(accent),
                    )
                    Text(
                        text = node.label,
                        color = Color.White,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Text(
                    text = "${node.filteredRssiDbm.toInt()} dBm · ±${String.format(Locale.US, "%.2f", node.uncertaintyRadiusMeters)}m",
                    color = accent,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            val tags = buildList {
                add(node.kind.shortLabel)
                add(if (node.isConverged) "LOCKED" else "ESTIMATING")
                node.manufacturerLabel?.let { add(it) }
                if (node.isPersonalDeviceHint) add("Personal")
                node.txPowerDbm?.let { add("TX ${it}dBm") }
            }.joinToString(" · ")
            Text(text = tags, color = RfMuted, fontSize = 10.5.sp)
            Text(
                text = String.format(
                    Locale.US,
                    "Pos (%+.2f, %+.2f, %+.2f)m · %d pts · ap %.1fm",
                    roomPos.x,
                    roomPos.y,
                    roomPos.z,
                    node.sampleCount,
                    node.apertureMeters,
                ),
                color = Color(0xFFCBD5E1),
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
            )
        }
    }
}

@Composable
private fun ApFilterRow(
    title: String,
    subtitle: String,
    badge: String?,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(11.dp),
        color = if (selected) RfCyan.copy(alpha = 0.16f) else RfCard,
        border = BorderStroke(1.dp, if (selected) RfCyan else RfBorder),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 9.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                Text(subtitle, color = RfMuted, fontFamily = FontFamily.Monospace, fontSize = 10.sp)
            }
            if (badge != null) {
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = RfViolet.copy(alpha = 0.22f),
                    border = BorderStroke(1.dp, RfViolet.copy(alpha = 0.6f)),
                ) {
                    Text(
                        text = badge,
                        color = RfViolet,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun TelemetryRow(label: String, value: String, accent: Color) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = RfCard,
        border = BorderStroke(1.dp, RfBorder),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 11.dp, vertical = 8.dp)) {
            Text(label, color = RfMuted, fontSize = 10.5.sp)
            Text(value, color = accent, fontFamily = FontFamily.Monospace, fontSize = 11.sp, fontWeight = FontWeight.Medium)
        }
    }
}

@Composable
private fun RfActionBanner(
    status: String,
    accent: Color,
    actionLabel: String?,
    onAction: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(11.dp),
        color = accent.copy(alpha = 0.12f),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.5f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = status,
                color = Color.White,
                fontSize = 11.5.sp,
                modifier = Modifier.weight(1f),
            )
            if (actionLabel != null) {
                Button(
                    onClick = onAction,
                    colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Color(0xFF081018)),
                    shape = RoundedCornerShape(8.dp),
                ) {
                    Text(actionLabel, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}
