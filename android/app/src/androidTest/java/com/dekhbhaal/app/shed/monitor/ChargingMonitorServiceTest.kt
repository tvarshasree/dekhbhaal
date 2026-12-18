package com.dekhbhaal.app.shed.monitor

import android.app.Notification
import android.os.PowerManager
import androidx.core.content.ContextCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dekhbhaal.app.DekhBhaalApp
import com.dekhbhaal.app.R
import com.dekhbhaal.app.core.PhoneRole
import com.dekhbhaal.app.core.ShedStatusNotification
import com.dekhbhaal.app.data.prefs.MonitoringFailureReason
import com.dekhbhaal.app.data.prefs.MonitoringStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Android integration tests for [ChargingMonitorService] and [ShedServiceController].
 * Note: simulated broadcasts (such as ACTION_SCREEN_OFF) verify in-process service resilience,
 * NOT physical 30-minute Doze/screen-off or reboot acceptance (which must be tested on device).
 */
@RunWith(AndroidJUnit4::class)
class ChargingMonitorServiceTest {

    private lateinit var app: DekhBhaalApp

    @Before
    fun setUp() = runBlocking {
        app = ApplicationProvider.getApplicationContext()
        app.container.serviceController.stopMonitoring()
        awaitCondition { !app.container.serviceController.serviceRunning.value }
    }

    @After
    fun tearDown() = runBlocking {
        app.container.serviceController.stopMonitoring()
        app.container.settingsStore.setMonitoringEnabled(false)
        awaitCondition { !app.container.serviceController.serviceRunning.value }
    }

    @Test
    fun serviceStartsInShedRole_andMarksMonitoringActive() = runBlocking {
        app.container.serviceController.selectRole(PhoneRole.SHED)
        val result = app.container.serviceController.startMonitoring()
        assertEquals(MonitoringStartResult.Started, result)

        awaitCondition {
            app.container.serviceController.serviceRunning.value &&
                app.container.settingsStore.settings.first().monitoringStatus == MonitoringStatus.ACTIVE
        }
        val settings = app.container.settingsStore.settings.first()
        assertTrue(settings.monitoringEnabled)
        assertEquals(MonitoringStatus.ACTIVE, settings.monitoringStatus)
        assertNull(settings.monitoringFailureReason)
    }

    @Test
    fun directServiceStartInCaretakerRole_stopsImmediatelyAndRecordsFailure() = runBlocking {
        app.container.serviceController.selectRole(PhoneRole.CARETAKER)
        ContextCompat.startForegroundService(app, ChargingMonitorService.startIntent(app))

        awaitCondition {
            val s = app.container.settingsStore.settings.first()
            !app.container.serviceController.serviceRunning.value &&
                s.monitoringStatus == MonitoringStatus.START_FAILED &&
                s.monitoringFailureReason == MonitoringFailureReason.ROLE_NOT_SHED
        }
        assertFalse(app.container.serviceController.serviceRunning.value)
    }

    @Test
    fun roleChangeToCaretakerWhileRunning_stopsServiceCleanly() = runBlocking {
        app.container.serviceController.selectRole(PhoneRole.SHED)
        app.container.serviceController.startMonitoring()
        awaitCondition { app.container.serviceController.serviceRunning.value }

        app.container.serviceController.selectRole(PhoneRole.CARETAKER)
        awaitCondition {
            !app.container.serviceController.serviceRunning.value &&
                app.container.settingsStore.settings.first().monitoringStatus == MonitoringStatus.STOPPED
        }
        val settings = app.container.settingsStore.settings.first()
        assertFalse(settings.monitoringEnabled)
        assertEquals(MonitoringStatus.STOPPED, settings.monitoringStatus)
    }

    @Test
    fun emulatorScreenOff_doesNotStopActiveMonitoringService() = runBlocking {
        app.container.serviceController.selectRole(PhoneRole.SHED)
        app.container.serviceController.startMonitoring()
        awaitCondition {
            app.container.serviceController.serviceRunning.value &&
                app.container.settingsStore.settings.first().monitoringStatus == MonitoringStatus.ACTIVE
        }

        // Emulator automation only; physical 30-min screen-off survival is verified separately on Phone A.
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val powerManager = app.getSystemService(PowerManager::class.java)
        try {
            automation.executeShellCommand("input keyevent KEYCODE_SLEEP").close()
            awaitCondition { !powerManager.isInteractive }
            delay(500)

            assertTrue(app.container.serviceController.serviceRunning.value)
            assertEquals(MonitoringStatus.ACTIVE, app.container.settingsStore.settings.first().monitoringStatus)
        } finally {
            automation.executeShellCommand("input keyevent KEYCODE_WAKEUP").close()
        }
    }

    @Test
    fun chargingNotificationBuild_reflectsInterruptedAndNormalStatesSilently() {
        val monitoringNotif = ShedStatusNotification.build(app, interrupted = false)
        val interruptedNotif = ShedStatusNotification.build(app, interrupted = true)

        assertEquals(
            app.getString(R.string.status_monitoring),
            monitoringNotif.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
        )
        assertEquals(
            app.getString(R.string.status_charging_stopped),
            interruptedNotif.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
        )
        assertTrue((monitoringNotif.flags and Notification.FLAG_ONLY_ALERT_ONCE) != 0)
        assertTrue((interruptedNotif.flags and Notification.FLAG_ONLY_ALERT_ONCE) != 0)
    }

    private suspend fun awaitCondition(timeoutMs: Long = 5_000L, predicate: suspend () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!predicate()) {
                delay(50)
            }
        }
    }
}
