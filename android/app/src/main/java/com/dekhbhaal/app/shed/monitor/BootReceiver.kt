package com.dekhbhaal.app.shed.monitor

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.dekhbhaal.app.DekhBhaalApp
import com.dekhbhaal.app.core.PhoneRole
import com.dekhbhaal.app.data.prefs.BootRecoveryOutcome
import com.dekhbhaal.app.data.prefs.SettingsStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Pure coroutine coordinator for boot and package-replace recovery.
 * Note: passing automated tests for this handler does NOT prove physical reboot recovery
 * (which must be verified on device after user unlock).
 */
class BootRecoveryHandler(
    private val settingsStore: SettingsStore,
    private val serviceController: ShedServiceController,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    suspend fun handle(action: String?) {
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }
        val settings = try {
            settingsStore.settings.first()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "boot recovery ($action): failed to read SettingsStore", e)
            runCatching { settingsStore.recordBootRecovery(BootRecoveryOutcome.FAILED, action, nowMs()) }
            return
        }
        when {
            settings.role != PhoneRole.SHED -> {
                runCatching { settingsStore.recordBootRecovery(BootRecoveryOutcome.SKIPPED_ROLE, action, nowMs()) }
                Log.i(TAG, "boot recovery skipped ($action): role=${settings.role}")
            }
            !settings.monitoringEnabled -> {
                runCatching { settingsStore.recordBootRecovery(BootRecoveryOutcome.SKIPPED_DISABLED, action, nowMs()) }
                Log.i(TAG, "boot recovery skipped ($action): monitoringEnabled=false")
            }
            else -> {
                val outcome = try {
                    val result = serviceController.startMonitoring()
                    if (result is MonitoringStartResult.Started) {
                        BootRecoveryOutcome.STARTED
                    } else {
                        BootRecoveryOutcome.FAILED
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "boot recovery ($action): startMonitoring threw", e)
                    BootRecoveryOutcome.FAILED
                }
                runCatching { settingsStore.recordBootRecovery(outcome, action, nowMs()) }
                Log.i(TAG, "boot recovery ($action) -> $outcome")
            }
        }
    }

    private companion object {
        const val TAG = "DekhBhaalBoot"
    }
}

/**
 * Restarts Shed monitoring after reboot (once unlocked) or app update.
 * Uses [goAsync] so DataStore reads never block the main thread, and always calls finish().
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }
        val container = (context.applicationContext as? DekhBhaalApp)?.container ?: return
        dispatch(
            action = action,
            pendingResult = goAsync(),
            handler = container.bootRecoveryHandler,
        )
    }

    internal interface PendingHandle {
        fun finish()
    }

    internal companion object {
        fun dispatch(
            action: String?,
            pendingResult: PendingResult,
            handler: BootRecoveryHandler,
            dispatcher: CoroutineDispatcher = Dispatchers.IO,
        ) {
            dispatch(
                action = action,
                pendingHandle = object : PendingHandle {
                    override fun finish() = pendingResult.finish()
                },
                handler = handler,
                dispatcher = dispatcher,
            )
        }

        fun dispatch(
            action: String?,
            pendingHandle: PendingHandle,
            handler: BootRecoveryHandler,
            dispatcher: CoroutineDispatcher = Dispatchers.IO,
        ) {
            CoroutineScope(SupervisorJob() + dispatcher).launch {
                try {
                    handler.handle(action)
                } catch (e: Exception) {
                    Log.e("DekhBhaalBoot", "boot recovery failed for $action", e)
                } finally {
                    pendingHandle.finish()
                }
            }
        }
    }
}
