package com.dekhbhaal.app.shed.sync

import com.dekhbhaal.app.core.PhoneRole
import com.dekhbhaal.app.data.db.EventEntity
import com.dekhbhaal.app.data.db.ShedIncidentRepository
import com.dekhbhaal.app.data.prefs.SettingsStore
import com.dekhbhaal.app.data.remote.BatchUploadOutcome
import com.dekhbhaal.app.data.remote.EventUploadDto
import com.dekhbhaal.app.data.remote.ShedApiGateway
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant

sealed interface OutboxSyncResult {
    data object Success : OutboxSyncResult
    data class Retry(val delaySeconds: Long? = null, val resyncTriggered: Boolean = false) : OutboxSyncResult
    data class AuthPaused(val reason: String) : OutboxSyncResult
    data object Skipped : OutboxSyncResult
}

/**
 * Drains the Room `PENDING` outbox chronologically in batches of up to 50.
 * - Only `accepted` and `duplicate` events transition to `SYNCED`.
 * - Per-event `rejected` rows become `REJECTED` (diagnostic visibility without infinite retry).
 * - `410 CURSOR_EXPIRED` triggers a full resync and preserves all `PENDING` rows without rejecting them.
 * - `401` / Keystore failures pause cleanly while preserving all `PENDING` rows.
 */
class OutboxSyncProcessor(
    private val settingsStore: SettingsStore,
    private val repository: ShedIncidentRepository,
    private val gateway: ShedApiGateway,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {

    private val mutex = Mutex()

    /** Serialized: the one-shot, delayed-retry and periodic workers may overlap. */
    suspend fun syncOnce(): OutboxSyncResult = mutex.withLock { drain() }

    private suspend fun drain(): OutboxSyncResult {
        val settings = settingsStore.settings.first()
        if (settings.role != PhoneRole.SHED || !settings.isShedRegistered) {
            return OutboxSyncResult.Skipped
        }
        val shedId = settings.shedId ?: return OutboxSyncResult.Skipped

        var batches = 0
        while (batches < MAX_BATCHES_PER_RUN) {
            val pending = repository.oldestPendingBatch(MAX_BATCH_SIZE)
            if (pending.isEmpty()) {
                return OutboxSyncResult.Success
            }
            batches++

            val payload = pending.map { it.toUploadDto() }
            val batchIds = pending.map { it.eventId }

            when (val outcome = gateway.uploadPendingBatch(shedId, payload)) {
                is BatchUploadOutcome.Success -> {
                    val byId = outcome.results.mapNotNull { res ->
                        res.eventId?.let { id -> id to res }
                    }.toMap()

                    val syncedIds = mutableListOf<String>()
                    val rejectedOutcomes = mutableListOf<Pair<String, String>>()
                    val retryIds = mutableListOf<String>()

                    for (id in batchIds) {
                        val item = byId[id]
                        when (item?.status) {
                            "accepted", "duplicate" -> syncedIds += id
                            "rejected" -> rejectedOutcomes += id to (item.error?.code ?: "VALIDATION_FAILED")
                            else -> retryIds += id
                        }
                    }

                    repository.applyBatchOutcomes(
                        syncedIds = syncedIds,
                        rejectedOutcomes = rejectedOutcomes,
                        retryableIds = retryIds,
                        retryableErrorCode = if (retryIds.isNotEmpty()) "MISSING_BATCH_ITEM" else null,
                    )
                    if (syncedIds.isNotEmpty()) {
                        settingsStore.recordLastSyncedAt(nowMs())
                    }
                    if (retryIds.isNotEmpty()) {
                        return OutboxSyncResult.Retry()
                    }
                }

                BatchUploadOutcome.CursorExpired -> {
                    // Never mark PENDING outbox rows rejected or discard them on 410 CURSOR_EXPIRED.
                    gateway.triggerFullResync(shedId)
                    return OutboxSyncResult.Retry(resyncTriggered = true)
                }

                is BatchUploadOutcome.RetryableFailure -> {
                    repository.applyBatchOutcomes(
                        syncedIds = emptyList(),
                        rejectedOutcomes = emptyList(),
                        retryableIds = batchIds,
                        retryableErrorCode = outcome.errorCode,
                    )
                    return OutboxSyncResult.Retry(delaySeconds = outcome.retryAfterSeconds)
                }

                is BatchUploadOutcome.AuthRequired -> {
                    // Keep PENDING rows intact for retry once user re-authenticates.
                    return OutboxSyncResult.AuthPaused(outcome.errorCode)
                }

                BatchUploadOutcome.KeystoreUnavailable -> {
                    return OutboxSyncResult.AuthPaused("KEYSTORE_UNAVAILABLE")
                }

                is BatchUploadOutcome.NonRetryableBatchFailure -> {
                    repository.applyBatchOutcomes(
                        syncedIds = emptyList(),
                        rejectedOutcomes = batchIds.map { it to outcome.errorCode },
                    )
                    return OutboxSyncResult.Success
                }
            }
        }
        return if (repository.oldestPendingBatch(1).isEmpty()) {
            OutboxSyncResult.Success
        } else {
            OutboxSyncResult.Retry()
        }
    }

    private fun EventEntity.toUploadDto(): EventUploadDto = EventUploadDto(
        eventId = eventId,
        incidentId = incidentId,
        type = type,
        occurredAt = Instant.ofEpochMilli(occurredAtMs).toString(),
        elapsedRealtimeMs = elapsedRealtimeMs,
        bootCount = bootCount,
        batteryPct = batteryPct,
        plugTypeBefore = plugTypeBefore,
        detectedLate = detectedLate,
    )

    companion object {
        const val MAX_BATCH_SIZE = 50
        private const val MAX_BATCHES_PER_RUN = 20
    }
}
