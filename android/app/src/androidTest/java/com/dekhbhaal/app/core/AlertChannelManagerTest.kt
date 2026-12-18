package com.dekhbhaal.app.core

import android.app.NotificationManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dekhbhaal.app.caretaker.AlertChannelManager
import com.dekhbhaal.app.caretaker.AlertPreferences
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AlertChannelManagerTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val manager = context.getSystemService(NotificationManager::class.java)

    private fun alertChannels() =
        manager.notificationChannels.filter { it.id.startsWith(AlertPreferences.CHANNEL_PREFIX) }

    @After
    fun tearDown() = alertChannels().forEach { manager.deleteNotificationChannel(it.id) }

    @Test
    fun changingPreferencesReplacesTheChannelWithTheChosenSoundAndVibration() {
        val alerts = AlertChannelManager(context)

        alerts.apply(AlertPreferences(customSound = false, vibration = true))
        val first = alertChannels().single()
        assertTrue(first.shouldVibrate())

        alerts.apply(AlertPreferences(customSound = true, vibration = false))
        val second = alertChannels().single()
        assertEquals("android.resource://${context.packageName}/raw/alert_custom", second.sound.toString())
        assertTrue(!second.shouldVibrate())
        assertEquals(NotificationManager.IMPORTANCE_HIGH, second.importance)
    }
}
