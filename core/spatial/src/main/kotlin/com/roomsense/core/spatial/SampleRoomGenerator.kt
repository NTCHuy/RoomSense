package com.roomsense.core.spatial

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Generates a realistic synthetic indoor studio room directly into [SparseVoxelGrid] and provides
 * deterministic simulated changes so Phase 2 greedy meshing, 3D DDA carving, and connected-component
 * change detection can be exercised immediately on emulators or non-depth devices.
 */
object SampleRoomGenerator {

    data class DemoScene(
        val planes: List<DetectedPlane>,
        val trajectory: List<Vec3>,
        val devicePose: Pose3D,
        val rfNodes: List<RfNodeModel> = emptyList(),
        val wifiHeatmapCells: List<WifiHeatmapCell> = emptyList(),
        val magneticSamples: List<MagneticFieldSample> = emptyList(),
        val acousticMarkers: List<AcousticEchoMarker> = emptyList(),
        val humans: List<HumanPresenceModel> = emptyList(),
    )

    fun populate(grid: SparseVoxelGrid, nowNanos: Long, nowEpochMillis: Long): DemoScene {
        grid.clear()
        val step = grid.config.voxelSizeMeters

        grid.integrateBatch { scope ->
            // 1. Static furniture & corner wainscoting baked into baseline (4 confirming hits each):
            // Desk tabletop against back wall (-Z)
            fillBox(scope, Vec3(-1.35f, 0.70f, -1.55f), Vec3(0.45f, 0.78f, -0.92f), step, 4, nowNanos)
            // Desk monitor
            fillBox(scope, Vec3(-0.72f, 0.80f, -1.48f), Vec3(-0.18f, 1.18f, -1.42f), step, 4, nowNanos)
            // Desk legs
            for (lx in listOf(-1.30f, 0.40f)) {
                for (lz in listOf(-1.50f, -0.96f)) {
                    fillBox(scope, Vec3(lx, 0.0f, lz), Vec3(lx + 0.07f, 0.70f, lz + 0.07f), step, 4, nowNanos)
                }
            }
            // Low media cabinet / baseboard strip along back wall (demonstrates greedy meshing compression)
            fillBox(scope, Vec3(0.65f, 0.0f, -1.62f), Vec3(1.85f, 0.42f, -1.25f), step, 4, nowNanos)

            // Tall bookshelf along left wall (-X) (spans FLOOR_LOW -> MID_STRUCTURE -> UPPER_WALL)
            fillBox(scope, Vec3(-2.02f, 0.0f, -0.45f), Vec3(-1.70f, 1.65f, 0.82f), step, 4, nowNanos)

            // Stool (will be carved out AFTER baseline capture -> RED ghost voxels)
            fillBox(scope, Vec3(0.92f, 0.0f, -0.35f), Vec3(1.38f, 0.46f, 0.10f), step, 4, nowNanos)

            // Small glass-wall acoustic fill strip on right edge (Phase 4 bucket preview)
            fillBox(
                scope,
                Vec3(1.98f, 0.55f, 0.25f),
                Vec3(2.04f, 1.15f, 0.95f),
                step,
                3,
                nowNanos,
                sourceBit = VoxelSourceBits.ACOUSTIC_ECHO,
            )
        }

        // 2. Capture Static Baseline Map
        grid.captureBaseline(nowEpochMillis - 12_000L)

        // 3. Remove the stool via repeated free-space misses (-> RED ghost cluster)
        grid.integrateBatch { scope ->
            carveBox(scope, Vec3(0.92f, 0.0f, -0.35f), Vec3(1.38f, 0.46f, 0.10f), step, 18, nowNanos)
            // Add a moved stool-sized object on the opposite side (-> GREEN added cluster + moved hint!)
            fillBox(scope, Vec3(-0.35f, 0.0f, 0.45f), Vec3(0.12f, 0.42f, 0.88f), step, 3, nowNanos)
        }

        // 4. Simulate one acoustic/RF disturbance zone near the far doorway corner
        grid.recordDisturbanceVariance(Vec3(1.65f, 0.95f, -0.95f), 0.92f, nowNanos, VoxelSourceBits.ACOUSTIC_ECHO)
        grid.recordDisturbanceVariance(Vec3(1.65f + step, 0.95f, -0.95f), 0.84f, nowNanos, VoxelSourceBits.RF_ANOMALY)

        val planes = listOf(
            DetectedPlane(
                id = 1001,
                category = PlaneCategory.FLOOR,
                centerPose = Pose3D(Vec3(0f, 0f, 0f), Quat.IDENTITY, nowNanos),
                extentX = 4.2f,
                extentZ = 3.4f,
                lastUpdatedNanos = nowNanos,
            ),
            DetectedPlane(
                id = 1002,
                category = PlaneCategory.WALL,
                centerPose = Pose3D(
                    position = Vec3(0f, 1.25f, -1.70f),
                    rotation = Quat.fromAxisAngle(Vec3.RIGHT, (PI / 2.0).toFloat()),
                    timestampNanos = nowNanos,
                ),
                extentX = 4.2f,
                extentZ = 2.5f,
                lastUpdatedNanos = nowNanos,
            ),
            DetectedPlane(
                id = 1003,
                category = PlaneCategory.WALL,
                centerPose = Pose3D(
                    position = Vec3(-2.10f, 1.25f, 0f),
                    rotation = Quat.fromAxisAngle(Vec3(0f, 0f, 1f), -(PI / 2.0).toFloat()),
                    timestampNanos = nowNanos,
                ),
                extentX = 2.5f,
                extentZ = 3.4f,
                lastUpdatedNanos = nowNanos,
            ),
            DetectedPlane(
                id = 1004,
                category = PlaneCategory.HORIZONTAL_SURFACE,
                centerPose = Pose3D(Vec3(-0.45f, 0.78f, -1.23f), Quat.IDENTITY, nowNanos),
                extentX = 1.80f,
                extentZ = 0.64f,
                lastUpdatedNanos = nowNanos,
            ),
        )

        val trajectory = (0..28).map { i ->
            val t = i / 28f * (1.45f * PI.toFloat())
            Vec3(
                x = 1.05f * cos(t) + 0.15f,
                y = 1.32f + 0.04f * sin(t * 4f),
                z = 0.85f * sin(t) + 0.25f,
            )
        }
        val devicePose = Pose3D(
            position = trajectory.last(),
            rotation = Quat.fromYawDegrees(38f),
            timestampNanos = nowNanos,
            frameId = FrameId.ROOM_WORLD,
            trackingQuality = TrackingQuality.TRACKING,
        )

        // 4. Phase 3 synthetic RF nodes, volumetric Wi-Fi RSSI heatmap, and geomagnetic field samples
        val routerPos = Vec3(1.52f, 0.92f, -1.35f)
        val rfNodes = listOf(
            RfNodeModel(
                id = "rtt:24:5a:4c:10:8f:01",
                label = "Studio-5G (RTT)",
                estimatedPosition = routerPos,
                uncertaintyRadiusMeters = 0.28f,
                filteredRssiDbm = -44f,
                sampleCount = 19,
                isPersonalDeviceHint = false,
                kind = RfNodeKind.WIFI_RTT,
                isConverged = true,
                apertureMeters = 2.15f,
                manufacturerLabel = "802.11mc AP",
                estimatedRangeMeters = 2.04f,
                lastSeenNanos = nowNanos,
            ),
            RfNodeModel(
                id = "ble:004c:desk-mac",
                label = "Workstation Pro",
                estimatedPosition = Vec3(-0.45f, 0.86f, -1.18f),
                uncertaintyRadiusMeters = 0.42f,
                filteredRssiDbm = -53f,
                sampleCount = 16,
                isPersonalDeviceHint = false,
                kind = RfNodeKind.BLE,
                isConverged = true,
                apertureMeters = 1.92f,
                manufacturerLabel = "Apple",
                txPowerDbm = -58,
                estimatedRangeMeters = 1.65f,
                rssiVarianceDbm2 = 1.4f,
                lastSeenNanos = nowNanos,
            ),
            RfNodeModel(
                id = "ble:009e:speaker",
                label = "Shelf Speaker",
                estimatedPosition = Vec3(-1.72f, 1.38f, 0.22f),
                uncertaintyRadiusMeters = 0.56f,
                filteredRssiDbm = -61f,
                sampleCount = 12,
                isPersonalDeviceHint = false,
                kind = RfNodeKind.BLE,
                isConverged = true,
                apertureMeters = 1.78f,
                manufacturerLabel = "Bose",
                txPowerDbm = -60,
                estimatedRangeMeters = 2.30f,
                rssiVarianceDbm2 = 2.1f,
                lastSeenNanos = nowNanos,
            ),
            RfNodeModel(
                id = "ble:0087:watch",
                label = "Fitness Watch",
                estimatedPosition = Vec3(0.72f, 1.05f, 0.88f),
                uncertaintyRadiusMeters = 0.78f,
                filteredRssiDbm = -58f,
                sampleCount = 9,
                isPersonalDeviceHint = true,
                kind = RfNodeKind.BLE,
                isConverged = true,
                apertureMeters = 1.44f,
                manufacturerLabel = "Garmin",
                txPowerDbm = -62,
                estimatedRangeMeters = 1.42f,
                rssiVarianceDbm2 = 9.6f,
                lastSeenNanos = nowNanos,
            ),
            RfNodeModel(
                id = "ble:02e5:sensor",
                label = "Espressif · 4A1F",
                estimatedPosition = Vec3(1.12f, 0.42f, 1.08f),
                uncertaintyRadiusMeters = 1.25f,
                filteredRssiDbm = -72f,
                sampleCount = 4,
                isPersonalDeviceHint = false,
                kind = RfNodeKind.BLE,
                isConverged = false,
                apertureMeters = 0.48f,
                manufacturerLabel = "Espressif",
                txPowerDbm = -59,
                estimatedRangeMeters = 3.16f,
                rssiVarianceDbm2 = 4.2f,
                lastSeenNanos = nowNanos,
            ),
        )

        val wifiCells = mutableListOf<WifiHeatmapCell>()
        for (ix in -3..3) {
            for (iz in -2..2) {
                val center = Vec3(ix * 0.55f, 1.15f, iz * 0.55f)
                val dist = center.distanceTo(routerPos).coerceAtLeast(0.45f)
                val logDist = kotlin.math.ln(dist.toDouble()) / kotlin.math.ln(10.0)
                val isShadow = (ix == 0 && iz == 0) || (ix == -1 && iz == 0)
                val shadowDip = if (isShadow) -11.5f else 0f
                val rssi = (-38f - 25f * logDist.toFloat() + shadowDip).coerceIn(-88f, -34f)
                val cellKey = VoxelKey.pack(ix, 2, iz).packed
                wifiCells += WifiHeatmapCell(
                    packedKey = cellKey,
                    centerGrid = center,
                    rssiDbm = rssi,
                    sampleCount = 6,
                    isShadowAnomaly = isShadow,
                    bssid = "24:5a:4c:10:8f:01",
                )
                grid.recordRfRssiSample(center, rssi, nowNanos)
            }
        }

        val magSamples = mutableListOf<MagneticFieldSample>()
        for (ix in -2..2) {
            for (iz in -2..1) {
                val center = Vec3(ix * 0.72f, 0.92f, iz * 0.72f)
                val nearDesk = center.distanceTo(Vec3(-0.45f, 0.92f, -1.25f)) < 0.85f
                val nearSpeaker = center.distanceTo(Vec3(-1.55f, 0.92f, 0.25f)) < 0.85f
                val field = when {
                    nearDesk -> Vec3(26f, -54f, -34f)    // steel frame + PSU anomaly (~69 µT)
                    nearSpeaker -> Vec3(-32f, -58f, -18f) // speaker magnet anomaly (~68 µT)
                    else -> Vec3(3.5f + ix * 0.9f, -38.5f, -24.0f + iz * 0.7f) // nominal ~45.5 µT
                }
                val mag = field.length()
                val cellKey = VoxelKey.pack(ix, 1, iz).packed
                magSamples += MagneticFieldSample(
                    packedKey = cellKey,
                    centerGrid = center,
                    fieldMicroTesla = field,
                    magnitudeMicroTesla = mag,
                    isAnomaly = nearDesk || nearSpeaker,
                )
                grid.recordMagneticSample(center, field, nowNanos)
            }
        }

        // 5. Phase 4 synthetic FMCW acoustic echo returns (glass panel fill + doorway micro-Doppler disturbance)
        val sonarOrigin = trajectory[trajectory.size / 2]
        val acousticMarkers = listOf(
            AcousticEchoMarker(
                id = "demo_echo_glass_1",
                position = Vec3(1.98f, 0.88f, 0.45f),
                originGrid = sonarOrigin,
                strength = 0.86f,
                variance = 0.14f,
                rangeMeters = sonarOrigin.distanceTo(Vec3(1.98f, 0.88f, 0.45f)),
                snrDb = 24.2f,
                azimuthDegrees = -4.5f,
                isDisturbance = false,
                lastSeenNanos = nowNanos,
            ),
            AcousticEchoMarker(
                id = "demo_echo_glass_2",
                position = Vec3(1.98f, 0.96f, 0.78f),
                originGrid = sonarOrigin,
                strength = 0.78f,
                variance = 0.11f,
                rangeMeters = sonarOrigin.distanceTo(Vec3(1.98f, 0.96f, 0.78f)),
                snrDb = 21.6f,
                azimuthDegrees = 6.0f,
                isDisturbance = false,
                lastSeenNanos = nowNanos,
            ),
            AcousticEchoMarker(
                id = "demo_echo_doorway_nlos",
                position = Vec3(1.68f, 0.98f, -0.96f),
                originGrid = devicePose.position,
                strength = 0.64f,
                variance = 0.88f,
                rangeMeters = devicePose.position.distanceTo(Vec3(1.68f, 0.98f, -0.96f)),
                snrDb = 17.8f,
                azimuthDegrees = null,
                isDisturbance = true,
                lastSeenNanos = nowNanos,
            ),
            AcousticEchoMarker(
                id = "demo_echo_back_wall",
                position = Vec3(0.45f, 1.18f, -1.66f),
                originGrid = devicePose.position,
                strength = 0.72f,
                variance = 0.09f,
                rangeMeters = devicePose.position.distanceTo(Vec3(0.45f, 1.18f, -1.66f)),
                snrDb = 19.4f,
                azimuthDegrees = 1.8f,
                isDisturbance = false,
                lastSeenNanos = nowNanos,
            ),
            AcousticEchoMarker(
                id = "demo_echo_bookshelf",
                position = Vec3(-1.66f, 1.08f, 0.18f),
                originGrid = trajectory[20],
                strength = 0.58f,
                variance = 0.12f,
                rangeMeters = trajectory[20].distanceTo(Vec3(-1.66f, 1.08f, 0.18f)),
                snrDb = 15.9f,
                azimuthDegrees = -8.2f,
                isDisturbance = false,
                lastSeenNanos = nowNanos,
            ),
        )

        // 6. Phase 5 synthetic non-intrusive generic humans (1 seated LOS 33-pt pose + 1 NLOS doorway silhouette)
        val seatedPose = Pose3D(
            position = Vec3(-0.46f, 0f, -0.48f),
            rotation = Quat.fromYawDegrees(0f), // facing desk (-Z)
            timestampNanos = nowNanos,
            frameId = FrameId.ARCORE_WORLD,
        )
        val seatedLandmarks = buildSyntheticSeatedPose33(seatedPose)
        val humans = listOf(
            HumanPresenceModel(
                trackId = "P1",
                kind = HumanPresenceKind.LINE_OF_SIGHT_POSE,
                rootPose = seatedPose,
                postureLabel = "Sitting",
                confidence = 0.91f,
                haloRadiusMeters = 0.42f,
                landmarksGrid = seatedLandmarks,
                landmarksRoom = seatedLandmarks,
                estimatedHeightMeters = 1.72f,
                sourceSummary = "MediaPipe 33-pt + Depth",
                lastSeenNanos = nowNanos,
            ),
            HumanPresenceModel(
                trackId = "N1",
                kind = HumanPresenceKind.INFERRED_NLOS_SILHOUETTE,
                rootPose = Pose3D(
                    position = Vec3(1.66f, 0f, -0.96f),
                    rotation = Quat.fromYawDegrees(58f),
                    timestampNanos = nowNanos,
                    frameId = FrameId.ARCORE_WORLD,
                ),
                postureLabel = "Inferred (NLOS)",
                confidence = 0.68f,
                haloRadiusMeters = 0.62f,
                estimatedHeightMeters = 1.70f,
                sourceSummary = "Acoustic Δ + RF",
                lastSeenNanos = nowNanos,
            ),
        )

        return DemoScene(
            planes = planes,
            trajectory = trajectory,
            devicePose = devicePose,
            rfNodes = rfNodes,
            wifiHeatmapCells = wifiCells,
            magneticSamples = magSamples,
            acousticMarkers = acousticMarkers,
            humans = humans,
        )
    }

    /** Builds a 33-landmark seated BlazePose skeleton in grid-root space (facing local `-Z`). */
    private fun buildSyntheticSeatedPose33(root: Pose3D): List<Vec3> {
        val local = MutableList(33) { Vec3(0f, 1.18f, -0.02f) }
        // Face cluster (0..10)
        local[0] = Vec3(0f, 1.18f, -0.10f)
        for (i in 1..3) local[i] = Vec3(-0.025f * i * 0.4f, 1.21f, -0.09f)
        for (i in 4..6) local[i] = Vec3(0.025f * (i - 3) * 0.4f, 1.21f, -0.09f)
        local[7] = Vec3(-0.085f, 1.19f, -0.01f)
        local[8] = Vec3(0.085f, 1.19f, -0.01f)
        local[9] = Vec3(-0.028f, 1.13f, -0.095f)
        local[10] = Vec3(0.028f, 1.13f, -0.095f)
        // Upper body (shoulders -> elbows -> wrists resting toward desk, facing -Z)
        local[11] = Vec3(-0.19f, 0.99f, -0.02f) // left shoulder
        local[12] = Vec3(0.19f, 0.99f, -0.02f)  // right shoulder
        local[13] = Vec3(-0.24f, 0.77f, -0.14f) // left elbow
        local[14] = Vec3(0.24f, 0.77f, -0.14f)  // right elbow
        local[15] = Vec3(-0.14f, 0.78f, -0.40f) // left wrist
        local[16] = Vec3(0.14f, 0.78f, -0.40f)  // right wrist
        for (i in listOf(17, 19, 21)) local[i] = local[15] + Vec3(0f, 0f, -0.07f)
        for (i in listOf(18, 20, 22)) local[i] = local[16] + Vec3(0f, 0f, -0.07f)
        // Lower body (seated hips -> knees forward -> ankles on floor)
        local[23] = Vec3(-0.12f, 0.48f, 0.04f)  // left hip
        local[24] = Vec3(0.12f, 0.48f, 0.04f)   // right hip
        local[25] = Vec3(-0.13f, 0.46f, -0.36f) // left knee
        local[26] = Vec3(0.13f, 0.46f, -0.36f)  // right knee
        local[27] = Vec3(-0.13f, 0.06f, -0.34f) // left ankle
        local[28] = Vec3(0.13f, 0.06f, -0.34f)  // right ankle
        local[29] = Vec3(-0.13f, 0.02f, -0.29f)
        local[30] = Vec3(0.13f, 0.02f, -0.29f)
        local[31] = Vec3(-0.13f, 0.02f, -0.45f)
        local[32] = Vec3(0.13f, 0.02f, -0.45f)
        return local.map(root::transformPoint)
    }

    /**
     * Cycles deterministic room edits so offline users can test live Diff / Change Log behavior.
     */
    fun applySimulatedChange(grid: SparseVoxelGrid, stepIndex: Int, nowNanos: Long): String {
        val step = grid.config.voxelSizeMeters
        return when (stepIndex % 3) {
            0 -> {
                grid.integrateBatch { scope ->
                    fillBox(scope, Vec3(-1.05f, 0.0f, 0.95f), Vec3(-0.62f, 0.34f, 1.30f), step, 3, nowNanos)
                }
                "Simulated: dropped backpack near (-0.8, +0.2, +1.1)m"
            }
            1 -> {
                grid.integrateBatch { scope ->
                    // Carve out the media cabinet's right half
                    carveBox(scope, Vec3(1.25f, 0.0f, -1.62f), Vec3(1.85f, 0.42f, -1.25f), step, 18, nowNanos)
                }
                "Simulated: removed bin beside back wall"
            }
            else -> {
                grid.integrateBatch { scope ->
                    // Restore stool & remove earlier backpack
                    fillBox(scope, Vec3(0.92f, 0.0f, -0.35f), Vec3(1.38f, 0.46f, 0.10f), step, 4, nowNanos)
                    carveBox(scope, Vec3(-1.05f, 0.0f, 0.95f), Vec3(-0.62f, 0.34f, 1.30f), step, 18, nowNanos)
                }
                "Simulated: returned stool & picked up backpack"
            }
        }
    }

    private fun fillBox(
        scope: VoxelWriteScope,
        min: Vec3,
        max: Vec3,
        step: Float,
        hits: Int,
        nowNanos: Long,
        sourceBit: Int = VoxelSourceBits.VISUAL_DEPTH,
    ) {
        var x = min.x
        while (x <= max.x + 1e-4f) {
            var y = min.y
            while (y <= max.y + 1e-4f) {
                var z = min.z
                while (z <= max.z + 1e-4f) {
                    val p = Vec3(x, y, z)
                    repeat(hits) { scope.integrateHit(p, nowNanos, sourceBit, 1f) }
                    z += step
                }
                y += step
            }
            x += step
        }
    }

    private fun carveBox(
        scope: VoxelWriteScope,
        min: Vec3,
        max: Vec3,
        step: Float,
        misses: Int,
        nowNanos: Long,
    ) {
        var x = min.x
        while (x <= max.x + 1e-4f) {
            var y = min.y
            while (y <= max.y + 1e-4f) {
                var z = min.z
                while (z <= max.z + 1e-4f) {
                    val p = Vec3(x, y, z)
                    repeat(misses) { scope.integrateMiss(p, nowNanos, 1f) }
                    z += step
                }
                y += step
            }
            x += step
        }
    }
}
