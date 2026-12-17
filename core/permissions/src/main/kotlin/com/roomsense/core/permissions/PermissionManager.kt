package com.roomsense.core.permissions

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Evaluates Android 12+ / 13+ runtime permissions cleanly across all RoomSense sensor groups,
 * persists "previously requested" state so permanently denied permissions are distinguished from
 * first-time prompts, and exposes a reactive [snapshot].
 */
@Singleton
class PermissionManager @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val hasUwbHardware: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_UWB)

    private val _snapshot = MutableStateFlow(evaluate(activity = null))
    val snapshot: StateFlow<PermissionSnapshot> = _snapshot.asStateFlow()

    fun refresh(activity: Activity? = null) {
        _snapshot.value = evaluate(activity)
    }

    fun markRequested(permissions: Collection<String>, activity: Activity? = null) {
        if (permissions.isNotEmpty()) {
            prefs.edit {
                permissions.forEach { putBoolean(keyFor(it), true) }
            }
        }
        refresh(activity)
    }

    fun openAppSettings(context: Context) {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null),
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    private fun evaluate(activity: Activity?): PermissionSnapshot {
        val states = PermissionGroup.entries.map { group ->
            if (group == PermissionGroup.UWB && !hasUwbHardware) {
                return@map PermissionGroupState(group, GroupGrantStatus.NOT_APPLICABLE, emptyList())
            }
            val required = group.requiredManifestPermissions()
            if (required.isEmpty()) {
                return@map PermissionGroupState(group, GroupGrantStatus.GRANTED, emptyList())
            }

            val missing = required.filter { perm ->
                ContextCompat.checkSelfPermission(context, perm) != PackageManager.PERMISSION_GRANTED
            }
            if (missing.isEmpty()) {
                return@map PermissionGroupState(group, GroupGrantStatus.GRANTED, emptyList())
            }

            val anyRequestedBefore = missing.any { prefs.getBoolean(keyFor(it), false) }
            val status = when {
                !anyRequestedBefore -> GroupGrantStatus.NOT_REQUESTED
                activity != null && missing.any {
                    ActivityCompat.shouldShowRequestPermissionRationale(activity, it)
                } -> GroupGrantStatus.DENIED_CAN_RETRY
                activity != null -> GroupGrantStatus.PERMANENTLY_DENIED
                else -> GroupGrantStatus.DENIED_CAN_RETRY
            }
            PermissionGroupState(group, status, missing)
        }
        return PermissionSnapshot(states)
    }

    private fun keyFor(permission: String): String = "requested_$permission"

    companion object {
        private const val PREFS_NAME = "roomsense_permissions"
    }
}

tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
