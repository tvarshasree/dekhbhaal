package com.dekhbhaal.app.shed.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.dekhbhaal.app.DekhBhaalApp
import com.dekhbhaal.app.core.CredentialScope
import com.dekhbhaal.app.data.remote.HeartbeatOutcome
import com.dekhbhaal.app.data.remote.RefreshOutcome
import java.util.concurrent.TimeUnit

/**
 * WorkManager scheduling is strictly best-effort on Android (Doze, battery saver, OEM rules,
 * and WorkManager's 15-minute minimum periodic interval apply).
 */
interface ShedWorkScheduler {
    fun enqueueOutboxSync()
    fun scheduleDelayedOutboxRetry(delaySeconds: Long)
    fun enqueueOpportunisticHeartbeat()
    fun ensurePeriodicWork()
    fun cancelAllShedWork()
}

class AndroidShedWorkScheduler(context: Context) : ShedWorkScheduler {
    private val workManager = WorkManager.getInstance(context.applicationContext)

    private val connectedConstraint = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .build()

    override fun enqueueOutboxSync() {
        val req = OneTimeWorkRequestBuilder<OutboxSyncWorker>()
            .setConstraints(connectedConstraint)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_INITIAL_SEC, TimeUnit.SECONDS)
            .addTag(UNIQUE_OUTBOX_WORK)
            .build()
        // REPLACE so a new event is not held behind an earlier attempt's exponential backoff. Cancelling a
        // running upload is safe: rows stay PENDING and the server de-duplicates by eventId.
        workManager.enqueueUniqueWork(UNIQUE_OUTBOX_WORK, ExistingWorkPolicy.REPLACE, req)
    }

    override fun scheduleDelayedOutboxRetry(delaySeconds: Long) {
        val safeDelay = delaySeconds.coerceAtLeast(1L)
        val req = OneTimeWorkRequestBuilder<OutboxSyncWorker>()
            .setConstraints(connectedConstraint)
            .setInitialDelay(safeDelay, TimeUnit.SECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_INITIAL_SEC, TimeUnit.SECONDS)
            .addTag(UNIQUE_OUTBOX_WORK)
            .build()
        workManager.enqueueUniqueWork(UNIQUE_OUTBOX_RETRY_WORK, ExistingWorkPolicy.REPLACE, req)
    }

    override fun enqueueOpportunisticHeartbeat() {
        val req = OneTimeWorkRequestBuilder<HeartbeatWorker>()
            .setConstraints(connectedConstraint)
            .addTag(UNIQUE_HEARTBEAT_ONESHOT)
            .build()
        workManager.enqueueUniqueWork(UNIQUE_HEARTBEAT_ONESHOT, ExistingWorkPolicy.KEEP, req)
    }

    override fun ensurePeriodicWork() {
        // Android WorkManager enforces a 15-minute minimum interval for periodic work (best-effort).
        val heartbeatReq = PeriodicWorkRequestBuilder<HeartbeatWorker>(
            HEARTBEAT_INTERVAL_MINUTES,
            TimeUnit.MINUTES,
        )
            .setConstraints(connectedConstraint)
            .build()
        workManager.enqueueUniquePeriodicWork(
            UNIQUE_HEARTBEAT_PERIODIC,
            ExistingPeriodicWorkPolicy.KEEP,
            heartbeatReq,
        )

        // Safety net: drains rows left behind by a failed or auth-paused one-shot sync.
        workManager.enqueueUniquePeriodicWork(
            UNIQUE_OUTBOX_PERIODIC,
            ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<OutboxSyncWorker>(HEARTBEAT_INTERVAL_MINUTES, TimeUnit.MINUTES)
                .setConstraints(connectedConstraint)
                .build(),
        )

        val refreshReq = PeriodicWorkRequestBuilder<TokenRefreshWorker>(
            REFRESH_INTERVAL_HOURS,
            TimeUnit.HOURS,
        )
            .setConstraints(connectedConstraint)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_INITIAL_SEC, TimeUnit.SECONDS)
            .build()
        workManager.enqueueUniquePeriodicWork(
            UNIQUE_REFRESH_PERIODIC,
            ExistingPeriodicWorkPolicy.KEEP,
            refreshReq,
        )
    }

    override fun cancelAllShedWork() {
        workManager.cancelUniqueWork(UNIQUE_OUTBOX_WORK)
        workManager.cancelUniqueWork(UNIQUE_OUTBOX_RETRY_WORK)
        workManager.cancelUniqueWork(UNIQUE_HEARTBEAT_ONESHOT)
        workManager.cancelUniqueWork(UNIQUE_HEARTBEAT_PERIODIC)
        workManager.cancelUniqueWork(UNIQUE_REFRESH_PERIODIC)
        workManager.cancelUniqueWork(UNIQUE_OUTBOX_PERIODIC)
    }

    companion object {
        const val UNIQUE_OUTBOX_WORK = "dekhbhaal_shed_outbox_sync"
        const val UNIQUE_OUTBOX_PERIODIC = "dekhbhaal_shed_outbox_periodic"
        const val UNIQUE_OUTBOX_RETRY_WORK = "dekhbhaal_shed_outbox_delayed_retry"
        const val UNIQUE_HEARTBEAT_ONESHOT = "dekhbhaal_shed_heartbeat_once"
        const val UNIQUE_HEARTBEAT_PERIODIC = "dekhbhaal_shed_heartbeat_periodic"
        const val UNIQUE_REFRESH_PERIODIC = "dekhbhaal_shed_token_refresh_periodic"
        const val HEARTBEAT_INTERVAL_MINUTES = 15L
        const val REFRESH_INTERVAL_HOURS = 24L
        const val BACKOFF_INITIAL_SEC = 30L
    }
}

class OutboxSyncWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val container = (applicationContext as DekhBhaalApp).container
        return when (val result = container.outboxSyncProcessor.syncOnce()) {
            OutboxSyncResult.Success,
            OutboxSyncResult.Skipped,
            -> Result.success()

            is OutboxSyncResult.AuthPaused -> {
                // Stop retry churn cleanly while keeping all Room PENDING events intact.
                Result.failure()
            }

            is OutboxSyncResult.Retry -> {
                val delay = result.delaySeconds
                if (delay != null && delay > 0L) {
                    container.workScheduler.scheduleDelayedOutboxRetry(delay)
                    Result.success()
                } else {
                    Result.retry()
                }
            }
        }
    }
}

class HeartbeatWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val container = (applicationContext as DekhBhaalApp).container
        return when (container.heartbeatProcessor.sendOnce()) {
            HeartbeatOutcome.Success -> Result.success()
            is HeartbeatOutcome.RetryableFailure -> Result.retry()
            is HeartbeatOutcome.AuthRequired,
            is HeartbeatOutcome.Rejected,
            HeartbeatOutcome.KeystoreUnavailable,
            -> Result.failure()
        }
    }
}

class TokenRefreshWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val container = (applicationContext as DekhBhaalApp).container
        val deviceOutcome = container.apiGateway.proactiveRefreshIfNeeded(CredentialScope.DEVICE)
        val ownerOutcome = container.apiGateway.proactiveRefreshIfNeeded(CredentialScope.OWNER)
        if (deviceOutcome is RefreshOutcome.Success) container.workScheduler.enqueueOutboxSync()
        return when {
            deviceOutcome is RefreshOutcome.TransientFailure ||
                ownerOutcome is RefreshOutcome.TransientFailure -> Result.retry()
            else -> Result.success()
        }
    }
}
