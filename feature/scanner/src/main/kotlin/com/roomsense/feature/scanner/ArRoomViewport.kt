package com.roomsense.feature.scanner

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.google.ar.core.Config
import com.google.ar.core.Plane
import com.google.android.filament.RenderableManager
import com.roomsense.core.sensors.ArCoreInstallState
import com.roomsense.core.sensors.SensorFrame
import com.roomsense.core.spatial.DetectedPlane
import com.roomsense.core.spatial.DiffMode
import com.roomsense.core.spatial.HumanPresenceKind
import com.roomsense.core.spatial.MapLayer
import com.roomsense.core.spatial.Pose3D
import com.roomsense.core.spatial.RfNodeKind
import com.roomsense.core.spatial.RoomMapSnapshot
import com.roomsense.core.spatial.TrackingQuality
import com.roomsense.core.spatial.Vec3
import com.roomsense.core.spatial.VoxelDiffStatus
import com.roomsense.core.spatial.VoxelVisualBucket
import com.roomsense.sensor.visionhuman.CapturedYuvFrame
import com.roomsense.sensor.visionhuman.HumanAvatarStyle
import com.roomsense.sensor.visionhuman.PoseLandmarkIndex
import com.roomsense.sensor.visionhuman.YuvCameraExtractor
import com.roomsense.sensor.visual.ArCoreDepthExtractor
import io.github.sceneview.ar.ARSceneView
import io.github.sceneview.math.Position
import io.github.sceneview.math.Scale
import io.github.sceneview.math.Size
import io.github.sceneview.rememberEngine
import io.github.sceneview.rememberMaterialLoader
import io.github.sceneview.rememberModelInstance
import io.github.sceneview.rememberModelLoader
import java.util.Locale
import kotlin.math.max

private const val POSE_THROTTLE_NANOS = 50_000_000L    // 20 Hz pose extraction
private const val DEPTH_THROTTLE_NANOS = 160_000_000L  // ~6 Hz Raw/Auto depth extraction
private const val PLANES_THROTTLE_NANOS = 200_000_000L // 5 Hz plane snapshot copy
private const val VISION_THROTTLE_NANOS = 125_000_000L // ~8 Hz camera extraction for MediaPipe pose

/**
 * Live ARCore camera viewport hosted via SceneView 4.x (`ARSceneView`).
 *
 * Threading rule: SceneView invokes `onSessionUpdated` on the main/render-submission thread while
 * Filament owns its native GL/Vulkan thread. Keep work here strictly lightweight: copy throttled
 * immutable [Pose3D], [DetectedPlane], and [SensorFrame.RawDepth] buffers (closing ARCore `Image`
 * handles immediately) and dispatch voxel fusion to `@SpatialFusionDispatcher`.
 */
@Composable
internal fun ArRoomViewport(
    state: ScannerUiState,
    canAcceptDepthFrame: () -> Boolean,
    canAcceptCameraFrame: () -> Boolean,
    onFrameExtracted: (Pose3D, List<DetectedPlane>?, TrackingQuality, String?) -> Unit,
    onDepthFrameExtracted: (SensorFrame.RawDepth) -> Unit,
    onCameraFrameExtracted: (CapturedYuvFrame) -> Unit,
    onDepthSupportDetected: (rawDepth: Boolean, automaticDepth: Boolean) -> Unit,
    onTrackingFailureChanged: (String?) -> Unit,
    onSessionFailed: (String) -> Unit,
    onRequestCameraPermission: () -> Unit,
    onInstallArCore: () -> Unit,
    onSwitchToDemoOrbit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val canMountAr = !LocalInspectionMode.current &&
        state.permissions.hasCamera &&
        state.capabilities.hasCamera &&
        state.capabilities.arCoreInstallState == ArCoreInstallState.SUPPORTED_INSTALLED &&
        state.arSessionError == null

    if (!canMountAr) {
        ArUnavailableFallback(
            state = state,
            onRequestCameraPermission = onRequestCameraPermission,
            onInstallArCore = onInstallArCore,
            onSwitchToDemoOrbit = onSwitchToDemoOrbit,
            modifier = modifier,
        )
        return
    }

    val latestOnFrame by rememberUpdatedState(onFrameExtracted)
    val latestOnDepthFrame by rememberUpdatedState(onDepthFrameExtracted)
    val latestOnCameraFrame by rememberUpdatedState(onCameraFrameExtracted)
    val latestOnDepthSupport by rememberUpdatedState(onDepthSupportDetected)
    val latestOnFailure by rememberUpdatedState(onTrackingFailureChanged)
    val latestOnSessionFailed by rememberUpdatedState(onSessionFailed)
    val latestCanAcceptDepth by rememberUpdatedState(canAcceptDepthFrame)
    val latestCanAcceptCamera by rememberUpdatedState(canAcceptCameraFrame)
    val latestPaused by rememberUpdatedState(state.isScanningPaused)

    // [0] pose, [1] planes, [2] depth attempt, [3] depth ts, [4] vision attempt, [5] vision ts
    val throttleStamps = remember { longArrayOf(0L, 0L, 0L, 0L, 0L, 0L) }
    // [0] rawDepthSupported, [1] automaticDepthSupported
    val depthFlags = remember { booleanArrayOf(false, false) }

    val engine = rememberEngine()
    val materialLoader = rememberMaterialLoader(engine)
    val modelLoader = rememberModelLoader(engine)

    val axisXMat = remember(materialLoader) { materialLoader.createUnlitColorInstance(Color(0xFFF87171)) }
    val axisYMat = remember(materialLoader) { materialLoader.createUnlitColorInstance(Color(0xFF34D399)) }
    val axisZMat = remember(materialLoader) { materialLoader.createUnlitColorInstance(Color(0xFF38BDF8)) }

    // Semi-transparent AR voxel shell so the live camera feed remains legible underneath.
    val voxelOverlayMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0x3D38BDF8), 0f, 0.75f) }
    val voxelAcousticMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0x522DD4BF), 0f, 0.65f) }
    val voxelDimMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0x1E64748B), 0f, 0.85f) }
    val addedMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0xB834D399), 0f, 0.45f) }
    val addedWireMat = remember(materialLoader) { materialLoader.createUnlitColorInstance(Color(0xFF6EE7B7)) }
    val removedMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0x6EF87171), 0f, 0.55f) }
    val disturbedMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0xCCFBBF24), 0.08f, 0.30f) }

    // Phase 3 RF / Wi-Fi / Geomagnetic overlay materials
    val rfBleCoreMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0xE638BDF8), 0.1f, 0.25f) }
    val rfBleHaloMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0x2238BDF8), 0f, 0.9f) }
    val rfPersonalCoreMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0xE6FB7185), 0.1f, 0.25f) }
    val rfRttCoreMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0xE6A78BFA), 0.1f, 0.25f) }
    val heatStrongMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0x3334D399), 0f, 0.9f) }
    val heatMidMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0x33FBBF24), 0f, 0.9f) }
    val heatWeakMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0x33F87171), 0f, 0.9f) }
    val heatAnomalyMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0x7AE879F9), 0f, 0.7f) }
    val magNominalMat = remember(materialLoader) { materialLoader.createUnlitColorInstance(Color(0xAA60A5FA)) }
    val magAnomalyMat = remember(materialLoader) { materialLoader.createUnlitColorInstance(Color(0xFFF43F5E)) }
    val acousticEchoCoreMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0xE02DD4BF), 0.1f, 0.25f) }
    val acousticEchoHaloMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0x2E2DD4BF), 0f, 0.85f) }
    val acousticDisturbHaloMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0x3DFBBF24), 0f, 0.85f) }
    val acousticRayMat = remember(materialLoader) { materialLoader.createUnlitColorInstance(Color(0x402DD4BF)) }

    // Phase 5 human avatar materials (subtle translucent frosted-glass in Live AR so real people stay visible)
    val humanLosBodyMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0x9ECCE3F8), 0.04f, 0.45f) }
    val humanLosGhostMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0x52BAE6FD), 0f, 0.60f) }
    val humanNlosBodyMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0x66FBBF24), 0f, 0.60f) }
    val humanLosRingMat = remember(materialLoader) { materialLoader.createUnlitColorInstance(Color(0xCC7DD3FC)) }
    val humanNlosRingMat = remember(materialLoader) { materialLoader.createUnlitColorInstance(Color(0xCCFBBF24)) }

    val snap: RoomMapSnapshot = state.mapSnapshot
    val latestCamPosState = rememberUpdatedState(snap.devicePoseGrid.position)
    val showLiveOverlay = !snap.isDemoRoomLoaded && !state.replayState.isReplaying && !state.isImportedArchiveLoaded
    val showDiff = showLiveOverlay &&
        MapLayer.CHANGE_DIFF in state.enabledLayers &&
        snap.hasBaseline &&
        snap.diffMode != DiffMode.BASELINE_ONLY
    val disturbedClusters = remember(snap.changeClusters, showDiff) {
        if (showDiff) snap.changeClusters.filter { it.status == VoxelDiffStatus.DISTURBED } else emptyList()
    }
    val showAcoustic = showLiveOverlay &&
        MapLayer.ACOUSTIC_WAVES in state.enabledLayers &&
        snap.acousticMarkers.isNotEmpty()
    val hasAcousticDisturbance = remember(snap.acousticMarkers, showAcoustic) {
        showAcoustic && snap.acousticMarkers.any { it.isDisturbance }
    }
    val showHumans = showLiveOverlay &&
        MapLayer.HUMAN_MODELS in state.enabledLayers &&
        snap.humans.isNotEmpty()
    val hasNlosHumans = remember(snap.humans, showHumans) {
        showHumans && snap.humans.any { it.kind == HumanPresenceKind.INFERRED_NLOS_SILHOUETTE }
    }
    val avatarStyle = state.humanVisionState.config.avatarStyle
    val pulseScale = rememberDisturbancePulse(
        active = disturbedClusters.isNotEmpty() || hasAcousticDisturbance || hasNlosHumans,
    )

    ARSceneView(
        modifier = modifier.fillMaxSize(),
        engine = engine,
        materialLoader = materialLoader,
        modelLoader = modelLoader,
        planeRenderer = MapLayer.VISUAL_PLANES in state.enabledLayers,
        sessionConfiguration = { session, config ->
            val rawDepth = runCatching {
                session.isDepthModeSupported(Config.DepthMode.RAW_DEPTH_ONLY)
            }.getOrDefault(false)
            val autoDepth = runCatching {
                session.isDepthModeSupported(Config.DepthMode.AUTOMATIC)
            }.getOrDefault(false)
            depthFlags[0] = rawDepth
            depthFlags[1] = autoDepth
            latestOnDepthSupport(rawDepth, autoDepth)

            config.depthMode = when {
                rawDepth -> Config.DepthMode.RAW_DEPTH_ONLY
                autoDepth -> Config.DepthMode.AUTOMATIC
                else -> Config.DepthMode.DISABLED
            }
            config.planeFindingMode = Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL
            config.updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
            config.focusMode = Config.FocusMode.AUTO
            config.lightEstimationMode = Config.LightEstimationMode.ENVIRONMENTAL_HDR
        },
        onTrackingFailureChanged = { reason ->
            latestOnFailure(reason.toUserGuidance())
        },
        onSessionFailed = { exception ->
            latestOnSessionFailed(exception.message ?: "Failed to start ARCore session")
        },
        onSessionUpdated = { session, frame ->
            val ts = frame.timestamp
            if (ts == 0L || ts - throttleStamps[0] < POSE_THROTTLE_NANOS) return@ARSceneView
            throttleStamps[0] = ts

            val camera = frame.camera
            val failure = camera.trackingFailureReason
            val quality = camera.trackingState.toTrackingQuality(failure)
            val pose3d = camera.displayOrientedPose.toPose3D(ts, quality)

            var planesCopy: List<DetectedPlane>? = null
            if (ts - throttleStamps[1] >= PLANES_THROTTLE_NANOS) {
                throttleStamps[1] = ts
                val camY = camera.pose.ty()
                val allPlanes = session.getAllTrackables(Plane::class.java)
                val mapped = ArrayList<DetectedPlane>(allPlanes.size)
                for (plane in allPlanes) {
                    plane.toDetectedPlaneOrNull(ts, camY)?.let(mapped::add)
                }
                planesCopy = mapped
            }

            latestOnFrame(pose3d, planesCopy, quality, failure.toUserGuidance())

            // Throttled Raw/Automatic depth extraction (~6 Hz), skipped while paused or worker busy.
            val hasAnyDepth = depthFlags[0] || depthFlags[1]
            if (hasAnyDepth &&
                !latestPaused &&
                quality == TrackingQuality.TRACKING &&
                ts - throttleStamps[2] >= DEPTH_THROTTLE_NANOS &&
                latestCanAcceptDepth()
            ) {
                throttleStamps[2] = ts
                val depthFrame = ArCoreDepthExtractor.extractLatest(
                    frame = frame,
                    preferRawDepth = depthFlags[0],
                    supportsAutomaticDepth = depthFlags[1],
                    lastDepthTimestampNanos = throttleStamps[3],
                )
                if (depthFrame != null) {
                    throttleStamps[3] = depthFrame.timestampNanos
                    latestOnDepthFrame(depthFrame)
                }
            }

            // Throttled compact YUV_420_888 camera copy (~8 Hz) for MediaPipe pose & masking.
            // Gate skips Frame.acquireCameraImage() entirely when disabled, busy, or model missing.
            if (quality == TrackingQuality.TRACKING &&
                ts - throttleStamps[4] >= VISION_THROTTLE_NANOS &&
                latestCanAcceptCamera()
            ) {
                throttleStamps[4] = ts
                val yuv = YuvCameraExtractor.extractSubsampled(
                    frame = frame,
                    lastTimestampNanos = throttleStamps[5],
                )
                if (yuv != null) {
                    throttleStamps[5] = yuv.timestampNanos
                    latestOnCameraFrame(yuv)
                }
            }
        },
    ) {
        val alignment = snap.originAlignment

        // 1. Unified ROOM_WORLD origin triad projected back into live ARCORE_WORLD space.
        if (showLiveOverlay && MapLayer.WORLD_AXES in state.enabledLayers) {
            val origin = alignment.toArCorePoint(Vec3.ZERO).toScenePosition()
            val tipX = alignment.toArCorePoint(Vec3(0.45f, 0f, 0f)).toScenePosition()
            val tipY = alignment.toArCorePoint(Vec3(0f, 0.45f, 0f)).toScenePosition()
            val tipZ = alignment.toArCorePoint(Vec3(0f, 0f, 0.45f)).toScenePosition()

            SphereNode(radius = 0.022f, position = origin, materialInstance = axisZMat)
            LineNode(start = origin, end = tipX, materialInstance = axisXMat)
            LineNode(start = origin, end = tipY, materialInstance = axisYMat)
            LineNode(start = origin, end = tipZ, materialInstance = axisZMat)
        }

        // 2. Translucent greedy-meshed voxel shell (already in ARCORE_WORLD — rendered at identity).
        if (showLiveOverlay && MapLayer.VOXELS in state.enabledLayers) {
            val meshes = if (snap.diffMode == DiffMode.BASELINE_ONLY && snap.hasBaseline) {
                snap.baselineMeshes
            } else {
                snap.chunkMeshes
            }
            val dimmed = snap.diffMode == DiffMode.COMPARE_DIFF && snap.hasBaseline
            for (mesh in meshes) {
                if (mesh.isEmpty) continue
                val mat = when {
                    dimmed -> voxelDimMat
                    mesh.bucket == VoxelVisualBucket.ACOUSTIC_FILL -> voxelAcousticMat
                    else -> voxelOverlayMat
                }
                key(mesh.chunkPackedKey, mesh.bucket.ordinal, mesh.dirtyVersion) {
                    val geometry = rememberVoxelGeometry(engine, mesh)
                    if (geometry != null) {
                        MeshNode(
                            primitiveType = RenderableManager.PrimitiveType.TRIANGLES,
                            vertexBuffer = geometry.vertexBuffer,
                            indexBuffer = geometry.indexBuffer,
                            boundingBox = geometry.boundingBox,
                            materialInstance = mat,
                            apply = {
                                isShadowCaster = false
                                isShadowReceiver = false
                            },
                        )
                    }
                }
            }
        }

        // 3. Dynamic Delta Layer directly anchored in ARCORE_WORLD (no per-frame coordinate conversion).
        if (showDiff) {
            val addedMesh = snap.diffMeshes.addedMesh
            if (addedMesh != null && !addedMesh.isEmpty) {
                key("ar_diff_added", addedMesh.dirtyVersion) {
                    val geometry = rememberVoxelGeometry(engine, addedMesh)
                    if (geometry != null) {
                        MeshNode(
                            primitiveType = RenderableManager.PrimitiveType.TRIANGLES,
                            vertexBuffer = geometry.vertexBuffer,
                            indexBuffer = geometry.indexBuffer,
                            boundingBox = geometry.boundingBox,
                            materialInstance = addedMat,
                            apply = {
                                isShadowCaster = false
                                isShadowReceiver = false
                            },
                        )
                    }
                }
            }

            val removedMesh = snap.diffMeshes.removedMesh
            if (removedMesh != null && !removedMesh.isEmpty) {
                key("ar_diff_removed", removedMesh.dirtyVersion) {
                    val geometry = rememberVoxelGeometry(engine, removedMesh)
                    if (geometry != null) {
                        MeshNode(
                            primitiveType = RenderableManager.PrimitiveType.TRIANGLES,
                            vertexBuffer = geometry.vertexBuffer,
                            indexBuffer = geometry.indexBuffer,
                            boundingBox = geometry.boundingBox,
                            materialInstance = removedMat,
                            apply = {
                                isShadowCaster = false
                                isShadowReceiver = false
                            },
                        )
                    }
                }
            }

            for (cluster in snap.changeClusters) {
                if (cluster.status != VoxelDiffStatus.ADDED) continue
                val edges = remember(cluster.id, cluster.minBoundGrid, cluster.maxBoundGrid) {
                    aabbWireframeEdges(cluster.minBoundGrid, cluster.maxBoundGrid)
                }
                key("ar_aabb_${cluster.id}") {
                    for (eIdx in edges.indices) {
                        val (a, b) = edges[eIdx]
                        LineNode(start = a, end = b, materialInstance = addedWireMat)
                    }
                }
            }

            for (cluster in disturbedClusters) {
                key("ar_dist_${cluster.id}") {
                    val span = cluster.maxBoundGrid - cluster.minBoundGrid
                    val baseRadius = (max(max(span.x, span.y), span.z) * 0.65f).coerceIn(0.09f, 0.40f)
                    SphereNode(
                        radius = baseRadius,
                        position = cluster.centroidGrid.toScenePosition(),
                        scale = Scale(pulseScale),
                        materialInstance = disturbedMat,
                        apply = {
                            isShadowCaster = false
                            isShadowReceiver = false
                        },
                    )
                }
            }
        }

        // 4. Phase 3 floating BLE / Wi-Fi RTT emitter nodes anchored in ARCORE_WORLD
        if (showLiveOverlay && MapLayer.BLE_RADAR in state.enabledLayers) {
            for (node in snap.rfNodes) {
                key("ar_rf_${node.id}") {
                    val pos = node.estimatedPosition.toScenePosition()
                    val coreMat = when {
                        node.kind == RfNodeKind.WIFI_RTT -> rfRttCoreMat
                        node.isPersonalDeviceHint -> rfPersonalCoreMat
                        else -> rfBleCoreMat
                    }
                    val labelColor = when {
                        node.kind == RfNodeKind.WIFI_RTT -> android.graphics.Color.rgb(196, 181, 253)
                        node.isPersonalDeviceHint -> android.graphics.Color.rgb(253, 164, 175)
                        else -> android.graphics.Color.rgb(186, 230, 253)
                    }
                    val haloRadius = node.uncertaintyRadiusMeters.coerceIn(0.20f, 1.35f)
                    SphereNode(
                        radius = 0.06f,
                        position = pos,
                        materialInstance = coreMat,
                        apply = { isShadowCaster = false },
                    )
                    SphereNode(
                        radius = 1.0f,
                        position = pos,
                        scale = Scale(haloRadius),
                        materialInstance = rfBleHaloMat,
                        apply = {
                            isShadowCaster = false
                            isShadowReceiver = false
                        },
                    )
                    val labelText = String.format(
                        Locale.US,
                        "%s\n%d dBm · ±%.1fm",
                        node.label,
                        node.filteredRssiDbm.toInt(),
                        node.uncertaintyRadiusMeters,
                    )
                    TextNode(
                        text = labelText,
                        fontSize = 32f,
                        textColor = labelColor,
                        widthMeters = 0.56f,
                        position = Position(pos.x, pos.y + 0.16f, pos.z),
                        cameraPositionProvider = { latestCamPosState.value.toScenePosition() },
                    )
                }
            }
        }

        // 5. Phase 3 volumetric Wi-Fi RSSI heatmap slabs in ARCORE_WORLD
        if (showLiveOverlay && MapLayer.RF_HEATMAP in state.enabledLayers) {
            for (cell in snap.wifiHeatmapCells) {
                key("ar_wifi_${cell.packedKey}") {
                    val mat = when {
                        cell.isShadowAnomaly -> heatAnomalyMat
                        cell.rssiDbm >= -56f -> heatStrongMat
                        cell.rssiDbm >= -70f -> heatMidMat
                        else -> heatWeakMat
                    }
                    CubeNode(
                        size = Size(0.42f, 0.08f, 0.42f),
                        position = cell.centerGrid.toScenePosition(),
                        materialInstance = mat,
                        apply = {
                            isShadowCaster = false
                            isShadowReceiver = false
                        },
                    )
                }
            }
        }

        // 6. Phase 3 geomagnetic 3-axis vectors in ARCORE_WORLD
        if (showLiveOverlay && MapLayer.MAGNETIC_FIELD in state.enabledLayers) {
            for (sample in snap.magneticSamples) {
                key("ar_mag_${sample.packedKey}") {
                    val start = sample.centerGrid
                    val dir = sample.fieldMicroTesla.normalized()
                    val len = ((sample.magnitudeMicroTesla / 45f) * 0.22f).coerceIn(0.12f, 0.36f)
                    val tip = start + dir * len
                    LineNode(
                        start = start.toScenePosition(),
                        end = tip.toScenePosition(),
                        materialInstance = if (sample.isAnomaly) magAnomalyMat else magNominalMat,
                    )
                }
            }
        }

        // 7. Phase 4 FMCW acoustic echo returns & pulsing NLOS disturbance markers in ARCORE_WORLD
        if (showAcoustic) {
            snap.acousticMarkers.forEachIndexed { idx, marker ->
                val stableKey = marker.id.ifEmpty { "echo_$idx" }
                key("ar_ac_$stableKey") {
                    val pos = marker.position.toScenePosition()
                    val coreMat = if (marker.isDisturbance) disturbedMat else acousticEchoCoreMat
                    val haloScale = if (marker.isDisturbance) {
                        (0.18f + 0.14f * marker.variance.coerceIn(0f, 1.2f)) * pulseScale
                    } else {
                        0.10f + 0.06f * marker.strength.coerceIn(0f, 1f)
                    }
                    SphereNode(
                        radius = if (marker.isDisturbance) 0.06f else 0.04f,
                        position = pos,
                        materialInstance = coreMat,
                        apply = { isShadowCaster = false },
                    )
                    SphereNode(
                        radius = 1.0f,
                        position = pos,
                        scale = Scale(haloScale),
                        materialInstance = if (marker.isDisturbance) acousticDisturbHaloMat else acousticEchoHaloMat,
                        apply = {
                            isShadowCaster = false
                            isShadowReceiver = false
                        },
                    )
                    marker.originGrid?.let { orig ->
                        LineNode(
                            start = orig.toScenePosition(),
                            end = pos,
                            materialInstance = acousticRayMat,
                        )
                    }
                }
            }
        }

        // 8. Phase 5 non-intrusive generic humanoid avatars anchored in ARCORE_WORLD
        if (showHumans) {
            val topLabelIds = remember(snap.humans) {
                snap.humans.sortedByDescending { it.confidence }.take(6).mapTo(HashSet()) { it.trackId }
            }
            for (human in snap.humans) {
                key("ar_human_${human.trackId}") {
                    val isNlos = human.kind == HumanPresenceKind.INFERRED_NLOS_SILHOUETTE
                    val hasFullPose = human.landmarksGrid.size >= PoseLandmarkIndex.COUNT
                    val useArticulated = !isNlos && hasFullPose && avatarStyle == HumanAvatarStyle.ARTICULATED_RIG
                    val ringMat = if (isNlos) humanNlosRingMat else humanLosRingMat
                    val ringRadius = (human.haloRadiusMeters.coerceIn(0.32f, 1.15f)) *
                        if (isNlos) (0.94f + (pulseScale - 1f) * 0.45f) else 1f
                    val ringSegs = remember(human.rootPose.position, ringRadius) {
                        HumanAvatarRig.floorRingSegments(human.rootPose.position, ringRadius, segments = 20)
                    }
                    for (sIdx in ringSegs.indices) {
                        val (a, b) = ringSegs[sIdx]
                        LineNode(start = a.toScenePosition(), end = b.toScenePosition(), materialInstance = ringMat)
                    }

                    if (useArticulated) {
                        val bodyMat = if (human.isOccluded) humanLosGhostMat else humanLosBodyMat
                        val rig = remember(human.landmarksGrid, human.estimatedHeightMeters) {
                            HumanAvatarRig.buildFromLandmarks(
                                landmarks = human.landmarksGrid,
                                scaleHint = human.estimatedHeightMeters / 1.70f,
                            )
                        }
                        key(human.isOccluded) {
                            for (bone in rig.bones) {
                                key(bone.id) {
                                    CylinderNode(
                                        radius = 1f,
                                        height = 1f,
                                        sideCount = 12,
                                        position = bone.midpoint.toScenePosition(),
                                        rotation = bone.rotation.toSceneRotation(),
                                        scale = Scale(bone.radiusX, bone.length, bone.radiusZ),
                                        materialInstance = bodyMat,
                                        apply = { isShadowCaster = false; isShadowReceiver = false },
                                    )
                                }
                            }
                            for (joint in rig.joints) {
                                key(joint.id) {
                                    SphereNode(
                                        radius = 1f,
                                        position = joint.center.toScenePosition(),
                                        rotation = joint.rotation.toSceneRotation(),
                                        scale = Scale(joint.radiusX, joint.radiusY, joint.radiusZ),
                                        materialInstance = bodyMat,
                                        apply = { isShadowCaster = false; isShadowReceiver = false },
                                    )
                                }
                            }
                        }
                    } else {
                        val assetPath = if (isNlos) HUMANOID_GLB_NLOS else HUMANOID_GLB_LOS
                        val modelInstance = rememberModelInstance(modelLoader, assetPath)
                        val heightM = human.estimatedHeightMeters.coerceIn(1.25f, 2.02f)
                        if (modelInstance != null) {
                            ModelNode(
                                modelInstance = modelInstance,
                                autoAnimate = false,
                                scaleToUnits = heightM,
                                centerOrigin = Position(0f, -1f, 0f),
                                position = human.rootPose.position.toScenePosition(),
                                rotation = human.rootPose.rotation.toSceneRotation(),
                                apply = { isShadowCaster = false; isShadowReceiver = false },
                            )
                        } else {
                            val fallbackMat = if (isNlos) humanNlosBodyMat else humanLosBodyMat
                            val fallbackRig = remember(human.rootPose, heightM) {
                                HumanAvatarRig.buildStandingSilhouette(human.rootPose, heightM)
                            }
                            for (bone in fallbackRig.bones) {
                                key(bone.id) {
                                    CylinderNode(
                                        radius = 1f,
                                        height = 1f,
                                        sideCount = 12,
                                        position = bone.midpoint.toScenePosition(),
                                        rotation = bone.rotation.toSceneRotation(),
                                        scale = Scale(bone.radiusX, bone.length, bone.radiusZ),
                                        materialInstance = fallbackMat,
                                        apply = { isShadowCaster = false; isShadowReceiver = false },
                                    )
                                }
                            }
                            for (joint in fallbackRig.joints) {
                                key(joint.id) {
                                    SphereNode(
                                        radius = 1f,
                                        position = joint.center.toScenePosition(),
                                        rotation = joint.rotation.toSceneRotation(),
                                        scale = Scale(joint.radiusX, joint.radiusY, joint.radiusZ),
                                        materialInstance = fallbackMat,
                                        apply = { isShadowCaster = false; isShadowReceiver = false },
                                    )
                                }
                            }
                        }
                    }

                    if (human.trackId in topLabelIds) {
                        val labelY = HumanAvatarRig.labelAnchorY(human)
                        val labelText = if (isNlos) {
                            String.format(
                                Locale.US,
                                "%s · NLOS %d%%",
                                human.trackId,
                                (human.confidence * 100f).toInt(),
                            )
                        } else {
                            String.format(
                                Locale.US,
                                "%s · %s",
                                human.trackId,
                                human.postureLabel,
                            )
                        }
                        TextNode(
                            text = labelText,
                            fontSize = 30f,
                            textColor = if (isNlos) {
                                android.graphics.Color.rgb(253, 230, 138)
                            } else {
                                android.graphics.Color.rgb(186, 230, 253)
                            },
                            widthMeters = 0.54f,
                            position = Position(human.rootPose.position.x, labelY, human.rootPose.position.z),
                            cameraPositionProvider = { latestCamPosState.value.toScenePosition() },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ArUnavailableFallback(
    state: ScannerUiState,
    onRequestCameraPermission: () -> Unit,
    onInstallArCore: () -> Unit,
    onSwitchToDemoOrbit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val (headline, body, primaryLabel, primaryAction) = when {
        LocalInspectionMode.current -> FallbackCopy(
            "ARCore Viewport Preview",
            "Live AR camera feed runs on a physical ARCore-capable device.",
            "Open 3D Demo",
            onSwitchToDemoOrbit,
        )
        state.arSessionError != null -> FallbackCopy(
            "AR Session Interrupted",
            state.arSessionError,
            "Open 3D Orbit Demo",
            onSwitchToDemoOrbit,
        )
        state.capabilities.supportsSensorFusionFallback && !state.permissions.hasCamera -> FallbackCopy(
            "Camera Permission Required",
            "Grant Camera access to start live Sensor-Fusion scanning.",
            "Grant Camera Access",
            onRequestCameraPermission,
        )
        !state.capabilities.hasCamera ||
            state.capabilities.arCoreInstallState == ArCoreInstallState.UNSUPPORTED_DEVICE -> FallbackCopy(
            "ARCore Not Supported",
            "This device or emulator lacks Google Play Services for AR.",
            "Open 3D Demo Room",
            onSwitchToDemoOrbit,
        )
        state.capabilities.arCoreInstallState == ArCoreInstallState.SUPPORTED_NEEDS_INSTALL_OR_UPDATE -> FallbackCopy(
            "ARCore Update Required",
            "Install or update Google Play Services for AR to enable 6-DoF visual-inertial SLAM and Depth API scanning.",
            "Install / Update ARCore",
            onInstallArCore,
        )
        state.capabilities.arCoreInstallState == ArCoreInstallState.CHECKING -> FallbackCopy(
            "Checking ARCore Support…",
            "Probing camera, ARCore availability, RF radios, microphone array, and inertial sensors.",
            "Open 3D Demo Room",
            onSwitchToDemoOrbit,
        )
        !state.permissions.hasCamera -> FallbackCopy(
            "Camera Permission Required",
            "Grant Camera access to run live ARCore room scanning, or explore the synthetic room in 3D Orbit mode.",
            "Grant Camera Access",
            onRequestCameraPermission,
        )
        else -> FallbackCopy(
            "ARCore Standby",
            "Preparing visual-inertial tracking.",
            "Open 3D Demo Room",
            onSwitchToDemoOrbit,
        )
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.radialGradient(
                    colors = listOf(Color(0xFF132030), Color(0xFF0A0F16)),
                ),
            ),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp),
            shape = RoundedCornerShape(20.dp),
            color = Color(0xD90F1722),
            border = BorderStroke(1.dp, Color(0x3364748B)),
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(
                    imageVector = RoomSenseIcons.Camera,
                    contentDescription = null,
                    tint = Color(0xFF38BDF8),
                    modifier = Modifier.size(36.dp),
                )
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = headline,
                    style = MaterialTheme.typography.titleMedium,
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = body,
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF94A3B8),
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(18.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = primaryAction,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF38BDF8),
                            contentColor = Color(0xFF04131E),
                        ),
                    ) {
                        Text(primaryLabel, fontWeight = FontWeight.SemiBold)
                    }
                    if (primaryAction !== onSwitchToDemoOrbit) {
                        OutlinedButton(
                            onClick = onSwitchToDemoOrbit,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, Color(0x4464748B)),
                        ) {
                            Text("3D Demo", color = Color.White)
                        }
                    }
                }
            }
        }
    }
}

private data class FallbackCopy(
    val headline: String,
    val body: String,
    val primaryLabel: String,
    val primaryAction: () -> Unit,
)
