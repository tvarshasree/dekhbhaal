package com.dekhbhaal.app.shed.monitor

import android.content.Context
import android.content.ContextWrapper
import com.dekhbhaal.app.core.PhoneRole
import com.dekhbhaal.app.data.prefs.InMemoryPreferencesDataStore
import com.dekhbhaal.app.data.prefs.MonitoringFailureReason
import com.dekhbhaal.app.data.prefs.MonitoringStatus
import com.dekhbhaal.app.data.prefs.SettingsStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ShedServiceControllerTest {

    private fun newStore(): SettingsStore = SettingsStore(InMemoryPreferencesDataStore())

    private fun dummyContext(): Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
    }

    @Test
    fun startMonitoring_rejectedWhenRoleIsCaretakerOrUnset() = runTest {
        val store = newStore()
        var started = false
        val controller = AndroidShedServiceController(
            context = dummyContext(),
            settingsStore = store,
            startForegroundServiceAction = { started = true },
            stopServiceAction = {},
            nowMs = { 1_000L },
        )

        // Role unset
        assertEquals(MonitoringStartResult.RejectedRole, controller.startMonitoring())
        assertFalse(started)
        var settings = store.settings.first()
        assertFalse(settings.monitoringEnabled)
        assertEquals(MonitoringStatus.START_FAILED, settings.monitoringStatus)
        assertEquals(MonitoringFailureReason.ROLE_NOT_SHED, settings.monitoringStatusUpdatedAtMs?.let { settings.monitoringFailureReason })

        // Role CARETAKER
        store.setRole(PhoneRole.CARETAKER)
        assertEquals(MonitoringStartResult.RejectedRole, controller.startMonitoring())
        assertFalse(started)
        settings = store.settings.first()
        assertFalse(settings.monitoringEnabled)
        assertEquals(MonitoringStatus.START_FAILED, settings.monitoringStatus)
        assertEquals(MonitoringFailureReason.ROLE_NOT_SHED, settings.monitoringFailureReason)
    }

    @Test
    fun startMonitoring_setsStartRequestedNeverActiveUntilServiceConfirms() = runTest {
        val store = newStore()
        store.setRole(PhoneRole.SHED)
        ShedServiceRuntime.markStopped()

        var serviceStartCalled = 0
        val controller = AndroidShedServiceController(
            context = dummyContext(),
            settingsStore = store,
            startForegroundServiceAction = { serviceStartCalled++ },
            stopServiceAction = {},
            nowMs = { 2_000L },
        )

        assertEquals(MonitoringStartResult.Started, controller.startMonitoring())
        assertEquals(1, serviceStartCalled)
        val settings = store.settings.first()
        assertTrue(settings.monitoringEnabled)
        assertEquals(MonitoringStatus.START_REQUESTED, settings.monitoringStatus)
        assertNull(settings.monitoringFailureReason)
    }

    @Test
    fun startMonitoring_recordsFailureReasonOnSecurityOrIllegalStateException() = runTest {
        val store = newStore()
        store.setRole(PhoneRole.SHED)

        val secController = AndroidShedServiceController(
            context = dummyContext(),
            settingsStore = store,
            startForegroundServiceAction = { throw SecurityException("denied") },
            stopServiceAction = {},
            nowMs = { 3_000L },
        )
        assertEquals(
            MonitoringStartResult.Failed(MonitoringFailureReason.SECURITY_EXCEPTION),
            secController.startMonitoring(),
        )
        var settings = store.settings.first()
        assertTrue(settings.monitoringEnabled) // intent stays separate from status
        assertEquals(MonitoringStatus.START_FAILED, settings.monitoringStatus)
        assertEquals(MonitoringFailureReason.SECURITY_EXCEPTION, settings.monitoringFailureReason)
        assertEquals(3_000L, settings.monitoringStatusUpdatedAtMs)

        val stateController = AndroidShedServiceController(
            context = dummyContext(),
            settingsStore = store,
            startForegroundServiceAction = { throw IllegalStateException("background blocked") },
            stopServiceAction = {},
            nowMs = { 4_000L },
        )
        assertEquals(
            MonitoringStartResult.Failed(MonitoringFailureReason.START_EXCEPTION),
            stateController.startMonitoring(),
        )
        settings = store.settings.first()
        assertEquals(MonitoringStatus.START_FAILED, settings.monitoringStatus)
        assertEquals(MonitoringFailureReason.START_EXCEPTION, settings.monitoringFailureReason)
        assertEquals(4_000L, settings.monitoringStatusUpdatedAtMs)
    }

    @Test
    fun selectRoleCaretaker_stopsServiceAndCannotRaceWithStartup() = runTest {
        val store = newStore()
        store.setRole(PhoneRole.SHED)
        var stopCount = 0
        val inStartGate = CompletableDeferred<Unit>()
        val releaseStart = CompletableDeferred<Unit>()

        val controller = AndroidShedServiceController(
            context = dummyContext(),
            settingsStore = store,
            startForegroundServiceAction = {
                inStartGate.complete(Unit)
                // Simulate synchronous service-start call while mutex is held
                while (!releaseStart.isCompleted) {
                    Thread.yield()
                }
            },
            stopServiceAction = { stopCount++ },
            nowMs = { 5_000L },
        )

        releaseStart.complete(Unit)
        val startDeferred = async { controller.startMonitoring() }
        val roleDeferred = async { controller.selectRole(PhoneRole.CARETAKER) }
        startDeferred.await()
        roleDeferred.await()

        val settings = store.settings.first()
        assertEquals(PhoneRole.CARETAKER, settings.role)
        assertFalse(settings.monitoringEnabled)
        assertEquals(MonitoringStatus.STOPPED, settings.monitoringStatus)
        assertEquals(1, stopCount)
    }

    @Test
    fun reconcileAfterLaunch_resetsStaleActiveToStoppedWhenServiceNotRunning() = runTest {
        val store = newStore()
        store.setRole(PhoneRole.SHED)
        store.setMonitoringEnabled(true)
        store.recordMonitoringStatus(MonitoringStatus.ACTIVE, atMs = 1_000L)
        ShedServiceRuntime.markStopped()

        val controller = AndroidShedServiceController(
            context = dummyContext(),
            settingsStore = store,
            startForegroundServiceAction = {},
            stopServiceAction = {},
            nowMs = { 9_000L },
        )
        controller.reconcileAfterLaunch()

        val settings = store.settings.first()
        assertTrue(settings.monitoringEnabled)
        assertEquals(MonitoringStatus.STOPPED, settings.monitoringStatus)
        assertEquals(9_000L, settings.monitoringStatusUpdatedAtMs)
    }

    @Test
    fun repeatedStartTaps_doNotDuplicateForegroundServiceStarts() = runTest {
        val store = newStore()
        store.setRole(PhoneRole.SHED)
        ShedServiceRuntime.markStopped()
        var startCalls = 0
        val controller = AndroidShedServiceController(
            context = dummyContext(),
            settingsStore = store,
            startForegroundServiceAction = { startCalls++ },
            stopServiceAction = {},
            nowMs = { 10_000L },
        )

        assertEquals(MonitoringStartResult.Started, controller.startMonitoring())
        // Second tap while START_REQUESTED is active
        assertEquals(MonitoringStartResult.Started, controller.startMonitoring())
        assertEquals(1, startCalls)

        // Tap again once service is actually running
        ShedServiceRuntime.markRunning()
        assertEquals(MonitoringStartResult.Started, controller.startMonitoring())
        assertEquals(1, startCalls)
        assertEquals(MonitoringStatus.ACTIVE, store.settings.first().monitoringStatus)
        ShedServiceRuntime.markStopped()
    }

    @Test
    fun stopMonitoring_clearsEnabledStopsServiceAndMarksStopped() = runTest {
        val store = newStore()
        store.setRole(PhoneRole.SHED)
        store.setMonitoringEnabled(true)
        store.recordMonitoringStatus(MonitoringStatus.ACTIVE, atMs = 1_000L)
        ShedServiceRuntime.markRunning()
        var stopCalls = 0

        val controller = AndroidShedServiceController(
            context = dummyContext(),
            settingsStore = store,
            startForegroundServiceAction = {},
            stopServiceAction = { stopCalls++ },
            nowMs = { 11_000L },
        )

        controller.stopMonitoring()
        assertEquals(1, stopCalls)
        assertFalse(controller.serviceRunning.value)
        val settings = store.settings.first()
        assertFalse(settings.monitoringEnabled)
        assertEquals(MonitoringStatus.STOPPED, settings.monitoringStatus)
        assertEquals(11_000L, settings.monitoringStatusUpdatedAtMs)
    }

    @Test
    fun startMonitoring_handlesDataStoreReadFailureWithoutCrashing() = runTest {
        val failingDataStore = object : androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences> {
            override val data = kotlinx.coroutines.flow.flow<androidx.datastore.preferences.core.Preferences> {
                throw IllegalStateException("datastore corrupt")
            }
            override suspend fun updateData(
                transform: suspend (t: androidx.datastore.preferences.core.Preferences) -> androidx.datastore.preferences.core.Preferences,
            ): androidx.datastore.preferences.core.Preferences = throw IllegalStateException("datastore corrupt")
        }
        val controller = AndroidShedServiceController(
            context = dummyContext(),
            settingsStore = SettingsStore(failingDataStore),
            startForegroundServiceAction = {},
            stopServiceAction = {},
        )
        var threw = false
        try {
            controller.startMonitoring()
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue(threw)
    }
}
