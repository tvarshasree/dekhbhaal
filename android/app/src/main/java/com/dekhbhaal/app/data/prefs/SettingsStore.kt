package com.dekhbhaal.app.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.dekhbhaal.app.core.AppLanguage
import com.dekhbhaal.app.core.PhoneRole
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import java.io.IOException

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

data class AppSettings(
    val language: AppLanguage?,
    val role: PhoneRole?,
)

/** Persistent local settings. Later milestones add device IDs, tokens and preferences here. */
class SettingsStore(context: Context) {

    private val dataStore = context.applicationContext.settingsDataStore

    val settings: Flow<AppSettings> = dataStore.data
        .catch { e -> if (e is IOException) emit(emptyPreferences()) else throw e }
        .map { prefs ->
            AppSettings(
                language = AppLanguage.fromTag(prefs[KEY_LANGUAGE]),
                role = PhoneRole.fromName(prefs[KEY_ROLE]),
            )
        }

    suspend fun setLanguage(language: AppLanguage) {
        dataStore.edit { it[KEY_LANGUAGE] = language.tag }
    }

    suspend fun setRole(role: PhoneRole) {
        dataStore.edit { it[KEY_ROLE] = role.name }
    }

    private companion object {
        val KEY_LANGUAGE = stringPreferencesKey("language")
        val KEY_ROLE = stringPreferencesKey("role")
    }
}
