package com.roomsense.core.permissions

import android.Manifest
import android.os.Build

/**
 * Logical sensor permission bundles mapped cleanly onto Android 9–16 runtime permission rules.
 */
enum class PermissionGroup(
    val title: String,
    val phaseLabel: String,
    val rationale: String,
    val isCore: Boolean,
) {
    CAMERA(
        title = "Camera (ARCore SLAM & Depth)",
        phaseLabel = "Core · Phase 1",
        rationale = "Tracks 6-DoF room pose, detects surfaces, and captures raw depth locally. Video frames never leave the device.",
        isCore = true,
    ),
    LOCATION_WIFI(
        title = "Location & Nearby Wi-Fi",
        phaseLabel = "Optional · Phase 3",
        rationale = "Required by Android for Wi-Fi RSSI heatmaps, 802.11mc RTT ranging, and unfiltered BLE advertisement payloads.",
        isCore = false,
    ),
    BLUETOOTH(
        title = "Bluetooth LE Scan & Connect",
        phaseLabel = "Optional · Phase 3",
        rationale = "Scans nearby BLE devices to estimate their 3D position via synthetic-aperture trilateration and read friendly labels.",
        isCore = false,
    ),
    AUDIO(
        title = "Microphone (Acoustic Sonar)",
        phaseLabel = "Optional · Phase 4",
        rationale = "Records reflected 17–22 kHz near-ultrasound chirps to measure blank walls, glass, and dark rooms. Speech is never stored.",
        isCore = false,
    ),
    UWB(
        title = "Ultra-Wideband (UWB)",
        phaseLabel = "Optional · Phase 3",
        rationale = "Enables optional passive UWB ranging fallback when supported by this phone's radio hardware.",
        isCore = false,
    );

    fun requiredManifestPermissions(): List<String> = when (this) {
        CAMERA -> listOf(Manifest.permission.CAMERA)
        AUDIO -> listOf(Manifest.permission.RECORD_AUDIO)
        BLUETOOTH -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
            )
        } else {
            emptyList()
        }
        LOCATION_WIFI -> buildList {
            // Android 12+ requires pairing COARSE with FINE location in runtime requests.
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.NEARBY_WIFI_DEVICES)
            }
        }
        UWB -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.UWB_RANGING)
        } else {
            emptyList()
        }
    }
}

enum class GroupGrantStatus {
    GRANTED,
    NOT_REQUESTED,
    DENIED_CAN_RETRY,
    PERMANENTLY_DENIED,
    NOT_APPLICABLE,
}

data class PermissionGroupState(
    val group: PermissionGroup,
    val status: GroupGrantStatus,
    val missingPermissions: List<String>,
) {
    val isGranted: Boolean
        get() = status == GroupGrantStatus.GRANTED || status == GroupGrantStatus.NOT_APPLICABLE
}

data class PermissionSnapshot(
    val groups: List<PermissionGroupState> = emptyList(),
) {
    fun isGranted(group: PermissionGroup): Boolean =
        groups.firstOrNull { it.group == group }?.isGranted ?: false

    fun missingFor(group: PermissionGroup): List<String> =
        groups.firstOrNull { it.group == group }?.missingPermissions ?: emptyList()

    val hasCamera: Boolean get() = isGranted(PermissionGroup.CAMERA)
    val allGranted: Boolean get() = groups.all { it.isGranted }
    val allMissingPermissions: List<String>
        get() = groups.flatMap { it.missingPermissions }.distinct()
}
