package com.dekhbhaal.app.data.prefs

import com.dekhbhaal.app.caretaker.AlertPreferences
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

/** The shed this phone joined as a caretaker. */
data class CaretakerMembership(
    val caretakerId: String,
    val shedId: String,
    val shedName: String,
    val rank: String,
    val backupOrder: Int?,
)

/**
 * Non-secret farm, shed, role, monitoring, and sync metadata stored in Preferences DataStore.
 * Sensitive bearer tokens and setup recovery secrets never live here; see [com.dekhbhaal.app.core.SecureCredentialStore].
 */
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
    val farmId: String? = null,
    val farmName: String? = null,
    val shedId: String? = null,
    val shedName: String? = null,
    val ownerName: String? = null,
    val ownerUserId: String? = null,
    val deviceId: String? = null,
    val ownerCredentialId: String? = null,
    val lastSyncedAtMs: Long? = null,
    val lastHeartbeatSentAtMs: Long? = null,
    val syncCursor: String? = null,
    val reauthReason: String? = null,
    val credentialStorageDegraded: Boolean = false,
    val debugApiBaseUrl: String? = null,
    val caretaker: CaretakerMembership? = null,
    val alertPreferences: AlertPreferences = AlertPreferences(),
    val caretakerReauthReason: String? = null,
    /** What the server was last told, so preferences are sent again only when something changed. */
    val reportedAlertState: String? = null,
) {
    val isShedRegistered: Boolean
        get() = !shedId.isNullOrBlank() && !deviceId.isNullOrBlank()
}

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
                farmId = prefs[KEY_FARM_ID],
                farmName = prefs[KEY_FARM_NAME],
                shedId = prefs[KEY_SHED_ID],
                shedName = prefs[KEY_SHED_NAME],
                ownerName = prefs[KEY_OWNER_NAME],
                ownerUserId = prefs[KEY_OWNER_USER_ID],
                deviceId = prefs[KEY_DEVICE_ID],
                ownerCredentialId = prefs[KEY_OWNER_CREDENTIAL_ID],
                lastSyncedAtMs = prefs[KEY_LAST_SYNCED_AT],
                lastHeartbeatSentAtMs = prefs[KEY_LAST_HEARTBEAT_AT],
                syncCursor = prefs[KEY_SYNC_CURSOR],
                reauthReason = prefs[KEY_REAUTH_REASON] ?: prefs[KEY_OWNER_REAUTH_REASON],
                credentialStorageDegraded = prefs[KEY_CREDENTIAL_STORAGE_DEGRADED] ?: false,
                debugApiBaseUrl = prefs[KEY_DEBUG_API_BASE_URL],
                caretaker = prefs[KEY_CARETAKER_ID]?.let { id ->
                    CaretakerMembership(
                        caretakerId = id,
                        shedId = prefs[KEY_CARETAKER_SHED_ID].orEmpty(),
                        shedName = prefs[KEY_CARETAKER_SHED_NAME].orEmpty(),
                        rank = prefs[KEY_CARETAKER_RANK].orEmpty(),
                        backupOrder = prefs[KEY_CARETAKER_BACKUP_ORDER]?.toInt(),
                    )
                },
                alertPreferences = AlertPreferences(
                    customSound = prefs[KEY_ALERT_CUSTOM_SOUND] ?: false,
                    vibration = prefs[KEY_ALERT_VIBRATION] ?: true,
                ),
                caretakerReauthReason = prefs[KEY_CARETAKER_REAUTH_REASON],
                reportedAlertState = prefs[KEY_REPORTED_ALERT_STATE],
            )
        }

    /** Forgets the shed or caretaker membership. Only the chosen language stays. */
    suspend fun clearForLogOut() {
        dataStore.edit { prefs ->
            val language = prefs[KEY_LANGUAGE]
            prefs.clear()
            if (language != null) prefs[KEY_LANGUAGE] = language
        }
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

    suspend fun saveShedRegistration(
        farmId: String,
        farmName: String,
        shedId: String,
        shedName: String,
        ownerName: String,
        ownerUserId: String,
        deviceId: String,
        ownerCredentialId: String,
    ) {
        dataStore.edit { prefs ->
            prefs[KEY_FARM_ID] = farmId
            prefs[KEY_FARM_NAME] = farmName
            prefs[KEY_SHED_ID] = shedId
            prefs[KEY_SHED_NAME] = shedName
            prefs[KEY_OWNER_NAME] = ownerName
            prefs[KEY_OWNER_USER_ID] = ownerUserId
            prefs[KEY_DEVICE_ID] = deviceId
            prefs[KEY_OWNER_CREDENTIAL_ID] = ownerCredentialId
            prefs.remove(KEY_REAUTH_REASON)
            prefs.remove(KEY_OWNER_REAUTH_REASON)
            prefs[KEY_CREDENTIAL_STORAGE_DEGRADED] = false
        }
    }

    suspend fun recordLastSyncedAt(atMs: Long) {
        dataStore.edit { it[KEY_LAST_SYNCED_AT] = atMs }
    }

    suspend fun recordLastHeartbeatAt(atMs: Long) {
        dataStore.edit { it[KEY_LAST_HEARTBEAT_AT] = atMs }
    }

    suspend fun saveSyncCursor(cursor: String?) {
        dataStore.edit { prefs ->
            if (cursor != null) prefs[KEY_SYNC_CURSOR] = cursor else prefs.remove(KEY_SYNC_CURSOR)
        }
    }

    /** Device and owner failures are stored apart so that one recovering does not hide the other. */
    suspend fun setAuthErrorState(reauthReason: String?, storageDegraded: Boolean = false, owner: Boolean = false) {
        dataStore.edit { prefs ->
            val key = if (owner) KEY_OWNER_REAUTH_REASON else KEY_REAUTH_REASON
            if (reauthReason != null) prefs[key] = reauthReason else prefs.remove(key)
            prefs[KEY_CREDENTIAL_STORAGE_DEGRADED] = storageDegraded
        }
    }

    suspend fun saveCaretakerMembership(membership: CaretakerMembership) {
        dataStore.edit { prefs ->
            prefs[KEY_CARETAKER_ID] = membership.caretakerId
            prefs[KEY_CARETAKER_SHED_ID] = membership.shedId
            prefs[KEY_CARETAKER_SHED_NAME] = membership.shedName
            prefs[KEY_CARETAKER_RANK] = membership.rank
            val order = membership.backupOrder
            if (order != null) {
                prefs[KEY_CARETAKER_BACKUP_ORDER] = order.toLong()
            } else {
                prefs.remove(KEY_CARETAKER_BACKUP_ORDER)
            }
            prefs.remove(KEY_CARETAKER_REAUTH_REASON)
            prefs.remove(KEY_REPORTED_ALERT_STATE)
        }
    }

    suspend fun setAlertPreferences(preferences: AlertPreferences) {
        dataStore.edit {
            it[KEY_ALERT_CUSTOM_SOUND] = preferences.customSound
            it[KEY_ALERT_VIBRATION] = preferences.vibration
        }
    }

    suspend fun setCaretakerReauthReason(reason: String?) {
        dataStore.edit { prefs ->
            if (reason != null) {
                prefs[KEY_CARETAKER_REAUTH_REASON] = reason
            } else {
                prefs.remove(KEY_CARETAKER_REAUTH_REASON)
            }
        }
    }

    suspend fun recordReportedAlertState(state: String) {
        dataStore.edit { it[KEY_REPORTED_ALERT_STATE] = state }
    }

    suspend fun setDebugApiBaseUrl(url: String?) {
        dataStore.edit { prefs ->
            if (url.isNullOrBlank()) prefs.remove(KEY_DEBUG_API_BASE_URL) else prefs[KEY_DEBUG_API_BASE_URL] = url.trim()
        }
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
        val KEY_FARM_ID = stringPreferencesKey("farm_id")
        val KEY_FARM_NAME = stringPreferencesKey("farm_name")
        val KEY_SHED_ID = stringPreferencesKey("shed_id")
        val KEY_SHED_NAME = stringPreferencesKey("shed_name")
        val KEY_OWNER_NAME = stringPreferencesKey("owner_name")
        val KEY_OWNER_USER_ID = stringPreferencesKey("owner_user_id")
        val KEY_DEVICE_ID = stringPreferencesKey("device_id")
        val KEY_OWNER_CREDENTIAL_ID = stringPreferencesKey("owner_credential_id")
        val KEY_LAST_SYNCED_AT = longPreferencesKey("last_synced_at_ms")
        val KEY_LAST_HEARTBEAT_AT = longPreferencesKey("last_heartbeat_at_ms")
        val KEY_SYNC_CURSOR = stringPreferencesKey("sync_cursor")
        val KEY_REAUTH_REASON = stringPreferencesKey("reauth_reason")
        val KEY_OWNER_REAUTH_REASON = stringPreferencesKey("owner_reauth_reason")
        val KEY_CREDENTIAL_STORAGE_DEGRADED = booleanPreferencesKey("credential_storage_degraded")
        val KEY_DEBUG_API_BASE_URL = stringPreferencesKey("debug_api_base_url")
        val KEY_CARETAKER_ID = stringPreferencesKey("caretaker_id")
        val KEY_CARETAKER_SHED_ID = stringPreferencesKey("caretaker_shed_id")
        val KEY_CARETAKER_SHED_NAME = stringPreferencesKey("caretaker_shed_name")
        val KEY_CARETAKER_RANK = stringPreferencesKey("caretaker_rank")
        val KEY_CARETAKER_BACKUP_ORDER = longPreferencesKey("caretaker_backup_order")
        val KEY_ALERT_CUSTOM_SOUND = booleanPreferencesKey("alert_custom_sound")
        val KEY_ALERT_VIBRATION = booleanPreferencesKey("alert_vibration")
        val KEY_CARETAKER_REAUTH_REASON = stringPreferencesKey("caretaker_reauth_reason")
        val KEY_REPORTED_ALERT_STATE = stringPreferencesKey("reported_alert_state")
    }
}
