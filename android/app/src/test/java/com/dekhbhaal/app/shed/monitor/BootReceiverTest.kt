package com.dekhbhaal.app.shed.monitor

import android.content.Intent
import com.dekhbhaal.app.core.PhoneRole
import com.dekhbhaal.app.data.prefs.BootRecoveryOutcome
import com.dekhbhaal.app.data.prefs.InMemoryPreferencesDataStore
import com.dekhbhaal.app.data.prefs.MonitoringFailureReason
import com.dekhbhaal.app.data.prefs.SettingsStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BootReceiverTest {

    private fun newStore(): SettingsStore = SettingsStore(InMemoryPreferencesDataStore())

    private class FakeController(
        private val result: MonitoringStartResult = MonitoringStartResult.Started,
    ) : ShedServiceController {
        var startCalls = 0
        override val serviceRunning: StateFlow<Boolean> = MutableStateFlow(false)
        override suspend fun startMonitoring(): MonitoringStartResult {
            startCalls++
            return result
        }
        override suspend fun stopMonitoring() = Unit
        override suspend fun selectRole(role: PhoneRole) = Unit
        override suspend fun reconcileAfterLaunch() = Unit
    }

    @Test
    fun bootCompleted_restartsOnlyWhenShedAndMonitoringEnabled() = runTest {
        val store = newStore()
        store.setRole(PhoneRole.SHED)
        store.setMonitoringEnabled(true)
        val controller = FakeController(MonitoringStartResult.Started)
        val handler = BootRecoveryHandler(store, controller, nowMs = { 10_000L })

        handler.handle(Intent.ACTION_BOOT_COMPLETED)

        assertEquals(1, controller.startCalls)
        val s = store.settings.first()
        assertEquals(BootRecoveryOutcome.STARTED, s.lastBootOutcome)
        assertEquals(Intent.ACTION_BOOT_COMPLETED, s.lastBootAction)
        assertEquals(10_000L, s.lastBootAtMs)
    }

    @Test
    fun myPackageReplaced_restartsIndependentlyWhenShedAndMonitoringEnabled() = runTest {
        val store = newStore()
        store.setRole(PhoneRole.SHED)
        store.setMonitoringEnabled(true)
        val controller = FakeController(MonitoringStartResult.Started)
        val handler = BootRecoveryHandler(store, controller, nowMs = { 20_000L })

        handler.handle(Intent.ACTION_MY_PACKAGE_REPLACED)

        assertEquals(1, controller.startCalls)
        val s = store.settings.first()
        assertEquals(BootRecoveryOutcome.STARTED, s.lastBootOutcome)
        assertEquals(Intent.ACTION_MY_PACKAGE_REPLACED, s.lastBootAction)
        assertEquals(20_000L, s.lastBootAtMs)
    }

    @Test
    fun bootCompleted_skippedWhenCaretakerOrUnsetOrDisabled() = runTest {
        val store = newStore()
        val controller = FakeController()
        val handler = BootRecoveryHandler(store, controller, nowMs = { 30_000L })

        // Unset
        handler.handle(Intent.ACTION_BOOT_COMPLETED)
        assertEquals(0, controller.startCalls)
        assertEquals(BootRecoveryOutcome.SKIPPED_ROLE, store.settings.first().lastBootOutcome)

        // Caretaker
        store.setRole(PhoneRole.CARETAKER)
        handler.handle(Intent.ACTION_MY_PACKAGE_REPLACED)
        assertEquals(0, controller.startCalls)
        assertEquals(BootRecoveryOutcome.SKIPPED_ROLE, store.settings.first().lastBootOutcome)

        // Shed, but monitoringEnabled = false on both BOOT_COMPLETED and MY_PACKAGE_REPLACED
        store.setRole(PhoneRole.SHED)
        store.setMonitoringEnabled(false)
        handler.handle(Intent.ACTION_BOOT_COMPLETED)
        assertEquals(0, controller.startCalls)
        assertEquals(BootRecoveryOutcome.SKIPPED_DISABLED, store.settings.first().lastBootOutcome)

        handler.handle(Intent.ACTION_MY_PACKAGE_REPLACED)
        assertEquals(0, controller.startCalls)
        assertEquals(BootRecoveryOutcome.SKIPPED_DISABLED, store.settings.first().lastBootOutcome)
        assertEquals(Intent.ACTION_MY_PACKAGE_REPLACED, store.settings.first().lastBootAction)
    }

    @Test
    fun bootRecovery_handlesDataStoreFailureSafelyAndFinishesPendingResult() = runTest {
        val failingDataStore = object : androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences> {
            override val data = kotlinx.coroutines.flow.flow<androidx.datastore.preferences.core.Preferences> {
                throw IllegalStateException("datastore corrupt")
            }
            override suspend fun updateData(
                transform: suspend (t: androidx.datastore.preferences.core.Preferences) -> androidx.datastore.preferences.core.Preferences,
            ): androidx.datastore.preferences.core.Preferences = throw IllegalStateException("datastore corrupt")
        }
        val controller = FakeController()
        val handler = BootRecoveryHandler(SettingsStore(failingDataStore), controller)
        var finished = false
        val handle = object : BootReceiver.PendingHandle {
            override fun finish() {
                finished = true
            }
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        BootReceiver.dispatch(Intent.ACTION_BOOT_COMPLETED, handle, handler, dispatcher)
        advanceUntilIdle()
        assertEquals(0, controller.startCalls)
        assertTrue(finished)
    }

    @Test
    fun bootRecovery_recordsFailureWhenServiceStartFails() = runTest {
        val store = newStore()
        store.setRole(PhoneRole.SHED)
        store.setMonitoringEnabled(true)
        val controller = FakeController(MonitoringStartResult.Failed(MonitoringFailureReason.FGS_START_NOT_ALLOWED))
        val handler = BootRecoveryHandler(store, controller, nowMs = { 40_000L })

        handler.handle(Intent.ACTION_BOOT_COMPLETED)

        assertEquals(1, controller.startCalls)
        assertEquals(BootRecoveryOutcome.FAILED, store.settings.first().lastBootOutcome)
    }

    @Test
    fun bootReceiverDispatch_alwaysFinishesPendingResultEvenOnFailure() = runTest {
        val store = newStore()
        store.setRole(PhoneRole.SHED)
        store.setMonitoringEnabled(true)
        val throwingController = object : ShedServiceController {
            override val serviceRunning: StateFlow<Boolean> = MutableStateFlow(false)
            override suspend fun startMonitoring(): MonitoringStartResult {
                throw IllegalStateException("boom")
            }
            override suspend fun stopMonitoring() = Unit
            override suspend fun selectRole(role: PhoneRole) = Unit
            override suspend fun reconcileAfterLaunch() = Unit
        }
        val handler = BootRecoveryHandler(store, throwingController)
        var finished = false
        val handle = object : BootReceiver.PendingHandle {
            override fun finish() {
                finished = true
            }
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        BootReceiver.dispatch(Intent.ACTION_BOOT_COMPLETED, handle, handler, dispatcher)
        advanceUntilIdle()
        assertTrue(finished)
    }
}
