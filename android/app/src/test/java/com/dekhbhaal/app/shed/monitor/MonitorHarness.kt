package com.dekhbhaal.app.shed.monitor

/**
 * Drives [ChargingStateMachine] the way ChargingMonitor does, with a fake clock, a fake timer
 * and an in-memory store that follows the same rules as ShedIncidentRepository (one open
 * incident at most; resume is idempotent). The real Room rules are checked by the on-device
 * test ShedIncidentRepositoryTest.
 */
class MonitorHarness(debounceMs: Long = MonitorConfig.DEFAULT_DEBOUNCE_MS) {

    data class Incident(val id: String, val openedAtMs: Long, val detectedLate: Boolean, var resumedAtMs: Long? = null) {
        val resolved: Boolean get() = false // Only a caretaker resolves; the shed never does.
        val open: Boolean get() = resumedAtMs == null
    }

    private val config = MonitorConfig(debounceMs)
    private var idCounter = 0
    private val ids = IdGenerator { prefix -> "$prefix-${++idCounter}" }

    // "Disk": survives kill().
    val incidents = mutableListOf<Incident>()
    val events = mutableListOf<EventRecord>()
    var lastPluggedIn: Boolean? = null
        private set
    private var lastPlugType = PlugType.UNKNOWN

    // "Process": lost on kill().
    var machine: ChargingStateMachine? = null
        private set
    private var timer: Pair<Long, Long>? = null // token to due elapsed time

    var elapsedMs = 1_000_000L
        private set
    private val wallOffsetMs = 1_760_000_000_000L
    val wallNow: Long get() = wallOffsetMs + elapsedMs

    var pluggedIn = true
        private set

    fun reading(plugged: Boolean = pluggedIn, type: PlugType = PlugType.AC) = PowerReading(
        pluggedIn = plugged,
        plugType = if (plugged) type else PlugType.NONE,
        batteryPct = 80,
        wallTimeMs = wallNow,
        elapsedRealtimeMs = elapsedMs,
        bootCount = 7,
        timeZone = "Asia/Kolkata",
    )

    fun startProcess() {
        val m = ChargingStateMachine(config, ids)
        machine = m
        val open = incidents.lastOrNull { it.open }?.id
        apply(m.start(PersistedMonitorState(lastPluggedIn, lastPlugType, open), reading()))
    }

    fun kill() {
        machine = null
        timer = null
    }

    fun unplug() = setPlugged(false)
    fun plug() = setPlugged(true)

    /** Charger state changes while the process may or may not be running. */
    fun setPlugged(plugged: Boolean) {
        pluggedIn = plugged
        machine?.let { apply(it.onPower(reading())) }
    }

    fun advance(ms: Long) {
        val target = elapsedMs + ms
        while (true) {
            val (token, due) = timer ?: break
            if (due > target) break
            elapsedMs = due
            timer = null
            machine?.let { apply(it.onDebounceElapsed(token, reading())) }
        }
        elapsedMs = target
    }

    val openIncidents: List<Incident> get() = incidents.filter { it.open }

    fun apply(effects: List<MonitorEffect>) {
        val m = machine ?: return
        for (e in effects) when (e) {
            is MonitorEffect.ScheduleDebounce -> timer = e.token to elapsedMs + e.delayMs
            MonitorEffect.CancelDebounce -> timer = null
            is MonitorEffect.OpenIncident -> {
                val existing = incidents.lastOrNull { it.open }
                if (existing != null) {
                    m.adoptOpenIncident(existing.id)
                } else {
                    incidents += Incident(e.incidentId, e.openedAtMs, e.detectedLate)
                    events += e.event
                    lastPluggedIn = false
                    lastPlugType = PlugType.NONE
                }
            }
            is MonitorEffect.RecordChargingResumed -> {
                val inc = incidents.first { it.id == e.incidentId }
                if (inc.resumedAtMs == null) {
                    inc.resumedAtMs = e.resumedAtMs
                    events += e.event
                }
                lastPluggedIn = true
                lastPlugType = e.plugType
            }
            is MonitorEffect.RecordPlugState -> {
                lastPluggedIn = e.pluggedIn
                lastPlugType = e.plugType
            }
        }
    }
}
