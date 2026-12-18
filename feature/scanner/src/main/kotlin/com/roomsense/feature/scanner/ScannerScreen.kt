package com.roomsense.feature.scanner

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.roomsense.core.export.SavedFileEntry
import com.roomsense.core.permissions.PermissionGateDialog
import com.roomsense.core.permissions.PermissionGroup
import com.roomsense.core.permissions.findActivity

@Composable
fun ScannerScreen(
    modifier: Modifier = Modifier,
    viewModel: ScannerViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val activity = context.findActivity()
    val lifecycleOwner = LocalLifecycleOwner.current

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        viewModel.onPermissionsResult(results.keys, activity)
    }

    var pendingSaveAs by remember { mutableStateOf<SavedFileEntry?>(null) }
    val saveAsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("*/*"),
    ) { uri ->
        val entry = pendingSaveAs
        pendingSaveAs = null
        if (uri != null && entry != null) {
            viewModel.copyFileToUri(entry.path, uri, entry.name)
        }
    }

    val importJsonLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) viewModel.importJsonFromUri(uri)
    }

    val importRecordingLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) viewModel.importRecordingFromUri(uri)
    }

    DisposableEffect(lifecycleOwner, activity) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> viewModel.onScreenResumed(activity)
                Lifecycle.Event.ON_PAUSE -> viewModel.onScreenPaused()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            viewModel.onScreenPaused()
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        when (state.viewportMode) {
            ViewportMode.LIVE_AR -> if (
                state.isSensorFusionMode &&
                state.permissions.hasCamera &&
                state.capabilities.hasCamera
            ) {
                Camera2SensorViewport(
                    state = state,
                    canAcceptDepthFrame = viewModel::canAcceptDepthFrame,
                    canAcceptCameraFrame = viewModel::canAcceptCameraFrame,
                    onDepthFrameExtracted = viewModel::onDepthFrameExtracted,
                    onCameraFrameExtracted = viewModel::onCameraFrameExtracted,
                    onNudgeStep = viewModel::nudgeSensorFusionStep,
                )
            } else {
                ArRoomViewport(
                    state = state,
                    canAcceptDepthFrame = viewModel::canAcceptDepthFrame,
                    canAcceptCameraFrame = viewModel::canAcceptCameraFrame,
                    onFrameExtracted = viewModel::onArFrameExtracted,
                    onDepthFrameExtracted = viewModel::onDepthFrameExtracted,
                    onCameraFrameExtracted = viewModel::onCameraFrameExtracted,
                    onDepthSupportDetected = viewModel::onDepthSupportDetected,
                    onTrackingFailureChanged = viewModel::onTrackingFailureChanged,
                    onSessionFailed = viewModel::onArSessionFailed,
                    onRequestCameraPermission = {
                        val missing = state.permissions.missingFor(PermissionGroup.CAMERA)
                        if (missing.isNotEmpty()) {
                            permissionLauncher.launch(missing.toTypedArray())
                        } else {
                            viewModel.setPermissionsDialogVisible(true)
                        }
                    },
                    onInstallArCore = { viewModel.requestArCoreInstall(activity) },
                    onSwitchToDemoOrbit = viewModel::continueInDemoMode,
                )
            }

            ViewportMode.ORBIT_3D -> OrbitRoomViewport(
                snapshot = state.mapSnapshot,
                enabledLayers = state.enabledLayers,
                avatarStyle = state.humanVisionState.config.avatarStyle,
                cameraPreset = state.orbitCameraPreset,
                resetToken = state.orbitResetToken,
            )
        }

        ScannerHud(
            state = state,
            onSelectMode = viewModel::setViewportMode,
            onOpenPermissions = { viewModel.setPermissionsDialogVisible(true) },
            onOpenDiagnostics = { viewModel.setDiagnosticsSheetVisible(true) },
            onSensorPillClick = viewModel::onSensorPillClicked,
            onOpenChangeLog = { viewModel.setChangeLogDialogVisible(true) },
            onOpenRfInspector = { viewModel.setRfInspectorVisible(true) },
            onOpenAcousticInspector = { viewModel.setAcousticInspectorVisible(true) },
            onOpenHumanInspector = { viewModel.setHumanInspectorVisible(true) },
            onOpenExportDialog = viewModel::openExportDialog,
            onToggleHudHidden = viewModel::toggleHudHidden,
            onToggleMiniMap = viewModel::toggleMiniMap,
            onApplyLayerPreset = viewModel::applyLayerPreset,
            onSelectOrbitCameraPreset = viewModel::selectOrbitCameraPreset,
            onToggleLayersStrip = viewModel::toggleLayersStrip,
            onToggleLayer = viewModel::toggleLayer,
            onSelectDiffMode = viewModel::setDiffMode,
            onSelectVoxelConfig = viewModel::setVoxelResolution,
            onToggleScanningPaused = viewModel::toggleScanningPaused,
            onRecenterOrigin = viewModel::recenterOrigin,
            onCaptureBaseline = viewModel::captureBaseline,
            onSimulateDemoChange = viewModel::simulateDemoChange,
            onLoadDemoRoom = viewModel::loadDemoRoom,
            onResetOrbit = viewModel::resetOrbitCamera,
            onClearMap = viewModel::clearMap,
            onStopRecording = viewModel::stopRecording,
            onToggleReplayPause = viewModel::toggleReplayPaused,
            onRestartReplay = viewModel::restartReplay,
            onStopReplay = { viewModel.stopReplay() },
            onCycleReplaySpeed = viewModel::cycleReplaySpeed,
            onToggleReplayLoop = viewModel::toggleReplayLooping,
            onSeekReplay = viewModel::seekReplayToFraction,
        )
    }

    if (state.showPermissionsDialog) {
        PermissionGateDialog(
            snapshot = state.permissions,
            onRequestPermissions = { perms ->
                if (perms.isNotEmpty()) permissionLauncher.launch(perms.toTypedArray())
            },
            onOpenSettings = { viewModel.openAppSettings(activity) },
            onContinueInDemo = viewModel::continueInDemoMode,
            onDismiss = { viewModel.setPermissionsDialogVisible(false) },
        )
    }

    if (state.showDiagnosticsSheet) {
        SensorDiagnosticsDialog(
            pills = state.sensorPills,
            capabilities = state.capabilities,
            changeLog = state.mapSnapshot.changeLog,
            onOpenRfInspector = {
                viewModel.setDiagnosticsSheetVisible(false)
                viewModel.setRfInspectorVisible(true)
            },
            onOpenAcousticInspector = {
                viewModel.setDiagnosticsSheetVisible(false)
                viewModel.setAcousticInspectorVisible(true)
            },
            onOpenHumanInspector = {
                viewModel.setDiagnosticsSheetVisible(false)
                viewModel.setHumanInspectorVisible(true)
            },
            onManagePermissions = {
                viewModel.setDiagnosticsSheetVisible(false)
                viewModel.setPermissionsDialogVisible(true)
            },
            onDismiss = { viewModel.setDiagnosticsSheetVisible(false) },
        )
    }

    if (state.showChangeLogDialog) {
        ChangeLogDialog(
            snapshot = state.mapSnapshot,
            onCaptureBaseline = viewModel::captureBaseline,
            onClearBaseline = viewModel::clearBaseline,
            onSimulateChange = viewModel::simulateDemoChange,
            onDismiss = { viewModel.setChangeLogDialogVisible(false) },
        )
    }

    if (state.showRfInspector) {
        val hasBlePerms = state.permissions.isGranted(PermissionGroup.BLUETOOTH) &&
            state.permissions.isGranted(PermissionGroup.LOCATION_WIFI)
        val hasWifiPerms = state.permissions.isGranted(PermissionGroup.LOCATION_WIFI)
        RfInspectorDialog(
            snapshot = state.mapSnapshot,
            rfState = state.rfState,
            initialTab = state.rfInspectorTab,
            hasBlePermission = hasBlePerms,
            hasWifiPermission = hasWifiPerms,
            onRequestBlePermission = {
                val missing = (
                    state.permissions.missingFor(PermissionGroup.BLUETOOTH) +
                        state.permissions.missingFor(PermissionGroup.LOCATION_WIFI)
                    ).distinct()
                if (missing.isNotEmpty()) {
                    permissionLauncher.launch(missing.toTypedArray())
                } else {
                    viewModel.setPermissionsDialogVisible(true)
                }
            },
            onRequestWifiPermission = {
                val missing = state.permissions.missingFor(PermissionGroup.LOCATION_WIFI)
                if (missing.isNotEmpty()) {
                    permissionLauncher.launch(missing.toTypedArray())
                } else {
                    viewModel.setPermissionsDialogVisible(true)
                }
            },
            onTriggerWifiScan = viewModel::triggerWifiScanNow,
            onSelectWifiBssid = viewModel::selectWifiBssid,
            onResetRf = viewModel::resetRfHistory,
            onDismiss = { viewModel.setRfInspectorVisible(false) },
        )
    }

    if (state.showAcousticInspector) {
        AcousticInspectorDialog(
            snapshot = state.mapSnapshot,
            liveState = state.acousticState,
            capabilities = state.capabilities,
            hasAudioPermission = state.permissions.isGranted(PermissionGroup.AUDIO),
            onToggleEnabled = viewModel::toggleSonarEnabled,
            onRequestAudioPermission = {
                val missing = state.permissions.missingFor(PermissionGroup.AUDIO)
                if (missing.isNotEmpty()) {
                    permissionLauncher.launch(missing.toTypedArray())
                } else {
                    viewModel.setPermissionsDialogVisible(true)
                }
            },
            onUpdateConfig = viewModel::updateAcousticConfig,
            onResetAcoustic = viewModel::resetAcousticHistory,
            onDismiss = { viewModel.setAcousticInspectorVisible(false) },
        )
    }

    if (state.showHumanInspector) {
        HumanInspectorDialog(
            snapshot = state.mapSnapshot,
            liveState = state.humanVisionState,
            hasCameraPermission = state.permissions.hasCamera,
            onToggleEnabled = viewModel::toggleHumanVisionEnabled,
            onUpdateConfig = viewModel::updateHumanVisionConfig,
            onRecheckModels = viewModel::recheckHumanModelAssets,
            onResetTracks = viewModel::resetHumanTracks,
            onDismiss = { viewModel.setHumanInspectorVisible(false) },
        )
    }

    if (state.showExportDialog) {
        ExportReplayDialog(
            selectedTab = state.exportDialogTab,
            metrics = state.roomMetrics,
            roomName = state.exportRoomName,
            sessionName = state.recordSessionName,
            options = state.exportOptions,
            isBusy = state.isExportBusy,
            lastArtifact = state.lastExportArtifact,
            recording = state.recordingState,
            replay = state.replayState,
            savedExports = state.savedExports,
            savedRecordings = state.savedRecordings,
            storageHint = state.storageHint,
            onSelectTab = viewModel::selectExportDialogTab,
            onRoomNameChanged = viewModel::updateExportRoomName,
            onSessionNameChanged = viewModel::updateRecordSessionName,
            onUpdateOptions = viewModel::updateExportOptions,
            onExportGltf = viewModel::exportGltf,
            onExportJson = viewModel::exportJson,
            onImportJsonUri = { importJsonLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) },
            onLoadJsonFile = viewModel::importJsonFromFile,
            onToggleRecording = viewModel::toggleRecording,
            onGenerateSampleLog = viewModel::generateSampleRecording,
            onImportRecordingUri = { importRecordingLauncher.launch(arrayOf("application/octet-stream", "*/*")) },
            onStartReplay = { path -> viewModel.startReplay(path) },
            onToggleReplayPause = viewModel::toggleReplayPaused,
            onRestartReplay = viewModel::restartReplay,
            onStopReplay = { viewModel.stopReplay() },
            onCycleReplaySpeed = viewModel::cycleReplaySpeed,
            onToggleReplayLoop = viewModel::toggleReplayLooping,
            onSeekReplay = viewModel::seekReplayToFraction,
            onSaveAsFile = { entry ->
                pendingSaveAs = entry
                saveAsLauncher.launch(entry.name)
            },
            onShareFile = { path, mime, name ->
                viewModel.buildShareIntent(path, mime, name)
                    .onSuccess { intent ->
                        runCatching { context.startActivity(intent) }
                            .onFailure { viewModel.showBanner("No compatible local app available to share") }
                    }
                    .onFailure { err ->
                        viewModel.showBanner(err.message ?: "Share failed")
                    }
            },
            onDeleteFile = viewModel::deleteSavedFile,
            onDismiss = { viewModel.setExportDialogVisible(false) },
        )
    }
}
