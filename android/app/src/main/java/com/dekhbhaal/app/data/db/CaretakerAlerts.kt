package com.dekhbhaal.app.data.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/** One row per received push attempt, so a duplicate delivery is ignored (ARCHITECTURE §6.1). */
@Entity(tableName = "seen_attempts")
data class SeenAttemptEntity(
    @PrimaryKey @ColumnInfo(name = "attempt_id") val attemptId: String,
    @ColumnInfo(name = "received_at_ms") val receivedAtMs: Long,
)

@Entity(tableName = "caretaker_incidents")
data class CaretakerIncidentEntity(
    @PrimaryKey @ColumnInfo(name = "incident_id") val incidentId: String,
    @ColumnInfo(name = "shed_name") val shedName: String,
    @ColumnInfo(name = "opened_at_ms") val openedAtMs: Long,
    @ColumnInfo(name = "last_attempt_number") val lastAttemptNumber: Int,
    /** NONE until this phone responds (P0-8). */
    @ColumnInfo(name = "local_ack_state") val localAckState: String = ACK_NONE,
    @ColumnInfo(name = "ack_at_ms") val ackAtMs: Long? = null,
    @ColumnInfo(name = "resolved_at_ms") val resolvedAtMs: Long? = null,
) {
    val isAcknowledged: Boolean
        get() = localAckState != ACK_NONE || ackAtMs != null || resolvedAtMs != null

    companion object {
        const val ACK_NONE = "NONE"
        const val ACK_PENDING_UPLOAD = "PENDING_UPLOAD"
        const val ACK_SENT = "SENT"
    }
}

@Dao
interface CaretakerAlertDao {
    /** Returns -1 if this attempt was already recorded. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSeen(attempt: SeenAttemptEntity): Long

    @Query("DELETE FROM seen_attempts WHERE received_at_ms < :beforeMs")
    suspend fun pruneSeen(beforeMs: Long)

    @Query("SELECT * FROM caretaker_incidents WHERE incident_id = :incidentId")
    suspend fun incident(incidentId: String): CaretakerIncidentEntity?

    @Query(
        "SELECT * FROM caretaker_incidents WHERE local_ack_state = 'NONE' AND ack_at_ms IS NULL " +
            "AND resolved_at_ms IS NULL AND opened_at_ms > :sinceMs ORDER BY opened_at_ms DESC",
    )
    fun observeUnanswered(sinceMs: Long): Flow<List<CaretakerIncidentEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(incident: CaretakerIncidentEntity)
}
