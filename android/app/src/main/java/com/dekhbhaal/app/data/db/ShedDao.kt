package com.dekhbhaal.app.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface ShedDao {

    @Query(
        "SELECT incident_id FROM shed_incidents " +
            "WHERE charging_resumed_at_ms IS NULL AND resolved_at_ms IS NULL " +
            "ORDER BY opened_at_ms DESC LIMIT 1",
    )
    suspend fun openIncidentId(): String?

    @Query(
        "SELECT incident_id FROM shed_incidents " +
            "WHERE charging_resumed_at_ms IS NULL AND resolved_at_ms IS NULL " +
            "ORDER BY opened_at_ms DESC LIMIT 1",
    )
    fun observeUnresumedIncidentId(): Flow<String?>

    @Query("SELECT * FROM monitor_state WHERE id = 0")
    fun observeMonitorState(): Flow<MonitorStateEntity?>

    @Query("SELECT COUNT(*) FROM events WHERE sync_state = 'PENDING'")
    fun observePendingEventCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM events WHERE sync_state = 'REJECTED'")
    fun observeRejectedEventCount(): Flow<Int>

    @Query("SELECT * FROM events WHERE sync_state = 'PENDING' ORDER BY occurred_at_ms ASC, event_id ASC LIMIT :limit")
    suspend fun oldestPendingEvents(limit: Int = 50): List<EventEntity>

    @Query("UPDATE events SET sync_state = 'SYNCED', last_error_code = NULL WHERE event_id IN (:eventIds)")
    suspend fun markEventsSynced(eventIds: List<String>)

    @Query("UPDATE events SET sync_state = 'REJECTED', last_error_code = :errorCode, attempts = attempts + 1 WHERE event_id = :eventId")
    suspend fun markEventRejected(eventId: String, errorCode: String)

    @Query("UPDATE events SET attempts = attempts + 1, last_error_code = :errorCode WHERE event_id IN (:eventIds) AND sync_state = 'PENDING'")
    suspend fun incrementPendingAttempts(eventIds: List<String>, errorCode: String?)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertIncident(incident: ShedIncidentEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertEvent(event: EventEntity)

    /** Returns 1 if this call marked it, 0 if it was already marked (or doesn't exist). */
    @Query(
        "UPDATE shed_incidents SET charging_resumed_at_ms = :resumedAtMs " +
            "WHERE incident_id = :incidentId AND charging_resumed_at_ms IS NULL",
    )
    suspend fun markChargingResumed(incidentId: String, resumedAtMs: Long): Int

    @Upsert
    suspend fun upsertMonitorState(state: MonitorStateEntity)

    @Query("SELECT * FROM monitor_state WHERE id = 0")
    suspend fun monitorState(): MonitorStateEntity?

    @Query("SELECT * FROM shed_incidents ORDER BY opened_at_ms, incident_id")
    suspend fun allIncidents(): List<ShedIncidentEntity>

    @Query("SELECT * FROM events ORDER BY occurred_at_ms, event_id")
    suspend fun allEvents(): List<EventEntity>
}
