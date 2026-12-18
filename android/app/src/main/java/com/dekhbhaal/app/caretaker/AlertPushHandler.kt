package com.dekhbhaal.app.caretaker

import androidx.room.withTransaction
import com.dekhbhaal.app.core.PhoneRole
import com.dekhbhaal.app.data.db.CaretakerIncidentEntity
import com.dekhbhaal.app.data.db.DekhBhaalDatabase
import com.dekhbhaal.app.data.db.SeenAttemptEntity
import java.time.Instant
import java.time.format.DateTimeParseException

data class AlertPush(
    val incidentId: String,
    val attemptId: String,
    val attemptType: String,
    val attemptNumber: Int,
    val shedName: String,
    val occurredAtMs: Long,
) {
    val isTest: Boolean get() = attemptType == "TEST"

    companion object {
        /** Null if the data is not a complete alert. */
        fun from(data: Map<String, String>): AlertPush? {
            if (data["type"] != "ALERT") return null
            val occurredAt = try {
                Instant.parse(data["occurredAt"].orEmpty()).toEpochMilli()
            } catch (_: DateTimeParseException) {
                return null
            }
            return AlertPush(
                incidentId = data["incidentId"]?.takeIf { it.isNotBlank() } ?: return null,
                attemptId = data["attemptId"]?.takeIf { it.isNotBlank() } ?: return null,
                attemptType = data["attemptType"] ?: return null,
                attemptNumber = data["attemptNumber"]?.toIntOrNull() ?: return null,
                shedName = data["shedName"].orEmpty(),
                occurredAtMs = occurredAt,
            )
        }
    }
}

enum class AlertDecision { IGNORE, SILENT, ALERT }

/** ARCHITECTURE §6.3, rules 1–4, in order. */
object AlertRules {
    fun decide(role: PhoneRole?, alreadySeen: Boolean, acknowledged: Boolean): AlertDecision = when {
        role != PhoneRole.CARETAKER -> AlertDecision.IGNORE
        alreadySeen -> AlertDecision.IGNORE
        acknowledged -> AlertDecision.SILENT
        else -> AlertDecision.ALERT
    }
}

fun interface AlertPoster {
    fun post(push: AlertPush, preferences: AlertPreferences)
}

/** The entry point for a received data push. The Firebase receiver will call this once configured. */
class AlertPushHandler(
    private val database: DekhBhaalDatabase,
    private val role: suspend () -> PhoneRole?,
    private val preferences: suspend () -> AlertPreferences,
    private val poster: AlertPoster,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    suspend fun handle(data: Map<String, String>): AlertDecision {
        val push = AlertPush.from(data) ?: return AlertDecision.IGNORE
        val currentRole = role()
        if (currentRole != PhoneRole.CARETAKER) return AlertDecision.IGNORE
        val dao = database.caretakerAlertDao()
        val decision = database.withTransaction {
            val now = nowMs()
            dao.pruneSeen(now - SEEN_RETENTION_MS)
            val alreadySeen = dao.insertSeen(SeenAttemptEntity(push.attemptId, now)) == -1L
            val existing = dao.incident(push.incidentId)
            val decision = AlertRules.decide(currentRole, alreadySeen, existing?.isAcknowledged == true)
            // A test is not an incident and is never stored as one.
            if (decision != AlertDecision.IGNORE && !push.isTest) {
                dao.upsert(
                    existing?.copy(lastAttemptNumber = push.attemptNumber)
                        ?: CaretakerIncidentEntity(
                            incidentId = push.incidentId,
                            shedName = push.shedName,
                            openedAtMs = push.occurredAtMs,
                            lastAttemptNumber = push.attemptNumber,
                        ),
                )
            }
            decision
        }
        if (decision == AlertDecision.ALERT) poster.post(push, preferences())
        return decision
    }

    private companion object {
        const val SEEN_RETENTION_MS = 30L * 24 * 60 * 60 * 1000
    }
}
