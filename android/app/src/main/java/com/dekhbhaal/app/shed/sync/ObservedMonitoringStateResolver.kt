package com.dekhbhaal.app.shed.sync

import com.dekhbhaal.app.data.prefs.AppSettings
import com.dekhbhaal.app.data.prefs.MonitoringStatus

/**
 * Resolves the wire `monitoringState` reported by heartbeats using real observed service/status state,
 * never trusting [AppSettings.monitoringEnabled] intent alone.
 */
object ObservedMonitoringStateResolver {
    fun resolve(settings: AppSettings, serviceRunning: Boolean): String = when {
        settings.monitoringStatus == MonitoringStatus.ACTIVE && serviceRunning -> "MONITORING"
        settings.monitoringStatus == MonitoringStatus.START_FAILED -> "UNAVAILABLE"
        settings.monitoringEnabled && !serviceRunning && settings.monitoringStatus != MonitoringStatus.START_REQUESTED ->
            "UNAVAILABLE"
        settings.monitoringStatus == MonitoringStatus.STOPPED &&
            !settings.monitoringEnabled &&
            settings.monitoringStatusUpdatedAtMs == null -> "NOT_STARTED"
        else -> "STOPPED"
    }
}
