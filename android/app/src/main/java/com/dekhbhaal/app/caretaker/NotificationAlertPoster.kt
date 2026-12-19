package com.dekhbhaal.app.caretaker

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.dekhbhaal.app.MainActivity
import com.dekhbhaal.app.R
import com.dekhbhaal.app.core.SystemDeviceState
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Posts on the caretaker's chosen channel; one notification per incident, and a reminder alerts again. */
class NotificationAlertPoster(context: Context, private val channels: AlertChannels) : AlertPoster {
    private val appContext = context.applicationContext

    override fun post(push: AlertPush, preferences: AlertPreferences) {
        if (!SystemDeviceState.areNotificationsEnabled(appContext)) return
        channels.apply(preferences)
        val time = Instant.ofEpochMilli(push.occurredAtMs)
            .atZone(ZoneId.systemDefault())
            .format(DateTimeFormatter.ofPattern("HH:mm"))
        val title = if (push.isTest) R.string.alert_test_title else R.string.alert_interruption_title
        val text = if (push.isTest) R.string.alert_test_text else R.string.alert_interruption_text
        val open = PendingIntent.getActivity(
            appContext,
            0,
            Intent(appContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(appContext, preferences.channelId)
            .setSmallIcon(R.drawable.ic_notif_shed)
            .setContentTitle(appContext.getString(title, push.shedName))
            .setContentText(appContext.getString(text, time))
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        appContext.getSystemService(NotificationManager::class.java)
            .notify(push.incidentId, ALERT_NOTIFICATION_ID, notification)
    }

    private companion object {
        const val ALERT_NOTIFICATION_ID = 2001
    }
}
