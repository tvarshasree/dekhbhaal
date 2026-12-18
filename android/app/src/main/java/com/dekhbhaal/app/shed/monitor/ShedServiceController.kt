package com.dekhbhaal.app.shed.monitor

import android.app.ForegroundServiceStartNotAllowedException
import android.app.ForegroundServiceTypeException
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.dekhbhaal.app.core.PhoneRole
import com.dekhbhaal.app.data.prefs.MonitoringFailureReason
import com.dekhbhaal.app.data.prefs.MonitoringStatus
import com.dekhbhaal.app.data.prefs.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

sealed interface MonitoringStartResult {
    data object Started : MonitoringStartResult
    data object RejectedRole : MonitoringStartResult
    data class Failed(val reason: MonitoringFailureReason) : MonitoringStartResult
}

/**
 * Boundary between ViewModels / receivers and [ChargingMonitorService].
 * Serializes role switches and start/stop commands so role changes cannot race with startup.
 */
interface ShedServiceController {
    val serviceRunning: StateFlow<Boolean>
    suspend fun startMonitoring(): MonitoringStartResult
    suspend fun stopMonitoring()
    suspend fun selectRole(role: PhoneRole)
    suspend fun reconcileAfterLaunch()
}

/** In-process live state of [ChargingMonitorService], kept separate from persisted SettingsStore status. */
internal object ShedServiceRuntime {
    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    fun markRunning() {
        _isRunning.value = true
    }

    fun markStopped() {
        _isRunning.value = false
    }
}

class AndroidShedServiceController(
    context: Context,
    private val settingsStore: SettingsStore,
    private val startForegroundServiceAction: () -> Unit = {
        ContextCompat.startForegroundService(context.applicationContext, ChargingMonitorService.startIntent(context.applicationContext))
    },
    private val stopServiceAction: () -> Unit = {
        context.applicationContext.stopService(ChargingMonitorService.startIntent(context.applicationContext))
    },
    private val nowMs: () -> Long = System::currentTimeMillis,
) : ShedServiceController {

    private val mutex = Mutex()

    override val serviceRunning: StateFlow<Boolean> = ShedServiceRuntime.isRunning

    override suspend fun startMonitoring(): MonitoringStartResult = mutex.withLock {
        val current = settingsStore.settings.first()
        if (current.role != PhoneRole.SHED) {
            settingsStore.setMonitoringEnabled(false)
            settingsStore.recordMonitoringStatus(
                status = MonitoringStatus.START_FAILED,
                reason = MonitoringFailureReason.ROLE_NOT_SHED,
                atMs = nowMs(),
            )
            Log.w(TAG, "rejected monitoring start: role=${current.role}")
            return@withLock MonitoringStartResult.RejectedRole
        }

        // Prevent duplicate foreground-service starts on repeated Start taps or duplicate broadcasts.
        if (serviceRunning.value) {
            settingsStore.setMonitoringEnabled(true)
            settingsStore.recordMonitoringStatus(
                status = MonitoringStatus.ACTIVE,
                reason = null,
                atMs = nowMs(),
            )
            return@withLock MonitoringStartResult.Started
        }

        if (current.monitoringStatus == MonitoringStatus.START_REQUESTED &&
            (nowMs() - (current.monitoringStatusUpdatedAtMs ?: 0L)) <= STALE_START_REQUEST_MS
        ) {
            return@withLock MonitoringStartResult.Started
        }

        settingsStore.setMonitoringEnabled(true)
        // Never report ACTIVE until ChargingMonitorService itself finishes FGS promotion and role checks.
        settingsStore.recordMonitoringStatus(
            status = MonitoringStatus.START_REQUESTED,
            reason = null,
            atMs = nowMs(),
        )

        return@withLock try {
            startForegroundServiceAction()
            MonitoringStartResult.Started
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val reason = classifyStartException(e)
            ShedServiceRuntime.markStopped()
            settingsStore.recordMonitoringStatus(
                status = MonitoringStatus.START_FAILED,
                reason = reason,
                atMs = nowMs(),
            )
            Log.e(TAG, "failed to start ChargingMonitorService: $reason", e)
            MonitoringStartResult.Failed(reason)
        }
    }

    override suspend fun stopMonitoring() = mutex.withLock {
        settingsStore.setMonitoringEnabled(false)
        runCatching { stopServiceAction() }
        ShedServiceRuntime.markStopped()
        settingsStore.recordMonitoringStatus(
            status = MonitoringStatus.STOPPED,
            reason = null,
            atMs = nowMs(),
        )
    }

    override suspend fun selectRole(role: PhoneRole) = mutex.withLock {
        settingsStore.setRole(role, nowMs())
        if (role != PhoneRole.SHED) {
            runCatching { stopServiceAction() }
            ShedServiceRuntime.markStopped()
        }
    }

    override suspend fun reconcileAfterLaunch() = mutex.withLock {
        val current = settingsStore.settings.first()
        val alive = serviceRunning.value
        val staleStartRequest = current.monitoringStatus == MonitoringStatus.START_REQUESTED &&
            (nowMs() - (current.monitoringStatusUpdatedAtMs ?: 0L)) > STALE_START_REQUEST_MS
        if (!alive && (current.monitoringStatus == MonitoringStatus.ACTIVE || staleStartRequest)) {
            settingsStore.recordMonitoringStatus(
                status = MonitoringStatus.STOPPED,
                reason = null,
                atMs = nowMs(),
            )
        }
    }

    internal companion object {
        private const val TAG = "ShedServiceController"
        private const val STALE_START_REQUEST_MS = 15_000L

        fun classifyStartException(e: Throwable): MonitoringFailureReason = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && e is ForegroundServiceStartNotAllowedException ->
                MonitoringFailureReason.FGS_START_NOT_ALLOWED
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && e is ForegroundServiceTypeException ->
                MonitoringFailureReason.FGS_TYPE_NOT_ALLOWED
            e is SecurityException -> MonitoringFailureReason.SECURITY_EXCEPTION
            else -> MonitoringFailureReason.START_EXCEPTION
        }
    }
}
