package com.dekhbhaal.app.shed.sync

import com.dekhbhaal.app.core.AppLanguage
import com.dekhbhaal.app.core.PhoneRole
import com.dekhbhaal.app.data.prefs.AppSettings
import com.dekhbhaal.app.data.prefs.MonitoringFailureReason
import com.dekhbhaal.app.data.prefs.MonitoringStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class ObservedMonitoringStateResolverTest {

    @Test
    fun reportsRealServiceStateNotIntentAlone() {
        val intentEnabledDeadService = AppSettings(
            language = AppLanguage.ENGLISH,
            role = PhoneRole.SHED,
            monitoringEnabled = true,
            monitoringStatus = MonitoringStatus.ACTIVE,
            monitoringStatusUpdatedAtMs = 1000L,
        )
        assertEquals("UNAVAILABLE", ObservedMonitoringStateResolver.resolve(intentEnabledDeadService, serviceRunning = false))
        assertEquals("MONITORING", ObservedMonitoringStateResolver.resolve(intentEnabledDeadService, serviceRunning = true))

        val failedStart = intentEnabledDeadService.copy(
            monitoringStatus = MonitoringStatus.START_FAILED,
            monitoringFailureReason = MonitoringFailureReason.FGS_START_NOT_ALLOWED,
        )
        assertEquals("UNAVAILABLE", ObservedMonitoringStateResolver.resolve(failedStart, serviceRunning = false))

        val stopped = AppSettings(
            language = AppLanguage.ENGLISH,
            role = PhoneRole.SHED,
            monitoringEnabled = false,
            monitoringStatus = MonitoringStatus.STOPPED,
            monitoringStatusUpdatedAtMs = 1000L,
        )
        assertEquals("STOPPED", ObservedMonitoringStateResolver.resolve(stopped, serviceRunning = false))

        val neverStarted = AppSettings(language = AppLanguage.ENGLISH, role = PhoneRole.SHED)
        assertEquals("NOT_STARTED", ObservedMonitoringStateResolver.resolve(neverStarted, serviceRunning = false))
    }
}
