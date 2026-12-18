package com.dekhbhaal.app.shed.monitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChargingStateMachineTest {

    private fun runningOnCharger(debounceMs: Long = MonitorConfig.DEFAULT_DEBOUNCE_MS) =
        MonitorHarness(debounceMs).apply { startProcess() }

    // ---- Debounce -------------------------------------------------------------------------

    @Test
    fun unplugFor10Seconds_opensExactlyOneIncidentWithOneEvent() {
        val h = runningOnCharger()
        val unpluggedAt = h.wallNow
        h.unplug()
        h.advance(10_000)

        assertEquals(1, h.incidents.size)
        assertEquals(1, h.events.size)
        val event = h.events.single()
        assertEquals(EventType.POSSIBLE_POWER_INTERRUPTION, event.type)
        assertEquals(h.incidents.single().id, event.incidentId)
        assertEquals("event time is when charging stopped, not when the debounce ended", unpluggedAt, event.occurredAtMs)
        assertEquals(PlugType.AC, event.plugTypeBefore)
        assertFalse(event.detectedLate)
        assertEquals(false, h.lastPluggedIn)
        assertTrue(h.machine!!.phase is MonitorPhase.Interrupted)
    }

    @Test
    fun flickerShorterThanDebounce_recordsNothing() {
        val h = runningOnCharger()
        h.unplug()
        h.advance(4_999)
        h.plug()
        h.advance(60_000)

        assertTrue(h.incidents.isEmpty())
        assertTrue(h.events.isEmpty())
        assertEquals(true, h.lastPluggedIn)
    }

    @Test
    fun debounceBoundary_4999msNothing_5000msOneIncident() {
        val h = runningOnCharger()
        h.unplug()
        h.advance(4_999)
        assertTrue(h.incidents.isEmpty())
        h.advance(1)
        assertEquals(1, h.incidents.size)
    }

    @Test
    fun timerFiringAfterReplug_isIgnored() {
        val m = ChargingStateMachine()
        val h = MonitorHarness()
        m.start(PersistedMonitorState(true, PlugType.AC, null), h.reading(plugged = true))
        val schedule = m.onPower(h.reading(plugged = false)).single() as MonitorEffect.ScheduleDebounce
        m.onPower(h.reading(plugged = true))
        h.advance(5_000)

        assertTrue(m.onDebounceElapsed(schedule.token, h.reading(plugged = false)).isEmpty())
        assertTrue(m.phase is MonitorPhase.Charging)
    }

    @Test
    fun timerFromEarlierUnplug_isIgnoredByLaterUnplug() {
        val m = ChargingStateMachine()
        val h = MonitorHarness()
        m.start(PersistedMonitorState(true, PlugType.AC, null), h.reading(plugged = true))
        val first = m.onPower(h.reading(plugged = false)).single() as MonitorEffect.ScheduleDebounce
        m.onPower(h.reading(plugged = true))
        h.advance(2_000)
        val second = m.onPower(h.reading(plugged = false)).single() as MonitorEffect.ScheduleDebounce
        assertNotEquals(first.token, second.token)

        h.advance(3_000) // 5 s after the first unplug, only 3 s after the second
        assertTrue(m.onDebounceElapsed(first.token, h.reading(plugged = false)).isEmpty())
        assertTrue(m.phase is MonitorPhase.DisconnectPending)
    }

    @Test
    fun timerFiringEarly_reschedulesRemainder() {
        val m = ChargingStateMachine()
        val h = MonitorHarness()
        m.start(PersistedMonitorState(true, PlugType.AC, null), h.reading(plugged = true))
        val schedule = m.onPower(h.reading(plugged = false)).single() as MonitorEffect.ScheduleDebounce
        h.advance(3_000)

        val effects = m.onDebounceElapsed(schedule.token, h.reading(plugged = false))
        assertEquals(listOf(MonitorEffect.ScheduleDebounce(schedule.token, 2_000)), effects)
    }

    @Test
    fun timerFiringWhileReadingSaysPlugged_treatedAsReconnect() {
        val m = ChargingStateMachine()
        val h = MonitorHarness()
        m.start(PersistedMonitorState(true, PlugType.AC, null), h.reading(plugged = true))
        val schedule = m.onPower(h.reading(plugged = false)).single() as MonitorEffect.ScheduleDebounce
        h.advance(5_000)

        // The reconnect broadcast was missed, but the reading at timer time shows the charger back.
        assertEquals(listOf(MonitorEffect.CancelDebounce), m.onDebounceElapsed(schedule.token, h.reading(plugged = true)))
        assertTrue(m.phase is MonitorPhase.Charging)
    }

    // ---- Resume and repeat ----------------------------------------------------------------

    @Test
    fun replugWhileOpen_recordsResumedWithSameIncident_andDoesNotResolve() {
        val h = runningOnCharger()
        h.unplug()
        h.advance(10_000)
        h.plug()

        val incident = h.incidents.single()
        assertEquals(listOf(EventType.POSSIBLE_POWER_INTERRUPTION, EventType.CHARGING_RESUMED), h.events.map { it.type })
        assertEquals(incident.id, h.events[1].incidentId)
        assertEquals(h.wallNow, incident.resumedAtMs)
        assertFalse(incident.resolved)
        assertFalse(h.events[1].detectedLate)
    }

    @Test
    fun unplugReplugUnplug_opensTwoDistinctIncidents() {
        val h = runningOnCharger()
        h.unplug(); h.advance(10_000)
        h.plug(); h.advance(1_000)
        h.unplug(); h.advance(10_000)

        assertEquals(2, h.incidents.size)
        assertNotEquals(h.incidents[0].id, h.incidents[1].id)
        assertEquals(1, h.openIncidents.size)
        assertEquals(h.incidents[1].id, h.openIncidents.single().id)
        assertEquals(3, h.events.size)
    }

    @Test
    fun repeatedSignals_haveNoExtraEffect() {
        val m = ChargingStateMachine()
        val h = MonitorHarness()
        m.start(PersistedMonitorState(true, PlugType.AC, null), h.reading(plugged = true))

        assertTrue(m.onPower(h.reading(plugged = true)).isEmpty())
        assertEquals(1, m.onPower(h.reading(plugged = false)).size)
        assertTrue(m.onPower(h.reading(plugged = false)).isEmpty())

        val harness = runningOnCharger()
        harness.unplug(); harness.unplug(); harness.advance(10_000); harness.unplug(); harness.advance(10_000)
        harness.plug(); harness.plug()
        assertEquals(1, harness.incidents.size)
        assertEquals(2, harness.events.size)
    }

    @Test
    fun changingChargerType_updatesStoredPlugType() {
        val m = ChargingStateMachine()
        val h = MonitorHarness()
        m.start(PersistedMonitorState(true, PlugType.AC, null), h.reading(plugged = true))
        val effects = m.onPower(h.reading(plugged = true, type = PlugType.USB))
        assertEquals(listOf(MonitorEffect.RecordPlugState(true, PlugType.USB, h.wallNow)), effects)
        assertTrue(m.onPower(h.reading(plugged = true, type = PlugType.UNKNOWN)).isEmpty())
    }

    @Test
    fun chargerTypeLearnedAfterConnect_isUsedForNextIncident() {
        val h = runningOnCharger()
        h.unplug(); h.advance(10_000)
        // Connect broadcast arrives before the battery status knows the charger type.
        h.apply(h.machine!!.onPower(h.reading(plugged = true, type = PlugType.UNKNOWN)))
        h.apply(h.machine!!.onPlugTypeObserved(PlugType.USB, h.wallNow))
        h.unplug(); h.advance(10_000)
        assertEquals(PlugType.USB, h.events.last().plugTypeBefore)
    }

    @Test
    fun plugTypeUpdate_neverCancelsOrStartsADebounce() {
        val m = ChargingStateMachine()
        val h = MonitorHarness()
        m.start(PersistedMonitorState(true, PlugType.AC, null), h.reading(plugged = true))
        m.onPower(h.reading(plugged = false))
        assertTrue(m.onPlugTypeObserved(PlugType.USB, h.wallNow).isEmpty())
        assertTrue(m.phase is MonitorPhase.DisconnectPending)
    }

    // ---- Configuration --------------------------------------------------------------------

    @Test
    fun customDebounce_isHonoured() {
        val h = runningOnCharger(debounceMs = 2_000)
        h.unplug()
        h.advance(1_999)
        assertTrue(h.incidents.isEmpty())
        h.advance(1)
        assertEquals(1, h.incidents.size)
    }

    @Test
    fun defaultDebounce_isFiveSeconds() {
        assertEquals(5_000L, MonitorConfig().debounceMs)
    }

    @Test(expected = IllegalArgumentException::class)
    fun debounceBelowMinimum_isRejected() {
        MonitorConfig(999)
    }

    @Test(expected = IllegalArgumentException::class)
    fun debounceAboveMaximum_isRejected() {
        MonitorConfig(60_001)
    }

    @Test(expected = IllegalStateException::class)
    fun powerSignalBeforeStart_isAnError() {
        ChargingStateMachine().onPower(MonitorHarness().reading(plugged = false))
    }

    // ---- Restart safety -------------------------------------------------------------------

    @Test
    fun restartWhileUnpluggedWithOpenIncident_neverCreatesSecond_evenAfterThreeRestarts() {
        val h = runningOnCharger()
        h.unplug(); h.advance(10_000)
        repeat(3) {
            h.kill()
            h.advance(30_000)
            h.startProcess()
            h.advance(30_000)
        }

        assertEquals(1, h.incidents.size)
        assertEquals(1, h.events.size)
        assertTrue(h.machine!!.phase is MonitorPhase.Interrupted)
    }

    @Test
    fun restartAfterReplugWhileStopped_recordsResumedAsDetectedLate() {
        val h = runningOnCharger()
        h.unplug(); h.advance(10_000)
        h.kill()
        h.plug()
        h.startProcess()

        val resumed = h.events.last()
        assertEquals(EventType.CHARGING_RESUMED, resumed.type)
        assertEquals(h.incidents.single().id, resumed.incidentId)
        assertTrue(resumed.detectedLate)
        assertTrue(h.openIncidents.isEmpty())
        assertEquals(true, h.lastPluggedIn)
    }

    @Test
    fun restartUnpluggedWhenLastKnownCharging_opensOneLateIncidentAfterDebounce() {
        val h = runningOnCharger()
        h.kill()
        h.unplug() // missed: process not running
        h.startProcess()
        h.advance(4_999)
        assertTrue(h.incidents.isEmpty())
        h.advance(1)

        val incident = h.incidents.single()
        assertTrue(incident.detectedLate)
        assertTrue(h.events.single().detectedLate)
    }

    @Test
    fun restartUnpluggedWhenLastKnownCharging_thenReplugWithinDebounce_recordsNothing() {
        val h = runningOnCharger()
        h.kill()
        h.unplug()
        h.startProcess()
        h.advance(2_000)
        h.plug()
        h.advance(10_000)
        assertTrue(h.incidents.isEmpty())
    }

    @Test
    fun killedDuringDebounce_thenRestartedUnplugged_opensOneLateIncident() {
        val h = runningOnCharger()
        h.unplug()
        h.advance(3_000)
        h.kill()
        h.startProcess()
        h.advance(5_000)

        assertEquals(1, h.incidents.size)
        assertTrue(h.incidents.single().detectedLate)
    }

    @Test
    fun firstRunUnplugged_recordsStateOnly_thenNormalCycleWorks() {
        val h = MonitorHarness()
        h.unplug()
        h.startProcess()
        h.advance(60_000)
        assertTrue(h.incidents.isEmpty())
        assertEquals(false, h.lastPluggedIn)
        assertEquals(MonitorPhase.Unplugged, h.machine!!.phase)

        h.plug()
        assertTrue(h.events.isEmpty())
        assertEquals(true, h.lastPluggedIn)

        h.unplug(); h.advance(10_000)
        assertEquals(1, h.incidents.size)
        assertFalse(h.incidents.single().detectedLate)
    }

    @Test
    fun firstRunPlugged_recordsChargingState() {
        val h = MonitorHarness()
        assertNull(h.lastPluggedIn)
        h.startProcess()
        assertEquals(true, h.lastPluggedIn)
        assertTrue(h.events.isEmpty())
    }

    @Test
    fun storeAlreadyHoldingOpenIncident_isAdopted_andResumedOnReplug() {
        val h = runningOnCharger()
        // Simulate an incident that the store holds but this machine doesn't know about.
        h.incidents += MonitorHarness.Incident("i-existing", h.wallNow, detectedLate = false)
        h.unplug(); h.advance(10_000)

        assertEquals(1, h.incidents.size)
        assertEquals(MonitorPhase.Interrupted("i-existing"), h.machine!!.phase)
        h.plug()
        assertEquals("i-existing", h.events.single { it.type == EventType.CHARGING_RESUMED }.incidentId)
    }
}
