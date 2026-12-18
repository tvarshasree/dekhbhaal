package com.dekhbhaal.app.data.db

import androidx.room.withTransaction
import com.dekhbhaal.app.shed.monitor.EventRecord
import com.dekhbhaal.app.shed.monitor.MonitorEffect
import com.dekhbhaal.app.shed.monitor.PersistedMonitorState
import com.dekhbhaal.app.shed.monitor.PlugType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

data class ShedLocalTelemetry(
    val lastPluggedIn: Boolean?,
    val lastPlugType: PlugType,
    val unresumedIncidentId: String?,
    val pendingEventCount: Int,
    val rejectedEventCount: Int = 0,
)

interface ShedTelemetrySource {
    fun observeTelemetry(): Flow<ShedLocalTelemetry>
}

/**
 * Local-first persistence for the shed monitor. Every write here happens before, and
 * independently of, any network attempt; P0-5 reads the PENDING outbox rows to upload them.
 */
class ShedIncidentRepository(private val db: DekhBhaalDatabase) : ShedTelemetrySource {

    private val dao = db.shedDao()

    fun observeMonitorState(): Flow<MonitorStateEntity?> = dao.observeMonitorState()

    fun observeUnresumedIncidentId(): Flow<String?> = dao.observeUnresumedIncidentId()

    fun observePendingEventCount(): Flow<Int> = dao.observePendingEventCount()

    override fun observeTelemetry(): Flow<ShedLocalTelemetry> =
        kotlinx.coroutines.flow.combine(
            dao.observeMonitorState(),
            dao.observeUnresumedIncidentId(),
            dao.observePendingEventCount(),
            dao.observeRejectedEventCount(),
        ) { state, unresumedId, pendingCount, rejectedCount ->
            ShedLocalTelemetry(
                lastPluggedIn = state?.lastPluggedIn,
                lastPlugType = state?.lastPlugType?.let(::plugTypeOf) ?: PlugType.UNKNOWN,
                unresumedIncidentId = unresumedId,
                pendingEventCount = pendingCount,
                rejectedEventCount = rejectedCount,
            )
        }

    suspend fun loadState(): PersistedMonitorState {
        val state = dao.monitorState()
        return PersistedMonitorState(
            lastPluggedIn = state?.lastPluggedIn,
            lastPlugType = state?.lastPlugType?.let(::plugTypeOf) ?: PlugType.UNKNOWN,
            openIncidentId = dao.openIncidentId(),
        )
    }

    /**
     * Opens the incident, writes its first event and records "unplugged", all or nothing.
     * If an incident is already open, nothing is written and that incident's ID is returned:
     * there is never more than one open incident.
     */
    suspend fun openIncident(effect: MonitorEffect.OpenIncident): String = db.withTransaction {
        val existing = dao.openIncidentId()
        if (existing != null) return@withTransaction existing
        dao.insertIncident(
            ShedIncidentEntity(
                incidentId = effect.incidentId,
                openedAtMs = effect.openedAtMs,
                detectedLate = effect.detectedLate,
            ),
        )
        dao.insertEvent(effect.event.toEntity())
        dao.upsertMonitorState(MonitorStateEntity(lastPluggedIn = false, lastPlugType = PlugType.NONE.name, updatedAtMs = effect.openedAtMs))
        effect.incidentId
    }

    /**
     * Marks the incident "charging resumed" (it stays open on the server until a caretaker
     * resolves it) and writes the event. Idempotent: a second call writes no second event.
     */
    suspend fun recordChargingResumed(effect: MonitorEffect.RecordChargingResumed): Boolean = db.withTransaction {
        val marked = dao.markChargingResumed(effect.incidentId, effect.resumedAtMs) == 1
        if (marked) dao.insertEvent(effect.event.toEntity())
        dao.upsertMonitorState(MonitorStateEntity(lastPluggedIn = true, lastPlugType = effect.plugType.name, updatedAtMs = effect.resumedAtMs))
        marked
    }

    suspend fun oldestPendingBatch(limit: Int = 50): List<EventEntity> =
        dao.oldestPendingEvents(limit)

    suspend fun pendingEventCount(): Int = dao.oldestPendingEvents(Int.MAX_VALUE).size

    /**
     * Atomically applies per-event batch outcomes:
     * - Only [syncedIds] (accepted/duplicate) become SYNCED.
     * - [rejectedOutcomes] become REJECTED with their error code for diagnostics.
     * - Uncommitted/transient [retryableIds] remain PENDING with incremented attempt count.
     */
    suspend fun applyBatchOutcomes(
        syncedIds: List<String>,
        rejectedOutcomes: List<Pair<String, String>>,
        retryableIds: List<String> = emptyList(),
        retryableErrorCode: String? = null,
    ) {
        if (syncedIds.isEmpty() && rejectedOutcomes.isEmpty() && retryableIds.isEmpty()) return
        db.withTransaction {
            if (syncedIds.isNotEmpty()) {
                dao.markEventsSynced(syncedIds)
            }
            for ((eventId, errorCode) in rejectedOutcomes) {
                dao.markEventRejected(eventId, errorCode)
            }
            if (retryableIds.isNotEmpty()) {
                dao.incrementPendingAttempts(retryableIds, retryableErrorCode)
            }
        }
    }

    suspend fun recordPlugState(effect: MonitorEffect.RecordPlugState) {
        dao.upsertMonitorState(
            MonitorStateEntity(lastPluggedIn = effect.pluggedIn, lastPlugType = effect.plugType.name, updatedAtMs = effect.atMs),
        )
    }

    private fun EventRecord.toEntity() = EventEntity(
        eventId = eventId,
        incidentId = incidentId,
        type = type.name,
        occurredAtMs = occurredAtMs,
        timeZone = timeZone,
        elapsedRealtimeMs = elapsedRealtimeMs,
        bootCount = bootCount,
        batteryPct = batteryPct,
        plugTypeBefore = plugTypeBefore.name,
        detectedLate = detectedLate,
    )

    private fun plugTypeOf(name: String): PlugType =
        PlugType.entries.firstOrNull { it.name == name } ?: PlugType.UNKNOWN
}
