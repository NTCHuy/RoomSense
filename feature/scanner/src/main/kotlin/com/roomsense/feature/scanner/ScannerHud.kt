package com.roomsense.feature.scanner

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.roomsense.core.export.RecordingStatus
import com.roomsense.core.export.ReplayPlaybackState
import com.roomsense.core.export.formatByteSize
import com.roomsense.core.export.formatDurationMmSs
import com.roomsense.core.sensors.ReplayModeState
import com.roomsense.core.sensors.SensorAvailability
import com.roomsense.core.sensors.SensorHealth
import com.roomsense.core.sensors.SensorModality
import com.roomsense.core.sensors.SensorPillState
import com.roomsense.core.spatial.DiffMode
import com.roomsense.core.spatial.MapLayer
import com.roomsense.core.spatial.TrackingQuality
import com.roomsense.core.spatial.VoxelGridConfig
import java.util.Locale

private val HudGlass = Color(0xCC0F1722)
private val HudGlassStrong = Color(0xE60D1520)
private val HudBorder = Color(0x3864748B)
private val Cyan = Color(0xFF38BDF8)
private val Emerald = Color(0xFF34D399)
private val Amber = Color(0xFFFBBF24)
private val Coral = Color(0xFFF87171)
private val Slate = Color(0xFF64748B)
private val Muted = Color(0xFF94A3B8)
private val Violet = Color(0xFFA78BFA)
private val Teal = Color(0xFF2DD4BF)
private val Sky = Color(0xFF7DD3FC)

@Composable
internal fun ScannerHud(
    state: ScannerUiState,
    onSelectMode: (ViewportMode) -> Unit,
    onOpenPermissions: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onSensorPillClick: (SensorModality) -> Unit,
    onOpenChangeLog: () -> Unit,
    onOpenRfInspector: () -> Unit,
    onOpenAcousticInspector: () -> Unit,
    onOpenHumanInspector: () -> Unit,
    onOpenExportDialog: (ExportDialogTab) -> Unit,
    onToggleHudHidden: () -> Unit,
    onToggleMiniMap: () -> Unit,
    onApplyLayerPreset: (LayerPreset) -> Unit,
    onSelectOrbitCameraPreset: (OrbitCameraPreset) -> Unit,
    onToggleLayersStrip: () -> Unit,
    onToggleLayer: (MapLayer) -> Unit,
    onSelectDiffMode: (DiffMode) -> Unit,
    onSelectVoxelConfig: (VoxelGridConfig) -> Unit,
    onToggleScanningPaused: () -> Unit,
    onRecenterOrigin: () -> Unit,
    onCaptureBaseline: () -> Unit,
    onSimulateDemoChange: () -> Unit,
    onLoadDemoRoom: () -> Unit,
    onResetOrbit: () -> Unit,
    onClearMap: () -> Unit,
    onStopRecording: () -> Unit,
    onToggleReplayPause: () -> Unit,
    onRestartReplay: () -> Unit,
    onStopReplay: () -> Unit,
    onCycleReplaySpeed: () -> Unit,
    onToggleReplayLoop: () -> Unit,
    onSeekReplay: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val snap = state.mapSnapshot

    Box(
        modifier = modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        if (state.isHudHidden) {
            Row(
                modifier = Modifier.align(Alignment.TopEnd),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (state.recordingState.isRecording) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = HudGlassStrong,
                        border = BorderStroke(1.dp, Coral.copy(alpha = 0.7f)),
                        modifier = Modifier.clickable(onClick = onStopRecording),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Box(modifier = Modifier.size(7.dp).clip(CircleShape).background(Coral))
                            Text(
                                text = "REC ${formatDurationMmSs(state.recordingState.elapsedMillis)}",
                                color = Coral,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }
                }
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = HudGlassStrong,
                    border = BorderStroke(1.dp, HudBorder),
                    modifier = Modifier.clickable(onClick = onToggleHudHidden),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Icon(
                            imageVector = RoomSenseIcons.Eye,
                            contentDescription = "Show HUD",
                            tint = Cyan,
                            modifier = Modifier.size(16.dp),
                        )
                        Text("Show HUD", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
            return@Box
        }

        // TOP CLUSTER: Mode switcher + sensor pills + tracking guidance + right-side mini-map / camera presets
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TopBar(
                mode = state.viewportMode,
                replayMode = state.replayMode,
                isImportedArchive = state.isImportedArchiveLoaded,
                isSensorFusionMode = state.isSensorFusionMode,
                allPermissionsGranted = state.permissions.allGranted,
                onSelectMode = onSelectMode,
                onOpenExport = {
                    val tab = if (state.recordingState.isRecording || state.replayState.isReplaying) {
                        ExportDialogTab.RECORD
                    } else {
                        ExportDialogTab.EXPORT
                    }
                    onOpenExportDialog(tab)
                },
                onToggleHudHidden = onToggleHudHidden,
                onOpenPermissions = onOpenPermissions,
            )

            SensorPillRow(
                pills = state.sensorPills,
                onClick = onSensorPillClick,
            )

            Box(modifier = Modifier.fillMaxWidth()) {
                val guidance = if (state.viewportMode == ViewportMode.LIVE_AR && state.permissions.hasCamera) {
                    state.arTrackingGuidance
                } else {
                    null
                }
                androidx.compose.animation.AnimatedVisibility(
                    visible = guidance != null,
                    enter = fadeIn(),
                    exit = fadeOut(),
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(end = if (state.showMiniMap && (snap.stats.occupiedVoxels > 0 || snap.planes.isNotEmpty() || snap.trajectoryGrid.isNotEmpty())) 116.dp else 0.dp),
                ) {
                    if (guidance != null) {
                        BannerPill(text = guidance, accent = Amber)
                    }
                }

                Column(
                    modifier = Modifier.align(Alignment.TopEnd),
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val hasMiniMapContent = snap.stats.occupiedVoxels > 0 ||
                        snap.planes.isNotEmpty() ||
                        snap.trajectoryGrid.isNotEmpty()
                    AnimatedVisibility(
                        visible = state.showMiniMap && hasMiniMapContent,
                        enter = fadeIn(),
                        exit = fadeOut(),
                    ) {
                        RoomMiniMap(
                            snapshot = snap,
                            metrics = state.roomMetrics,
                            enabledLayers = state.enabledLayers,
                        )
                    }
                    if (state.viewportMode == ViewportMode.ORBIT_3D) {
                        OrbitPresetStrip(
                            activePreset = state.orbitCameraPreset,
                            onSelect = onSelectOrbitCameraPreset,
                        )
                    }
                }
            }
        }

        // BOTTOM CLUSTER: Toast + layers/presets drawer + REC/REPLAY bar + DiffMode bar + telemetry dock
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter),
            verticalArrangement = Arrangement.spacedBy(7.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            AnimatedVisibility(visible = state.transientBanner != null, enter = fadeIn(), exit = fadeOut()) {
                state.transientBanner?.let { msg ->
                    BannerPill(text = msg, accent = Cyan)
                }
            }

            AnimatedVisibility(visible = state.showLayersStrip) {
                LayerAndToolsStrip(
                    enabledLayers = state.enabledLayers,
                    currentVoxelSizeMeters = snap.stats.voxelSizeMeters,
                    showMiniMap = state.showMiniMap,
                    isDemoRoomLoaded = snap.isDemoRoomLoaded,
                    hasAnyVoxels = snap.stats.occupiedVoxels > 0,
                    onToggleLayer = onToggleLayer,
                    onApplyPreset = onApplyLayerPreset,
                    onSelectVoxelConfig = onSelectVoxelConfig,
                    onToggleMiniMap = onToggleMiniMap,
                    onOpenDiagnostics = onOpenDiagnostics,
                    onOpenChangeLog = onOpenChangeLog,
                    onOpenRfInspector = onOpenRfInspector,
                    onOpenAcousticInspector = onOpenAcousticInspector,
                    onOpenHumanInspector = onOpenHumanInspector,
                    onOpenExport = { onOpenExportDialog(ExportDialogTab.EXPORT) },
                    onClearMap = onClearMap,
                )
            }

            AnimatedVisibility(visible = state.recordingState.isRecording, enter = fadeIn(), exit = fadeOut()) {
                RecordingTransportBar(
                    recording = state.recordingState,
                    onStop = onStopRecording,
                )
            }

            AnimatedVisibility(visible = state.replayState.isReplaying, enter = fadeIn(), exit = fadeOut()) {
                ReplayTransportBar(
                    replay = state.replayState,
                    onTogglePause = onToggleReplayPause,
                    onRestart = onRestartReplay,
                    onStop = onStopReplay,
                    onCycleSpeed = onCycleReplaySpeed,
                    onToggleLoop = onToggleReplayLoop,
                    onSeek = onSeekReplay,
                )
            }

            // Compact Scan / Live Diff / Baseline switcher appears automatically when a baseline is locked.
            AnimatedVisibility(visible = snap.hasBaseline, enter = fadeIn(), exit = fadeOut()) {
                DiffModeBar(
                    diffMode = snap.diffMode,
                    addedVoxels = snap.stats.addedVoxels,
                    removedVoxels = snap.stats.removedVoxels,
                    clusterCount = snap.stats.clusterCount,
                    onSelectDiffMode = onSelectDiffMode,
                    onOpenChangeLog = onOpenChangeLog,
                )
            }

            TelemetryDock(
                state = state,
                onToggleLayers = onToggleLayersStrip,
                onToggleScanningPaused = onToggleScanningPaused,
                onRecenterOrigin = onRecenterOrigin,
                onCaptureBaseline = onCaptureBaseline,
                onSimulateDemoChange = onSimulateDemoChange,
                onLoadDemoRoom = onLoadDemoRoom,
                onResetOrbit = onResetOrbit,
                onClearMap = onClearMap,
                onOpenChangeLog = onOpenChangeLog,
                onOpenRfInspector = onOpenRfInspector,
                onOpenAcousticInspector = onOpenAcousticInspector,
                onOpenHumanInspector = onOpenHumanInspector,
            )
        }
    }
}

@Composable
private fun TopBar(
    mode: ViewportMode,
    replayMode: ReplayModeState,
    isImportedArchive: Boolean,
    isSensorFusionMode: Boolean,
    allPermissionsGranted: Boolean,
    onSelectMode: (ViewportMode) -> Unit,
    onOpenExport: () -> Unit,
    onToggleHudHidden: () -> Unit,
    onOpenPermissions: () -> Unit,
) {
    val isRec = replayMode == ReplayModeState.RECORDING
    val isRep = replayMode == ReplayModeState.REPLAYING
    val (badgeText, badgeColor, dotColor) = when {
        isRec -> Triple("REC", Coral, Coral)
        isRep -> Triple("REP", Sky, Sky)
        isImportedArchive -> Triple("ARC", Emerald, Emerald)
        isSensorFusionMode -> Triple("SF", Teal, Teal)
        else -> Triple("P6", Cyan, Cyan)
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Surface(
            shape = RoundedCornerShape(13.dp),
            color = HudGlass,
            border = BorderStroke(1.dp, if (isRec) Coral.copy(alpha = 0.65f) else HudBorder),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 9.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
                Text(
                    text = "RoomSense",
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 12.sp,
                    maxLines = 1,
                )
                Text(
                    text = badgeText,
                    color = badgeColor,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 9.5.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }

        Surface(
            shape = RoundedCornerShape(13.dp),
            color = HudGlassStrong,
            border = BorderStroke(1.dp, HudBorder),
        ) {
            Row(modifier = Modifier.padding(2.5.dp)) {
                ModeSegment(
                    label = if (isSensorFusionMode) "Live Scan" else "Live AR",
                    selected = mode == ViewportMode.LIVE_AR,
                    onClick = { onSelectMode(ViewportMode.LIVE_AR) },
                )
                ModeSegment(
                    label = "3D Orbit",
                    selected = mode == ViewportMode.ORBIT_3D,
                    onClick = { onSelectMode(ViewportMode.ORBIT_3D) },
                )
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
            TopIconButton(
                icon = if (isRec) RoomSenseIcons.Record else RoomSenseIcons.Export,
                contentDescription = "Export and Replay Studio",
                tint = if (isRec) Coral else if (isRep) Sky else Cyan,
                border = if (isRec) Coral.copy(alpha = 0.65f) else HudBorder,
                onClick = onOpenExport,
            )
            TopIconButton(
                icon = RoomSenseIcons.EyeOff,
                contentDescription = "Hide HUD",
                tint = Color(0xFFCBD5E1),
                border = HudBorder,
                onClick = onToggleHudHidden,
            )
            TopIconButton(
                icon = RoomSenseIcons.Shield,
                contentDescription = "Sensor permissions",
                tint = if (allPermissionsGranted) Emerald else Amber,
                border = if (allPermissionsGranted) HudBorder else Amber.copy(alpha = 0.6f),
                onClick = onOpenPermissions,
            )
        }
    }
}

@Composable
private fun TopIconButton(
    icon: ImageVector,
    contentDescription: String,
    tint: Color,
    border: Color,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = HudGlass,
        border = BorderStroke(1.dp, border),
        modifier = Modifier.clickable(onClick = onClick),
    ) {
        Box(
            modifier = Modifier.padding(7.5.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = tint,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

@Composable
private fun OrbitPresetStrip(
    activePreset: OrbitCameraPreset,
    onSelect: (OrbitCameraPreset) -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = HudGlassStrong,
        border = BorderStroke(1.dp, HudBorder),
    ) {
        Row(modifier = Modifier.padding(2.dp), horizontalArrangement = Arrangement.spacedBy(1.dp)) {
            OrbitCameraPreset.entries.forEach { preset ->
                val active = preset == activePreset
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(7.dp))
                        .background(if (active) Cyan.copy(alpha = 0.24f) else Color.Transparent)
                        .clickable { onSelect(preset) }
                        .padding(horizontal = 6.dp, vertical = 3.5.dp),
                ) {
                    Text(
                        text = preset.shortLabel,
                        color = if (active) Cyan else Muted,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}

@Composable
private fun RecordingTransportBar(
    recording: RecordingStatus,
    onStop: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(13.dp),
        color = HudGlassStrong,
        border = BorderStroke(1.dp, Coral.copy(alpha = 0.65f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                modifier = Modifier.weight(1f),
            ) {
                Box(modifier = Modifier.size(8.dp).clip(CircleShape).background(Coral))
                Text(
                    text = "REC ${formatDurationMmSs(recording.elapsedMillis)} · ${recording.framesWritten}f · ${formatByteSize(recording.bytesWritten)}",
                    color = Color.White,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            SmallToolChip(label = "Stop", accent = Coral, onClick = onStop)
        }
    }
}

@Composable
private fun ReplayTransportBar(
    replay: ReplayPlaybackState,
    onTogglePause: () -> Unit,
    onRestart: () -> Unit,
    onStop: () -> Unit,
    onCycleSpeed: () -> Unit,
    onToggleLoop: () -> Unit,
    onSeek: (Float) -> Unit,
) {
    var scrubPreview by remember(replay.filePath) { mutableStateOf<Float?>(null) }
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = HudGlassStrong,
        border = BorderStroke(1.dp, Sky.copy(alpha = 0.6f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "REPLAY · ${replay.sessionName}",
                    color = Sky,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "${formatDurationMmSs(replay.elapsedMillis)} / ${formatDurationMmSs(replay.durationMillis)}",
                    color = Color(0xFFE2E8F0),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                )
            }
            Slider(
                value = scrubPreview ?: replay.progress,
                onValueChange = { scrubPreview = it },
                onValueChangeFinished = {
                    val target = scrubPreview
                    scrubPreview = null
                    if (target != null) onSeek(target)
                },
                modifier = Modifier.height(26.dp),
                colors = SliderDefaults.colors(
                    thumbColor = Cyan,
                    activeTrackColor = Cyan,
                    inactiveTrackColor = Color(0x4464748B),
                ),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SmallToolChip(if (replay.isPaused) "Play" else "Pause", Cyan, onTogglePause)
                SmallToolChip("${replay.speedMultiplier}×", Violet, onCycleSpeed)
                SmallToolChip(
                    label = if (replay.isLooping) "Loop" else "Once",
                    accent = if (replay.isLooping) Emerald else Muted,
                    onClick = onToggleLoop,
                )
                SmallToolChip("Restart", Muted, onRestart)
                Spacer(modifier = Modifier.weight(1f))
                SmallToolChip("Stop", Coral, onStop)
            }
        }
    }
}

@Composable
private fun ModeSegment(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val bg = if (selected) Cyan else Color.Transparent
    val fg = if (selected) Color(0xFF04131E) else Muted
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 5.5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = fg,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

@Composable
private fun SensorPillRow(
    pills: List<SensorPillState>,
    onClick: (SensorModality) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        pills.forEach { pill ->
            val dotColor = when {
                pill.availability == SensorAvailability.REPLAY_MODE -> Cyan
                pill.availability == SensorAvailability.UNSUPPORTED_HARDWARE -> Slate.copy(alpha = 0.55f)
                pill.availability == SensorAvailability.MISSING_PERMISSION -> Amber
                pill.availability == SensorAvailability.ARCORE_UPDATE_REQUIRED -> Amber
                pill.health is SensorHealth.Active -> Emerald
                pill.health is SensorHealth.Starting -> Cyan
                pill.health is SensorHealth.Error -> Coral
                pill.health is SensorHealth.Degraded -> Amber
                else -> Slate
            }
            val textColor = if (pill.availability == SensorAvailability.UNSUPPORTED_HARDWARE) {
                Slate
            } else {
                Color(0xFFE2E8F0)
            }
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = HudGlass,
                border = BorderStroke(1.dp, HudBorder),
                modifier = Modifier.clickable { onClick(pill.modality) },
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(dotColor),
                    )
                    Text(
                        text = pill.modality.shortLabel,
                        color = textColor,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }
    }
}

@Composable
private fun DiffModeBar(
    diffMode: DiffMode,
    addedVoxels: Int,
    removedVoxels: Int,
    clusterCount: Int,
    onSelectDiffMode: (DiffMode) -> Unit,
    onOpenChangeLog: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = HudGlassStrong,
            border = BorderStroke(1.dp, HudBorder),
        ) {
            Row(modifier = Modifier.padding(3.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                DiffMode.entries.forEach { mode ->
                    val selected = diffMode == mode
                    val activeColor = when (mode) {
                        DiffMode.SCAN_LIVE -> Cyan
                        DiffMode.COMPARE_DIFF -> Emerald
                        DiffMode.BASELINE_ONLY -> Color(0xFF93C5FD)
                    }
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(9.dp))
                            .background(if (selected) activeColor.copy(alpha = 0.25f) else Color.Transparent)
                            .clickable { onSelectDiffMode(mode) }
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                    ) {
                        Text(
                            text = mode.shortLabel,
                            color = if (selected) activeColor else Muted,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
        }

        val badgeAccent = when {
            addedVoxels > 0 -> Emerald
            removedVoxels > 0 -> Coral
            clusterCount > 0 -> Amber
            else -> Muted
        }
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = HudGlassStrong,
            border = BorderStroke(1.dp, badgeAccent.copy(alpha = 0.5f)),
            modifier = Modifier.clickable(onClick = onOpenChangeLog),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Icon(
                    imageVector = RoomSenseIcons.History,
                    contentDescription = "Change log",
                    tint = badgeAccent,
                    modifier = Modifier.size(13.dp),
                )
                Text(
                    text = "+$addedVoxels/-$removedVoxels · $clusterCount Δ",
                    color = badgeAccent,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

@Composable
private fun LayerAndToolsStrip(
    enabledLayers: Set<MapLayer>,
    currentVoxelSizeMeters: Float,
    showMiniMap: Boolean,
    isDemoRoomLoaded: Boolean,
    hasAnyVoxels: Boolean,
    onToggleLayer: (MapLayer) -> Unit,
    onApplyPreset: (LayerPreset) -> Unit,
    onSelectVoxelConfig: (VoxelGridConfig) -> Unit,
    onToggleMiniMap: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onOpenChangeLog: () -> Unit,
    onOpenRfInspector: () -> Unit,
    onOpenAcousticInspector: () -> Unit,
    onOpenHumanInspector: () -> Unit,
    onOpenExport: () -> Unit,
    onClearMap: () -> Unit,
) {
    val presets = listOf(
        VoxelGridConfig.FINE_5CM,
        VoxelGridConfig.BALANCED_8CM,
        VoxelGridConfig.COARSE_10CM,
    )

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = HudGlassStrong,
        border = BorderStroke(1.dp, HudBorder),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "VIEW",
                    color = Muted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 9.5.sp,
                    fontWeight = FontWeight.Bold,
                )
                LayerPreset.entries.forEach { preset ->
                    val matched = enabledLayers == preset.layers
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = if (matched) Cyan.copy(alpha = 0.24f) else Color(0x331E293B),
                        border = BorderStroke(1.dp, if (matched) Cyan else HudBorder),
                        modifier = Modifier.clickable { onApplyPreset(preset) },
                    ) {
                        Text(
                            text = preset.label,
                            color = if (matched) Cyan else Color(0xFFCBD5E1),
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.5.dp),
                        )
                    }
                }
                Spacer(modifier = Modifier.width(4.dp))
                SmallToolChip(
                    label = if (showMiniMap) "Map On" else "Map Off",
                    accent = if (showMiniMap) Emerald else Muted,
                    onClick = onToggleMiniMap,
                )
                SmallToolChip(label = "Export · Rec", accent = Cyan, onClick = onOpenExport)
            }

            Row(
                modifier = Modifier
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                MapLayer.entries.forEach { layer ->
                    val locked = layer.implementedInPhase > ScannerViewModel.CURRENT_PHASE
                    val active = layer in enabledLayers && !locked
                    val bg = if (active) Cyan.copy(alpha = 0.22f) else Color(0x441E293B)
                    val border = if (active) Cyan else HudBorder
                    val label = if (locked) "${layer.shortLabel} · P${layer.implementedInPhase}" else layer.shortLabel
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = bg,
                        border = BorderStroke(1.dp, border),
                        modifier = Modifier.clickable { onToggleLayer(layer) },
                    ) {
                        Text(
                            text = label,
                            color = when {
                                active -> Cyan
                                locked -> Slate
                                else -> Color(0xFFCBD5E1)
                            },
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        )
                    }
                }
            }

            HorizontalDivider(color = HudBorder, modifier = Modifier.padding(horizontal = 10.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "RES",
                    color = Muted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                )
                presets.forEach { preset ->
                    val selected = kotlin.math.abs(preset.voxelSizeMeters - currentVoxelSizeMeters) < 0.002f
                    val short = "${(preset.voxelSizeMeters * 100f).toInt()}cm"
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = if (selected) Emerald.copy(alpha = 0.22f) else Color(0x441E293B),
                        border = BorderStroke(1.dp, if (selected) Emerald else HudBorder),
                        modifier = Modifier.clickable { onSelectVoxelConfig(preset) },
                    ) {
                        Text(
                            text = short,
                            color = if (selected) Emerald else Muted,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }
                Spacer(modifier = Modifier.width(6.dp))
                SmallToolChip(label = "Sensors", accent = Muted, onClick = onOpenDiagnostics)
                SmallToolChip(label = "RF", accent = Violet, onClick = onOpenRfInspector)
                SmallToolChip(label = "Sonar", accent = Teal, onClick = onOpenAcousticInspector)
                SmallToolChip(label = "Humans", accent = Sky, onClick = onOpenHumanInspector)
                SmallToolChip(label = "Log", accent = Cyan, onClick = onOpenChangeLog)
                if (hasAnyVoxels || isDemoRoomLoaded) {
                    SmallToolChip(label = "Clear Map", accent = Coral, onClick = onClearMap)
                }
            }
        }
    }
}

@Composable
private fun SmallToolChip(label: String, accent: Color, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = accent.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.5f)),
        modifier = Modifier.clickable(onClick = onClick),
    ) {
        Text(
            text = label,
            color = accent,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun TelemetryDock(
    state: ScannerUiState,
    onToggleLayers: () -> Unit,
    onToggleScanningPaused: () -> Unit,
    onRecenterOrigin: () -> Unit,
    onCaptureBaseline: () -> Unit,
    onSimulateDemoChange: () -> Unit,
    onLoadDemoRoom: () -> Unit,
    onResetOrbit: () -> Unit,
    onClearMap: () -> Unit,
    onOpenChangeLog: () -> Unit,
    onOpenRfInspector: () -> Unit,
    onOpenAcousticInspector: () -> Unit,
    onOpenHumanInspector: () -> Unit,
) {
    val snap = state.mapSnapshot
    val pose = snap.devicePose
    val yawDeg = ((pose.rotation.toYawDegrees() % 360f) + 360f) % 360f

    val (statusLabel, statusColor) = when {
        state.replayMode == ReplayModeState.RECORDING -> "REC" to Coral
        state.replayMode == ReplayModeState.REPLAYING -> "REPLAY" to Sky
        state.isImportedArchiveLoaded -> "ARCHIVE" to Emerald
        state.isScanningPaused && state.viewportMode == ViewportMode.LIVE_AR -> "PAUSED" to Amber
        state.replayMode == ReplayModeState.DEMO_SYNTHETIC -> "DEMO" to Cyan
        state.viewportMode == ViewportMode.ORBIT_3D -> "ORBIT" to Cyan
        state.arTrackingQuality == TrackingQuality.TRACKING -> "LOCKED" to Emerald
        state.isSensorFusionMode -> "FUSION" to Teal
        pose.trackingQuality == TrackingQuality.PDR_FALLBACK || state.rfState.environment.pdrActive -> "PDR" to Violet
        state.arTrackingQuality == TrackingQuality.LIMITED_INITIALIZING -> "INIT" to Amber
        state.arTrackingQuality == TrackingQuality.LIMITED_RELOCALIZING -> "RELOC" to Amber
        else -> "LOST" to Coral
    }

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = HudGlassStrong,
        border = BorderStroke(1.dp, HudBorder),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 11.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = String.format(
                        Locale.US,
                        "X %+.2f  Y %+.2f  Z %+.2f m   %03.0f°",
                        pose.position.x,
                        pose.position.y,
                        pose.position.z,
                        yawDeg,
                    ),
                    color = Color.White,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (state.acousticState.isEmitting) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(Teal.copy(alpha = 0.22f))
                                .clickable(onClick = onOpenAcousticInspector)
                                .padding(horizontal = 5.dp, vertical = 1.dp),
                        ) {
                            Text(
                                text = "SONAR",
                                color = Teal,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                        Spacer(modifier = Modifier.width(7.dp))
                    }
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(statusColor),
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                        text = statusLabel,
                        color = statusColor,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            val resCm = (snap.stats.voxelSizeMeters * 100f).toInt()
            val trisText = if (snap.stats.activeTriangles >= 1_000) {
                String.format(Locale.US, "%.1fk", snap.stats.activeTriangles / 1_000f)
            } else {
                snap.stats.activeTriangles.toString()
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(11.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (state.roomMetrics.hasBounds) {
                    val d = state.roomMetrics.dimensionsMeters
                    MetricChip(String.format(Locale.US, "%.1f×%.1f", d.x, d.z), "m")
                }
                MetricChip("${snap.stats.occupiedVoxels}", "vox ${resCm}cm")
                MetricChip(trisText, "tris")
                MetricChip("${snap.stats.allocatedChunks}", "chk")
                MetricChip("${snap.planes.size}", "pln")
                Box(modifier = Modifier.clickable(onClick = onOpenRfInspector)) {
                    val rfTotal = snap.stats.rfNodeCount
                    MetricChip("$rfTotal", "rf")
                }
                Box(modifier = Modifier.clickable(onClick = onOpenAcousticInspector)) {
                    val sonarVal = when {
                        state.acousticState.isEmitting -> "${snap.stats.acousticMarkerCount}●"
                        snap.stats.acousticMarkerCount > 0 -> "${snap.stats.acousticMarkerCount}"
                        else -> "off"
                    }
                    MetricChip(sonarVal, "sonar")
                }
                Box(modifier = Modifier.clickable(onClick = onOpenHumanInspector)) {
                    MetricChip("${snap.stats.trackedHumanCount}", "ppl")
                }
                if (snap.stats.depthFramesIntegrated > 0L) {
                    val modeTag = when (state.lastDepthSourceMode?.name) {
                        "AUTOMATIC_DEPTH" -> "auto"
                        "MONOCULAR_PARALLAX" -> "mvs"
                        else -> "raw"
                    }
                    val ms = String.format(Locale.US, "%.1fms", snap.stats.lastDepthIntegrationMs)
                    MetricChip("${snap.stats.depthFramesIntegrated}", "$modeTag · $ms")
                } else {
                    MetricChip("${snap.stats.estimatedMemoryBytes / 1024L}KB", "mem")
                }
            }

            Spacer(modifier = Modifier.height(9.dp))

            // 5 compact action buttons tuned cleanly for both Live AR and 3D Orbit workflows
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DockAction(
                    icon = RoomSenseIcons.Layers,
                    label = "Layers",
                    highlighted = state.showLayersStrip,
                    onClick = onToggleLayers,
                    modifier = Modifier.weight(1f),
                )
                if (state.viewportMode == ViewportMode.LIVE_AR) {
                    DockAction(
                        icon = if (state.isScanningPaused) RoomSenseIcons.Play else RoomSenseIcons.Pause,
                        label = if (state.isScanningPaused) "Resume" else "Pause",
                        highlighted = state.isScanningPaused,
                        accent = if (state.isScanningPaused) Amber else Cyan,
                        onClick = onToggleScanningPaused,
                        modifier = Modifier.weight(1f),
                    )
                    DockAction(
                        icon = RoomSenseIcons.Crosshair,
                        label = "Origin",
                        highlighted = false,
                        onClick = onRecenterOrigin,
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    DockAction(
                        icon = RoomSenseIcons.Refresh,
                        label = "Reset",
                        highlighted = false,
                        onClick = onResetOrbit,
                        modifier = Modifier.weight(1f),
                    )
                    DockAction(
                        icon = RoomSenseIcons.Sparkles,
                        label = "Sim Δ",
                        highlighted = false,
                        accent = Emerald,
                        onClick = onSimulateDemoChange,
                        modifier = Modifier.weight(1f),
                    )
                }
                DockAction(
                    icon = RoomSenseIcons.Bookmark,
                    label = if (snap.hasBaseline) "Re-Snap" else "Baseline",
                    highlighted = snap.hasBaseline,
                    accent = Emerald,
                    onClick = onCaptureBaseline,
                    modifier = Modifier.weight(1f),
                )
                when {
                    snap.hasBaseline -> DockAction(
                        icon = RoomSenseIcons.History,
                        label = "Log",
                        highlighted = state.showChangeLogDialog,
                        onClick = onOpenChangeLog,
                        modifier = Modifier.weight(1f),
                    )
                    snap.isDemoRoomLoaded || snap.stats.occupiedVoxels > 0 -> DockAction(
                        icon = RoomSenseIcons.Trash,
                        label = "Clear",
                        highlighted = false,
                        onClick = onClearMap,
                        modifier = Modifier.weight(1f),
                    )
                    else -> DockAction(
                        icon = RoomSenseIcons.Cube,
                        label = "Demo",
                        highlighted = false,
                        onClick = onLoadDemoRoom,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun MetricChip(value: String, unit: String) {
    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(
            text = value,
            color = Color(0xFFE2E8F0),
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            text = unit,
            color = Muted,
            fontSize = 10.sp,
        )
    }
}

@Composable
private fun DockAction(
    icon: ImageVector,
    label: String,
    highlighted: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    accent: Color = Cyan,
) {
    val bg = if (highlighted) accent.copy(alpha = 0.2f) else Color(0x551E293B)
    val border = if (highlighted) accent.copy(alpha = 0.7f) else HudBorder
    val tint = if (highlighted) accent else Color(0xFFE2E8F0)

    Surface(
        shape = RoundedCornerShape(11.dp),
        color = bg,
        border = BorderStroke(1.dp, border),
        modifier = modifier.clickable(onClick = onClick),
    ) {
        Column(
            modifier = Modifier.padding(vertical = 8.dp, horizontal = 2.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = tint,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = label,
                color = tint,
                style = MaterialTheme.typography.labelSmall,
                fontSize = 10.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun BannerPill(
    text: String,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(999.dp),
        color = HudGlassStrong,
        border = BorderStroke(1.dp, accent.copy(alpha = 0.6f)),
    ) {
        Text(
            text = text,
            color = Color.White,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
        )
    }
}
