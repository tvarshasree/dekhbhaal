package com.dekhbhaal.app.data.db

import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dekhbhaal.app.shed.monitor.EventRecord
import com.dekhbhaal.app.shed.monitor.EventType
import com.dekhbhaal.app.shed.monitor.MonitorEffect
import com.dekhbhaal.app.shed.monitor.PlugType
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Runs on a phone/emulator against real SQLite (in memory): the transaction rules of P0-2. */
@RunWith(AndroidJUnit4::class)
class ShedIncidentRepositoryTest {

    private lateinit var db: DekhBhaalDatabase
    private lateinit var repo: ShedIncidentRepository
    private val dao get() = db.shedDao()

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(context, DekhBhaalDatabase::class.java).build()
        repo = ShedIncidentRepository(db)
    }

    @After
    fun tearDown() = db.close()

    private fun event(id: String, incident: String, type: EventType = EventType.POSSIBLE_POWER_INTERRUPTION) = EventRecord(
        eventId = id, incidentId = incident, type = type, occurredAtMs = 1_000, timeZone = "Asia/Kolkata",
        elapsedRealtimeMs = 500, bootCount = 3, batteryPct = 90, plugTypeBefore = PlugType.AC, detectedLate = false,
    )

    private fun open(incident: String, eventId: String) =
        MonitorEffect.OpenIncident(incident, openedAtMs = 1_000, detectedLate = false, event = event(eventId, incident))

    @Test
    fun openIncident_writesIncidentEventAndStateTogether() = runBlocking {
        assertEquals("i-1", repo.openIncident(open("i-1", "e-1")))

        assertEquals(listOf("i-1"), dao.allIncidents().map { it.incidentId })
        val stored = dao.allEvents().single()
        assertEquals("e-1", stored.eventId)
        assertEquals("POSSIBLE_POWER_INTERRUPTION", stored.type)
        assertEquals(EventEntity.SYNC_PENDING, stored.syncState)
        assertEquals(false, dao.monitorState()?.lastPluggedIn)
        assertEquals("i-1", repo.loadState().openIncidentId)
    }

    @Test
    fun secondOpenIncident_isRefused_andExistingIdReturned() = runBlocking {
        repo.openIncident(open("i-1", "e-1"))
        assertEquals("i-1", repo.openIncident(open("i-2", "e-2")))

        assertEquals(1, dao.allIncidents().size)
        assertEquals(1, dao.allEvents().size)
    }

    @Test
    fun failedEventInsert_rollsBackTheIncident() = runBlocking {
        // An event with the same ID already exists, so the event insert inside the transaction fails.
        dao.insertEvent(EventEntity("e-dup", null, "CHARGING_RESUMED", 0, "UTC", 0, null, null, "NONE", false))
        try {
            repo.openIncident(open("i-1", "e-dup"))
            fail("expected a constraint failure")
        } catch (expected: SQLiteConstraintException) {
            // expected
        }
        assertTrue("incident must not exist without its event", dao.allIncidents().isEmpty())
        assertNull(repo.loadState().openIncidentId)
        assertNull(dao.monitorState())
    }

    @Test
    fun chargingResumed_marksIncident_isIdempotent_andNeverResolves() = runBlocking {
        repo.openIncident(open("i-1", "e-1"))
        val resumed = MonitorEffect.RecordChargingResumed("i-1", 9_000, PlugType.AC, event("e-2", "i-1", EventType.CHARGING_RESUMED))
        assertTrue(repo.recordChargingResumed(resumed))
        assertFalse(repo.recordChargingResumed(resumed.copy(event = event("e-3", "i-1", EventType.CHARGING_RESUMED))))

        val incident = dao.allIncidents().single()
        assertEquals(9_000L, incident.chargingResumedAtMs)
        assertNull(incident.resolvedAtMs)
        assertEquals(listOf("e-1", "e-2"), dao.allEvents().map { it.eventId })
        assertNull(repo.loadState().openIncidentId)
        assertEquals(true, dao.monitorState()?.lastPluggedIn)
    }

    @Test
    fun afterResume_aNewIncidentCanOpen() = runBlocking {
        repo.openIncident(open("i-1", "e-1"))
        repo.recordChargingResumed(MonitorEffect.RecordChargingResumed("i-1", 9_000, PlugType.AC, event("e-2", "i-1", EventType.CHARGING_RESUMED)))
        assertEquals("i-2", repo.openIncident(open("i-2", "e-3")))
        assertEquals(2, dao.allIncidents().size)
    }

    @Test
    fun loadState_onFreshDatabase_isEmpty() = runBlocking {
        val state = repo.loadState()
        assertNull(state.lastPluggedIn)
        assertNull(state.openIncidentId)
        assertEquals(PlugType.UNKNOWN, state.lastPlugType)
    }
}
