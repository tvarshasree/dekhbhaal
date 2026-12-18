package com.dekhbhaal.app.shed.monitor

import android.app.ForegroundServiceStartNotAllowedException
import android.app.ForegroundServiceTypeException
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.ServiceCompat
import com.dekhbhaal.app.DekhBhaalApp
import com.dekhbhaal.app.core.PhoneRole
import com.dekhbhaal.app.core.ShedStatusNotification
import com.dekhbhaal.app.data.prefs.MonitoringFailureReason
import com.dekhbhaal.app.data.prefs.MonitoringStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Provisional `specialUse` foreground service that owns [ChargingMonitor] in Shed mode.
 * Google Play `specialUse` approval is not guaranteed.
 *
 * Security & role rules:
 *  - Promotes to foreground synchronously in [onStartCommand] to meet Android 12+ timing rules.
 *  - Independently verifies persisted [PhoneRole.SHED] and stops immediately if CARETAKER or unset.
 *  - Never reports [MonitoringStatus.ACTIVE] until promotion, role check, and monitor start succeed.
 */
class ChargingMonitorService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var roleObserverJob: Job? = null
    private var phaseObserverJob: Job? = null

    private val container get() = (application as DekhBhaalApp).container

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopMonitoringAndSelf(MonitoringStatus.STOPPED, reason = null)
            return START_NOT_STICKY
        }

        val promotionFailure = promoteToForeground()
        if (promotionFailure != null) {
            ShedServiceRuntime.markStopped()
            serviceScope.launch {
                withContext(NonCancellable) {
                    container.settingsStore.recordMonitoringStatus(
                        status = MonitoringStatus.START_FAILED,
                        reason = promotionFailure,
                    )
                }
                stopSelf()
            }
            return START_NOT_STICKY
        }

        val isStickyNullRestart = intent == null
        serviceScope.launch {
            val settings = container.settingsStore.settings.first()
            if (settings.role != PhoneRole.SHED) {
                Log.w(TAG, "stopping ChargingMonitorService: persisted role is ${settings.role}")
                stopMonitoringAndSelf(MonitoringStatus.START_FAILED, MonitoringFailureReason.ROLE_NOT_SHED, disableIntent = true)
                return@launch
            }
            if (isStickyNullRestart && !settings.monitoringEnabled) {
                Log.i(TAG, "stopping sticky restart because monitoringEnabled=false")
                stopMonitoringAndSelf(MonitoringStatus.STOPPED, reason = null)
                return@launch
            }

            container.chargingMonitor.start()
            ShedServiceRuntime.markRunning()
            container.settingsStore.recordMonitoringStatus(MonitoringStatus.ACTIVE, reason = null)
            startObservers()
        }

        return START_STICKY
    }

    private fun promoteToForeground(): MonitoringFailureReason? {
        return try {
            val notification = ShedStatusNotification.build(
                context = this,
                interrupted = container.chargingMonitor.phase.value is MonitorPhase.Interrupted,
            )
            val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                0
            }
            ServiceCompat.startForeground(
                this,
                ShedStatusNotification.NOTIFICATION_ID,
                notification,
                fgsType,
            )
            null
        } catch (e: Exception) {
            val reason = when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && e is ForegroundServiceStartNotAllowedException ->
                    MonitoringFailureReason.FGS_START_NOT_ALLOWED
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && e is ForegroundServiceTypeException ->
                    MonitoringFailureReason.FGS_TYPE_NOT_ALLOWED
                e is SecurityException -> MonitoringFailureReason.SECURITY_EXCEPTION
                else -> MonitoringFailureReason.START_EXCEPTION
            }
            Log.e(TAG, "startForeground failed: $reason", e)
            reason
        }
    }

    private fun startObservers() {
        if (roleObserverJob == null) {
            roleObserverJob = serviceScope.launch {
                container.settingsStore.settings.collectLatest { settings ->
                    if (settings.role != PhoneRole.SHED) {
                        Log.w(TAG, "role changed to ${settings.role}; stopping service")
                        stopMonitoringAndSelf(MonitoringStatus.STOPPED, reason = null)
                    }
                }
            }
        }
        if (phaseObserverJob == null) {
            phaseObserverJob = serviceScope.launch {
                container.chargingMonitor.phase
                    .map { it is MonitorPhase.Interrupted }
                    .distinctUntilChanged()
                    .collectLatest { interrupted ->
                        ShedStatusNotification.updateIfPermitted(this@ChargingMonitorService, interrupted)
                    }
            }
        }
    }

    private fun stopMonitoringAndSelf(
        status: MonitoringStatus,
        reason: MonitoringFailureReason?,
        disableIntent: Boolean = false,
    ) {
        container.chargingMonitor.stop()
        ShedServiceRuntime.markStopped()
        serviceScope.launch {
            withContext(NonCancellable) {
                if (disableIntent) container.settingsStore.setMonitoringEnabled(false)
                container.settingsStore.recordMonitoringStatus(status, reason)
            }
            ServiceCompat.stopForeground(this@ChargingMonitorService, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        container.chargingMonitor.stop()
        ShedServiceRuntime.markStopped()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "ChargingMonitorService"
        const val ACTION_START = "com.dekhbhaal.app.action.START_MONITORING"
        const val ACTION_STOP = "com.dekhbhaal.app.action.STOP_MONITORING"

        fun startIntent(context: Context): Intent =
            Intent(context, ChargingMonitorService::class.java).setAction(ACTION_START)

        fun stopIntent(context: Context): Intent =
            Intent(context, ChargingMonitorService::class.java).setAction(ACTION_STOP)
    }
}
