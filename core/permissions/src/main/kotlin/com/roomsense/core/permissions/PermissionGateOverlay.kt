package com.roomsense.core.permissions

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

private val SheetSurface = Color(0xFF0F1722)
private val CardSurface = Color(0xFF162131)
private val Hairline = Color(0x3364748B)
private val AccentCyan = Color(0xFF38BDF8)
private val AccentEmerald = Color(0xFF34D399)
private val AccentAmber = Color(0xFFFBBF24)
private val AccentRed = Color(0xFFF87171)
private val MutedText = Color(0xFF94A3B8)

/**
 * Transparent permission setup & privacy overview dialog.
 * Allows granting all sensors at once, granting only the core camera, requesting individual
 * optional groups, opening Android Settings for permanently denied permissions, or continuing
 * straight into the offline 3D Orbit Demo viewer.
 */
@Composable
fun PermissionGateDialog(
    snapshot: PermissionSnapshot,
    onRequestPermissions: (List<String>) -> Unit,
    onOpenSettings: () -> Unit,
    onContinueInDemo: () -> Unit,
    onDismiss: () -> Unit,
) {
    val visibleGroups = snapshot.groups.filter { it.status != GroupGrantStatus.NOT_APPLICABLE }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 24.dp),
            shape = RoundedCornerShape(20.dp),
            color = SheetSurface,
            border = BorderStroke(1.dp, Hairline),
            tonalElevation = 8.dp,
        ) {
            Column(
                modifier = Modifier
                    .padding(20.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    text = "Sensor Permissions",
                    style = MaterialTheme.typography.titleLarge,
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "All scanning runs 100% on-device. Grant optional radios/audio now or enable them later as each modality activates.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MutedText,
                )
                Spacer(modifier = Modifier.height(14.dp))

                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    visibleGroups.forEach { item ->
                        PermissionGroupRow(
                            state = item,
                            onGrant = { onRequestPermissions(item.missingPermissions) },
                            onOpenSettings = onOpenSettings,
                        )
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))
                HorizontalDivider(color = Hairline)
                Spacer(modifier = Modifier.height(14.dp))

                if (!snapshot.allGranted) {
                    val missing = snapshot.allMissingPermissions
                    Button(
                        onClick = { onRequestPermissions(missing) },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = AccentCyan,
                            contentColor = Color(0xFF04131E),
                        ),
                    ) {
                        Text("Grant All Sensors (${missing.size})", fontWeight = FontWeight.SemiBold)
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (!snapshot.hasCamera) {
                        val camMissing = snapshot.missingFor(PermissionGroup.CAMERA)
                        OutlinedButton(
                            onClick = {
                                if (camMissing.isNotEmpty()) onRequestPermissions(camMissing)
                                else onOpenSettings()
                            },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, AccentCyan.copy(alpha = 0.5f)),
                        ) {
                            Text("Camera Only", color = AccentCyan)
                        }
                    }
                    OutlinedButton(
                        onClick = onContinueInDemo,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, Hairline),
                    ) {
                        Text("3D Demo Mode", color = Color.White)
                    }
                }

                Spacer(modifier = Modifier.height(4.dp))
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                ) {
                    Text(if (snapshot.hasCamera) "Done" else "Close", color = MutedText)
                }
            }
        }
    }
}

@Composable
private fun PermissionGroupRow(
    state: PermissionGroupState,
    onGrant: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val (dotColor, badgeText) = when (state.status) {
        GroupGrantStatus.GRANTED -> AccentEmerald to "Granted"
        GroupGrantStatus.NOT_REQUESTED -> AccentAmber to "Required"
        GroupGrantStatus.DENIED_CAN_RETRY -> AccentAmber to "Denied"
        GroupGrantStatus.PERMANENTLY_DENIED -> AccentRed to "Blocked"
        GroupGrantStatus.NOT_APPLICABLE -> MutedText to "N/A"
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = CardSurface,
        border = BorderStroke(1.dp, Hairline),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f),
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(dotColor),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Column {
                        Text(
                            text = state.group.title,
                            style = MaterialTheme.typography.labelLarge,
                            color = Color.White,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = state.group.phaseLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (state.group.isCore) AccentCyan else MutedText,
                        )
                    }
                }
                when (state.status) {
                    GroupGrantStatus.GRANTED -> {
                        Text(
                            text = badgeText,
                            style = MaterialTheme.typography.labelSmall,
                            color = AccentEmerald,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    GroupGrantStatus.PERMANENTLY_DENIED -> {
                        TextButton(onClick = onOpenSettings) {
                            Text("Settings", color = AccentRed, style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    else -> {
                        TextButton(onClick = onGrant) {
                            Text("Allow", color = AccentCyan, style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = state.group.rationale,
                style = MaterialTheme.typography.bodySmall,
                color = MutedText,
            )
        }
    }
}
