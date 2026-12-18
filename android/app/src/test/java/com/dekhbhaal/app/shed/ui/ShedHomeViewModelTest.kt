package com.dekhbhaal.app.shed.ui

import com.dekhbhaal.app.core.DevicePermissionsSnapshot
import com.dekhbhaal.app.core.DeviceStateReader
import com.dekhbhaal.app.core.PhoneRole
import com.dekhbhaal.app.data.db.ShedLocalTelemetry
import com.dekhbhaal.app.data.db.ShedTelemetrySource
import com.dekhbhaal.app.data.prefs.InMemoryPreferencesDataStore
import com.dekhbhaal.app.data.prefs.MonitoringFailureReason
import com.dekhbhaal.app.data.prefs.MonitoringStatus
import com.dekhbhaal.app.data.prefs.SettingsStore
import com.dekhbhaal.app.shed.monitor.MonitoringStartResult
import com.dekhbhaal.app.shed.monitor.PlugType
import com.dekhbhaal.app.shed.monitor.ShedServiceController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ShedHomeViewModelTest {

    private val mainDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun newStore(): SettingsStore = SettingsStore(InMemoryPreferencesDataStore())

    private fun fakeTelemetry(): ShedTelemetrySource = object : ShedTelemetrySource {
        override fun observeTelemetry() = flowOf(
            ShedLocalTelemetry(
                lastPluggedIn = true,
                lastPlugType = PlugType.AC,
                unresumedIncidentId = null,
                pendingEventCount = 0,
            ),
        )
    }

    private class FakeController(private val store: SettingsStore) : ShedServiceController {
        private val _running = MutableStateFlow(false)
        override val serviceRunning: StateFlow<Boolean> = _running

        override suspend fun startMonitoring(): MonitoringStartResult {
            store.setMonitoringEnabled(true)
            _running.value = true
            store.recordMonitoringStatus(MonitoringStatus.ACTIVE)
            return MonitoringStartResult.Started
        }

        override suspend fun stopMonitoring() {
            store.setMonitoringEnabled(false)
            _running.value = false
            store.recordMonitoringStatus(MonitoringStatus.STOPPED)
        }

        override suspend fun selectRole(role: PhoneRole) {
            store.setRole(role)
        }

        override suspend fun reconcileAfterLaunch() = Unit
    }

    @Test
    fun notificationDenial_doesNotMarkMonitoringUnavailable() = runTest(mainDispatcher) {
        val store = newStore()
        store.setRole(PhoneRole.SHED)
        var snapshot = DevicePermissionsSnapshot(notificationsEnabled = false, batteryOptimizationExempt = false)
        val vm = ShedHomeViewModel(
            settingsStore = store,
            telemetrySource = fakeTelemetry(),
            serviceController = FakeController(store),
            deviceStateReader = object : DeviceStateReader {
                override fun read() = snapshot
            },
        )
        val collectJob = backgroundScope.launch { vm.uiState.collect { } }

        vm.onStartMonitoringClicked()
        advanceUntilIdle()

        val state = vm.uiState.value
        assertTrue(state.isMonitoringActive)
        assertEquals(MonitoringStatus.ACTIVE, state.monitoringStatus)
        assertFalse(state.notificationsEnabled)

        // Turning notifications on updates independently without disrupting monitoring
        snapshot = snapshot.copy(notificationsEnabled = true)
        vm.refreshDeviceState()
        advanceUntilIdle()
        assertTrue(vm.uiState.value.notificationsEnabled)
        assertTrue(vm.uiState.value.isMonitoringActive)
        collectJob.cancel()
    }

    @Test
    fun batteryExemption_readsLiveState_andUnavailableRequestIsGraceful() = runTest(mainDispatcher) {
        val store = newStore()
        store.setRole(PhoneRole.SHED)
        var snapshot = DevicePermissionsSnapshot(notificationsEnabled = true, batteryOptimizationExempt = false)
        val vm = ShedHomeViewModel(
            settingsStore = store,
            telemetrySource = fakeTelemetry(),
            serviceController = FakeController(store),
            deviceStateReader = object : DeviceStateReader {
                override fun read() = snapshot
            },
        )
        val collectJob = backgroundScope.launch { vm.uiState.collect { } }
        advanceUntilIdle()

        assertFalse(vm.uiState.value.batteryOptimizationExempt)
        vm.onBatteryRequestUnavailable()
        advanceUntilIdle()
        assertTrue(vm.uiState.value.batteryRequestUnavailable)

        // User skips prompt, then later grants exemption in Android settings: live check wins
        vm.onSkipBatteryOptimization()
        snapshot = snapshot.copy(batteryOptimizationExempt = true)
        vm.refreshDeviceState()
        advanceUntilIdle()

        assertTrue(vm.uiState.value.batteryOptimizationExempt)
        assertFalse(vm.uiState.value.batteryRequestUnavailable)
        collectJob.cancel()
    }

    @Test
    fun serviceStartFailure_preservesIntentSeparatelyFromFailedStatus() = runTest(mainDispatcher) {
        val store = newStore()
        store.setRole(PhoneRole.SHED)
        val failingController = object : ShedServiceController {
            override val serviceRunning: StateFlow<Boolean> = MutableStateFlow(false)
            override suspend fun startMonitoring(): MonitoringStartResult {
                store.setMonitoringEnabled(true)
                store.recordMonitoringStatus(MonitoringStatus.START_FAILED, MonitoringFailureReason.FGS_START_NOT_ALLOWED)
                return MonitoringStartResult.Failed(MonitoringFailureReason.FGS_START_NOT_ALLOWED)
            }
            override suspend fun stopMonitoring() = Unit
            override suspend fun selectRole(role: PhoneRole) = Unit
            override suspend fun reconcileAfterLaunch() = Unit
        }
        val vm = ShedHomeViewModel(
            settingsStore = store,
            telemetrySource = fakeTelemetry(),
            serviceController = failingController,
            deviceStateReader = object : DeviceStateReader {
                override fun read() = DevicePermissionsSnapshot(true, true)
            },
        )
        val collectJob = backgroundScope.launch { vm.uiState.collect { } }

        vm.onStartMonitoringClicked()
        advanceUntilIdle()

        val state = vm.uiState.value
        assertTrue(state.monitoringEnabled)
        assertFalse(state.isMonitoringActive)
        assertEquals(MonitoringStatus.START_FAILED, state.monitoringStatus)
        assertEquals(MonitoringFailureReason.FGS_START_NOT_ALLOWED, state.monitoringFailureReason)
        collectJob.cancel()
    }
}
