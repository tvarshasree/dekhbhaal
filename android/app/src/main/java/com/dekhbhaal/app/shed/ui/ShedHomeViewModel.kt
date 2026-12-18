package com.dekhbhaal.app.shed.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.dekhbhaal.app.core.DevicePermissionsSnapshot
import com.dekhbhaal.app.core.DeviceStateReader
import com.dekhbhaal.app.data.db.ShedLocalTelemetry
import com.dekhbhaal.app.data.db.ShedTelemetrySource
import com.dekhbhaal.app.data.prefs.AppSettings
import com.dekhbhaal.app.data.prefs.MonitoringFailureReason
import com.dekhbhaal.app.data.prefs.MonitoringStatus
import com.dekhbhaal.app.data.prefs.SettingsStore
import com.dekhbhaal.app.shed.monitor.PlugType
import com.dekhbhaal.app.shed.monitor.ShedServiceController
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Immutable UI state for Shed Home and Checklist.
 * Keeps service/monitoring, notification permission, and battery optimization states strictly separate.
 */
data class ShedHomeUiState(
    val monitoringEnabled: Boolean = false,
    val monitoringStatus: MonitoringStatus = MonitoringStatus.STOPPED,
    val monitoringFailureReason: MonitoringFailureReason? = null,
    val serviceRunning: Boolean = false,
    val notificationsEnabled: Boolean = true,
    val batteryOptimizationExempt: Boolean = false,
    val batteryPromptSkipped: Boolean = false,
    val batteryRequestUnavailable: Boolean = false,
    val lastPluggedIn: Boolean? = null,
    val lastPlugType: PlugType = PlugType.UNKNOWN,
    val unresumedIncidentId: String? = null,
    val pendingEventCount: Int = 0,
) {
    val isMonitoringActive: Boolean
        get() = monitoringStatus == MonitoringStatus.ACTIVE && serviceRunning
}

/**
 * Shed Home ViewModel: observes persisted settings, live OS permission/exemption state,
 * Room telemetry, and [ShedServiceController] without owning the Service lifecycle.
 */
class ShedHomeViewModel(
    private val settingsStore: SettingsStore,
    private val telemetrySource: ShedTelemetrySource,
    private val serviceController: ShedServiceController,
    private val deviceStateReader: DeviceStateReader,
) : ViewModel() {

    private val deviceSnapshot = MutableStateFlow(deviceStateReader.read())
    private val batteryRequestError = MutableStateFlow(false)

    val uiState: StateFlow<ShedHomeUiState> = combine(
        settingsStore.settings,
        serviceController.serviceRunning,
        telemetrySource.observeTelemetry(),
        deviceSnapshot,
        batteryRequestError,
    ) { settings: AppSettings, running: Boolean, telemetry: ShedLocalTelemetry, os: DevicePermissionsSnapshot, batteryErr: Boolean ->
        ShedHomeUiState(
            monitoringEnabled = settings.monitoringEnabled,
            monitoringStatus = settings.monitoringStatus,
            monitoringFailureReason = settings.monitoringFailureReason,
            serviceRunning = running,
            notificationsEnabled = os.notificationsEnabled,
            batteryOptimizationExempt = os.batteryOptimizationExempt,
            batteryPromptSkipped = settings.batteryPromptSkipped,
            batteryRequestUnavailable = batteryErr && !os.batteryOptimizationExempt,
            lastPluggedIn = telemetry.lastPluggedIn,
            lastPlugType = telemetry.lastPlugType,
            unresumedIncidentId = telemetry.unresumedIncidentId,
            pendingEventCount = telemetry.pendingEventCount,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = ShedHomeUiState(),
    )

    init {
        viewModelScope.launch {
            serviceController.reconcileAfterLaunch()
        }
    }

    fun refreshDeviceState() {
        deviceSnapshot.value = deviceStateReader.read()
        if (deviceSnapshot.value.batteryOptimizationExempt) {
            batteryRequestError.value = false
        }
    }

    fun onStartMonitoringClicked() {
        viewModelScope.launch {
            serviceController.startMonitoring()
        }
    }

    fun onStopMonitoringClicked() {
        viewModelScope.launch {
            serviceController.stopMonitoring()
        }
    }

    fun onSkipBatteryOptimization() {
        viewModelScope.launch {
            settingsStore.setBatteryPromptSkipped(true)
        }
    }

    fun onBatteryRequestUnavailable() {
        batteryRequestError.value = true
    }

    class Factory(
        private val settingsStore: SettingsStore,
        private val telemetrySource: ShedTelemetrySource,
        private val serviceController: ShedServiceController,
        private val deviceStateReader: DeviceStateReader,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            ShedHomeViewModel(settingsStore, telemetrySource, serviceController, deviceStateReader) as T
    }
}
