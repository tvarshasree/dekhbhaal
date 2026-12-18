package com.dekhbhaal.app.shed.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.dekhbhaal.app.core.ConnectivitySource
import com.dekhbhaal.app.core.DevicePermissionsSnapshot
import com.dekhbhaal.app.core.DeviceStateReader
import com.dekhbhaal.app.data.db.ShedLocalTelemetry
import com.dekhbhaal.app.data.db.ShedTelemetrySource
import com.dekhbhaal.app.data.prefs.AppSettings
import com.dekhbhaal.app.data.prefs.MonitoringFailureReason
import com.dekhbhaal.app.data.prefs.MonitoringStatus
import com.dekhbhaal.app.data.prefs.SettingsStore
import com.dekhbhaal.app.shed.monitor.MonitoringStartResult
import com.dekhbhaal.app.shed.monitor.PlugType
import com.dekhbhaal.app.shed.monitor.ShedServiceController
import com.dekhbhaal.app.shed.sync.ShedWorkScheduler
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Immutable UI state for Shed Home and Checklist.
 * Keeps service/monitoring, notification permission, battery optimization, and sync/auth states separate.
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
    val rejectedEventCount: Int = 0,
    val isShedRegistered: Boolean = false,
    val shedName: String? = null,
    val isOnline: Boolean = true,
    val lastSyncedAtMs: Long? = null,
    val lastHeartbeatSentAtMs: Long? = null,
    val reauthReason: String? = null,
    val credentialStorageDegraded: Boolean = false,
) {
    val isMonitoringActive: Boolean
        get() = monitoringStatus == MonitoringStatus.ACTIVE && serviceRunning
}

/**
 * Shed Home ViewModel: observes persisted settings, live OS permission/exemption state,
 * Room telemetry, connectivity, and [ShedServiceController] without owning the Service lifecycle.
 */
class ShedHomeViewModel(
    private val settingsStore: SettingsStore,
    private val telemetrySource: ShedTelemetrySource,
    private val serviceController: ShedServiceController,
    private val deviceStateReader: DeviceStateReader,
    private val connectivitySource: ConnectivitySource? = null,
    private val workScheduler: ShedWorkScheduler? = null,
) : ViewModel() {

    private val deviceSnapshot = MutableStateFlow(deviceStateReader.read())
    private val batteryRequestError = MutableStateFlow(false)

    private val statusCombine = combine(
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
            rejectedEventCount = telemetry.rejectedEventCount,
            isShedRegistered = settings.isShedRegistered,
            shedName = settings.shedName,
            lastSyncedAtMs = settings.lastSyncedAtMs,
            lastHeartbeatSentAtMs = settings.lastHeartbeatSentAtMs,
            reauthReason = settings.reauthReason,
            credentialStorageDegraded = settings.credentialStorageDegraded,
        )
    }

    val uiState: StateFlow<ShedHomeUiState> = combine(
        statusCombine,
        connectivitySource?.isOnline ?: flowOf(true),
    ) { base, online ->
        base.copy(isOnline = online)
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = ShedHomeUiState(),
    )

    init {
        viewModelScope.launch {
            serviceController.reconcileAfterLaunch()
            if (settingsStore.settings.first().isShedRegistered) {
                workScheduler?.ensurePeriodicWork()
                workScheduler?.enqueueOutboxSync()
            }
        }
    }

    fun refreshDeviceState() {
        deviceSnapshot.value = deviceStateReader.read()
        if (deviceSnapshot.value.batteryOptimizationExempt) {
            batteryRequestError.value = false
        }
        connectivitySource?.isCurrentlyOnline()
    }

    fun onStartMonitoringClicked() {
        viewModelScope.launch {
            val result = serviceController.startMonitoring()
            if (result is MonitoringStartResult.Started) {
                workScheduler?.ensurePeriodicWork()
                workScheduler?.enqueueOpportunisticHeartbeat()
            }
        }
    }

    fun onStopMonitoringClicked() {
        viewModelScope.launch {
            serviceController.stopMonitoring()
            workScheduler?.enqueueOpportunisticHeartbeat()
        }
    }

    fun onSyncNowClicked() {
        workScheduler?.enqueueOutboxSync()
        workScheduler?.enqueueOpportunisticHeartbeat()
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
        private val connectivitySource: ConnectivitySource? = null,
        private val workScheduler: ShedWorkScheduler? = null,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            ShedHomeViewModel(
                settingsStore,
                telemetrySource,
                serviceController,
                deviceStateReader,
                connectivitySource,
                workScheduler,
            ) as T
    }
}
