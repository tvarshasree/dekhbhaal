package com.dekhbhaal.app.caretaker

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.net.Uri
import android.provider.Settings
import com.dekhbhaal.app.R
import com.dekhbhaal.app.core.SystemDeviceState

data class AlertPreferences(val customSound: Boolean = false, val vibration: Boolean = true) {
    /** A channel's sound and vibration cannot change after creation, so each combination has its own id. */
    val channelId: String
        get() = "${CHANNEL_PREFIX}${if (customSound) "custom" else "default"}_${if (vibration) "vib" else "novib"}"

    companion object {
        const val CHANNEL_PREFIX = "caretaker_alerts_"
    }
}

interface AlertChannels {
    /** Creates the channel for [preferences] and removes the other caretaker alert channels. */
    fun apply(preferences: AlertPreferences)

    /** False if Android would not let an alert on this channel be heard. */
    fun alertsEnabled(preferences: AlertPreferences): Boolean
}

/** Caretaker phone only. The shed phone never creates these channels. */
class AlertChannelManager(context: Context) : AlertChannels {
    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(NotificationManager::class.java)

    override fun apply(preferences: AlertPreferences) {
        manager.notificationChannels
            .filter { it.id.startsWith(AlertPreferences.CHANNEL_PREFIX) && it.id != preferences.channelId }
            .forEach { manager.deleteNotificationChannel(it.id) }
        val sound = if (preferences.customSound) {
            Uri.parse("android.resource://${appContext.packageName}/raw/alert_custom")
        } else {
            Settings.System.DEFAULT_NOTIFICATION_URI
        }
        val channel = NotificationChannel(
            preferences.channelId,
            appContext.getString(R.string.alert_channel_name),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = appContext.getString(R.string.alert_channel_description)
            setSound(
                sound,
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            enableVibration(preferences.vibration)
        }
        manager.createNotificationChannel(channel)
    }

    override fun alertsEnabled(preferences: AlertPreferences): Boolean {
        if (!SystemDeviceState.areNotificationsEnabled(appContext)) return false
        val channel = manager.getNotificationChannel(preferences.channelId) ?: return false
        return channel.importance >= NotificationManager.IMPORTANCE_DEFAULT && channel.sound != null
    }
}
