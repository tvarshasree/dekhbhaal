package com.dekhbhaal.app.shed.sync

import com.dekhbhaal.app.core.DeviceStateReader
import com.dekhbhaal.app.core.PhoneRole
import com.dekhbhaal.app.data.db.ShedIncidentRepository
import com.dekhbhaal.app.data.prefs.SettingsStore
import com.dekhbhaal.app.data.remote.HeartbeatOutcome
import com.dekhbhaal.app.data.remote.HeartbeatRequest
import com.dekhbhaal.app.data.remote.ShedApiGateway
import com.dekhbhaal.app.shed.monitor.PowerReading
import com.dekhbhaal.app.shed.monitor.ShedServiceController
import kotlinx.coroutines.flow.first
import java.time.Instant

/**
 * Inspects real observed service/monitoring status, live OS permissions, and Room outbox count
 * to report a truthful heartbeat without confusing heartbeat liveness with monitoring reliability.
 */
class HeartbeatProcessor(
    private val settingsStore: SettingsStore,
    private val repository: ShedIncidentRepository,
    private val serviceController: ShedServiceController,
    private val deviceStateReader: DeviceStateReader,
    private val powerReader: () -> PowerReading,
    private val gateway: ShedApiGateway,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {

    suspend fun sendOnce(): HeartbeatOutcome {
        val settings = settingsStore.settings.first()
        if (settings.role != PhoneRole.SHED || !settings.isShedRegistered) {
            return HeartbeatOutcome.Rejected("ROLE_OR_UNREGISTERED")
        }
        val shedId = settings.shedId ?: return HeartbeatOutcome.Rejected("ROLE_OR_UNREGISTERED")

        val monitoringState = ObservedMonitoringStateResolver.resolve(
            settings = settings,
            serviceRunning = serviceController.serviceRunning.value,
        )
        val power = powerReader()
        val osState = deviceStateReader.read()
        val pendingCount = repository.pendingEventCount()

        return gateway.sendHeartbeat(
            shedId = shedId,
            request = HeartbeatRequest(
                monitoringState = monitoringState,
                charging = power.pluggedIn,
                batteryPct = power.batteryPct,
                pendingEvents = pendingCount,
                notificationsEnabled = osState.notificationsEnabled,
                batteryOptimizationExempt = osState.batteryOptimizationExempt,
                deviceTime = Instant.ofEpochMilli(nowMs()).toString(),
            ),
        )
    }
}
