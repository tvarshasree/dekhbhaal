package com.dekhbhaal.app.data.remote

import com.dekhbhaal.app.core.CredentialScope
import com.dekhbhaal.app.core.SecureCredentialStore
import com.dekhbhaal.app.core.StoredCredentials
import com.dekhbhaal.app.data.prefs.SettingsStore
import kotlinx.coroutines.flow.first
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import retrofit2.Response
import java.io.IOException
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

    suspend fun proactiveRefreshIfNeeded(
        scope: CredentialScope,
        force: Boolean = false,
    ): RefreshOutcome {
        val creds = credentialStore.readCredentials().getOrElse {
            settingsStore.setAuthErrorState("KEYSTORE_UNAVAILABLE", storageDegraded = true)
            return RefreshOutcome.KeystoreUnavailable
        }

        val token = creds.tokenFor(scope)
        val expiresAt = creds.expiresAtFor(scope)
        if (token.isNullOrBlank() || expiresAt == null) {
            return RefreshOutcome.AuthRequired("UNAUTHENTICATED")
        }

        val leadMs = when (scope) {
            CredentialScope.DEVICE -> DEVICE_REFRESH_LEAD_MS
            CredentialScope.OWNER -> OWNER_REFRESH_LEAD_MS
        }
        val remainingMs = expiresAt - nowMs()
        if (remainingMs <= 0L) {
            settingsStore.setAuthErrorState("TOKEN_EXPIRED", storageDegraded = false)
            return RefreshOutcome.AuthRequired("TOKEN_EXPIRED")
        }
        if (!force && remainingMs > leadMs) {
            return RefreshOutcome.NotNeeded
        }

        val refreshOpId = creds.pendingRefreshOpIdFor(scope) ?: UUID.randomUUID().toString().also { opId ->
            credentialStore.savePendingRefreshOpId(scope, opId).getOrElse {
                settingsStore.setAuthErrorState("KEYSTORE_UNAVAILABLE", storageDegraded = true)
                return RefreshOutcome.KeystoreUnavailable
            }
        }

        val api = try {
            apiProvider()
        } catch (t: Throwable) {
            return RefreshOutcome.TransientFailure(null, t.message)
        }

        val resp = try {
            api.refreshToken("Bearer $token", RefreshDeviceRequest(refreshOpId))
        } catch (io: IOException) {
            // Keep pendingRefreshOpId for idempotent retry after lost response.
            return RefreshOutcome.TransientFailure(null, io.message)
        } catch (se: SerializationException) {
            return RefreshOutcome.TransientFailure(null, se.message)
        }

        if (resp.isSuccessful) {
            val body = resp.body() ?: return RefreshOutcome.TransientFailure(null, "INTERNAL")
            val newToken = when (scope) {
                CredentialScope.DEVICE -> body.deviceToken
                CredentialScope.OWNER -> body.ownerToken
            } ?: return RefreshOutcome.TransientFailure(null, "INTERNAL")
            val newExpIso = when (scope) {
                CredentialScope.DEVICE -> body.tokenExpiresAt
                CredentialScope.OWNER -> body.ownerTokenExpiresAt
            }
            val newExpMs = parseIsoMs(newExpIso) ?: (nowMs() + when (scope) {
                CredentialScope.DEVICE -> 30L * 24 * 60 * 60 * 1000
                CredentialScope.OWNER -> 7L * 24 * 60 * 60 * 1000
            })

            credentialStore.updateCredentials { current ->
                when (scope) {
                    CredentialScope.DEVICE -> current.copy(
                        deviceToken = newToken,
                        deviceTokenExpiresAtMs = newExpMs,
                        pendingDeviceRefreshOpId = null,
                    )
                    CredentialScope.OWNER -> current.copy(
                        ownerToken = newToken,
                        ownerTokenExpiresAtMs = newExpMs,
                        pendingOwnerRefreshOpId = null,
                    )
                }
            }.getOrElse {
                settingsStore.setAuthErrorState("KEYSTORE_UNAVAILABLE", storageDegraded = true)
                return RefreshOutcome.KeystoreUnavailable
            }
            settingsStore.setAuthErrorState(null, storageDegraded = false)
            return RefreshOutcome.Success(newToken, newExpMs)
        }

        val code = parseErrorCode(resp) ?: "INTERNAL"
        if (resp.code() == 401) {
            credentialStore.clearPendingRefreshOpId(scope)
            if (scope == CredentialScope.DEVICE || code == "TOKEN_REVOKED") {
                settingsStore.setAuthErrorState(code, storageDegraded = false)
            }
            return RefreshOutcome.AuthRequired(code)
        }
        return RefreshOutcome.TransientFailure(parseRetryAfterSeconds(resp), code)
    }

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
            if (code == "TOKEN_ROTATED") {
                when (val recovered = proactiveRefreshIfNeeded(CredentialScope.DEVICE, force = true)) {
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
            } else {
                settingsStore.setAuthErrorState(code, storageDegraded = false)
                return BatchUploadOutcome.AuthRequired(code)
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

        val resp = try {
            api.postHeartbeat("Bearer $token", shedId, request)
        } catch (io: IOException) {
            return HeartbeatOutcome.RetryableFailure(null, io.message)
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

        if (resp.code() == 401 && parseErrorCode(resp) == "TOKEN_ROTATED") {
            val recovered = proactiveRefreshIfNeeded(CredentialScope.OWNER, force = true)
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
