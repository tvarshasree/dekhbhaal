package com.dekhbhaal.app.data.remote

import com.dekhbhaal.app.data.prefs.CaretakerMembership
import com.dekhbhaal.app.caretaker.AlertPreferences
import com.dekhbhaal.app.core.CredentialScope
import com.dekhbhaal.app.core.SecureCredentialStore
import com.dekhbhaal.app.core.StoredCredentials
import com.dekhbhaal.app.data.prefs.SettingsStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import retrofit2.Response
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.UUID

sealed interface SetupOutcome {
    data class Success(val response: SetupShedResponse) : SetupOutcome
    data class ApiFailure(val httpStatus: Int, val errorCode: String) : SetupOutcome
    data class NetworkFailure(val message: String) : SetupOutcome
    data object KeystoreUnavailable : SetupOutcome
}

sealed interface JoinOutcome {
    data class Success(val response: CaretakerJoinResponse) : JoinOutcome
    data class ApiFailure(val httpStatus: Int, val errorCode: String) : JoinOutcome
    data class NetworkFailure(val message: String) : JoinOutcome
    data object KeystoreUnavailable : JoinOutcome
}

sealed interface PairingCodeOutcome {
    data class Success(val response: CreatePairingCodeResponse) : PairingCodeOutcome
    data class ApiFailure(val httpStatus: Int, val errorCode: String) : PairingCodeOutcome
    data class NetworkFailure(val message: String) : PairingCodeOutcome
    data object AuthRequired : PairingCodeOutcome
    data object KeystoreUnavailable : PairingCodeOutcome
}

sealed interface BatchUploadOutcome {
    data class Success(val results: List<BatchEventResultDto>) : BatchUploadOutcome
    data object CursorExpired : BatchUploadOutcome
    data class RetryableFailure(val retryAfterSeconds: Long?, val errorCode: String?) : BatchUploadOutcome
    data class NonRetryableBatchFailure(val errorCode: String) : BatchUploadOutcome
    data class AuthRequired(val errorCode: String) : BatchUploadOutcome
    data object KeystoreUnavailable : BatchUploadOutcome
}

sealed interface HeartbeatOutcome {
    data object Success : HeartbeatOutcome
    data class RetryableFailure(val retryAfterSeconds: Long?, val errorCode: String?) : HeartbeatOutcome
    data class AuthRequired(val errorCode: String) : HeartbeatOutcome
    data class Rejected(val errorCode: String) : HeartbeatOutcome
    data object KeystoreUnavailable : HeartbeatOutcome
}

sealed interface RefreshOutcome {
    data class Success(val token: String, val expiresAtMs: Long) : RefreshOutcome
    data object NotNeeded : RefreshOutcome
    data class TransientFailure(val retryAfterSeconds: Long?, val errorCode: String?) : RefreshOutcome
    data class AuthRequired(val errorCode: String) : RefreshOutcome
    data object KeystoreUnavailable : RefreshOutcome
}

enum class AckOutcome { DONE, RETRY, REFUSED }

/**
 * Coordinates authenticated API calls against [DekhBhaalApi], keeping [CredentialScope.DEVICE]
 * and [CredentialScope.OWNER] credentials completely separate, preserving recovery secrets until
 * durable persistence finishes, and protecting local Room state on Keystore or auth failures.
 */
class ShedApiGateway(
    private val settingsStore: SettingsStore,
    private val credentialStore: SecureCredentialStore,
    private val apiProvider: suspend () -> DekhBhaalApi,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val json: Json = DekhBhaalApiFactory.defaultJson,
) {
    private val random = SecureRandom()
    private val refreshMutex = Mutex()

    suspend fun completeSetupOrRecover(
        farmName: String,
        shedName: String,
        ownerName: String,
        language: String,
        appVersion: String,
    ): SetupOutcome {
        val registered = settingsStore.settings.first().isShedRegistered
        val existingCreds = credentialStore.readCredentials().getOrElse {
            // An unregistered phone has no access to lose, so an unreadable blob is cleared instead of
            // blocking setup forever.
            val cleared = if (registered) null else {
                credentialStore.quarantineCorruptedData()
                credentialStore.readCredentials().getOrNull()
            }
            cleared ?: run {
                settingsStore.setAuthErrorState("KEYSTORE_UNAVAILABLE", storageDegraded = true)
                return SetupOutcome.KeystoreUnavailable
            }
        }
        // Setup with a fresh key would create a second shed and orphan this one's caretakers and events.
        if (registered && existingCreds.pendingSetupIdempotencyKey == null) {
            return SetupOutcome.ApiFailure(409, "SETUP_ALREADY_COMPLETED")
        }

        val idempotencyKey = existingCreds.pendingSetupIdempotencyKey ?: UUID.randomUUID().toString()
        val recoverySecret = existingCreds.pendingSetupRecoverySecret ?: generateRecoverySecret()

        if (existingCreds.pendingSetupIdempotencyKey == null || existingCreds.pendingSetupRecoverySecret == null) {
            credentialStore.savePendingSetupRecovery(idempotencyKey, recoverySecret).getOrElse {
                settingsStore.setAuthErrorState("KEYSTORE_UNAVAILABLE", storageDegraded = true)
                return SetupOutcome.KeystoreUnavailable
            }
        }

        val api = try {
            apiProvider()
        } catch (t: Throwable) {
            return SetupOutcome.NetworkFailure(t.message ?: "Invalid endpoint")
        }

        val resp = try {
            api.setupShed(
                idempotencyKey = idempotencyKey,
                request = SetupShedRequest(
                    farmName = farmName,
                    shedName = shedName,
                    ownerName = ownerName,
                    language = language,
                    appVersion = appVersion,
                    recoverySecret = recoverySecret,
                ),
            )
        } catch (io: IOException) {
            return SetupOutcome.NetworkFailure(io.message ?: "Network error")
        } catch (se: SerializationException) {
            return SetupOutcome.NetworkFailure(se.message ?: "Truncated response")
        }

        if (resp.isSuccessful) {
            val body = resp.body() ?: return SetupOutcome.ApiFailure(resp.code(), "INTERNAL")
            val deviceExpMs = parseIsoMs(body.tokenExpiresAt) ?: (nowMs() + 30L * 24 * 60 * 60 * 1000)
            val ownerExpMs = parseIsoMs(body.ownerTokenExpiresAt) ?: (nowMs() + 7L * 24 * 60 * 60 * 1000)

            // Step 1: persist BOTH credentials before touching pending recovery secret.
            credentialStore.updateCredentials { current ->
                current.copy(
                    deviceToken = body.deviceToken,
                    deviceTokenExpiresAtMs = deviceExpMs,
                    ownerToken = body.ownerToken,
                    ownerTokenExpiresAtMs = ownerExpMs,
                    deviceRefreshToken = body.deviceRefreshToken,
                    deviceRefreshExpiresAtMs = parseIsoMs(body.deviceRefreshExpiresAt),
                    ownerRefreshToken = body.ownerRefreshToken,
                    ownerRefreshExpiresAtMs = parseIsoMs(body.ownerRefreshExpiresAt),
                    pendingDeviceRefreshToken = null,
                    pendingOwnerRefreshToken = null,
                )
            }.getOrElse {
                settingsStore.setAuthErrorState("KEYSTORE_UNAVAILABLE", storageDegraded = true)
                return SetupOutcome.KeystoreUnavailable
            }

            // Step 2: persist ordinary metadata in DataStore.
            settingsStore.saveShedRegistration(
                farmId = body.farmId,
                farmName = farmName,
                shedId = body.shedId,
                shedName = shedName,
                ownerName = ownerName,
                ownerUserId = body.userId,
                deviceId = body.deviceId,
                ownerCredentialId = body.ownerCredentialId,
            )

            // Step 3: only after both durable writes complete, erase recovery secret.
            credentialStore.clearPendingSetupRecovery()
            return SetupOutcome.Success(body)
        }

        val errorCode = parseErrorCode(resp) ?: "INTERNAL"
        if (errorCode == "SETUP_ALREADY_COMPLETED" || errorCode == "SETUP_RECOVERY_EXPIRED") {
            credentialStore.clearPendingSetupRecovery()
        }
        return SetupOutcome.ApiFailure(resp.code(), errorCode)
    }

    /**
     * Refreshes the access token when it is close to (or past) expiry, or when [force] is set.
     * Serialized: a refresh credential is single-use, so two callers must never spend the same one.
     *
     * @param rejectedAccessToken the token a request just failed with; if another caller has already
     * replaced it, the stored one is returned without spending a second credential.
     */
    suspend fun proactiveRefreshIfNeeded(
        scope: CredentialScope,
        force: Boolean = false,
        rejectedAccessToken: String? = null,
    ): RefreshOutcome = refreshMutex.withLock { refreshLocked(scope, force, rejectedAccessToken) }

    private suspend fun refreshLocked(
        scope: CredentialScope,
        force: Boolean,
        rejectedAccessToken: String?,
    ): RefreshOutcome {
        val creds = credentialStore.readCredentials().getOrElse { return keystoreFailure() }
        val accessToken = creds.tokenFor(scope)
        val accessExpiresAt = creds.expiresAtFor(scope) ?: 0L
        if (rejectedAccessToken != null && accessToken != null && accessToken != rejectedAccessToken) {
            return RefreshOutcome.Success(accessToken, accessExpiresAt)
        }

        val leadMs = when (scope) {
            CredentialScope.DEVICE, CredentialScope.CARETAKER -> DEVICE_REFRESH_LEAD_MS
            CredentialScope.OWNER -> OWNER_REFRESH_LEAD_MS
        }
        if (!force && accessToken != null && accessExpiresAt - nowMs() > leadMs) {
            return RefreshOutcome.NotNeeded
        }
        val current = creds.refreshTokenFor(scope)
        if (current.isNullOrBlank()) {
            // A phone that was never set up has no cloud access to lose, so nothing to warn about.
            return if (accessToken == null) {
                RefreshOutcome.AuthRequired("UNAUTHENTICATED")
            } else {
                authFailure(scope, "UNAUTHENTICATED")
            }
        }
        if ((creds.refreshExpiresAtFor(scope) ?: 0L) <= nowMs()) {
            return authFailure(scope, "REFRESH_TOKEN_EXPIRED")
        }

        val api = try {
            apiProvider()
        } catch (t: Throwable) {
            return RefreshOutcome.TransientFailure(null, t.message)
        }

        // Saved before the first send, and reused until the server confirms a rotation.
        val next = creds.pendingRefreshTokenFor(scope) ?: newRefreshToken(current).also {
            savePendingRefresh(scope, current, it).getOrElse { return keystoreFailure() }
        }

        val outcome = spendRefreshToken(api, scope, current, next)
        val lostResponse = creds.pendingRefreshTokenFor(scope) != null &&
            outcome is RefreshOutcome.AuthRequired && outcome.errorCode == "REFRESH_TOKEN_INVALID"
        if (!lostResponse) {
            return if (outcome is RefreshOutcome.AuthRequired) authFailure(scope, outcome.errorCode) else outcome
        }

        // An earlier rotation succeeded but its response never arrived: the pending credential is now current.
        val following = newRefreshToken(next)
        savePendingRefresh(scope, next, following).getOrElse { return keystoreFailure() }
        val retried = spendRefreshToken(api, scope, next, following)
        return if (retried is RefreshOutcome.AuthRequired) authFailure(scope, retried.errorCode) else retried
    }

    private suspend fun spendRefreshToken(
        api: DekhBhaalApi,
        scope: CredentialScope,
        current: String,
        next: String,
    ): RefreshOutcome {
        val resp = try {
            api.refreshToken(RefreshDeviceRequest(current, sha256Hex(next.substringAfter('.'))))
        } catch (io: IOException) {
            return RefreshOutcome.TransientFailure(null, io.message)
        } catch (se: SerializationException) {
            return RefreshOutcome.TransientFailure(null, se.message)
        }

        if (!resp.isSuccessful) {
            val code = parseErrorCode(resp)
            return if (resp.code() == 401 && code != null) {
                RefreshOutcome.AuthRequired(code)
            } else {
                RefreshOutcome.TransientFailure(parseRetryAfterSeconds(resp), code ?: "INTERNAL")
            }
        }

        val body = resp.body() ?: return RefreshOutcome.TransientFailure(null, "INTERNAL")
        val owner = scope == CredentialScope.OWNER
        val newToken = (if (owner) body.ownerToken else body.deviceToken)
            ?: return RefreshOutcome.TransientFailure(null, "INTERNAL")
        val newExpMs = parseIsoMs(if (owner) body.ownerTokenExpiresAt else body.tokenExpiresAt)
            ?: return RefreshOutcome.TransientFailure(null, "INTERNAL")
        val refreshExpMs = parseIsoMs(if (owner) body.ownerRefreshExpiresAt else body.deviceRefreshExpiresAt)
            ?: return RefreshOutcome.TransientFailure(null, "INTERNAL")

        credentialStore.updateCredentials {
            if (scope == CredentialScope.CARETAKER) {
                it.copy(
                    caretakerToken = newToken,
                    caretakerTokenExpiresAtMs = newExpMs,
                    caretakerRefreshToken = next,
                    caretakerRefreshExpiresAtMs = refreshExpMs,
                    pendingCaretakerRefreshToken = null,
                )
            } else if (owner) {
                it.copy(
                    ownerToken = newToken,
                    ownerTokenExpiresAtMs = newExpMs,
                    ownerRefreshToken = next,
                    ownerRefreshExpiresAtMs = refreshExpMs,
                    pendingOwnerRefreshToken = null,
                )
            } else {
                it.copy(
                    deviceToken = newToken,
                    deviceTokenExpiresAtMs = newExpMs,
                    deviceRefreshToken = next,
                    deviceRefreshExpiresAtMs = refreshExpMs,
                    pendingDeviceRefreshToken = null,
                )
            }
        }.getOrElse { return keystoreFailure() }
        if (scope == CredentialScope.CARETAKER) {
            settingsStore.setCaretakerReauthReason(null)
        } else {
            settingsStore.setAuthErrorState(null, storageDegraded = false, owner = owner)
        }
        return RefreshOutcome.Success(newToken, newExpMs)
    }

    private suspend fun savePendingRefresh(scope: CredentialScope, current: String, next: String) =
        credentialStore.updateCredentials {
            when (scope) {
                CredentialScope.DEVICE -> it.copy(deviceRefreshToken = current, pendingDeviceRefreshToken = next)
                CredentialScope.OWNER -> it.copy(ownerRefreshToken = current, pendingOwnerRefreshToken = next)
                CredentialScope.CARETAKER ->
                    it.copy(caretakerRefreshToken = current, pendingCaretakerRefreshToken = next)
            }
        }

    private suspend fun keystoreFailure(): RefreshOutcome {
        settingsStore.setAuthErrorState("KEYSTORE_UNAVAILABLE", storageDegraded = true)
        return RefreshOutcome.KeystoreUnavailable
    }

    private suspend fun authFailure(scope: CredentialScope, code: String): RefreshOutcome {
        if (scope == CredentialScope.CARETAKER) {
            settingsStore.setCaretakerReauthReason(code)
        } else {
            settingsStore.setAuthErrorState(code, storageDegraded = false, owner = scope == CredentialScope.OWNER)
        }
        return RefreshOutcome.AuthRequired(code)
    }

    /** `<credentialId>.<32 random bytes>`, keeping the id of the credential it replaces. */
    private fun newRefreshToken(previous: String): String =
        previous.substringBefore('.') + "." + generateRecoverySecret()

    private fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

    suspend fun uploadPendingBatch(shedId: String, events: List<EventUploadDto>): BatchUploadOutcome {
        when (val refresh = proactiveRefreshIfNeeded(CredentialScope.DEVICE, force = false)) {
            is RefreshOutcome.KeystoreUnavailable -> return BatchUploadOutcome.KeystoreUnavailable
            is RefreshOutcome.AuthRequired -> return BatchUploadOutcome.AuthRequired(refresh.errorCode)
            is RefreshOutcome.TransientFailure -> {
                // Proceed with current still-unexpired token or let caller retry if expired.
            }
            else -> Unit
        }

        val creds = credentialStore.readCredentials().getOrElse {
            settingsStore.setAuthErrorState("KEYSTORE_UNAVAILABLE", storageDegraded = true)
            return BatchUploadOutcome.KeystoreUnavailable
        }
        val token = creds.deviceToken ?: return BatchUploadOutcome.AuthRequired("UNAUTHENTICATED")

        val api = try {
            apiProvider()
        } catch (t: Throwable) {
            return BatchUploadOutcome.RetryableFailure(null, t.message)
        }

        var resp = try {
            api.uploadEventsBatch("Bearer $token", shedId, EventsBatchRequest(events))
        } catch (io: IOException) {
            return BatchUploadOutcome.RetryableFailure(null, io.message)
        } catch (se: SerializationException) {
            return BatchUploadOutcome.RetryableFailure(null, se.message)
        }

        if (resp.code() == 401) {
            val code = parseErrorCode(resp) ?: "UNAUTHENTICATED"
            when (val recovered = proactiveRefreshIfNeeded(CredentialScope.DEVICE, force = true, rejectedAccessToken = token)) {
                is RefreshOutcome.Success -> {
                    resp = try {
                        api.uploadEventsBatch("Bearer ${recovered.token}", shedId, EventsBatchRequest(events))
                    } catch (io: IOException) {
                        return BatchUploadOutcome.RetryableFailure(null, io.message)
                    } catch (se: SerializationException) {
                        return BatchUploadOutcome.RetryableFailure(null, se.message)
                    }
                }
                is RefreshOutcome.KeystoreUnavailable -> return BatchUploadOutcome.KeystoreUnavailable
                is RefreshOutcome.TransientFailure -> {
                    return BatchUploadOutcome.RetryableFailure(recovered.retryAfterSeconds, recovered.errorCode)
                }
                else -> {
                    settingsStore.setAuthErrorState(code, storageDegraded = false)
                    return BatchUploadOutcome.AuthRequired(code)
                }
            }
        }

        if (resp.isSuccessful) {
            val body = resp.body() ?: return BatchUploadOutcome.RetryableFailure(null, "INTERNAL")
            return BatchUploadOutcome.Success(body.results)
        }

        val apiCode = parseErrorCode(resp)
        val errCode = apiCode ?: "INTERNAL"
        if (resp.code() == 410 && errCode == "CURSOR_EXPIRED") {
            return BatchUploadOutcome.CursorExpired
        }
        if (resp.code() == 401) {
            settingsStore.setAuthErrorState(errCode, storageDegraded = false)
            return BatchUploadOutcome.AuthRequired(errCode)
        }
        if (resp.code() == 429) {
            return BatchUploadOutcome.RetryableFailure(parseRetryAfterSeconds(resp) ?: 60L, errCode)
        }
        // Without our error envelope the response did not come from the API (gateway, proxy, wrong URL):
        // never reject queued events on it.
        if (apiCode == null || resp.code() == 409 || resp.code() >= 500) {
            return BatchUploadOutcome.RetryableFailure(parseRetryAfterSeconds(resp), errCode)
        }
        return BatchUploadOutcome.NonRetryableBatchFailure(errCode)
    }

    suspend fun triggerFullResync(shedId: String): Boolean {
        val creds = credentialStore.readCredentials().getOrElse { return false }
        val token = creds.deviceToken ?: return false
        val api = try {
            apiProvider()
        } catch (_: Throwable) {
            return false
        }
        return try {
            val resp = api.syncChanges("Bearer $token", shedId, cursor = null)
            if (resp.isSuccessful) {
                resp.body()?.nextCursor?.let { settingsStore.saveSyncCursor(it) }
                settingsStore.recordLastSyncedAt(nowMs())
                true
            } else {
                false
            }
        } catch (_: IOException) {
            false
        }
    }

    suspend fun sendHeartbeat(shedId: String, request: HeartbeatRequest): HeartbeatOutcome {
        when (val refresh = proactiveRefreshIfNeeded(CredentialScope.DEVICE, force = false)) {
            is RefreshOutcome.KeystoreUnavailable -> return HeartbeatOutcome.KeystoreUnavailable
            is RefreshOutcome.AuthRequired -> return HeartbeatOutcome.AuthRequired(refresh.errorCode)
            else -> Unit
        }
        val creds = credentialStore.readCredentials().getOrElse {
            settingsStore.setAuthErrorState("KEYSTORE_UNAVAILABLE", storageDegraded = true)
            return HeartbeatOutcome.KeystoreUnavailable
        }
        val token = creds.deviceToken ?: return HeartbeatOutcome.AuthRequired("UNAUTHENTICATED")

        val api = try {
            apiProvider()
        } catch (t: Throwable) {
            return HeartbeatOutcome.RetryableFailure(null, t.message)
        }

        var resp = try {
            api.postHeartbeat("Bearer $token", shedId, request)
        } catch (io: IOException) {
            return HeartbeatOutcome.RetryableFailure(null, io.message)
        }
        if (resp.code() == 401) {
            val recovered = proactiveRefreshIfNeeded(CredentialScope.DEVICE, force = true, rejectedAccessToken = token)
            if (recovered is RefreshOutcome.TransientFailure) {
                return HeartbeatOutcome.RetryableFailure(recovered.retryAfterSeconds, recovered.errorCode)
            }
            if (recovered is RefreshOutcome.Success) {
                resp = try {
                    api.postHeartbeat("Bearer ${recovered.token}", shedId, request)
                } catch (io: IOException) {
                    return HeartbeatOutcome.RetryableFailure(null, io.message)
                }
            }
        }

        if (resp.isSuccessful) {
            settingsStore.recordLastHeartbeatAt(nowMs())
            return HeartbeatOutcome.Success
        }
        val code = parseErrorCode(resp) ?: "INTERNAL"
        return when {
            resp.code() == 401 -> {
                settingsStore.setAuthErrorState(code, storageDegraded = false)
                HeartbeatOutcome.AuthRequired(code)
            }
            resp.code() == 429 || resp.code() == 409 || resp.code() >= 500 -> {
                HeartbeatOutcome.RetryableFailure(parseRetryAfterSeconds(resp), code)
            }
            else -> HeartbeatOutcome.Rejected(code)
        }
    }

    /** Not retried on a lost response: the code is single-use (API_SPEC §4.3). */
    suspend fun joinShed(pairingCode: String, name: String, language: String, appVersion: String): JoinOutcome {
        // Checked before the single-use code is spent.
        credentialStore.readCredentials().getOrElse { return JoinOutcome.KeystoreUnavailable }
        val resp = try {
            apiProvider().joinShed(CaretakerJoinRequest(pairingCode, name, language, appVersion))
        } catch (io: IOException) {
            return JoinOutcome.NetworkFailure(io.message ?: "Network error")
        } catch (se: SerializationException) {
            return JoinOutcome.NetworkFailure(se.message ?: "Unreadable response")
        } catch (iae: IllegalArgumentException) {
            return JoinOutcome.NetworkFailure(iae.message ?: "Invalid endpoint")
        }
        if (!resp.isSuccessful) {
            return JoinOutcome.ApiFailure(resp.code(), parseErrorCode(resp) ?: "INTERNAL")
        }
        val body = resp.body() ?: return JoinOutcome.ApiFailure(resp.code(), "INTERNAL")
        val expiresAt = parseIsoMs(body.tokenExpiresAt)
        val refreshExpiresAt = parseIsoMs(body.deviceRefreshExpiresAt)
        if (expiresAt == null || refreshExpiresAt == null) return JoinOutcome.ApiFailure(resp.code(), "INTERNAL")
        refreshMutex.withLock {
            credentialStore.updateCredentials {
                it.copy(
                    caretakerToken = body.deviceToken,
                    caretakerTokenExpiresAtMs = expiresAt,
                    caretakerRefreshToken = body.deviceRefreshToken,
                    caretakerRefreshExpiresAtMs = refreshExpiresAt,
                    pendingCaretakerRefreshToken = null,
                )
            }
        }.getOrElse { return JoinOutcome.KeystoreUnavailable }
        settingsStore.saveCaretakerMembership(
            CaretakerMembership(body.caretakerId, body.shedId, body.shedName, body.rank, body.backupOrder),
        )
        return JoinOutcome.Success(body)
    }

    /** Returns false if the server has not been told yet; it is tried again on the next call. */
    suspend fun syncCaretakerPreferences(preferences: AlertPreferences, notificationsEnabled: Boolean): Boolean {
        val settings = settingsStore.settings.first()
        val caretakerId = settings.caretaker?.caretakerId ?: return false
        val state = "${preferences.channelId}|$notificationsEnabled"
        if (settings.reportedAlertState == state) return true
        val request = CaretakerPreferencesRequest(
            soundMode = if (preferences.customSound) "CUSTOM" else "DEFAULT",
            vibration = preferences.vibration,
            notificationsEnabled = notificationsEnabled,
        )
        when (proactiveRefreshIfNeeded(CredentialScope.CARETAKER)) {
            is RefreshOutcome.KeystoreUnavailable, is RefreshOutcome.AuthRequired -> return false
            else -> Unit
        }
        val token = credentialStore.readCredentials().getOrNull()?.caretakerToken ?: return false
        return try {
            val api = apiProvider()
            var resp = api.updateCaretakerPreferences("Bearer $token", caretakerId, request)
            if (resp.code() == 401) {
                val recovered = proactiveRefreshIfNeeded(
                    CredentialScope.CARETAKER,
                    force = true,
                    rejectedAccessToken = token,
                )
                if (recovered !is RefreshOutcome.Success) return false
                resp = api.updateCaretakerPreferences("Bearer ${recovered.token}", caretakerId, request)
            }
            if (resp.isSuccessful) settingsStore.recordReportedAlertState(state)
            resp.isSuccessful
        } catch (_: IOException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    private var registeredPushToken: String? = null

    /** Tells the server where to push this caretaker's alerts. False if it has not been told. */
    suspend fun registerPushToken(fcmToken: String): Boolean {
        val caretakerId = settingsStore.settings.first().caretaker?.caretakerId ?: return false
        val state = "$caretakerId|$fcmToken"
        if (registeredPushToken == state) return true
        when (proactiveRefreshIfNeeded(CredentialScope.CARETAKER)) {
            is RefreshOutcome.KeystoreUnavailable, is RefreshOutcome.AuthRequired -> return false
            else -> Unit
        }
        val token = credentialStore.readCredentials().getOrNull()?.caretakerToken ?: return false
        val request = RegisterTokenRequest(fcmToken)
        return try {
            val api = apiProvider()
            var resp = api.registerPushToken("Bearer $token", request)
            if (resp.code() == 401) {
                val recovered = proactiveRefreshIfNeeded(
                    CredentialScope.CARETAKER,
                    force = true,
                    rejectedAccessToken = token,
                )
                if (recovered !is RefreshOutcome.Success) return false
                resp = api.registerPushToken("Bearer ${recovered.token}", request)
            }
            if (resp.isSuccessful) registeredPushToken = state
            resp.isSuccessful
        } catch (_: IOException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    /** Tells the server this caretaker has seen the alert, which stops the escalation. */
    suspend fun acknowledge(incidentId: String): AckOutcome {
        when (proactiveRefreshIfNeeded(CredentialScope.CARETAKER)) {
            is RefreshOutcome.AuthRequired -> return AckOutcome.REFUSED
            is RefreshOutcome.KeystoreUnavailable -> return AckOutcome.RETRY
            else -> Unit
        }
        val token = credentialStore.readCredentials().getOrNull()?.caretakerToken ?: return AckOutcome.REFUSED
        return try {
            val api = apiProvider()
            var resp = api.acknowledge("Bearer $token", incidentId)
            if (resp.code() == 401) {
                val recovered = proactiveRefreshIfNeeded(
                    CredentialScope.CARETAKER,
                    force = true,
                    rejectedAccessToken = token,
                )
                if (recovered !is RefreshOutcome.Success) return AckOutcome.RETRY
                resp = api.acknowledge("Bearer ${recovered.token}", incidentId)
            }
            when {
                resp.isSuccessful -> AckOutcome.DONE
                resp.code() >= 500 || resp.code() == 429 -> AckOutcome.RETRY
                else -> AckOutcome.REFUSED
            }
        } catch (_: IOException) {
            AckOutcome.RETRY
        } catch (_: IllegalArgumentException) {
            AckOutcome.REFUSED
        }
    }

    /** Asks the server to push a test alert to this caretaker. True means the server accepted the request. */
    suspend fun requestTestAlert(): Boolean {
        val membership = settingsStore.settings.first().caretaker ?: return false
        when (proactiveRefreshIfNeeded(CredentialScope.CARETAKER)) {
            is RefreshOutcome.KeystoreUnavailable, is RefreshOutcome.AuthRequired -> return false
            else -> Unit
        }
        val token = credentialStore.readCredentials().getOrNull()?.caretakerToken ?: return false
        return try {
            apiProvider()
                .sendTestAlert("Bearer $token", membership.shedId, TestAlertRequest(membership.caretakerId))
                .isSuccessful
        } catch (_: IOException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    /** Pairing code creation strictly uses [CredentialScope.OWNER] (`ownerToken`), never `deviceToken`. */
    suspend fun createPairingCode(
        shedId: String,
        rank: String,
        backupOrder: Int? = null,
    ): PairingCodeOutcome {
        when (val refresh = proactiveRefreshIfNeeded(CredentialScope.OWNER, force = false)) {
            is RefreshOutcome.KeystoreUnavailable -> return PairingCodeOutcome.KeystoreUnavailable
            is RefreshOutcome.AuthRequired -> return PairingCodeOutcome.AuthRequired
            else -> Unit
        }

        val creds = credentialStore.readCredentials().getOrElse {
            settingsStore.setAuthErrorState("KEYSTORE_UNAVAILABLE", storageDegraded = true)
            return PairingCodeOutcome.KeystoreUnavailable
        }
        val ownerToken = creds.ownerToken ?: return PairingCodeOutcome.AuthRequired

        val api = try {
            apiProvider()
        } catch (t: Throwable) {
            return PairingCodeOutcome.NetworkFailure(t.message ?: "Invalid endpoint")
        }

        var resp = try {
            api.createPairingCode(
                authorization = "Bearer $ownerToken",
                shedId = shedId,
                request = CreatePairingCodeRequest(rank = rank, backupOrder = backupOrder),
            )
        } catch (io: IOException) {
            return PairingCodeOutcome.NetworkFailure(io.message ?: "Network error")
        }

        if (resp.code() == 401) {
            val recovered = proactiveRefreshIfNeeded(CredentialScope.OWNER, force = true, rejectedAccessToken = ownerToken)
            if (recovered is RefreshOutcome.TransientFailure) {
                return PairingCodeOutcome.NetworkFailure(recovered.errorCode ?: "Network error")
            }
            if (recovered is RefreshOutcome.Success) {
                resp = try {
                    api.createPairingCode(
                        authorization = "Bearer ${recovered.token}",
                        shedId = shedId,
                        request = CreatePairingCodeRequest(rank = rank, backupOrder = backupOrder),
                    )
                } catch (io: IOException) {
                    return PairingCodeOutcome.NetworkFailure(io.message ?: "Network error")
                }
            }
        }

        if (resp.isSuccessful) {
            val body = resp.body() ?: return PairingCodeOutcome.ApiFailure(resp.code(), "INTERNAL")
            return PairingCodeOutcome.Success(body)
        }
        val code = parseErrorCode(resp) ?: "INTERNAL"
        if (resp.code() == 401) {
            return PairingCodeOutcome.AuthRequired
        }
        return PairingCodeOutcome.ApiFailure(resp.code(), code)
    }

    private fun generateRecoverySecret(): String {
        val bytes = ByteArray(32)
        random.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun parseErrorCode(resp: Response<*>): String? {
        val raw = try {
            resp.errorBody()?.string()
        } catch (_: Throwable) {
            null
        } ?: return null
        return try {
            json.decodeFromString<ApiErrorEnvelope>(raw).error?.code
        } catch (_: Throwable) {
            null
        }
    }

    private fun parseRetryAfterSeconds(resp: Response<*>): Long? {
        val header = resp.headers()["Retry-After"]?.trim() ?: return null
        header.toLongOrNull()?.let { return it.coerceAtLeast(1L) }
        return try {
            val targetMs = ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME)
                .toInstant()
                .toEpochMilli()
            ((targetMs - nowMs()) / 1000L).coerceAtLeast(1L)
        } catch (_: Throwable) {
            null
        }
    }

    private fun parseIsoMs(iso: String?): Long? {
        if (iso.isNullOrBlank()) return null
        return try {
            Instant.parse(iso).toEpochMilli()
        } catch (_: Throwable) {
            null
        }
    }

    companion object {
        const val DEVICE_REFRESH_LEAD_MS = 7L * 24 * 60 * 60 * 1000
        const val OWNER_REFRESH_LEAD_MS = 2L * 24 * 60 * 60 * 1000
    }
}
