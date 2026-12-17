package com.roomsense.feature.scanner

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import com.roomsense.core.sensors.DeviceCapabilities
import com.roomsense.core.sensors.SensorAvailability
import com.roomsense.core.sensors.SensorHealth
import com.roomsense.core.sensors.SensorPillState
import com.roomsense.core.spatial.ChangeLogEvent

@Composable
internal fun SensorDiagnosticsDialog(
    pills: List<SensorPillState>,
    capabilities: DeviceCapabilities,
    changeLog: List<ChangeLogEvent>,
    onOpenRfInspector: () -> Unit,
    onOpenAcousticInspector: () -> Unit,
    onOpenHumanInspector: () -> Unit,
    onManagePermissions: () -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 24.dp),
            shape = RoundedCornerShape(20.dp),
            color = Color(0xFF0F1722),
            border = BorderStroke(1.dp, Color(0x3864748B)),
        ) {
            Column(
                modifier = Modifier
                    .padding(20.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Sensors",
                        style = MaterialTheme.typography.titleMedium,
                        color = Color.White,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        modifier = Modifier.weight(1f),
                    )
                    val compactPad = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                    Row {
                        TextButton(onClick = onOpenRfInspector, contentPadding = compactPad) {
                            Text("RF", color = Color(0xFFA78BFA), fontSize = 11.sp)
                        }
                        TextButton(onClick = onOpenAcousticInspector, contentPadding = compactPad) {
                            Text("Sonar", color = Color(0xFF2DD4BF), fontSize = 11.sp)
                        }
                        TextButton(onClick = onOpenHumanInspector, contentPadding = compactPad) {
                            Text("Pose", color = Color(0xFF7DD3FC), fontSize = 11.sp)
                        }
                        TextButton(onClick = onManagePermissions, contentPadding = compactPad) {
                            Text("Perms", color = Color(0xFF38BDF8), fontSize = 11.sp)
                        }
                    }
                }
                Text(
                    text = "Mics: ${capabilities.microphoneCount} (${capabilities.nativeAudioSampleRateHz} Hz) · " +
                        "Unprocessed: ${if (capabilities.supportsUnprocessedAudio) "Yes" else "No"} · " +
                        "Dual-Mic: ${if (capabilities.hasDualMicrophones) "Yes" else "No"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF94A3B8),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.5.sp,
                )

                Spacer(modifier = Modifier.height(12.dp))
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    pills.forEach { pill ->
                        val (dot, tag) = when {
                            pill.availability == SensorAvailability.REPLAY_MODE -> Color(0xFF38BDF8) to "REPLAY"
                            pill.availability == SensorAvailability.UNSUPPORTED_HARDWARE -> Color(0xFF475569) to "NONE"
                            pill.availability == SensorAvailability.MISSING_PERMISSION -> Color(0xFFFBBF24) to "PERM"
                            pill.availability == SensorAvailability.ARCORE_UPDATE_REQUIRED -> Color(0xFFFBBF24) to "UPDATE"
                            pill.health is SensorHealth.Active -> Color(0xFF34D399) to "ACTIVE"
                            pill.health is SensorHealth.Starting -> Color(0xFF38BDF8) to "INIT"
                            pill.health is SensorHealth.Degraded -> Color(0xFFFBBF24) to "WARN"
                            pill.health is SensorHealth.Error -> Color(0xFFF87171) to "ERROR"
                            pill.availability == SensorAvailability.PENDING_PHASE ->
                                Color(0xFF64748B) to "P${pill.modality.implementedInPhase}"
                            else -> Color(0xFF64748B) to "IDLE"
                        }
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = Color(0xFF162131),
                            border = BorderStroke(1.dp, Color(0x2864748B)),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(dot),
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = pill.modality.displayName,
                                        color = Color.White,
                                        fontSize = 12.5.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    Text(
                                        text = pill.detail,
                                        color = Color(0xFF94A3B8),
                                        fontSize = 11.sp,
                                    )
                                }
                                Text(
                                    text = tag,
                                    color = dot,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                        }
                    }
                }

                if (changeLog.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(14.dp))
                    HorizontalDivider(color = Color(0x3364748B))
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = "Recent Change Log",
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    changeLog.take(6).forEach { event ->
                        Text(
                            text = "• ${event.summary}",
                            color = Color(0xFFCBD5E1),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            modifier = Modifier.padding(vertical = 2.dp),
                        )
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.align(Alignment.End),
                ) {
                    Text("Close", color = Color(0xFF94A3B8))
                }
            }
        }
    }
}
