package com.dekhbhaal.app.shed.monitor

import java.util.UUID

/** How the shed phone is (or was) plugged in. Stored by name, so never rename entries. */
enum class PlugType { AC, USB, WIRELESS, DOCK, NONE, UNKNOWN }

/** Event types written to the outbox. Names match API_SPEC §5 `type` values. */
enum class EventType { POSSIBLE_POWER_INTERRUPTION, CHARGING_RESUMED }

/**
 * One reading of the phone's power state, plus the clocks needed to describe it later.
 * "Plugged in" means a charger is connected, not that the battery is charging: optimised
 * charging can pause charging while the phone is still connected, and that is not an interruption.
 */
data class PowerReading(
    val pluggedIn: Boolean,
    val plugType: PlugType,
    val batteryPct: Int?,
    val wallTimeMs: Long,
    val elapsedRealtimeMs: Long,
    val bootCount: Int?,
    val timeZone: String,
)

data class MonitorConfig(val debounceMs: Long = DEFAULT_DEBOUNCE_MS) {
    init {
        require(debounceMs in MIN_DEBOUNCE_MS..MAX_DEBOUNCE_MS) {
            "debounceMs must be between $MIN_DEBOUNCE_MS and $MAX_DEBOUNCE_MS"
        }
    }

    companion object {
        /** Approved debounce: an unplug shorter than this records nothing. */
        const val DEFAULT_DEBOUNCE_MS = 5_000L
        const val MIN_DEBOUNCE_MS = 1_000L
        const val MAX_DEBOUNCE_MS = 60_000L
    }
}

/** What survives a process restart: read from the local database before the machine starts. */
data class PersistedMonitorState(
    /** Last confirmed charger state; null on the very first run. */
    val lastPluggedIn: Boolean?,
    val lastPlugType: PlugType,
    /** Incident whose charging has not resumed and which is not resolved; at most one exists. */
    val openIncidentId: String?,
)

fun interface IdGenerator {
    fun newId(prefix: String): String
}

object UuidIdGenerator : IdGenerator {
    override fun newId(prefix: String): String = "$prefix-${UUID.randomUUID()}"
}

/** An outbox row as the machine describes it; the repository stores it with sync state PENDING. */
data class EventRecord(
    val eventId: String,
    val incidentId: String,
    val type: EventType,
    val occurredAtMs: Long,
    val timeZone: String,
    val elapsedRealtimeMs: Long,
    val bootCount: Int?,
    val batteryPct: Int?,
    val plugTypeBefore: PlugType,
    val detectedLate: Boolean,
)

/** Work the coordinator must carry out, in order, after each input. */
sealed interface MonitorEffect {
    data class ScheduleDebounce(val token: Long, val delayMs: Long) : MonitorEffect
    data object CancelDebounce : MonitorEffect

    /** Persist incident + event + "unplugged" state in one local transaction. */
    data class OpenIncident(
        val incidentId: String,
        val openedAtMs: Long,
        val detectedLate: Boolean,
        val event: EventRecord,
    ) : MonitorEffect

    /** Mark the incident "charging resumed" (never resolved) and add the event, in one transaction. */
    data class RecordChargingResumed(
        val incidentId: String,
        val resumedAtMs: Long,
        val plugType: PlugType,
        val event: EventRecord,
    ) : MonitorEffect

    data class RecordPlugState(val pluggedIn: Boolean, val plugType: PlugType, val atMs: Long) : MonitorEffect
}

sealed interface MonitorPhase {
    data object NotStarted : MonitorPhase
    data class Charging(val plugType: PlugType) : MonitorPhase

    /** Unplugged with no incident (first run while unplugged). */
    data object Unplugged : MonitorPhase

    data class DisconnectPending(
        val token: Long,
        val since: PowerReading,
        val plugTypeBefore: PlugType,
        val detectedLate: Boolean,
    ) : MonitorPhase

    data class Interrupted(val incidentId: String) : MonitorPhase
}

/**
 * Pure charging state machine (ARCHITECTURE §5.1). No Android, no I/O, no clock of its own:
 * every input carries a [PowerReading], and every output is a [MonitorEffect].
 *
 * CHARGING → DISCONNECT_PENDING (debounce) → INTERRUPTED (incident opened) → CHARGING (resumed).
 * It never produces sound, vibration or notifications: the shed phone is always silent.
 */
class ChargingStateMachine(
    private val config: MonitorConfig = MonitorConfig(),
    private val ids: IdGenerator = UuidIdGenerator,
) {
    var phase: MonitorPhase = MonitorPhase.NotStarted
        private set

    private var lastToken = 0L

    /** Called once per process/monitor start with the persisted state and a fresh reading. */
    fun start(persisted: PersistedMonitorState, now: PowerReading): List<MonitorEffect> {
        val effects = mutableListOf<MonitorEffect>()
        if (phase is MonitorPhase.DisconnectPending) effects += MonitorEffect.CancelDebounce
        val open = persisted.openIncidentId
        when {
            // Restart while unplugged with an incident already open: never a second incident.
            open != null && !now.pluggedIn -> phase = MonitorPhase.Interrupted(open)
            // Charger came back while we were not running.
            open != null -> {
                effects += resumed(open, now, detectedLate = true)
                phase = MonitorPhase.Charging(now.plugType)
            }
            now.pluggedIn -> {
                effects += MonitorEffect.RecordPlugState(true, now.plugType, now.wallTimeMs)
                phase = MonitorPhase.Charging(now.plugType)
            }
            // Last known charging, now unplugged, no incident: we missed the unplug. Debounce from now.
            persisted.lastPluggedIn == true -> effects += beginPending(now, persisted.lastPlugType, detectedLate = true)
            // First run (or already known unplugged with no incident): nothing happened that we saw.
            else -> {
                effects += MonitorEffect.RecordPlugState(false, PlugType.NONE, now.wallTimeMs)
                phase = MonitorPhase.Unplugged
            }
        }
        return effects
    }

    /** A charger connect/disconnect signal (or any fresh reading). Repeated signals are harmless. */
    fun onPower(reading: PowerReading): List<MonitorEffect> {
        return when (val p = phase) {
            MonitorPhase.NotStarted -> error("start() must be called before onPower()")
            is MonitorPhase.Charging ->
                if (!reading.pluggedIn) {
                    beginPending(reading, p.plugType, detectedLate = false)
                } else {
                    onPlugTypeObserved(reading.plugType, reading.wallTimeMs)
                }
            is MonitorPhase.DisconnectPending -> if (reading.pluggedIn) {
                // Reconnected within the debounce: a flicker, nothing is recorded.
                phase = MonitorPhase.Charging(reading.plugType)
                listOf(MonitorEffect.CancelDebounce)
            } else {
                emptyList()
            }
            is MonitorPhase.Interrupted -> if (reading.pluggedIn) {
                phase = MonitorPhase.Charging(reading.plugType)
                listOf(resumed(p.incidentId, reading, detectedLate = false))
            } else {
                emptyList()
            }
            MonitorPhase.Unplugged -> if (reading.pluggedIn) {
                phase = MonitorPhase.Charging(reading.plugType)
                listOf(MonitorEffect.RecordPlugState(true, reading.plugType, reading.wallTimeMs))
            } else {
                emptyList()
            }
        }
    }

    /**
     * A battery update named the charger type. Only refines the type while charging: the battery
     * status can lag a connect/disconnect broadcast, so it never starts or cancels a debounce.
     */
    fun onPlugTypeObserved(type: PlugType, atMs: Long): List<MonitorEffect> {
        val p = phase as? MonitorPhase.Charging ?: return emptyList()
        if (type == PlugType.UNKNOWN || type == PlugType.NONE || type == p.plugType) return emptyList()
        phase = MonitorPhase.Charging(type)
        return listOf(MonitorEffect.RecordPlugState(true, type, atMs))
    }

    /** The debounce timer fired. Stale tokens (from a cancelled debounce) are ignored. */
    fun onDebounceElapsed(token: Long, reading: PowerReading): List<MonitorEffect> {
        val p = phase as? MonitorPhase.DisconnectPending ?: return emptyList()
        if (p.token != token) return emptyList()
        if (reading.pluggedIn) return onPower(reading)
        val waited = reading.elapsedRealtimeMs - p.since.elapsedRealtimeMs
        if (waited < config.debounceMs) {
            return listOf(MonitorEffect.ScheduleDebounce(token, config.debounceMs - waited))
        }
        val incidentId = ids.newId(INCIDENT_PREFIX)
        val since = p.since
        val event = EventRecord(
            eventId = ids.newId(EVENT_PREFIX),
            incidentId = incidentId,
            type = EventType.POSSIBLE_POWER_INTERRUPTION,
            // When charging stopped (or, if detected late, when we found out), not when the debounce ended.
            occurredAtMs = since.wallTimeMs,
            timeZone = since.timeZone,
            elapsedRealtimeMs = since.elapsedRealtimeMs,
            bootCount = since.bootCount,
            batteryPct = since.batteryPct,
            plugTypeBefore = p.plugTypeBefore,
            detectedLate = p.detectedLate,
        )
        phase = MonitorPhase.Interrupted(incidentId)
        return listOf(MonitorEffect.OpenIncident(incidentId, since.wallTimeMs, p.detectedLate, event))
    }

    /**
     * The repository found an incident already open and kept it instead of ours.
     * Track that one so a later reconnect resumes it.
     */
    fun adoptOpenIncident(incidentId: String) {
        if (phase is MonitorPhase.Interrupted) phase = MonitorPhase.Interrupted(incidentId)
    }

    private fun beginPending(reading: PowerReading, plugTypeBefore: PlugType, detectedLate: Boolean): List<MonitorEffect> {
        val token = ++lastToken
        phase = MonitorPhase.DisconnectPending(token, reading, plugTypeBefore, detectedLate)
        return listOf(MonitorEffect.ScheduleDebounce(token, config.debounceMs))
    }

    private fun resumed(incidentId: String, reading: PowerReading, detectedLate: Boolean) =
        MonitorEffect.RecordChargingResumed(
            incidentId = incidentId,
            resumedAtMs = reading.wallTimeMs,
            plugType = reading.plugType,
            event = EventRecord(
                eventId = ids.newId(EVENT_PREFIX),
                incidentId = incidentId,
                type = EventType.CHARGING_RESUMED,
                occurredAtMs = reading.wallTimeMs,
                timeZone = reading.timeZone,
                elapsedRealtimeMs = reading.elapsedRealtimeMs,
                bootCount = reading.bootCount,
                batteryPct = reading.batteryPct,
                plugTypeBefore = PlugType.NONE,
                detectedLate = detectedLate,
            ),
        )

    private companion object {
        const val INCIDENT_PREFIX = "i"
        const val EVENT_PREFIX = "e"
    }
}
