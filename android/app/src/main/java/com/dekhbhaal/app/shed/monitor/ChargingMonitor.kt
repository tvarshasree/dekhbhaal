package com.dekhbhaal.app.shed.monitor

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.util.Log
import androidx.annotation.MainThread
import androidx.core.content.ContextCompat
import com.dekhbhaal.app.data.db.ShedIncidentRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Connects Android power broadcasts to [ChargingStateMachine] and carries out its effects,
 * one input at a time. Every incident and event is written to the local database first;
 * nothing here touches the network (outbox upload is P0-5) and nothing here makes a sound.
 *
 * Owned by [ChargingMonitorService] so monitoring survives screen-off and app backgrounding.
 */
class ChargingMonitor(
    context: Context,
    private val repository: ShedIncidentRepository,
    private val reader: PowerStateReader,
    private val config: MonitorConfig = MonitorConfig(),
    private val ids: IdGenerator = UuidIdGenerator,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val onEventPersisted: () -> Unit = {},
    private val onTransitionObserved: () -> Unit = {},
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val mutex = Mutex()

    private val _phase = MutableStateFlow<MonitorPhase>(MonitorPhase.NotStarted)
    val phase: StateFlow<MonitorPhase> = _phase.asStateFlow()

    // Changed only on the main thread by start()/stop(); queued work from an older run is dropped.
    @Volatile private var generation = 0
    private var receiver: BroadcastReceiver? = null

    // Guarded by mutex.
    private var machine: ChargingStateMachine? = null
    private var debounceJob: Job? = null

    @MainThread
    fun start() {
        if (receiver != null) return
        val gen = ++generation
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_POWER_CONNECTED -> {
                        val reading = reader.read(pluggedOverride = true)
                        scope.launch { step(gen) { m -> m.onPower(reading) } }
                    }
                    Intent.ACTION_POWER_DISCONNECTED -> {
                        val reading = reader.read(pluggedOverride = false)
                        scope.launch { step(gen) { m -> m.onPower(reading) } }
                    }
                    // Frequent; only used to learn the charger type that a connect broadcast can precede.
                    Intent.ACTION_BATTERY_CHANGED -> {
                        val extra = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
                        if (extra > 0) {
                            val type = reader.plugTypeOf(extra)
                            val at = System.currentTimeMillis()
                            scope.launch { step(gen) { m -> m.onPlugTypeObserved(type, at) } }
                        }
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(Intent.ACTION_BATTERY_CHANGED)
        }
        // Registered before the first reading, so no transition between the two is missed.
        ContextCompat.registerReceiver(appContext, r, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        receiver = r
        val initialReading = reader.read()
        scope.launch {
            mutex.withLock {
                if (gen != generation) return@withLock
                debounceJob?.cancel()
                val m = ChargingStateMachine(config, ids)
                machine = m
                val effects = m.start(repository.loadState(), initialReading)
                _phase.value = m.phase
                Log.i(TAG, "monitor started: ${m.phase.label()}")
                apply(gen, m, effects)
            }
        }
    }

    @MainThread
    fun stop() {
        val r = receiver ?: return
        receiver = null
        appContext.unregisterReceiver(r)
        val gen = ++generation
        _phase.value = MonitorPhase.NotStarted
        scope.launch {
            mutex.withLock {
                if (gen != generation) return@withLock
                debounceJob?.cancel()
                debounceJob = null
                machine = null
                _phase.value = MonitorPhase.NotStarted
                Log.i(TAG, "monitor stopped")
            }
        }
    }

    private suspend fun step(gen: Int, input: (ChargingStateMachine) -> List<MonitorEffect>) {
        mutex.withLock {
            if (gen != generation) return
            // Not started yet: start() reads the current state itself, so this input is covered.
            val m = machine ?: return
            val effects = input(m)
            _phase.value = m.phase
            apply(gen, m, effects)
        }
    }

    private suspend fun apply(gen: Int, m: ChargingStateMachine, effects: List<MonitorEffect>) {
        for (effect in effects) {
            try {
                applyOne(gen, m, effect)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Logged without payload: no IDs of people, tokens or personal data exist here.
                Log.e(TAG, "failed to apply ${effect::class.simpleName}", e)
                if (effect is MonitorEffect.OpenIncident) {
                    // Reconcile machine back to persisted state so in-memory phase never drifts from Room.
                    runCatching { m.start(repository.loadState(), reader.read()) }
                    _phase.value = m.phase
                }
            }
        }
    }

    private suspend fun applyOne(gen: Int, m: ChargingStateMachine, effect: MonitorEffect) {
        when (effect) {
            is MonitorEffect.ScheduleDebounce -> {
                cancelDebounceUnlessCurrent()
                debounceJob = scope.launch {
                    delay(effect.delayMs)
                    val reading = reader.read()
                    step(gen) { mm -> mm.onDebounceElapsed(effect.token, reading) }
                }
            }
            MonitorEffect.CancelDebounce -> {
                cancelDebounceUnlessCurrent()
                Log.i(TAG, "reconnected within debounce: nothing recorded")
            }
            is MonitorEffect.OpenIncident -> {
                val kept = withContext(NonCancellable) { repository.openIncident(effect) }
                if (kept != effect.incidentId) {
                    m.adoptOpenIncident(kept)
                    _phase.value = m.phase
                    Log.w(TAG, "incident already open; no duplicate created")
                } else {
                    Log.i(TAG, "incident opened ${effect.incidentId} detectedLate=${effect.detectedLate}")
                }
                onEventPersisted()
            }
            is MonitorEffect.RecordChargingResumed -> {
                val marked = withContext(NonCancellable) { repository.recordChargingResumed(effect) }
                Log.i(TAG, "charging resumed ${effect.incidentId} recorded=$marked detectedLate=${effect.event.detectedLate}")
                if (marked) onEventPersisted() else onTransitionObserved()
            }
            is MonitorEffect.RecordPlugState -> {
                withContext(NonCancellable) { repository.recordPlugState(effect) }
                Log.i(TAG, "plug state pluggedIn=${effect.pluggedIn}")
                onTransitionObserved()
            }
        }
    }

    /** Never cancel the coroutine we are running in (the debounce job applying its own result). */
    private suspend fun cancelDebounceUnlessCurrent() {
        val current = currentCoroutineContext()[Job]
        debounceJob?.takeIf { it !== current }?.cancel()
        debounceJob = null
    }

    private fun MonitorPhase.label(): String = when (this) {
        MonitorPhase.NotStarted -> "NOT_STARTED"
        is MonitorPhase.Charging -> "CHARGING"
        MonitorPhase.Unplugged -> "UNPLUGGED"
        is MonitorPhase.DisconnectPending -> "DISCONNECT_PENDING"
        is MonitorPhase.Interrupted -> "INTERRUPTED"
    }

    private companion object {
        const val TAG = "DekhBhaalMonitor"
    }
}
