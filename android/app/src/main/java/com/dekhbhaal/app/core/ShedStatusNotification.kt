package com.dekhbhaal.app.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.dekhbhaal.app.MainActivity
import com.dekhbhaal.app.R

/**
 * Silent foreground-service notification for the Shed phone (ARCHITECTURE §2 I2, §5.4).
 * Lives outside `shed/` so ShedSilenceTest keeps forbidding notification/audio APIs in shed code.
 */
object ShedStatusNotification {

    const val CHANNEL_ID = "shed_monitoring_status"
    const val NOTIFICATION_ID = 1001

    /**
     * Creates (or returns) the low-importance silent status channel.
     * Never overrides user-controlled settings on an existing channel; only updates localized label/description.
     */
    fun ensureChannel(context: Context): NotificationChannel =
        ensureChannel(context, CHANNEL_ID)

    internal fun ensureChannel(context: Context, channelId: String): NotificationChannel {
        val manager = context.getSystemService(NotificationManager::class.java)
        val name = context.getString(R.string.shed_notif_channel_name)
        val desc = context.getString(R.string.shed_notif_channel_description)
        val existing = manager.getNotificationChannel(channelId)
        if (existing != null) {
            if (existing.name?.toString() != name || existing.description != desc) {
                val updated = NotificationChannel(channelId, name, existing.importance).apply {
                    description = desc
                }
                manager.createNotificationChannel(updated)
            }
            return manager.getNotificationChannel(channelId) ?: existing
        }
        val channel = NotificationChannel(channelId, name, NotificationManager.IMPORTANCE_LOW).apply {
            description = desc
            setSound(null, null)
            enableVibration(false)
            vibrationPattern = null
            enableLights(false)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
        return manager.getNotificationChannel(channelId) ?: channel
    }

    /** Builds the ongoing silent notification reflecting current charging/monitoring status. */
    fun build(context: Context, interrupted: Boolean): Notification {
        ensureChannel(context)
        val launchIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val textRes = if (interrupted) R.string.status_charging_stopped else R.string.status_monitoring
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_shed)
            .setContentTitle(context.getString(R.string.home_shed_title))
            .setContentText(context.getString(textRes))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(pendingIntent)
            .build()
    }

    /** Updates the active status notification only if notifications are currently permitted. */
    fun updateIfPermitted(context: Context, interrupted: Boolean) {
        if (!SystemDeviceState.areNotificationsEnabled(context)) return
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, build(context, interrupted))
    }
}
