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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.roomsense.core.export.ExportArtifact
import com.roomsense.core.export.ExportOptions
import com.roomsense.core.export.GltfFormat
import com.roomsense.core.export.RecordingStatus
import com.roomsense.core.export.ReplayPlaybackState
import com.roomsense.core.export.RoomExportMetrics
import com.roomsense.core.export.SavedFileEntry
import com.roomsense.core.export.SavedFileKind
import com.roomsense.core.export.SensorLogSummary
import com.roomsense.core.export.formatByteSize
import com.roomsense.core.export.formatDurationMmSs
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val DlgBg = Color(0xF50B121D)
private val DlgCard = Color(0xFF131E2E)
private val DlgBorder = Color(0x4064748B)
private val DlgCyan = Color(0xFF38BDF8)
private val DlgEmerald = Color(0xFF34D399)
private val DlgAmber = Color(0xFFFBBF24)
private val DlgCoral = Color(0xFFF87171)
private val DlgViolet = Color(0xFFA78BFA)
private val DlgMuted = Color(0xFF94A3B8)

enum class ExportDialogTab(val label: String) {
    EXPORT("Export"),
    RECORD("Record"),
    LIBRARY("Library"),
}

@Composable
internal fun ExportReplayDialog(
    selectedTab: ExportDialogTab,
    metrics: RoomExportMetrics,
    roomName: String,
    sessionName: String,
    options: ExportOptions,
    isBusy: Boolean,
    lastArtifact: ExportArtifact?,
    recording: RecordingStatus,
    replay: ReplayPlaybackState,
    savedExports: List<SavedFileEntry>,
    savedRecordings: List<SensorLogSummary>,
    storageHint: String,
    onSelectTab: (ExportDialogTab) -> Unit,
    onRoomNameChanged: (String) -> Unit,
    onSessionNameChanged: (String) -> Unit,
    onUpdateOptions: ((ExportOptions) -> ExportOptions) -> Unit,
    onExportGltf: (GltfFormat) -> Unit,
    onExportJson: () -> Unit,
    onImportJsonUri: () -> Unit,
    onLoadJsonFile: (String) -> Unit,
    onToggleRecording: () -> Unit,
    onGenerateSampleLog: () -> Unit,
    onImportRecordingUri: () -> Unit,
    onStartReplay: (String) -> Unit,
    onToggleReplayPause: () -> Unit,
    onRestartReplay: () -> Unit,
    onStopReplay: () -> Unit,
    onCycleReplaySpeed: () -> Unit,
    onToggleReplayLoop: () -> Unit,
    onSeekReplay: (Float) -> Unit,
    onSaveAsFile: (SavedFileEntry) -> Unit,
    onShareFile: (path: String, mimeType: String, name: String) -> Unit,
    onDeleteFile: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .heightIn(max = 680.dp),
            shape = RoundedCornerShape(22.dp),
            color = DlgBg,
            border = BorderStroke(1.dp, DlgBorder),
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column {
                        Text(
                            text = "Export & Replay Studio",
                            color = Color.White,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "100% offline · glTF 2.0, JSON archive & .rslg codec",
                            color = DlgMuted,
                            fontSize = 11.sp,
                        )
                    }
                    TextButton(onClick = onDismiss) {
                        Text("Done", color = DlgCyan, fontWeight = FontWeight.SemiBold)
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                // 3-tab bar
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = DlgCard,
                    border = BorderStroke(1.dp, DlgBorder),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(modifier = Modifier.padding(3.dp), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                        ExportDialogTab.entries.forEach { tab ->
                            val active = tab == selectedTab
                            val badge = when (tab) {
                                ExportDialogTab.RECORD -> if (savedRecordings.isNotEmpty()) " (${savedRecordings.size})" else ""
                                ExportDialogTab.LIBRARY -> if (savedExports.isNotEmpty()) " (${savedExports.size})" else ""
                                ExportDialogTab.EXPORT -> ""
                            }
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(9.dp))
                                    .background(if (active) DlgCyan.copy(alpha = 0.22f) else Color.Transparent)
                                    .clickable { onSelectTab(tab) }
                                    .padding(vertical = 7.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = "${tab.label}$badge",
                                    color = if (active) DlgCyan else DlgMuted,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    }
                }

                if (isBusy) {
                    Spacer(modifier = Modifier.height(8.dp))
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.dp)
                            .clip(RoundedCornerShape(2.dp)),
                        color = DlgCyan,
                        trackColor = DlgCard,
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))

                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    when (selectedTab) {
                        ExportDialogTab.EXPORT -> ExportTabContent(
                            metrics = metrics,
                            roomName = roomName,
                            options = options,
                            isBusy = isBusy,
                            lastArtifact = lastArtifact,
                            onRoomNameChanged = onRoomNameChanged,
                            onUpdateOptions = onUpdateOptions,
                            onExportGltf = onExportGltf,
                            onExportJson = onExportJson,
                            onImportJsonUri = onImportJsonUri,
                            onSaveAsFile = onSaveAsFile,
                            onShareFile = onShareFile,
                        )
                        ExportDialogTab.RECORD -> RecordTabContent(
                            sessionName = sessionName,
                            recording = recording,
                            replay = replay,
                            isBusy = isBusy,
                            savedRecordings = savedRecordings,
                            onSessionNameChanged = onSessionNameChanged,
                            onToggleRecording = onToggleRecording,
                            onGenerateSampleLog = onGenerateSampleLog,
                            onImportRecordingUri = onImportRecordingUri,
                            onStartReplay = onStartReplay,
                            onToggleReplayPause = onToggleReplayPause,
                            onRestartReplay = onRestartReplay,
                            onStopReplay = onStopReplay,
                            onCycleReplaySpeed = onCycleReplaySpeed,
                            onToggleReplayLoop = onToggleReplayLoop,
                            onSeekReplay = onSeekReplay,
                            onShareFile = onShareFile,
                            onDeleteFile = onDeleteFile,
                        )
                        ExportDialogTab.LIBRARY -> LibraryTabContent(
                            savedExports = savedExports,
                            storageHint = storageHint,
                            onLoadJsonFile = onLoadJsonFile,
                            onSaveAsFile = onSaveAsFile,
                            onShareFile = onShareFile,
                            onDeleteFile = onDeleteFile,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ExportTabContent(
    metrics: RoomExportMetrics,
    roomName: String,
    options: ExportOptions,
    isBusy: Boolean,
    lastArtifact: ExportArtifact?,
    onRoomNameChanged: (String) -> Unit,
    onUpdateOptions: ((ExportOptions) -> ExportOptions) -> Unit,
    onExportGltf: (GltfFormat) -> Unit,
    onExportJson: () -> Unit,
    onImportJsonUri: () -> Unit,
    onSaveAsFile: (SavedFileEntry) -> Unit,
    onShareFile: (path: String, mimeType: String, name: String) -> Unit,
) {
    // Room metrics card
    SectionCard(title = "CURRENT MAP (ROOM_WORLD)") {
        val dimsText = if (metrics.hasBounds) {
            String.format(
                Locale.US,
                "%.2f × %.2f × %.2f m  (%.1f m²)",
                metrics.dimensionsMeters.x,
                metrics.dimensionsMeters.z,
                metrics.dimensionsMeters.y,
                metrics.estimatedFloorAreaM2,
            )
        } else {
            "Empty map — scan a room or load the Demo room"
        }
        Text(
            text = dimsText,
            color = if (metrics.hasBounds) Color.White else DlgMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "${metrics.occupiedVoxelCount} vox · ${metrics.baselineVoxelCount} base · ${metrics.triangleCount} tris · ${metrics.planeCount} pln · ${metrics.rfNodeCount} rf · ${metrics.acousticMarkerCount} sonar · ${metrics.humanCount} ppl",
            color = DlgMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.5.sp,
        )
    }

    OutlinedTextField(
        value = roomName,
        onValueChange = onRoomNameChanged,
        label = { Text("Export file stem", fontSize = 11.sp) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
        colors = OutlinedTextFieldDefaults.colors(
            focusedTextColor = Color.White,
            unfocusedTextColor = Color.White,
            focusedBorderColor = DlgCyan,
            unfocusedBorderColor = DlgBorder,
            focusedLabelColor = DlgCyan,
            unfocusedLabelColor = DlgMuted,
        ),
    )

    // Included layers & privacy toggles
    SectionCard(title = "INCLUDED LAYERS") {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ToggleChip("Voxels", options.includeVoxels, DlgCyan) {
                    onUpdateOptions { it.copy(includeVoxels = !it.includeVoxels) }
                }
                ToggleChip("Planes", options.includePlanes, DlgCyan) {
                    onUpdateOptions { it.copy(includePlanes = !it.includePlanes) }
                }
                ToggleChip("Diff", options.includeDiff, DlgEmerald) {
                    onUpdateOptions { it.copy(includeDiff = !it.includeDiff) }
                }
                ToggleChip("Path", options.includeTrajectory, DlgCyan) {
                    onUpdateOptions { it.copy(includeTrajectory = !it.includeTrajectory) }
                }
            }
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ToggleChip("RF / Mag", options.includeRf, DlgViolet) {
                    onUpdateOptions { it.copy(includeRf = !it.includeRf) }
                }
                ToggleChip("Sonar", options.includeAcoustic, Color(0xFF2DD4BF)) {
                    onUpdateOptions { it.copy(includeAcoustic = !it.includeAcoustic) }
                }
                ToggleChip("Humans", options.includeHumans, DlgAmber) {
                    onUpdateOptions { it.copy(includeHumans = !it.includeHumans) }
                }
                ToggleChip("Pretty JSON", options.prettyPrintJson, DlgMuted) {
                    onUpdateOptions { it.copy(prettyPrintJson = !it.prettyPrintJson) }
                }
            }
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "Only generic geometry & anonymized overlays are exported — never raw RGB camera pixels or audio.",
            color = DlgMuted,
            fontSize = 10.sp,
        )
    }

    // Export actions
    val hasData = metrics.hasBounds || metrics.occupiedVoxelCount > 0 || metrics.planeCount > 0
    Button(
        onClick = { onExportGltf(GltfFormat.GLB) },
        enabled = !isBusy && hasData,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.buttonColors(containerColor = DlgCyan, contentColor = Color(0xFF04131E)),
    ) {
        Icon(RoomSenseIcons.Export, contentDescription = null, modifier = Modifier.size(16.dp))
        Spacer(modifier = Modifier.width(8.dp))
        Text("Export glTF 2.0 (.glb)", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
    }

    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(
            onClick = { onExportGltf(GltfFormat.GLTF_EMBEDDED) },
            enabled = !isBusy && hasData,
            modifier = Modifier.weight(1f),
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(1.dp, DlgCyan.copy(alpha = 0.55f)),
        ) {
            Text(".gltf (JSON)", color = DlgCyan, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        }
        Button(
            onClick = onExportJson,
            enabled = !isBusy && hasData,
            modifier = Modifier.weight(1.25f),
            shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(containerColor = DlgEmerald, contentColor = Color(0xFF041B12)),
        ) {
            Text("JSON Archive", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        }
    }

    OutlinedButton(
        onClick = onImportJsonUri,
        enabled = !isBusy,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, DlgBorder),
    ) {
        Text("Import .roomsense.json Archive…", color = Color(0xFFE2E8F0), fontSize = 12.sp)
    }

    if (lastArtifact != null) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = DlgEmerald.copy(alpha = 0.12f),
            border = BorderStroke(1.dp, DlgEmerald.copy(alpha = 0.5f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(11.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = lastArtifact.summary,
                    color = DlgEmerald,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MiniActionPill("Save As…", DlgCyan) { onSaveAsFile(lastArtifact.entry) }
                    MiniActionPill("Share", DlgEmerald) {
                        onShareFile(lastArtifact.entry.path, lastArtifact.entry.kind.mimeType, lastArtifact.entry.name)
                    }
                }
            }
        }
    }
}

@Composable
private fun RecordTabContent(
    sessionName: String,
    recording: RecordingStatus,
    replay: ReplayPlaybackState,
    isBusy: Boolean,
    savedRecordings: List<SensorLogSummary>,
    onSessionNameChanged: (String) -> Unit,
    onToggleRecording: () -> Unit,
    onGenerateSampleLog: () -> Unit,
    onImportRecordingUri: () -> Unit,
    onStartReplay: (String) -> Unit,
    onToggleReplayPause: () -> Unit,
    onRestartReplay: () -> Unit,
    onStopReplay: () -> Unit,
    onCycleReplaySpeed: () -> Unit,
    onToggleReplayLoop: () -> Unit,
    onSeekReplay: (Float) -> Unit,
    onShareFile: (path: String, mimeType: String, name: String) -> Unit,
    onDeleteFile: (String) -> Unit,
) {
    SectionCard(title = "BINARY SENSOR RECORDER (.RSLG)") {
        OutlinedTextField(
            value = sessionName,
            onValueChange = onSessionNameChanged,
            enabled = !recording.isRecording,
            label = { Text("Session name", fontSize = 11.sp) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = Color.White,
                unfocusedTextColor = Color.White,
                disabledTextColor = DlgMuted,
                focusedBorderColor = DlgCoral,
                unfocusedBorderColor = DlgBorder,
                focusedLabelColor = DlgCoral,
                unfocusedLabelColor = DlgMuted,
            ),
        )
        Spacer(modifier = Modifier.height(8.dp))
        Button(
            onClick = onToggleRecording,
            enabled = !replay.isReplaying && !isBusy,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (recording.isRecording) DlgCoral else Color(0xFFDC2626),
                contentColor = Color.White,
            ),
        ) {
            Icon(
                imageVector = if (recording.isRecording) RoomSenseIcons.Stop else RoomSenseIcons.Record,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = if (recording.isRecording) "Stop Recording & Flush Footer" else "Start Live Sensor Recording",
                fontWeight = FontWeight.SemiBold,
                fontSize = 13.sp,
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        if (recording.isRecording || recording.framesWritten > 0L) {
            Text(
                text = "${formatDurationMmSs(recording.elapsedMillis)} · ${recording.framesWritten} frames · ${recording.framesDropped} dropped · ${formatByteSize(recording.bytesWritten)}",
                color = if (recording.isRecording) DlgCoral else DlgMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
            )
        }
        recording.lastError?.let { err ->
            Text(text = err, color = DlgAmber, fontSize = 11.sp)
        }
        Text(
            text = "Crash-safe CRC-32 framed binary stream with per-frame zlib on depth. Zero raw RGB or PCM audio.",
            color = DlgMuted,
            fontSize = 10.sp,
        )
    }

    if (replay.isReplaying) {
        var scrubPreview by remember(replay.filePath) { mutableStateOf<Float?>(null) }
        SectionCard(title = "ACTIVE REPLAY · ${replay.sessionName.uppercase(Locale.US)}") {
            Slider(
                value = scrubPreview ?: replay.progress,
                onValueChange = { scrubPreview = it },
                onValueChangeFinished = {
                    val target = scrubPreview
                    scrubPreview = null
                    if (target != null) onSeekReplay(target)
                },
                colors = SliderDefaults.colors(
                    thumbColor = DlgCyan,
                    activeTrackColor = DlgCyan,
                    inactiveTrackColor = Color(0x4464748B),
                ),
            )
            Text(
                text = "${formatDurationMmSs(replay.elapsedMillis)} / ${formatDurationMmSs(replay.durationMillis)} · frame ${replay.currentFrameIndex + 1}/${replay.totalFrames}",
                color = DlgCyan,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.5.sp,
            )
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                MiniActionPill(if (replay.isPaused) "Resume" else "Pause", DlgCyan, onToggleReplayPause)
                MiniActionPill("${replay.speedMultiplier}×", DlgViolet, onCycleReplaySpeed)
                MiniActionPill(if (replay.isLooping) "Loop On" else "Loop", DlgEmerald, onToggleReplayLoop)
                MiniActionPill("Restart", DlgMuted, onRestartReplay)
                MiniActionPill("Stop", DlgCoral, onStopReplay)
            }
        }
    }

    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(
            onClick = onGenerateSampleLog,
            enabled = !isBusy && !recording.isRecording,
            modifier = Modifier.weight(1f),
            shape = RoundedCornerShape(11.dp),
            border = BorderStroke(1.dp, DlgCyan.copy(alpha = 0.55f)),
        ) {
            Text("Generate Sample .rslg", color = DlgCyan, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
        }
        OutlinedButton(
            onClick = onImportRecordingUri,
            enabled = !isBusy,
            modifier = Modifier.weight(0.85f),
            shape = RoundedCornerShape(11.dp),
            border = BorderStroke(1.dp, DlgBorder),
        ) {
            Text("Open .rslg…", color = Color(0xFFE2E8F0), fontSize = 11.5.sp)
        }
    }

    SectionCard(title = "SAVED RECORDINGS (${savedRecordings.size})") {
        if (savedRecordings.isEmpty()) {
            Text(
                text = "No .rslg sessions yet. Tap Start Recording during a live scan or generate a 6 s synthetic multi-modal sample.",
                color = DlgMuted,
                fontSize = 11.5.sp,
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                savedRecordings.forEachIndexed { idx, rec ->
                    if (idx > 0) HorizontalDivider(color = DlgBorder)
                    RecordingRow(
                        summary = rec,
                        isActive = replay.isReplaying && replay.filePath == rec.filePath,
                        canPlay = !recording.isRecording && !isBusy,
                        onPlay = { onStartReplay(rec.filePath) },
                        onStop = onStopReplay,
                        onShare = { onShareFile(rec.filePath, SavedFileKind.SENSOR_LOG.mimeType, rec.fileName) },
                        onDelete = { onDeleteFile(rec.filePath) },
                    )
                }
            }
        }
    }
}

@Composable
private fun RecordingRow(
    summary: SensorLogSummary,
    isActive: Boolean,
    canPlay: Boolean,
    onPlay: () -> Unit,
    onStop: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.weight(1f),
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(if (isActive) DlgCyan else if (summary.isTruncated) DlgAmber else DlgEmerald),
                )
                Text(
                    text = summary.header.sessionName,
                    color = Color.White,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = formatByteSize(summary.fileSizeBytes),
                color = DlgMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.5.sp,
            )
        }
        val truncTag = if (summary.isTruncated) " · recovered" else ""
        Text(
            text = "${formatDurationMmSs(summary.durationMillis)} · ${summary.frameCount} frames$truncTag · ${formatTimestamp(summary.header.createdEpochMillis)}",
            color = DlgMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (isActive) {
                MiniActionPill("Stop", DlgCoral, onStop)
            } else if (canPlay) {
                MiniActionPill("Replay", DlgCyan, onPlay)
            }
            MiniActionPill("Share", DlgEmerald, onShare)
            if (!isActive) {
                MiniActionPill("Delete", DlgCoral, onDelete)
            }
        }
    }
}

@Composable
private fun LibraryTabContent(
    savedExports: List<SavedFileEntry>,
    storageHint: String,
    onLoadJsonFile: (String) -> Unit,
    onSaveAsFile: (SavedFileEntry) -> Unit,
    onShareFile: (path: String, mimeType: String, name: String) -> Unit,
    onDeleteFile: (String) -> Unit,
) {
    SectionCard(title = "SAVED EXPORTS (${savedExports.size})") {
        if (savedExports.isEmpty()) {
            Text(
                text = "No exported rooms yet. Export a .glb, .gltf, or .roomsense.json from the Export tab.",
                color = DlgMuted,
                fontSize = 11.5.sp,
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                savedExports.forEachIndexed { idx, file ->
                    if (idx > 0) HorizontalDivider(color = DlgBorder)
                    val accent = when (file.kind) {
                        SavedFileKind.GLB -> DlgCyan
                        SavedFileKind.GLTF -> DlgViolet
                        SavedFileKind.JSON_ARCHIVE -> DlgEmerald
                        SavedFileKind.SENSOR_LOG -> DlgAmber
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(7.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(5.dp))
                                    .background(accent.copy(alpha = 0.2f))
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                            ) {
                                Text(
                                    text = file.kind.badge,
                                    color = accent,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 9.5.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                            Text(
                                text = file.name,
                                color = Color.White,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = formatByteSize(file.sizeBytes),
                                color = DlgMuted,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                            )
                        }
                        Text(
                            text = formatTimestamp(file.lastModifiedMillis),
                            color = DlgMuted,
                            fontSize = 10.sp,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (file.kind == SavedFileKind.JSON_ARCHIVE) {
                                MiniActionPill("Load", DlgEmerald) { onLoadJsonFile(file.path) }
                            }
                            MiniActionPill("Save As…", DlgCyan) { onSaveAsFile(file) }
                            MiniActionPill("Share", DlgViolet) { onShareFile(file.path, file.kind.mimeType, file.name) }
                            MiniActionPill("Delete", DlgCoral) { onDeleteFile(file.path) }
                        }
                    }
                }
            }
        }
    }

    Text(
        text = "App-private storage (zero extra permission): $storageHint",
        color = DlgMuted,
        fontFamily = FontFamily.Monospace,
        fontSize = 9.5.sp,
    )
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = DlgCard,
        border = BorderStroke(1.dp, DlgBorder),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(
                text = title,
                color = DlgMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 9.5.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.8.sp,
            )
            Spacer(modifier = Modifier.height(6.dp))
            content()
        }
    }
}

@Composable
private fun ToggleChip(label: String, selected: Boolean, accent: Color, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (selected) accent.copy(alpha = 0.22f) else Color(0x331E293B),
        border = BorderStroke(1.dp, if (selected) accent else DlgBorder),
        modifier = Modifier.clickable(onClick = onClick),
    ) {
        Text(
            text = label,
            color = if (selected) accent else DlgMuted,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun MiniActionPill(label: String, accent: Color, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(7.dp),
        color = accent.copy(alpha = 0.16f),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.5f)),
        modifier = Modifier.clickable(onClick = onClick),
    ) {
        Text(
            text = label,
            color = accent,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.5.dp),
        )
    }
}

private fun formatTimestamp(epochMillis: Long): String =
    SimpleDateFormat("MMM d, HH:mm", Locale.US).format(Date(epochMillis))
