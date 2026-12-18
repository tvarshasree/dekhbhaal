package com.dekhbhaal.app.core

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/** Snapshot of live OS permission and power-exemption states (never cached across sessions). */
data class DevicePermissionsSnapshot(
    val notificationsEnabled: Boolean,
    val batteryOptimizationExempt: Boolean,
)

interface DeviceStateReader {
    fun read(): DevicePermissionsSnapshot
}

class AndroidDeviceStateReader(context: Context) : DeviceStateReader {
    private val appContext = context.applicationContext

    override fun read(): DevicePermissionsSnapshot = DevicePermissionsSnapshot(
        notificationsEnabled = SystemDeviceState.areNotificationsEnabled(appContext),
        batteryOptimizationExempt = SystemDeviceState.isIgnoringBatteryOptimizations(appContext),
    )
}

object SystemDeviceState {

    /**
     * Checks live notification permission (Android 13+) AND app-level notification toggle.
     * Independent of whether charging monitoring is running.
     */
    fun areNotificationsEnabled(context: Context): Boolean {
        val runtimeGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        return runtimeGranted && NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    /** Queries the live OS exemption state; never relies on a saved preference. */
    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(PowerManager::class.java) ?: return false
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    fun appNotificationSettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        }

    fun requestIgnoreBatteryOptimizationsIntent(context: Context): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
        }

    fun batteryOptimizationListIntent(): Intent =
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)

    fun appDetailsSettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
        }
}
