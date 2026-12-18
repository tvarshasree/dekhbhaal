package com.dekhbhaal.app.data.prefs

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.dekhbhaal.app.core.AppLanguage
import com.dekhbhaal.app.core.PhoneRole
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsStoreTest {

    private fun newStore(): SettingsStore = SettingsStore(InMemoryPreferencesDataStore())

    @Test
    fun ioExceptionOnRead_fallsBackToSafeDefaults() = runTest {
        val ioFailingStore = object : DataStore<Preferences> {
            override val data: Flow<Preferences> = flow { throw IOException("disk read error") }
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
                emptyPreferences()
        }
        val settings = SettingsStore(ioFailingStore).settings.first()
        assertNull(settings.language)
        assertNull(settings.role)
        assertFalse(settings.monitoringEnabled)
        assertEquals(MonitoringStatus.STOPPED, settings.monitoringStatus)
    }

    @Test
    fun switchingAwayFromShed_atomicallyClearsMonitoringEnabledAndStatus() = runTest {
        val store = newStore()
        store.setLanguage(AppLanguage.ENGLISH)
        store.setRole(PhoneRole.SHED)
        store.setMonitoringEnabled(true)
        store.recordMonitoringStatus(MonitoringStatus.ACTIVE, atMs = 1_000L)

        store.setRole(PhoneRole.CARETAKER, nowMs = 2_000L)
        val updated = store.settings.first()
        assertEquals(PhoneRole.CARETAKER, updated.role)
        assertFalse(updated.monitoringEnabled)
        assertEquals(MonitoringStatus.STOPPED, updated.monitoringStatus)
        assertNull(updated.monitoringFailureReason)
        assertEquals(2_000L, updated.monitoringStatusUpdatedAtMs)
        assertTrue(updated.language == AppLanguage.ENGLISH)
    }
}
