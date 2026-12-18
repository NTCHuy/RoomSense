package com.roomsense.feature.scanner

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalInspectionMode
import com.google.android.filament.RenderableManager
import com.roomsense.core.spatial.DiffMode
import com.roomsense.core.spatial.HumanPresenceKind
import com.roomsense.core.spatial.MapLayer
import com.roomsense.core.spatial.PlaneCategory
import com.roomsense.core.spatial.RfNodeKind
import com.roomsense.core.spatial.RoomMapSnapshot
import com.roomsense.core.spatial.VoxelDiffStatus
import com.roomsense.core.spatial.VoxelVisualBucket
import com.roomsense.sensor.visionhuman.HumanAvatarStyle
import com.roomsense.sensor.visionhuman.PoseLandmarkIndex
import io.github.sceneview.SceneView
import io.github.sceneview.math.Position
import io.github.sceneview.math.Scale
import io.github.sceneview.math.Size
import io.github.sceneview.rememberCameraManipulator
import io.github.sceneview.rememberCameraNode
import io.github.sceneview.rememberEngine
import io.github.sceneview.rememberMainLightNode
import io.github.sceneview.rememberMaterialLoader
import io.github.sceneview.rememberModelInstance
import io.github.sceneview.rememberModelLoader
import java.util.Locale
import kotlin.math.max

/**
 * Free-orbit 3D room map viewer built on Google Filament via SceneView 4.x (`SceneView`).
 *
 * Renders greedy-meshed voxel chunks via [MeshNode] inside a single root `Node` transformed by
 * [RoomMapSnapshot.originAlignment] so re-centering the floor origin never rotates or re-meshes
 * the underlying discrete voxel grid.
 *
 * Note on SceneView 4.67+: pass a fixed `orbitHomePosition` (never `cameraNode.worldPosition`)
 * so the camera manipulator is not rebuilt during active orbit drags; increment [resetToken]
 * only when the user explicitly taps Reset View.
 */
/** Quick camera viewpoints for [OrbitRoomViewport] (`TOP` uses a tiny +Z offset to avoid gimbal lock). */
enum class OrbitCameraPreset(
    val shortLabel: String,
    val homePosition: Position,
    val targetPosition: Position,
) {
    ISO("Iso", Position(3.8f, 3.0f, 4.6f), Position(0f, 0.65f, 0f)),
    TOP("Top", Position(0f, 7.2f, 0.08f), Position(0f, 0.0f, 0f)),
    FRONT("Front", Position(0f, 1.85f, 5.4f), Position(0f, 0.85f, 0f)),
    SIDE("Side", Position(5.6f, 1.85f, 0f), Position(0f, 0.85f, 0f)),
}

@Composable
internal fun OrbitRoomViewport(
    snapshot: RoomMapSnapshot,
    enabledLayers: Set<MapLayer>,
    avatarStyle: HumanAvatarStyle,
    cameraPreset: OrbitCameraPreset,
    resetToken: Int,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.radialGradient(
                    colors = listOf(Color(0xFF142132), Color(0xFF0A0F16)),
                ),
            ),
    ) {
        if (LocalInspectionMode.current) {
            Text(
                text = "3D Orbit Room Viewer (Filament)",
                color = Color(0xFF94A3B8),
                modifier = Modifier.align(Alignment.Center),
            )
            return
        }

        val engine = rememberEngine()
        val materialLoader = rememberMaterialLoader(engine)
        val modelLoader = rememberModelLoader(engine)
        val cameraNode = rememberCameraNode(engine)

        // MaterialLoader owns and disposes created MaterialInstances when this viewport leaves composition.
        val gridMat = remember(materialLoader) { materialLoader.createUnlitColorInstance(Color(0x55334155)) }
        val axisXMat = remember(materialLoader) { materialLoader.createUnlitColorInstance(Color(0xFFF87171)) }
        val axisYMat = remember(materialLoader) { materialLoader.createUnlitColorInstance(Color(0xFF34D399)) }
        val axisZMat = remember(materialLoader) { materialLoader.createUnlitColorInstance(Color(0xFF38BDF8)) }

        val floorPlaneMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0x2E38BDF8), 0f, 0.9f) }
        val wallPlaneMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0x26818CF8), 0f, 0.9f) }
        val ceilingPlaneMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0x1F64748B), 0f, 0.9f) }
        val tablePlaneMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0x400EA5E9), 0f, 0.7f) }

        // Height- & modality-coded opaque PBR materials for crisp normal-shaded room geometry.
        val floorLowMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0xFF1E3A5F), 0.04f, 0.82f) }
        val midStructMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0xFF38BDF8), 0.06f, 0.58f) }
        val upperWallMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0xFF818CF8), 0.05f, 0.68f) }
        val acousticFillMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0xFF2DD4BF), 0.08f, 0.50f) }

        // Translucent / baseline materials (distinct instances because Filament locks blend mode from initial alpha).
        val dimmedStaticMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0x66475569), 0f, 0.85f) }
        val baselineMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0xFF5B8FA8), 0.05f, 0.72f) }

        // Dynamic Delta Layer materials
        val diffAddedMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0xE834D399), 0.08f, 0.42f) }
        val diffAddedWireMat = remember(materialLoader) { materialLoader.createUnlitColorInstance(Color(0xFF6EE7B7)) }
        val diffRemovedMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0x70F87171), 0f, 0.65f) }
        val diffRemovedWireMat = remember(materialLoader) { materialLoader.createUnlitColorInstance(Color(0xBBFCA5A5)) }
        val diffDisturbedMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0xCCFBBF24), 0.1f, 0.30f) }

        val pathMat = remember(materialLoader) { materialLoader.createUnlitColorInstance(Color(0xCC22D3EE)) }
        val phoneMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0xFFFFFFFF), 0.2f, 0.25f) }

        // Phase 3 RF / Wi-Fi Heatmap / Geomagnetic materials
        val rfBleCoreMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0xFF38BDF8), 0.1f, 0.25f) }
        val rfBleHaloMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0x2838BDF8), 0f, 0.9f) }
        val rfPersonalCoreMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0xFFFB7185), 0.1f, 0.25f) }
        val rfPersonalHaloMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0x2AFB7185), 0f, 0.9f) }
        val rfRttCoreMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0xFFA78BFA), 0.15f, 0.22f) }
        val rfRttHaloMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0x30A78BFA), 0f, 0.9f) }
        val rfUwbCoreMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0xFF34D399), 0.15f, 0.22f) }
        val rfUwbHaloMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0x3034D399), 0f, 0.9f) }
        val rfDropLineMat = remember(materialLoader) { materialLoader.createUnlitColorInstance(Color(0x5594A3B8)) }

        val heatStrongMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0x4D34D399), 0f, 0.9f) }
        val heatGoodMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0x4522D3EE), 0f, 0.9f) }
        val heatMidMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0x45FBBF24), 0f, 0.9f) }
        val heatWeakMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0x45FB923C), 0f, 0.9f) }
        val heatPoorMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0x45F87171), 0f, 0.9f) }
        val heatAnomalyMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0x8CE879F9), 0f, 0.7f) }

        val magNominalMat = remember(materialLoader) { materialLoader.createUnlitColorInstance(Color(0xCC60A5FA)) }
        val magAnomalyMat = remember(materialLoader) { materialLoader.createUnlitColorInstance(Color(0xFFF43F5E)) }

        // Phase 4 FMCW acoustic echo & NLOS disturbance marker materials
        val acousticEchoCoreMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0xFF2DD4BF), 0.12f, 0.25f) }
        val acousticEchoHaloMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0x362DD4BF), 0f, 0.85f) }
        val acousticRayMat = remember(materialLoader) { materialLoader.createUnlitColorInstance(Color(0x4D2DD4BF)) }
        val acousticDisturbRayMat = remember(materialLoader) { materialLoader.createUnlitColorInstance(Color(0x7AFBBF24)) }
        val acousticDisturbCoreMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0xFFFBBF24), 0.15f, 0.22f) }
        val acousticDisturbHaloMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0x42FBBF24), 0f, 0.85f) }

        // Phase 5 non-intrusive generic humanoid avatar materials (distinct opaque vs translucent blend modes)
        val humanLosBodyMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0xFFCCE3F8), 0.04f, 0.42f) }
        val humanLosJointMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0xFFE2F1FF), 0.08f, 0.32f) }
        val humanLosGhostMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0x94BAE6FD), 0f, 0.55f) }
        val humanNlosBodyMat = remember(materialLoader) { materialLoader.createColorInstance(Color(0x70FBBF24), 0f, 0.60f) }
        val humanLosRingMat = remember(materialLoader) { materialLoader.createUnlitColorInstance(Color(0xB87DD3FC)) }
        val humanNlosRingMat = remember(materialLoader) { materialLoader.createUnlitColorInstance(Color(0xCCFBBF24)) }

        val showDiff = MapLayer.CHANGE_DIFF in enabledLayers &&
            snapshot.hasBaseline &&
            snapshot.diffMode != DiffMode.BASELINE_ONLY
        val disturbedClusters = remember(snapshot.changeClusters, showDiff) {
            if (showDiff) snapshot.changeClusters.filter { it.status == VoxelDiffStatus.DISTURBED } else emptyList()
        }
        val showAcoustic = MapLayer.ACOUSTIC_WAVES in enabledLayers && snapshot.acousticMarkers.isNotEmpty()
        val hasAcousticDisturbance = remember(snapshot.acousticMarkers, showAcoustic) {
            showAcoustic && snapshot.acousticMarkers.any { it.isDisturbance }
        }
        val showHumans = MapLayer.HUMAN_MODELS in enabledLayers && snapshot.humans.isNotEmpty()
        val hasNlosHumans = remember(snapshot.humans, showHumans) {
            showHumans && snapshot.humans.any { it.kind == HumanPresenceKind.INFERRED_NLOS_SILHOUETTE }
        }
        val pulseScale = rememberDisturbancePulse(
            active = disturbedClusters.isNotEmpty() || hasAcousticDisturbance || hasNlosHumans,
        )
        val dimmedForDiff = snapshot.diffMode == DiffMode.COMPARE_DIFF && snapshot.hasBaseline

        val rootPose = snapshot.originAlignment.roomFromArCore

        SceneView(
            modifier = Modifier.fillMaxSize(),
            engine = engine,
            materialLoader = materialLoader,
            modelLoader = modelLoader,
            isOpaque = false,
            cameraNode = cameraNode,
            mainLightNode = rememberMainLightNode(engine) { intensity = 105_000f },
            cameraManipulator = rememberCameraManipulator(
                orbitHomePosition = cameraPreset.homePosition,
                targetPosition = cameraPreset.targetPosition,
                key = resetToken,
            ),
        ) {
            // 1. Metric 1 m reference floor grid & unified RGB world origin triad anchored at ROOM_WORLD (0, 0, 0)
            if (MapLayer.WORLD_AXES in enabledLayers) {
                val halfExtent = 4
                for (i in -halfExtent..halfExtent) {
                    val f = i.toFloat()
                    LineNode(
                        start = Position(f, -0.004f, -halfExtent.toFloat()),
                        end = Position(f, -0.004f, halfExtent.toFloat()),
                        materialInstance = gridMat,
                    )
                    LineNode(
                        start = Position(-halfExtent.toFloat(), -0.004f, f),
                        end = Position(halfExtent.toFloat(), -0.004f, f),
                        materialInstance = gridMat,
                    )
                }
                val origin = Position(0f, 0.005f, 0f)
                SphereNode(radius = 0.03f, position = origin, materialInstance = phoneMat)
                LineNode(start = origin, end = Position(0.85f, 0.005f, 0f), materialInstance = axisXMat)
                LineNode(start = origin, end = Position(0f, 0.85f, 0f), materialInstance = axisYMat)
                LineNode(start = origin, end = Position(0f, 0.005f, 0.85f), materialInstance = axisZMat)
            }

            // Single parent transform mapping canonical grid-root geometry into user-aligned ROOM_WORLD.
            Node(
                position = rootPose.position.toScenePosition(),
                rotation = rootPose.rotation.toSceneRotation(),
            ) {
                // 2. Detected ARCore / architectural planes rendered as crisp translucent slabs
                if (MapLayer.VISUAL_PLANES in enabledLayers) {
                    for (plane in snapshot.planes) {
                        key(plane.id) {
                            val mat = when (plane.category) {
                                PlaneCategory.FLOOR -> floorPlaneMat
                                PlaneCategory.WALL -> wallPlaneMat
                                PlaneCategory.CEILING -> ceilingPlaneMat
                                PlaneCategory.HORIZONTAL_SURFACE -> tablePlaneMat
                            }
                            CubeNode(
                                size = Size(plane.extentX, 0.008f, plane.extentZ),
                                position = plane.centerPose.position.toScenePosition(),
                                rotation = plane.centerPose.rotation.toSceneRotation(),
                                materialInstance = mat,
                                apply = {
                                    isShadowCaster = false
                                    isShadowReceiver = false
                                },
                            )
                        }
                    }
                }

                // 3. Greedy-meshed voxel chunks (or frozen Static Baseline in BASELINE_ONLY mode)
                if (MapLayer.VOXELS in enabledLayers) {
                    val activeMeshes = if (snapshot.diffMode == DiffMode.BASELINE_ONLY && snapshot.hasBaseline) {
                        snapshot.baselineMeshes
                    } else {
                        snapshot.chunkMeshes
                    }
                    for (mesh in activeMeshes) {
                        if (mesh.isEmpty) continue
                        key(mesh.chunkPackedKey, mesh.bucket.ordinal, mesh.dirtyVersion) {
                            val geometry = rememberVoxelGeometry(engine, mesh)
                            if (geometry != null) {
                                val mat = when {
                                    snapshot.diffMode == DiffMode.BASELINE_ONLY -> baselineMat
                                    dimmedForDiff -> dimmedStaticMat
                                    mesh.bucket == VoxelVisualBucket.FLOOR_LOW -> floorLowMat
                                    mesh.bucket == VoxelVisualBucket.MID_STRUCTURE -> midStructMat
                                    mesh.bucket == VoxelVisualBucket.UPPER_WALL -> upperWallMat
                                    mesh.bucket == VoxelVisualBucket.ACOUSTIC_FILL -> acousticFillMat
                                    else -> midStructMat
                                }
                                // Key MeshNode (not Geometry) on blend-mode change so GPU buffers stay cached.
                                key(dimmedForDiff, snapshot.diffMode == DiffMode.BASELINE_ONLY) {
                                    MeshNode(
                                        primitiveType = RenderableManager.PrimitiveType.TRIANGLES,
                                        vertexBuffer = geometry.vertexBuffer,
                                        indexBuffer = geometry.indexBuffer,
                                        boundingBox = geometry.boundingBox,
                                        materialInstance = mat,
                                        apply = {
                                            isShadowCaster = !dimmedForDiff
                                            isShadowReceiver = !dimmedForDiff
                                        },
                                    )
                                }
                            }
                        }
                    }
                }

                // 4. Dynamic Delta Layer: consolidated added/removed meshes + AABB wireframes + pulsing amber orbs
                if (showDiff) {
                    val addedMesh = snapshot.diffMeshes.addedMesh
                    if (addedMesh != null && !addedMesh.isEmpty) {
                        key("diff_added", addedMesh.dirtyVersion) {
                            val geometry = rememberVoxelGeometry(engine, addedMesh)
                            if (geometry != null) {
                                MeshNode(
                                    primitiveType = RenderableManager.PrimitiveType.TRIANGLES,
                                    vertexBuffer = geometry.vertexBuffer,
                                    indexBuffer = geometry.indexBuffer,
                                    boundingBox = geometry.boundingBox,
                                    materialInstance = diffAddedMat,
                                    apply = {
                                        isShadowCaster = false
                                        isShadowReceiver = false
                                    },
                                )
                            }
                        }
                    }

                    val removedMesh = snapshot.diffMeshes.removedMesh
                    if (removedMesh != null && !removedMesh.isEmpty) {
                        key("diff_removed", removedMesh.dirtyVersion) {
                            val geometry = rememberVoxelGeometry(engine, removedMesh)
                            if (geometry != null) {
                                MeshNode(
                                    primitiveType = RenderableManager.PrimitiveType.TRIANGLES,
                                    vertexBuffer = geometry.vertexBuffer,
                                    indexBuffer = geometry.indexBuffer,
                                    boundingBox = geometry.boundingBox,
                                    materialInstance = diffRemovedMat,
                                    apply = {
                                        isShadowCaster = false
                                        isShadowReceiver = false
                                    },
                                )
                            }
                        }
                    }

                    // Crisp 12-edge wireframe bounding boxes around semantic added/removed clusters
                    for (cluster in snapshot.changeClusters) {
                        if (cluster.status == VoxelDiffStatus.DISTURBED) continue
                        val wireMat = if (cluster.status == VoxelDiffStatus.ADDED) diffAddedWireMat else diffRemovedWireMat
                        val edges = remember(cluster.id, cluster.minBoundGrid, cluster.maxBoundGrid) {
                            aabbWireframeEdges(cluster.minBoundGrid, cluster.maxBoundGrid)
                        }
                        key("aabb_${cluster.id}") {
                            for (eIdx in edges.indices) {
                                val (a, b) = edges[eIdx]
                                LineNode(start = a, end = b, materialInstance = wireMat)
                            }
                        }
                    }

                    // Pulsing amber heat orbs for active acoustic/RF disturbances (scaled via transform matrix)
                    for (cluster in disturbedClusters) {
                        key("dist_${cluster.id}") {
                            val span = cluster.maxBoundGrid - cluster.minBoundGrid
                            val baseRadius = (max(max(span.x, span.y), span.z) * 0.65f).coerceIn(0.09f, 0.45f)
                            SphereNode(
                                radius = baseRadius,
                                position = cluster.centroidGrid.toScenePosition(),
                                scale = Scale(pulseScale),
                                materialInstance = diffDisturbedMat,
                                apply = {
                                    isShadowCaster = false
                                    isShadowReceiver = false
                                },
                            )
                        }
                    }
                }

                // 5. Phone 6-DoF pose marker + decimated walking trajectory breadcrumb (in grid root frame)
                if (MapLayer.CAMERA_TRAJECTORY in enabledLayers) {
                    val pts = snapshot.trajectoryGrid
                    for (i in 0 until pts.size - 1) {
                        key(i) {
                            LineNode(
                                start = pts[i].toScenePosition(),
                                end = pts[i + 1].toScenePosition(),
                                materialInstance = pathMat,
                            )
                        }
                    }
                    val devicePos = snapshot.devicePoseGrid.position
                    val fwd = snapshot.devicePoseGrid.forward()
                    val right = snapshot.devicePoseGrid.right()
                    val headingTip = devicePos + fwd * 0.72f
                    val barbLeft = headingTip - fwd * 0.18f - right * 0.14f
                    val barbRight = headingTip - fwd * 0.18f + right * 0.14f
                    val fovLeft = devicePos + fwd * 0.90f - right * 0.48f
                    val fovRight = devicePos + fwd * 0.90f + right * 0.48f
                    SphereNode(
                        radius = 0.065f,
                        position = devicePos.toScenePosition(),
                        materialInstance = phoneMat,
                    )
                    SphereNode(
                        radius = 0.032f,
                        position = headingTip.toScenePosition(),
                        materialInstance = pathMat,
                    )
                    LineNode(
                        start = devicePos.toScenePosition(),
                        end = headingTip.toScenePosition(),
                        materialInstance = pathMat,
                    )
                    LineNode(
                        start = headingTip.toScenePosition(),
                        end = barbLeft.toScenePosition(),
                        materialInstance = pathMat,
                    )
                    LineNode(
                        start = headingTip.toScenePosition(),
                        end = barbRight.toScenePosition(),
                        materialInstance = pathMat,
                    )
                    LineNode(
                        start = devicePos.toScenePosition(),
                        end = fovLeft.toScenePosition(),
                        materialInstance = axisZMat,
                    )
                    LineNode(
                        start = devicePos.toScenePosition(),
                        end = fovRight.toScenePosition(),
                        materialInstance = axisZMat,
                    )
                    LineNode(
                        start = fovLeft.toScenePosition(),
                        end = fovRight.toScenePosition(),
                        materialInstance = axisZMat,
                    )
                }

                // 6. Phase 3 BLE Radar & Wi-Fi RTT floating labeled spheres with uncertainty halos
                if (MapLayer.BLE_RADAR in enabledLayers) {
                    for (node in snapshot.rfNodes) {
                        key("rf_${node.id}") {
                            val pos = node.estimatedPosition.toScenePosition()
                            val coreMat = when {
                                node.kind == RfNodeKind.WIFI_RTT -> rfRttCoreMat
                                node.kind == RfNodeKind.UWB -> rfUwbCoreMat
                                node.isPersonalDeviceHint -> rfPersonalCoreMat
                                else -> rfBleCoreMat
                            }
                            val haloMat = when {
                                node.kind == RfNodeKind.WIFI_RTT -> rfRttHaloMat
                                node.kind == RfNodeKind.UWB -> rfUwbHaloMat
                                node.isPersonalDeviceHint -> rfPersonalHaloMat
                                else -> rfBleHaloMat
                            }
                            val labelColor = when {
                                node.kind == RfNodeKind.WIFI_RTT -> android.graphics.Color.rgb(196, 181, 253)
                                node.kind == RfNodeKind.UWB -> android.graphics.Color.rgb(110, 231, 183)
                                node.isPersonalDeviceHint -> android.graphics.Color.rgb(253, 164, 175)
                                else -> android.graphics.Color.rgb(186, 230, 253)
                            }
                            val coreRadius = if (node.kind == RfNodeKind.WIFI_RTT) 0.08f else 0.065f
                            val haloRadius = node.uncertaintyRadiusMeters.coerceIn(0.20f, 1.55f)

                            SphereNode(
                                radius = coreRadius,
                                position = pos,
                                materialInstance = coreMat,
                                apply = { isShadowCaster = false },
                            )
                            // Scale a unit sphere rather than mutating radius to avoid re-tessellation on updates.
                            SphereNode(
                                radius = 1.0f,
                                position = pos,
                                scale = Scale(haloRadius),
                                materialInstance = haloMat,
                                apply = {
                                    isShadowCaster = false
                                    isShadowReceiver = false
                                },
                            )
                            LineNode(
                                start = pos,
                                end = Position(pos.x, 0f, pos.z),
                                materialInstance = rfDropLineMat,
                            )
                            val tag = if (node.isConverged) "" else "?"
                            val labelText = String.format(
                                Locale.US,
                                "%s%s\n%d dBm · ±%.1fm",
                                node.label,
                                tag,
                                node.filteredRssiDbm.toInt(),
                                node.uncertaintyRadiusMeters,
                            )
                            TextNode(
                                text = labelText,
                                fontSize = 34f,
                                textColor = labelColor,
                                widthMeters = 0.62f,
                                position = Position(pos.x, pos.y + coreRadius + 0.14f, pos.z),
                                cameraPositionProvider = { cameraNode.worldPosition },
                            )
                        }
                    }
                }

                // 7. Phase 3 volumetric 3D Wi-Fi RSSI heatmap (emerald strong -> coral weak; magenta = shadow dip)
                if (MapLayer.RF_HEATMAP in enabledLayers) {
                    for (cell in snapshot.wifiHeatmapCells) {
                        key("wifi_${cell.packedKey}") {
                            val mat = when {
                                cell.isShadowAnomaly -> heatAnomalyMat
                                cell.rssiDbm >= -48f -> heatStrongMat
                                cell.rssiDbm >= -58f -> heatGoodMat
                                cell.rssiDbm >= -68f -> heatMidMat
                                cell.rssiDbm >= -78f -> heatWeakMat
                                else -> heatPoorMat
                            }
                            CubeNode(
                                size = Size(0.46f, 0.12f, 0.46f),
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

                // 8. Phase 3 geomagnetic 3-axis vector field (rose = local anomaly, blue = nominal Earth field)
                if (MapLayer.MAGNETIC_FIELD in enabledLayers) {
                    for (sample in snapshot.magneticSamples) {
                        key("mag_${sample.packedKey}") {
                            val start = sample.centerGrid
                            val dir = sample.fieldMicroTesla.normalized()
                            val len = ((sample.magnitudeMicroTesla / 45f) * 0.24f).coerceIn(0.14f, 0.42f)
                            val tip = start + dir * len
                            val mat = if (sample.isAnomaly) magAnomalyMat else magNominalMat
                            SphereNode(
                                radius = if (sample.isAnomaly) 0.028f else 0.018f,
                                position = start.toScenePosition(),
                                materialInstance = mat,
                                apply = { isShadowCaster = false },
                            )
                            LineNode(
                                start = start.toScenePosition(),
                                end = tip.toScenePosition(),
                                materialInstance = mat,
                            )
                        }
                    }
                }

                // 9. Phase 4 FMCW acoustic echo returns & micro-Doppler NLOS disturbance orbs
                if (showAcoustic) {
                    snapshot.acousticMarkers.forEachIndexed { idx, marker ->
                        val stableKey = marker.id.ifEmpty { "echo_$idx" }
                        key("ac_$stableKey") {
                            val pos = marker.position.toScenePosition()
                            val coreMat = if (marker.isDisturbance) acousticDisturbCoreMat else acousticEchoCoreMat
                            val haloMat = if (marker.isDisturbance) acousticDisturbHaloMat else acousticEchoHaloMat
                            val coreRadius = if (marker.isDisturbance) 0.07f else (0.042f + 0.025f * marker.strength.coerceIn(0f, 1f))
                            val baseHalo = if (marker.isDisturbance) {
                                (0.20f + 0.16f * marker.variance.coerceIn(0f, 1.2f)) * pulseScale
                            } else {
                                (0.11f + 0.08f * marker.strength.coerceIn(0f, 1f))
                            }

                            SphereNode(
                                radius = coreRadius,
                                position = pos,
                                materialInstance = coreMat,
                                apply = { isShadowCaster = false },
                            )
                            SphereNode(
                                radius = 1.0f,
                                position = pos,
                                scale = Scale(baseHalo),
                                materialInstance = haloMat,
                                apply = {
                                    isShadowCaster = false
                                    isShadowReceiver = false
                                },
                            )
                            marker.originGrid?.let { orig ->
                                LineNode(
                                    start = orig.toScenePosition(),
                                    end = pos,
                                    materialInstance = if (marker.isDisturbance) acousticDisturbRayMat else acousticRayMat,
                                )
                            }
                            if (idx < 6 && marker.rangeMeters > 0f) {
                                val text = if (marker.isDisturbance) {
                                    String.format(Locale.US, "NLOS %.1fm", marker.rangeMeters)
                                } else {
                                    String.format(Locale.US, "%.2fm · %.0fdB", marker.rangeMeters, marker.snrDb)
                                }
                                TextNode(
                                    text = text,
                                    fontSize = 28f,
                                    textColor = if (marker.isDisturbance) {
                                        android.graphics.Color.rgb(253, 230, 138)
                                    } else {
                                        android.graphics.Color.rgb(153, 246, 228)
                                    },
                                    widthMeters = 0.46f,
                                    position = Position(pos.x, pos.y + coreRadius + 0.11f, pos.z),
                                    cameraPositionProvider = { cameraNode.worldPosition },
                                )
                            }
                        }
                    }
                }

                // 10. Phase 5 non-intrusive generic humanoid avatars (LOS 33-pt rig / glTF + NLOS silhouettes)
                if (showHumans) {
                    val topLabelIds = remember(snapshot.humans) {
                        snapshot.humans.sortedByDescending { it.confidence }.take(6).mapTo(HashSet()) { it.trackId }
                    }
                    for (human in snapshot.humans) {
                        key("human_${human.trackId}") {
                            val isNlos = human.kind == HumanPresenceKind.INFERRED_NLOS_SILHOUETTE
                            val hasFullPose = human.landmarksGrid.size >= PoseLandmarkIndex.COUNT
                            val useArticulated = !isNlos && hasFullPose && avatarStyle == HumanAvatarStyle.ARTICULATED_RIG
                            val ringMat = if (isNlos) humanNlosRingMat else humanLosRingMat
                            val ringRadius = (human.haloRadiusMeters.coerceIn(0.32f, 1.15f)) *
                                if (isNlos) (0.94f + (pulseScale - 1f) * 0.45f) else 1f
                            val ringSegs = remember(human.rootPose.position, ringRadius) {
                                HumanAvatarRig.floorRingSegments(human.rootPose.position, ringRadius, segments = 24)
                            }
                            for (sIdx in ringSegs.indices) {
                                val (a, b) = ringSegs[sIdx]
                                LineNode(start = a.toScenePosition(), end = b.toScenePosition(), materialInstance = ringMat)
                            }

                            if (useArticulated) {
                                val bodyMat = if (human.isOccluded) humanLosGhostMat else humanLosBodyMat
                                val jointMat = if (human.isOccluded) humanLosGhostMat else humanLosJointMat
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
                                                apply = {
                                                    isShadowCaster = !human.isOccluded
                                                    isShadowReceiver = !human.isOccluded
                                                },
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
                                                materialInstance = jointMat,
                                                apply = {
                                                    isShadowCaster = !human.isOccluded
                                                    isShadowReceiver = !human.isOccluded
                                                },
                                            )
                                        }
                                    }
                                }
                            } else {
                                // One distinct ModelInstance per track (SceneView PR #5272 — never share instances).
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
                                        apply = {
                                            isShadowCaster = !isNlos
                                            isShadowReceiver = !isNlos
                                        },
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
                                        "%s · NLOS %d%%\n%s",
                                        human.trackId,
                                        (human.confidence * 100f).toInt(),
                                        human.sourceSummary.ifBlank { "RF / Acoustic" },
                                    )
                                } else {
                                    String.format(
                                        Locale.US,
                                        "%s · %s\n%d%%",
                                        human.trackId,
                                        human.postureLabel,
                                        (human.confidence * 100f).toInt(),
                                    )
                                }
                                TextNode(
                                    text = labelText,
                                    fontSize = 32f,
                                    textColor = if (isNlos) {
                                        android.graphics.Color.rgb(253, 230, 138)
                                    } else {
                                        android.graphics.Color.rgb(186, 230, 253)
                                    },
                                    widthMeters = 0.62f,
                                    position = Position(human.rootPose.position.x, labelY, human.rootPose.position.z),
                                    cameraPositionProvider = { cameraNode.worldPosition },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
