package com.dekhbhaal.app.core

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dekhbhaal.app.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Android integration tests for the Shed phone's silent status notification channel and builder. */
@RunWith(AndroidJUnit4::class)
class ShedStatusNotificationTest {

    @Test
    fun channelIsLowImportanceSilentAndNoVibration() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val channel = ShedStatusNotification.ensureChannel(context)
        val manager = context.getSystemService(NotificationManager::class.java)
        val stored = manager.getNotificationChannel(ShedStatusNotification.CHANNEL_ID)

        assertNotNull(stored)
        assertEquals(NotificationManager.IMPORTANCE_LOW, stored!!.importance)
        assertNull("Shed channel must have sound=null", stored.sound)
        assertFalse("Shed channel must never vibrate", stored.shouldVibrate())
        assertNull("Shed channel must have no vibration pattern", stored.vibrationPattern)
        assertFalse("Shed channel should not show badge", stored.canShowBadge())
        assertEquals(channel.id, stored.id)
    }

    @Test
    fun notificationTextUpdatesForChargingStateAndRemainsSilent() {
        val context = ApplicationProvider.getApplicationContext<Context>()

        val normal = ShedStatusNotification.build(context, interrupted = false)
        assertEquals(
            context.getString(R.string.status_monitoring),
            normal.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
        )
        assertTrue((normal.flags and Notification.FLAG_ONGOING_EVENT) != 0)
        assertTrue((normal.flags and Notification.FLAG_ONLY_ALERT_ONCE) != 0)

        val interrupted = ShedStatusNotification.build(context, interrupted = true)
        assertEquals(
            context.getString(R.string.status_charging_stopped),
            interrupted.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
        )
        assertTrue((interrupted.flags and Notification.FLAG_ONLY_ALERT_ONCE) != 0)
    }

    @Test
    fun existingChannel_preservesUserConfiguredPreferences() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = context.getSystemService(NotificationManager::class.java)
        // Use a unique channel ID because Android remembers deleted settings for previously created IDs.
        val testChannelId = "test_existing_channel_${System.nanoTime()}"

        val existing = android.app.NotificationChannel(
            testChannelId,
            "Old Name",
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            setSound(null, null)
            enableVibration(false)
            setShowBadge(true)
        }
        manager.createNotificationChannel(existing)
        val before = manager.getNotificationChannel(testChannelId)!!

        try {
            val after = ShedStatusNotification.ensureChannel(context, testChannelId)
            assertEquals(before.importance, after.importance)
            assertEquals(before.canShowBadge(), after.canShowBadge())
            assertEquals(before.lockscreenVisibility, after.lockscreenVisibility)
            assertTrue("Existing user-controlled badge setting must not be overridden", after.canShowBadge())
            assertEquals(context.getString(R.string.shed_notif_channel_name), after.name?.toString())
            assertNull(after.sound)
            assertFalse(after.shouldVibrate())
        } finally {
            manager.deleteNotificationChannel(testChannelId)
        }
    }
}
