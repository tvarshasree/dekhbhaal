package com.dekhbhaal.app.core

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dekhbhaal.app.caretaker.AlertDecision
import com.dekhbhaal.app.caretaker.AlertPreferences
import com.dekhbhaal.app.caretaker.AlertPushHandler
import com.dekhbhaal.app.data.db.DekhBhaalDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AlertDeliveryTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "upgrade-test.db"

    @After
    fun tearDown() {
        context.deleteDatabase(name)
    }

    /** Builds a version 1 file from the exported schema SQL, then opens it with the current code. */
    @Test
    fun upgradingFromVersion1KeepsQueuedShedEvents() = runBlocking {
        context.openOrCreateDatabase(name, 0, null).use { db ->
            listOf(
                "CREATE TABLE shed_incidents (incident_id TEXT NOT NULL, opened_at_ms INTEGER NOT NULL, " +
                    "detected_late INTEGER NOT NULL, charging_resumed_at_ms INTEGER, server_state TEXT, " +
                    "ack_by TEXT, ack_at_ms INTEGER, resolved_at_ms INTEGER, PRIMARY KEY(incident_id))",
                "CREATE TABLE events (event_id TEXT NOT NULL, incident_id TEXT, type TEXT NOT NULL, " +
                    "occurred_at_ms INTEGER NOT NULL, tz TEXT NOT NULL, elapsed_realtime_ms INTEGER NOT NULL, " +
                    "boot_count INTEGER, battery_pct INTEGER, plug_type_before TEXT NOT NULL, " +
                    "detected_late INTEGER NOT NULL, sync_state TEXT NOT NULL, attempts INTEGER NOT NULL, " +
                    "last_error_code TEXT, PRIMARY KEY(event_id))",
                "CREATE INDEX index_events_incident_id ON events (incident_id)",
                "CREATE INDEX index_events_sync_state ON events (sync_state)",
            ).forEach(db::execSQL)
            db.execSQL(
                "INSERT INTO events VALUES ('e-1', NULL, 'MONITORING_STARTED', 1, 'UTC', 1, NULL, NULL, " +
                    "'AC', 0, 'PENDING', 0, NULL)",
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS monitor_state (id INTEGER NOT NULL, last_plugged_in INTEGER NOT NULL, last_plug_type TEXT NOT NULL, updated_at_ms INTEGER NOT NULL, PRIMARY KEY(id))",
            )
            db.version = 1
        }

        val room = Room.databaseBuilder(context, DekhBhaalDatabase::class.java, name)
            .addMigrations(DekhBhaalDatabase.MIGRATION_1_2)
            .build()
        try {
            room.openHelper.writableDatabase.query("SELECT sync_state FROM events").use {
                assertEquals(1, it.count)
                it.moveToFirst()
                assertEquals("PENDING", it.getString(0))
            }
        } finally {
            room.close()
        }
    }

    @Test
    fun aDuplicatePushAlertsOnce() = runBlocking {
        val room = Room.inMemoryDatabaseBuilder(context, DekhBhaalDatabase::class.java).build()
        var posted = 0
        val handler = AlertPushHandler(room, { PhoneRole.CARETAKER }, { AlertPreferences() }, { _, _ -> posted++ })
        val data = mapOf(
            "type" to "ALERT",
            "incidentId" to "i-1",
            "attemptId" to "a-1",
            "attemptType" to "INITIAL",
            "attemptNumber" to "1",
            "shedName" to "North",
            "occurredAt" to "2026-12-18T10:00:00Z",
        )
        try {
            assertEquals(AlertDecision.ALERT, handler.handle(data))
            assertEquals(AlertDecision.IGNORE, handler.handle(data))
            assertEquals(1, posted)
        } finally {
            room.close()
        }
    }
}
