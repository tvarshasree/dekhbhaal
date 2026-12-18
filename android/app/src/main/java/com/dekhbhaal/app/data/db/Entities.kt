package com.dekhbhaal.app.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Local shed incident (ARCHITECTURE §5.2). "Open" = charging not resumed and not resolved;
 * at most one is open at a time, enforced inside [ShedIncidentRepository]'s transaction.
 * Charging resuming never resolves an incident: only a caretaker (via the backend) does.
 */
@Entity(tableName = "shed_incidents")
data class ShedIncidentEntity(
    @PrimaryKey @ColumnInfo(name = "incident_id") val incidentId: String,
    @ColumnInfo(name = "opened_at_ms") val openedAtMs: Long,
    @ColumnInfo(name = "detected_late") val detectedLate: Boolean,
    @ColumnInfo(name = "charging_resumed_at_ms") val chargingResumedAtMs: Long? = null,
    /** Last state reported by the backend; null until the first sync (P0-5). */
    @ColumnInfo(name = "server_state") val serverState: String? = null,
    @ColumnInfo(name = "ack_by") val ackBy: String? = null,
    @ColumnInfo(name = "ack_at_ms") val ackAtMs: Long? = null,
    @ColumnInfo(name = "resolved_at_ms") val resolvedAtMs: Long? = null,
)

/** Event outbox: written before any network attempt; P0-5 uploads PENDING rows oldest first. */
@Entity(
    tableName = "events",
    indices = [Index("incident_id"), Index("sync_state")],
)
data class EventEntity(
    @PrimaryKey @ColumnInfo(name = "event_id") val eventId: String,
    /** Nullable for future incident-less types (MONITORING_STARTED/STOPPED). */
    @ColumnInfo(name = "incident_id") val incidentId: String?,
    @ColumnInfo(name = "type") val type: String,
    @ColumnInfo(name = "occurred_at_ms") val occurredAtMs: Long,
    @ColumnInfo(name = "tz") val timeZone: String,
    @ColumnInfo(name = "elapsed_realtime_ms") val elapsedRealtimeMs: Long,
    @ColumnInfo(name = "boot_count") val bootCount: Int?,
    @ColumnInfo(name = "battery_pct") val batteryPct: Int?,
    @ColumnInfo(name = "plug_type_before") val plugTypeBefore: String,
    @ColumnInfo(name = "detected_late") val detectedLate: Boolean,
    @ColumnInfo(name = "sync_state") val syncState: String = SYNC_PENDING,
    @ColumnInfo(name = "attempts") val attempts: Int = 0,
    @ColumnInfo(name = "last_error_code") val lastErrorCode: String? = null,
) {
    companion object {
        const val SYNC_PENDING = "PENDING"
        const val SYNC_SYNCED = "SYNCED"
        const val SYNC_REJECTED = "REJECTED"
    }
}

/** Single row (id 0): last confirmed charger state, so a restart neither misses nor repeats an incident. */
@Entity(tableName = "monitor_state")
data class MonitorStateEntity(
    @PrimaryKey @ColumnInfo(name = "id") val id: Int = SINGLETON_ID,
    @ColumnInfo(name = "last_plugged_in") val lastPluggedIn: Boolean,
    @ColumnInfo(name = "last_plug_type") val lastPlugType: String,
    @ColumnInfo(name = "updated_at_ms") val updatedAtMs: Long,
) {
    companion object {
        const val SINGLETON_ID = 0
    }
}
