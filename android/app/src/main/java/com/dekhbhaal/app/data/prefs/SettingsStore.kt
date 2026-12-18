package com.dekhbhaal.app.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.dekhbhaal.app.core.AppLanguage
import com.dekhbhaal.app.core.PhoneRole
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import java.io.IOException

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

/**
 * Persisted runtime status of the Shed foreground service, kept strictly separate from
 * [AppSettings.monitoringEnabled] (user intent).
 */
enum class MonitoringStatus {
    STOPPED,
    START_REQUESTED,
    ACTIVE,
    START_FAILED;

    companion object {
        fun fromName(name: String?): MonitoringStatus =
            entries.firstOrNull { it.name == name } ?: STOPPED
    }
}

enum class MonitoringFailureReason {
    ROLE_NOT_SHED,
    FGS_START_NOT_ALLOWED,
    FGS_TYPE_NOT_ALLOWED,
    SECURITY_EXCEPTION,
    START_EXCEPTION;

    companion object {
        fun fromName(name: String?): MonitoringFailureReason? =
            entries.firstOrNull { it.name == name }
    }
}

enum class BootRecoveryOutcome {
    STARTED,
    SKIPPED_ROLE,
    SKIPPED_DISABLED,
    FAILED;

    companion object {
        fun fromName(name: String?): BootRecoveryOutcome? =
            entries.firstOrNull { it.name == name }
    }
}

data class AppSettings(
    val language: AppLanguage?,
    val role: PhoneRole?,
    /** Whether the user wants Shed monitoring enabled (separate from [monitoringStatus]). */
    val monitoringEnabled: Boolean = false,
    val monitoringStatus: MonitoringStatus = MonitoringStatus.STOPPED,
    val monitoringFailureReason: MonitoringFailureReason? = null,
    val monitoringStatusUpdatedAtMs: Long? = null,
    val lastBootOutcome: BootRecoveryOutcome? = null,
    val lastBootAction: String? = null,
    val lastBootAtMs: Long? = null,
    /** UI prompt dismissal only; never indicates actual OS battery-optimization exemption. */
    val batteryPromptSkipped: Boolean = false,
)

/** Persistent local settings and monitoring/boot records backed by DataStore. */
class SettingsStore(private val dataStore: DataStore<Preferences>) {

    constructor(context: Context) : this(context.applicationContext.settingsDataStore)

    val settings: Flow<AppSettings> = dataStore.data
        .catch { e -> if (e is IOException) emit(emptyPreferences()) else throw e }
        .map { prefs ->
            AppSettings(
                language = AppLanguage.fromTag(prefs[KEY_LANGUAGE]),
                role = PhoneRole.fromName(prefs[KEY_ROLE]),
                monitoringEnabled = prefs[KEY_MONITORING_ENABLED] ?: false,
                monitoringStatus = MonitoringStatus.fromName(prefs[KEY_MONITORING_STATUS]),
                monitoringFailureReason = MonitoringFailureReason.fromName(prefs[KEY_MONITORING_FAILURE_REASON]),
                monitoringStatusUpdatedAtMs = prefs[KEY_MONITORING_UPDATED_AT],
                lastBootOutcome = BootRecoveryOutcome.fromName(prefs[KEY_LAST_BOOT_OUTCOME]),
                lastBootAction = prefs[KEY_LAST_BOOT_ACTION],
                lastBootAtMs = prefs[KEY_LAST_BOOT_AT],
                batteryPromptSkipped = prefs[KEY_BATTERY_PROMPT_SKIPPED] ?: false,
            )
        }

    suspend fun setLanguage(language: AppLanguage) {
        dataStore.edit { it[KEY_LANGUAGE] = language.tag }
    }

    /** Updates the role. Switching away from SHED atomically clears monitoring intent and status. */
    suspend fun setRole(role: PhoneRole, nowMs: Long = System.currentTimeMillis()) {
        dataStore.edit { prefs ->
            prefs[KEY_ROLE] = role.name
            if (role != PhoneRole.SHED) {
                prefs[KEY_MONITORING_ENABLED] = false
                prefs[KEY_MONITORING_STATUS] = MonitoringStatus.STOPPED.name
                prefs.remove(KEY_MONITORING_FAILURE_REASON)
                prefs[KEY_MONITORING_UPDATED_AT] = nowMs
            }
        }
    }

    suspend fun setMonitoringEnabled(enabled: Boolean) {
        dataStore.edit { it[KEY_MONITORING_ENABLED] = enabled }
    }

    suspend fun recordMonitoringStatus(
        status: MonitoringStatus,
        reason: MonitoringFailureReason? = null,
        atMs: Long = System.currentTimeMillis(),
    ) {
        dataStore.edit { prefs ->
            prefs[KEY_MONITORING_STATUS] = status.name
            if (reason != null) {
                prefs[KEY_MONITORING_FAILURE_REASON] = reason.name
            } else {
                prefs.remove(KEY_MONITORING_FAILURE_REASON)
            }
            prefs[KEY_MONITORING_UPDATED_AT] = atMs
        }
    }

    suspend fun recordBootRecovery(
        outcome: BootRecoveryOutcome,
        action: String,
        atMs: Long = System.currentTimeMillis(),
    ) {
        dataStore.edit { prefs ->
            prefs[KEY_LAST_BOOT_OUTCOME] = outcome.name
            prefs[KEY_LAST_BOOT_ACTION] = action
            prefs[KEY_LAST_BOOT_AT] = atMs
        }
    }

    suspend fun setBatteryPromptSkipped(skipped: Boolean) {
        dataStore.edit { it[KEY_BATTERY_PROMPT_SKIPPED] = skipped }
    }

    private companion object {
        val KEY_LANGUAGE = stringPreferencesKey("language")
        val KEY_ROLE = stringPreferencesKey("role")
        val KEY_MONITORING_ENABLED = booleanPreferencesKey("monitoring_enabled")
        val KEY_MONITORING_STATUS = stringPreferencesKey("monitoring_status")
        val KEY_MONITORING_FAILURE_REASON = stringPreferencesKey("monitoring_failure_reason")
        val KEY_MONITORING_UPDATED_AT = longPreferencesKey("monitoring_updated_at_ms")
        val KEY_LAST_BOOT_OUTCOME = stringPreferencesKey("last_boot_outcome")
        val KEY_LAST_BOOT_ACTION = stringPreferencesKey("last_boot_action")
        val KEY_LAST_BOOT_AT = longPreferencesKey("last_boot_at_ms")
        val KEY_BATTERY_PROMPT_SKIPPED = booleanPreferencesKey("battery_prompt_skipped")
    }
}
