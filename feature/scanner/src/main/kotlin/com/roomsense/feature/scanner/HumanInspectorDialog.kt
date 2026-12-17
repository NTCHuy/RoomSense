package com.roomsense.feature.scanner

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.roomsense.core.spatial.HumanPresenceKind
import com.roomsense.core.spatial.HumanPresenceModel
import com.roomsense.core.spatial.RoomMapSnapshot
import com.roomsense.sensor.visionhuman.HumanAvatarStyle
import com.roomsense.sensor.visionhuman.HumanVisionConfig
import com.roomsense.sensor.visionhuman.HumanVisionState
import com.roomsense.sensor.visionhuman.ModelAssetStatus
import com.roomsense.sensor.visionhuman.NormalizedJoint
import com.roomsense.sensor.visionhuman.PoseLandmarkIndex
import com.roomsense.sensor.visionhuman.PoseModelVariant
import com.roomsense.sensor.visionhuman.VisionDelegatePreference
import java.util.Locale

private val HvBg = Color(0xFF0F1722)
private val HvCard = Color(0xFF152030)
private val HvBorder = Color(0x3864748B)
private val HvSky = Color(0xFF7DD3FC)
private val HvCyan = Color(0xFF38BDF8)
private val HvAmber = Color(0xFFFBBF24)
private val HvEmerald = Color(0xFF34D399)
private val HvCoral = Color(0xFFF87171)
private val HvMuted = Color(0xFF94A3B8)
private val HvSlate = Color(0xFF64748B)

/**
 * Phase 5 Human Vision & NLOS Presence Inspector dialog.
 *
 * Displays only anonymized 2D/3D stick-figure geometry (never raw camera pixels), MediaPipe `.task`
 * offline bundle status + Rescan button, avatar style switcher (`Rigged 33-pt` vs `glTF Mannequin`),
 * model variant / delegate / mask dilation controls, NLOS fusion toggle, and active track readout.
 */
@Composable
internal fun HumanInspectorDialog(
    snapshot: RoomMapSnapshot,
    liveState: HumanVisionState,
    hasCameraPermission: Boolean,
    onToggleEnabled: () -> Unit,
    onUpdateConfig: ((HumanVisionConfig) -> HumanVisionConfig) -> Unit,
    onRecheckModels: () -> Unit,
    onResetTracks: () -> Unit,
    onDismiss: () -> Unit,
) {
    val cfg = liveState.config
    val tel = liveState.telemetry
    val isDemo = snapshot.isDemoRoomLoaded && !liveState.hasLiveData
    val previewPoses = remember(isDemo, liveState.previewPoses) {
        when {
            liveState.previewPoses.isNotEmpty() -> liveState.previewPoses
            isDemo -> listOf(PoseLandmarkIndex.demoPreviewPose())
            else -> emptyList()
        }
    }
    val humans = snapshot.humans
    val losCount = humans.count { it.kind == HumanPresenceKind.LINE_OF_SIGHT_POSE }
    val nlosCount = humans.count { it.kind == HumanPresenceKind.INFERRED_NLOS_SILHOUETTE }
    val alignment = snapshot.originAlignment

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 22.dp),
            shape = RoundedCornerShape(20.dp),
            color = HvBg,
            border = BorderStroke(1.dp, HvBorder),
        ) {
            Column(
                modifier = Modifier
                    .padding(18.dp)
                    .heightIn(max = 680.dp),
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(HvSky.copy(alpha = 0.16f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = RoomSenseIcons.PersonPose,
                                contentDescription = "Human presence",
                                tint = HvSky,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        Column {
                            Text(
                                text = "Human Pose & NLOS",
                                style = MaterialTheme.typography.titleMedium,
                                color = Color.White,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = "MediaPipe 33-pt · ${cfg.modelVariant.shortLabel} · ${tel.activeDelegateLabel}",
                                color = HvMuted,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                            )
                        }
                    }

                    val pillAccent = when {
                        !hasCameraPermission && !isDemo -> HvAmber
                        cfg.enabled -> HvEmerald
                        else -> HvSlate
                    }
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = pillAccent.copy(alpha = if (cfg.enabled) 0.22f else 0.14f),
                        border = BorderStroke(1.dp, pillAccent.copy(alpha = 0.65f)),
                        modifier = Modifier.clickable(onClick = onToggleEnabled),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Box(modifier = Modifier.size(7.dp).clip(CircleShape).background(pillAccent))
                            Text(
                                text = if (cfg.enabled) "Active" else "Off",
                                color = pillAccent,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    // Model asset status + Rescan card
                    val (statusColor, statusTitle) = when (tel.modelStatus) {
                        ModelAssetStatus.LOADED_FROM_ASSETS -> HvEmerald to "Model Loaded (APK assets)"
                        ModelAssetStatus.LOADED_FROM_STORAGE -> HvEmerald to "Model Loaded (Side-loaded)"
                        ModelAssetStatus.MISSING_MODEL -> HvAmber to "Offline .task Model Missing"
                        ModelAssetStatus.LOAD_ERROR -> HvCoral to "Model Load Error"
                        ModelAssetStatus.UNCHECKED -> HvCyan to "Checking Model Bundle…"
                    }
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = statusColor.copy(alpha = 0.10f),
                        border = BorderStroke(1.dp, statusColor.copy(alpha = 0.42f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 11.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = statusTitle,
                                    color = statusColor,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = if (tel.modelStatus == ModelAssetStatus.MISSING_MODEL) {
                                        "Place ${tel.modelFileName} in app/src/main/assets/ or adb push to ${tel.storageHintPath} (NLOS RF/Sonar inference still works)."
                                    } else {
                                        tel.detailMessage
                                    },
                                    color = Color(0xFFCBD5E1),
                                    fontSize = 10.sp,
                                    lineHeight = 13.5.sp,
                                )
                            }
                            TextButton(onClick = onRecheckModels) {
                                Text("Rescan", color = HvCyan, fontSize = 11.sp)
                            }
                        }
                    }

                    // Anonymized 2D stick-figure preview Canvas (zero camera pixels)
                    PosePreviewCanvasCard(
                        poses = previewPoses,
                        isDemo = isDemo,
                    )

                    // 4 telemetry tiles
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        HvTile(
                            label = "INFERENCE",
                            value = if (tel.lastInferenceMs > 0f) {
                                String.format(Locale.US, "%.0f ms", tel.lastInferenceMs)
                            } else if (isDemo) "28 ms" else "—",
                            sub = "${tel.framesProcessed} fr · ${tel.framesDropped} drop",
                            accent = HvCyan,
                            modifier = Modifier.weight(1f),
                        )
                        HvTile(
                            label = "TRACKED",
                            value = "$losCount / $nlosCount",
                            sub = "LOS / NLOS",
                            accent = if (losCount + nlosCount > 0) HvSky else HvMuted,
                            modifier = Modifier.weight(1f),
                        )
                        val maskedTotal = snapshot.stats.maskedDepthPixelsTotal
                        val maskedText = if (maskedTotal >= 1_000L) {
                            String.format(Locale.US, "%.1fk", maskedTotal / 1_000f)
                        } else {
                            maskedTotal.toString()
                        }
                        HvTile(
                            label = "MASKED PX",
                            value = maskedText,
                            sub = if (tel.maskedPixelCoveragePct > 0f) {
                                String.format(Locale.US, "%.0f%% frame", tel.maskedPixelCoveragePct)
                            } else "excluded",
                            accent = HvEmerald,
                            modifier = Modifier.weight(1f),
                        )
                        HvTile(
                            label = "MASK SRC",
                            value = when {
                                isDemo -> "Demo"
                                tel.usedSegmentationMask -> "Seg"
                                tel.framesProcessed > 0L -> "Skel"
                                else -> "—"
                            },
                            sub = "dilate ${cfg.maskDilationRadius}px",
                            accent = HvAmber,
                            modifier = Modifier.weight(1f),
                        )
                    }

                    // Controls card
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = HvCard,
                        border = BorderStroke(1.dp, HvBorder),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(9.dp),
                        ) {
                            // Avatar Style
                            OptionRow(label = "Avatar Style") {
                                HumanAvatarStyle.entries.forEach { style ->
                                    SelectChip(
                                        label = style.shortLabel,
                                        selected = cfg.avatarStyle == style,
                                        accent = HvSky,
                                        onClick = { onUpdateConfig { it.copy(avatarStyle = style) } },
                                    )
                                }
                            }

                            // Model Variant
                            OptionRow(label = "Model Bundle") {
                                PoseModelVariant.entries.forEach { variant ->
                                    SelectChip(
                                        label = variant.shortLabel,
                                        selected = cfg.modelVariant == variant,
                                        accent = HvCyan,
                                        onClick = { onUpdateConfig { it.copy(modelVariant = variant) } },
                                    )
                                }
                            }
                            Text(
                                text = cfg.modelVariant.description,
                                color = HvMuted,
                                fontSize = 10.sp,
                            )

                            // Delegate
                            OptionRow(label = "Delegate") {
                                VisionDelegatePreference.entries.forEach { del ->
                                    SelectChip(
                                        label = del.shortLabel,
                                        selected = cfg.delegate == del,
                                        accent = HvEmerald,
                                        onClick = { onUpdateConfig { it.copy(delegate = del) } },
                                    )
                                }
                            }

                            // Mask Dilation Radius
                            OptionRow(label = "Mask Dilation") {
                                listOf(0, 1, 2).forEach { r ->
                                    SelectChip(
                                        label = "${r}px",
                                        selected = cfg.maskDilationRadius == r,
                                        accent = HvAmber,
                                        onClick = { onUpdateConfig { it.copy(maskDilationRadius = r) } },
                                    )
                                }
                            }

                            HorizontalDivider(color = HvBorder)

                            ToggleRow(
                                title = "Segmentation Mask",
                                subtitle = "Use pixel mask for depth exclusion (falls back to capsule skeleton)",
                                checked = cfg.enableSegmentationMask,
                                onCheckedChange = { c -> onUpdateConfig { it.copy(enableSegmentationMask = c) } },
                            )

                            ToggleRow(
                                title = "NLOS Presence Fusion",
                                subtitle = "Infer translucent silhouettes from BLE motion, Wi-Fi shadow & acoustic Δ",
                                checked = cfg.enableNlosInference,
                                onCheckedChange = { c -> onUpdateConfig { it.copy(enableNlosInference = c) } },
                            )
                        }
                    }

                    // Active tracked humans list
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = HvCard,
                        border = BorderStroke(1.dp, HvBorder),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = "TRACKED HUMANS (${humans.size})",
                                color = HvMuted,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                            )
                            if (humans.isEmpty()) {
                                Text(
                                    text = "No active human tracks. Point the camera toward a person in Live AR or open the 3D Demo Room to preview seated LOS and NLOS silhouettes.",
                                    color = HvMuted,
                                    fontSize = 11.sp,
                                    lineHeight = 15.sp,
                                )
                            } else {
                                humans.forEach { h ->
                                    val roomPos = alignment.toRoomPoint(h.rootPose.position)
                                    HumanTrackRow(human = h, roomPos = roomPos)
                                }
                            }
                        }
                    }

                    Text(
                        text = "Privacy: 100% on-device. Raw YUV frames are discarded immediately after MediaPipe inference; only anonymized 33-point coordinates, coarse posture labels, and generic featureless avatars are stored.",
                        color = HvSlate,
                        fontSize = 10.sp,
                        lineHeight = 13.5.sp,
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    TextButton(onClick = onResetTracks) {
                        Text("Clear Tracks", color = HvCoral)
                    }
                    TextButton(onClick = onDismiss) {
                        Text("Close", color = HvCyan)
                    }
                }
            }
        }
    }
}

@Composable
private fun PosePreviewCanvasCard(
    poses: List<List<NormalizedJoint>>,
    isDemo: Boolean,
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = Color(0xFF0A121C),
        border = BorderStroke(1.dp, HvBorder),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (isDemo) "ANONYMIZED POSE PREVIEW (DEMO)" else "ANONYMIZED POSE PREVIEW",
                    color = HvMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 9.5.sp,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = "NO CAMERA PIXELS",
                    color = HvEmerald,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 9.sp,
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(142.dp),
                contentAlignment = Alignment.Center,
            ) {
                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(142.dp),
                ) {
                    val w = size.width
                    val h = size.height
                    // Subtle square viewport grid centered inside the wide card
                    val boxH = h * 0.92f
                    val boxW = (boxH * 0.85f).coerceAtMost(w * 0.92f)
                    val ox = (w - boxW) * 0.5f
                    val oy = (h - boxH) * 0.5f
                    for (i in 0..4) {
                        val fx = ox + boxW * (i / 4f)
                        val fy = oy + boxH * (i / 4f)
                        drawLine(Color(0x22475569), Offset(fx, oy), Offset(fx, oy + boxH), 1f)
                        drawLine(Color(0x22475569), Offset(ox, fy), Offset(ox + boxW, fy), 1f)
                    }

                    val palette = listOf(HvSky, HvEmerald, HvAmber)
                    poses.forEachIndexed { pIdx, pose ->
                        if (pose.size < PoseLandmarkIndex.COUNT) return@forEachIndexed
                        val col = palette[pIdx % palette.size]
                        for ((aIdx, bIdx) in PoseLandmarkIndex.SKELETON_EDGES) {
                            val a = pose[aIdx]
                            val b = pose[bIdx]
                            if (a.visibility < 0.25f || b.visibility < 0.25f) continue
                            drawLine(
                                color = col.copy(alpha = 0.88f),
                                start = Offset(ox + a.x * boxW, oy + a.y * boxH),
                                end = Offset(ox + b.x * boxW, oy + b.y * boxH),
                                strokeWidth = 3.6f,
                                cap = StrokeCap.Round,
                            )
                        }
                        val nose = pose[PoseLandmarkIndex.NOSE]
                        if (nose.visibility > 0.25f) {
                            drawCircle(
                                color = col.copy(alpha = 0.30f),
                                radius = boxH * 0.085f,
                                center = Offset(ox + nose.x * boxW, oy + nose.y * boxH),
                            )
                        }
                        for (idx in intArrayOf(
                            PoseLandmarkIndex.LEFT_SHOULDER, PoseLandmarkIndex.RIGHT_SHOULDER,
                            PoseLandmarkIndex.LEFT_ELBOW, PoseLandmarkIndex.RIGHT_ELBOW,
                            PoseLandmarkIndex.LEFT_WRIST, PoseLandmarkIndex.RIGHT_WRIST,
                            PoseLandmarkIndex.LEFT_HIP, PoseLandmarkIndex.RIGHT_HIP,
                            PoseLandmarkIndex.LEFT_KNEE, PoseLandmarkIndex.RIGHT_KNEE,
                            PoseLandmarkIndex.LEFT_ANKLE, PoseLandmarkIndex.RIGHT_ANKLE,
                        )) {
                            val j = pose[idx]
                            if (j.visibility < 0.25f) continue
                            drawCircle(
                                color = Color.White,
                                radius = 3.5f,
                                center = Offset(ox + j.x * boxW, oy + j.y * boxH),
                            )
                        }
                    }
                }
                if (poses.isEmpty()) {
                    Text(
                        text = "Waiting for pose detection…",
                        color = HvSlate,
                        fontSize = 11.sp,
                    )
                }
            }
        }
    }
}

@Composable
private fun OptionRow(label: String, content: @Composable () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, color = Color(0xFFE2E8F0), fontSize = 11.5.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { content() }
    }
}

@Composable
private fun SelectChip(label: String, selected: Boolean, accent: Color, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (selected) accent.copy(alpha = 0.22f) else Color(0x440F172A),
        border = BorderStroke(1.dp, if (selected) accent else HvBorder),
        modifier = Modifier.clickable(onClick = onClick),
    ) {
        Text(
            text = label,
            color = if (selected) accent else HvMuted,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun ToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
            Text(title, color = Color(0xFFE2E8F0), fontSize = 11.5.sp)
            Text(subtitle, color = HvMuted, fontSize = 9.8.sp, lineHeight = 13.sp)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color(0xFF04131E),
                checkedTrackColor = HvSky,
            ),
        )
    }
}

@Composable
private fun HvTile(
    label: String,
    value: String,
    sub: String,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = HvCard,
        border = BorderStroke(1.dp, HvBorder),
        modifier = modifier,
    ) {
        Column(modifier = Modifier.padding(horizontal = 8.dp, vertical = 7.dp)) {
            Text(label, color = HvMuted, fontFamily = FontFamily.Monospace, fontSize = 8.5.sp)
            Spacer(modifier = Modifier.height(2.dp))
            Text(value, color = accent, fontFamily = FontFamily.Monospace, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            Text(sub, color = HvSlate, fontSize = 8.8.sp, maxLines = 1)
        }
    }
}

@Composable
private fun HumanTrackRow(
    human: HumanPresenceModel,
    roomPos: com.roomsense.core.spatial.Vec3,
) {
    val isNlos = human.kind == HumanPresenceKind.INFERRED_NLOS_SILHOUETTE
    val accent = if (isNlos) HvAmber else HvSky
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0x550F172A))
            .padding(horizontal = 9.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
            Box(modifier = Modifier.size(7.dp).clip(CircleShape).background(accent))
            Spacer(modifier = Modifier.width(8.dp))
            Column {
                Text(
                    text = "${human.trackId} · ${human.postureLabel}" + if (human.isOccluded && !isNlos) " (coasting)" else "",
                    color = Color.White,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = String.format(
                        Locale.US,
                        "ROOM (%.2f, %.2f, %.2f) m · %.2fm%s",
                        roomPos.x,
                        roomPos.y,
                        roomPos.z,
                        human.estimatedHeightMeters,
                        if (human.sourceSummary.isNotBlank()) " · ${human.sourceSummary}" else "",
                    ),
                    color = HvMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 9.2.sp,
                )
            }
        }
        Text(
            text = "${(human.confidence * 100f).toInt()}%",
            color = accent,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}
