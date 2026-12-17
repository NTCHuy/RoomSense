package com.roomsense.feature.scanner

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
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
import com.roomsense.core.spatial.ChangeCluster
import com.roomsense.core.spatial.ChangeLogEvent
import com.roomsense.core.spatial.RoomMapSnapshot
import com.roomsense.core.spatial.VoxelDiffStatus
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val DlgBg = Color(0xFF0F1722)
private val DlgCard = Color(0xFF152030)
private val DlgBorder = Color(0x3864748B)
private val DlgCyan = Color(0xFF38BDF8)
private val DlgEmerald = Color(0xFF34D399)
private val DlgCoral = Color(0xFFF87171)
private val DlgAmber = Color(0xFFFBBF24)
private val DlgMuted = Color(0xFF94A3B8)

/**
 * Inspects clustered Dynamic Delta changes (volumes in liters, ROOM_WORLD centroids, confidence,
 * moved-object hints) alongside the deduplicated timestamped change log.
 */
@Composable
internal fun ChangeLogDialog(
    snapshot: RoomMapSnapshot,
    onCaptureBaseline: () -> Unit,
    onClearBaseline: () -> Unit,
    onSimulateChange: () -> Unit,
    onDismiss: () -> Unit,
) {
    var activeFilter by remember { mutableStateOf<VoxelDiffStatus?>(null) }

    val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }
    val baselineText = snapshot.baselineCapturedEpochMillis?.let {
        "Baseline locked at ${timeFmt.format(Date(it))} · ${snapshot.stats.baselineVoxels} voxels"
    } ?: "No baseline snapshot locked yet"

    val filteredClusters = remember(snapshot.changeClusters, activeFilter) {
        if (activeFilter == null) snapshot.changeClusters
        else snapshot.changeClusters.filter { it.status == activeFilter }
    }
    val filteredLog = remember(snapshot.changeLog, activeFilter) {
        if (activeFilter == null) snapshot.changeLog
        else snapshot.changeLog.filter { it.status == activeFilter }
    }

    val addedCount = snapshot.changeClusters.count { it.status == VoxelDiffStatus.ADDED }
    val removedCount = snapshot.changeClusters.count { it.status == VoxelDiffStatus.REMOVED }
    val disturbedCount = snapshot.changeClusters.count { it.status == VoxelDiffStatus.DISTURBED }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 24.dp),
            shape = RoundedCornerShape(20.dp),
            color = DlgBg,
            border = BorderStroke(1.dp, DlgBorder),
        ) {
            Column(modifier = Modifier.padding(18.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Change Detection Log",
                        style = MaterialTheme.typography.titleMedium,
                        color = Color.White,
                        fontWeight = FontWeight.SemiBold,
                    )
                    TextButton(onClick = onDismiss) {
                        Text("Close", color = DlgCyan)
                    }
                }

                Text(
                    text = baselineText,
                    color = DlgMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                )

                Spacer(modifier = Modifier.height(10.dp))

                // Summary counter chips acting as filter toggles
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    FilterChipPill(
                        label = "All (${snapshot.changeClusters.size})",
                        accent = DlgCyan,
                        selected = activeFilter == null,
                        onClick = { activeFilter = null },
                    )
                    FilterChipPill(
                        label = "Added ($addedCount)",
                        accent = DlgEmerald,
                        selected = activeFilter == VoxelDiffStatus.ADDED,
                        onClick = {
                            activeFilter = if (activeFilter == VoxelDiffStatus.ADDED) null else VoxelDiffStatus.ADDED
                        },
                    )
                    FilterChipPill(
                        label = "Removed ($removedCount)",
                        accent = DlgCoral,
                        selected = activeFilter == VoxelDiffStatus.REMOVED,
                        onClick = {
                            activeFilter = if (activeFilter == VoxelDiffStatus.REMOVED) null else VoxelDiffStatus.REMOVED
                        },
                    )
                    FilterChipPill(
                        label = "Disturbed ($disturbedCount)",
                        accent = DlgAmber,
                        selected = activeFilter == VoxelDiffStatus.DISTURBED,
                        onClick = {
                            activeFilter = if (activeFilter == VoxelDiffStatus.DISTURBED) null else VoxelDiffStatus.DISTURBED
                        },
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 380.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "ACTIVE CLUSTERS",
                        color = DlgMuted,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    if (filteredClusters.isEmpty()) {
                        Text(
                            text = if (snapshot.hasBaseline) "No matching changes detected." else "Tap Snapshot Baseline to start tracking changes.",
                            color = DlgMuted,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(vertical = 4.dp),
                        )
                    } else {
                        filteredClusters.forEach { cluster ->
                            ClusterCard(cluster = cluster)
                        }
                    }

                    Spacer(modifier = Modifier.height(6.dp))
                    HorizontalDivider(color = DlgBorder)
                    Spacer(modifier = Modifier.height(6.dp))

                    Text(
                        text = "EVENT TIMELINE (${filteredLog.size})",
                        color = DlgMuted,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    if (filteredLog.isEmpty()) {
                        Text(
                            text = "No change events recorded yet.",
                            color = DlgMuted,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(vertical = 4.dp),
                        )
                    } else {
                        filteredLog.forEach { event ->
                            EventRow(event = event, timeFmt = timeFmt)
                        }
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = onCaptureBaseline,
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = DlgCyan,
                            contentColor = Color(0xFF04131E),
                        ),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            text = if (snapshot.hasBaseline) "Re-Snapshot" else "Snapshot",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    if (snapshot.isDemoRoomLoaded) {
                        OutlinedButton(
                            onClick = onSimulateChange,
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, DlgEmerald.copy(alpha = 0.6f)),
                        ) {
                            Text("Simulate Δ", color = DlgEmerald, fontSize = 12.sp)
                        }
                    }
                    if (snapshot.hasBaseline) {
                        OutlinedButton(
                            onClick = onClearBaseline,
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, DlgCoral.copy(alpha = 0.55f)),
                        ) {
                            Text("Clear", color = DlgCoral, fontSize = 12.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FilterChipPill(
    label: String,
    accent: Color,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = if (selected) accent.copy(alpha = 0.22f) else DlgCard,
        border = BorderStroke(1.dp, if (selected) accent else DlgBorder),
        modifier = Modifier.clickable(onClick = onClick),
    ) {
        Text(
            text = label,
            color = if (selected) accent else Color(0xFFCBD5E1),
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
        )
    }
}

@Composable
private fun ClusterCard(cluster: ChangeCluster) {
    val accent = statusColor(cluster.status)
    val c = cluster.centroidRoom
    val coords = String.format(Locale.US, "(%+.2f, %+.2f, %+.2f) m", c.x, c.y, c.z)
    val vol = String.format(Locale.US, "%.1f L", cluster.volumeLiters)
    val confPct = (cluster.confidence * 100f).toInt().coerceIn(0, 100)

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = DlgCard,
        border = BorderStroke(1.dp, accent.copy(alpha = 0.45f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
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
                        text = "${cluster.status.label} #${cluster.id}",
                        color = Color.White,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Text(
                    text = "${cluster.voxelCount} vox · $vol · $confPct%",
                    color = accent,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Text(
                text = "Room coords: $coords",
                color = DlgMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.5.sp,
            )
            cluster.movedHint?.let { hint ->
                Text(
                    text = hint,
                    color = DlgCyan,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
    }
}

@Composable
private fun EventRow(event: ChangeLogEvent, timeFmt: SimpleDateFormat) {
    val accent = statusColor(event.status)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = timeFmt.format(Date(event.timestampEpochMillis)),
            color = DlgMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.5.sp,
        )
        Box(
            modifier = Modifier
                .padding(top = 5.dp)
                .size(6.dp)
                .clip(CircleShape)
                .background(accent),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = event.summary,
                color = Color(0xFFE2E8F0),
                fontSize = 11.5.sp,
            )
            if (event.voxelCount > 0 && event.volumeLiters > 0f) {
                Text(
                    text = String.format(
                        Locale.US,
                        "%d vox · %.1f L · (%+.1f, %+.1f, %+.1f) m",
                        event.voxelCount,
                        event.volumeLiters,
                        event.centroid.x,
                        event.centroid.y,
                        event.centroid.z,
                    ),
                    color = DlgMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                )
            }
        }
    }
}

private fun statusColor(status: VoxelDiffStatus): Color = when (status) {
    VoxelDiffStatus.ADDED -> DlgEmerald
    VoxelDiffStatus.REMOVED -> DlgCoral
    VoxelDiffStatus.DISTURBED -> DlgAmber
}
