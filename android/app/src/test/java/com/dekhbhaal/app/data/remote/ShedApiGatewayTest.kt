package com.dekhbhaal.app.data.remote

import com.dekhbhaal.app.core.CredentialScope
import com.dekhbhaal.app.core.KeystoreCredentialStore
import com.dekhbhaal.app.core.KeystoreCipher
import com.dekhbhaal.app.core.StoredCredentials
import com.dekhbhaal.app.data.prefs.InMemoryPreferencesDataStore
import com.dekhbhaal.app.data.prefs.SettingsStore
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

private class PassThroughTestCipher : KeystoreCipher {
    override fun encrypt(plaintext: ByteArray): ByteArray = plaintext
    override fun decrypt(ciphertext: ByteArray): ByteArray = ciphertext
}

class ShedApiGatewayTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun gateway(
        settingsStore: SettingsStore,
        credStore: KeystoreCredentialStore,
        nowMs: Long = 1_700_000_000_000L,
    ): ShedApiGateway = ShedApiGateway(
        settingsStore = settingsStore,
        credentialStore = credStore,
        apiProvider = {
            DekhBhaalApiFactory.create(
                baseUrl = server.url("/v1/").toString(),
                allowInsecureLoopbackForTest = true,
            )
        },
        nowMs = { nowMs },
    )

    @Test(expected = IllegalArgumentException::class)
    fun rejectsCleartextHttpForNonTestEndpoints() {
        ApiEndpointPolicy.normalizeHttps("http://api.dekhbhaal.example/v1/")
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsCleartextHttpEvenWithLoopbackFlagForNonLocalHosts() {
        DekhBhaalApiFactory.create("http://staging.dekhbhaal.example/v1/", allowInsecureLoopbackForTest = true)
    }

    @Test
    fun setupPersistsPendingRecoveryBeforeCallAndRetriesSameKeyOnCrashUntilBothTokensSaved() = runTest {
        val settingsStore = SettingsStore(InMemoryPreferencesDataStore())
        val credStore = KeystoreCredentialStore(InMemoryPreferencesDataStore(), PassThroughTestCipher())
        val gw = gateway(settingsStore, credStore)

        // Attempt 1 loses network response after sending setup.
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        val first = gw.completeSetupOrRecover("Farm 1", "Shed 1", "Ramesh", "en", "0.1.0")
        assertTrue(first is SetupOutcome.NetworkFailure)

        val storedAfterCrash = credStore.readCredentials().getOrThrow()
        assertNotNull(storedAfterCrash.pendingSetupIdempotencyKey)
        assertNotNull(storedAfterCrash.pendingSetupRecoverySecret)

        // Attempt 2 recovers using identical Idempotency-Key & recoverySecret and gets both deviceToken + ownerToken.
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{
                  "farmId":"f-1","shedId":"s-1","userId":"u-1",
                  "deviceId":"d-1","deviceToken":"dev-tok-1","tokenExpiresAt":"2030-01-01T00:00:00Z",
                  "ownerCredentialId":"o-1","ownerToken":"own-tok-1","ownerTokenExpiresAt":"2030-01-01T00:00:00Z",
                  "deviceRefreshToken":"d-1.devsecret","deviceRefreshExpiresAt":"2030-02-01T00:00:00Z",
                  "ownerRefreshToken":"o-1.ownsecret","ownerRefreshExpiresAt":"2030-02-01T00:00:00Z"
                }""",
            ),
        )
        val second = gw.completeSetupOrRecover("Farm 1", "Shed 1", "Ramesh", "en", "0.1.0")
        assertTrue(second is SetupOutcome.Success)

        val req1 = server.takeRequest()
        val req2 = server.takeRequest()
        assertEquals(req1.getHeader("Idempotency-Key"), req2.getHeader("Idempotency-Key"))

        val afterSuccess = credStore.readCredentials().getOrThrow()
        assertEquals("dev-tok-1", afterSuccess.deviceToken)
        assertEquals("own-tok-1", afterSuccess.ownerToken)
        assertNull(afterSuccess.pendingSetupRecoverySecret)
        assertEquals("d-1.devsecret", afterSuccess.deviceRefreshToken)
        assertEquals("o-1.ownsecret", afterSuccess.ownerRefreshToken)
        assertEquals("o-1", settingsStore.settings.first().ownerCredentialId)
    }

    private val now = 1_700_000_000_000L
    private val day = 24L * 60 * 60 * 1000

    private fun expiredDeviceCredentials() = StoredCredentials(
        deviceToken = "dev-tok-0",
        deviceTokenExpiresAtMs = now - day,
        deviceRefreshToken = "d-1.refresh0",
        deviceRefreshExpiresAtMs = now + 60 * day,
        ownerToken = "own-tok-0",
        ownerTokenExpiresAtMs = now + 5 * day,
        ownerRefreshToken = "o-1.ownrefresh0",
        ownerRefreshExpiresAtMs = now + 20 * day,
    )

    private fun refreshed(token: String) = MockResponse().setResponseCode(200).setBody(
        """{"deviceToken":"$token","tokenExpiresAt":"2030-01-01T00:00:00Z","deviceRefreshExpiresAt":"2030-02-01T00:00:00Z"}""",
    )

    private fun denied(code: String) =
        MockResponse().setResponseCode(401).setBody("""{"error":{"code":"$code"}}""")

    private fun sha256(value: String) = java.security.MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

    private suspend fun store(credentials: StoredCredentials) =
        KeystoreCredentialStore(InMemoryPreferencesDataStore(), PassThroughTestCipher())
            .also { it.saveCredentials(credentials).getOrThrow() }

    @Test
    fun refreshOnAPhoneThatWasNeverSetUpRaisesNoWarning() = runTest {
        val settingsStore = SettingsStore(InMemoryPreferencesDataStore())
        val gw = gateway(settingsStore, store(StoredCredentials()), now)

        for (scope in CredentialScope.entries) {
            assertEquals(RefreshOutcome.AuthRequired("UNAUTHENTICATED"), gw.proactiveRefreshIfNeeded(scope))
        }

        assertNull(settingsStore.settings.first().reauthReason)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun expiredAccessTokenIsRenewedWithTheRefreshCredentialOnly() = runTest {
        val credStore = store(expiredDeviceCredentials())
        val gw = gateway(SettingsStore(InMemoryPreferencesDataStore()), credStore, now)
        server.enqueue(refreshed("dev-tok-1"))

        assertTrue(gw.proactiveRefreshIfNeeded(CredentialScope.DEVICE) is RefreshOutcome.Success)

        val request = server.takeRequest()
        assertNull(request.getHeader("Authorization"))
        val body = request.body.readUtf8()
        assertTrue(body.contains("d-1.refresh0"))
        val after = credStore.readCredentials().getOrThrow()
        assertTrue(body.contains(sha256(after.deviceRefreshToken!!.substringAfter('.'))))
        assertEquals("dev-tok-1", after.deviceToken)
        assertNull(after.pendingDeviceRefreshToken)
        assertEquals("own-tok-0", after.ownerToken)
        assertEquals("o-1.ownrefresh0", after.ownerRefreshToken)
    }

    @Test
    fun unsentRefreshKeepsTheSameNextCredentialForTheRetry() = runTest {
        val credStore = store(expiredDeviceCredentials())
        val gw = gateway(SettingsStore(InMemoryPreferencesDataStore()), credStore, now)
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(refreshed("dev-tok-1"))

        assertTrue(gw.proactiveRefreshIfNeeded(CredentialScope.DEVICE) is RefreshOutcome.TransientFailure)
        val pending = credStore.readCredentials().getOrThrow().pendingDeviceRefreshToken
        assertNotNull(pending)
        assertTrue(gw.proactiveRefreshIfNeeded(CredentialScope.DEVICE) is RefreshOutcome.Success)

        assertEquals(server.takeRequest().body.readUtf8(), server.takeRequest().body.readUtf8())
        assertEquals(pending, credStore.readCredentials().getOrThrow().deviceRefreshToken)
    }

    @Test
    fun lostResponseAfterServerRotatedRecoversWithThePendingCredential() = runTest {
        val credStore = store(expiredDeviceCredentials())
        val gw = gateway(SettingsStore(InMemoryPreferencesDataStore()), credStore, now)
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(denied("REFRESH_TOKEN_INVALID"))
        server.enqueue(refreshed("dev-tok-2"))

        gw.proactiveRefreshIfNeeded(CredentialScope.DEVICE)
        val pending = credStore.readCredentials().getOrThrow().pendingDeviceRefreshToken!!
        assertTrue(gw.proactiveRefreshIfNeeded(CredentialScope.DEVICE) is RefreshOutcome.Success)

        server.takeRequest()
        server.takeRequest()
        assertTrue(server.takeRequest().body.readUtf8().contains(pending))
        assertEquals("dev-tok-2", credStore.readCredentials().getOrThrow().deviceToken)
    }

    @Test
    fun concurrentRefreshSpendsTheCredentialOnce() = runTest {
        val credStore = store(expiredDeviceCredentials())
        val gw = gateway(SettingsStore(InMemoryPreferencesDataStore()), credStore, now)
        server.enqueue(refreshed("dev-tok-1"))

        coroutineScope {
            listOf(
                async { gw.proactiveRefreshIfNeeded(CredentialScope.DEVICE) },
                async { gw.proactiveRefreshIfNeeded(CredentialScope.DEVICE) },
            ).awaitAll()
        }

        assertEquals(1, server.requestCount)
    }

    @Test
    fun deadRefreshCredentialPausesUploadAndOwnerSuccessDoesNotHideIt() = runTest {
        val settingsStore = SettingsStore(InMemoryPreferencesDataStore())
        val gw = gateway(settingsStore, store(expiredDeviceCredentials()), now)
        server.enqueue(denied("TOKEN_REVOKED"))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"ownerToken":"own-1","ownerTokenExpiresAt":"2030-01-01T00:00:00Z","ownerRefreshExpiresAt":"2030-02-01T00:00:00Z"}""",
            ),
        )

        assertEquals(BatchUploadOutcome.AuthRequired("TOKEN_REVOKED"), gw.uploadPendingBatch("s-1", emptyList()))
        assertTrue(gw.proactiveRefreshIfNeeded(CredentialScope.OWNER, force = true) is RefreshOutcome.Success)

        assertEquals("TOKEN_REVOKED", settingsStore.settings.first().reauthReason)
    }

    @Test
    fun parsesRetryAfterHeaderOn429RateLimitedResponse() = runTest {
        val nowMs = 1_700_000_000_000L
        val settingsStore = SettingsStore(InMemoryPreferencesDataStore())
        val credStore = KeystoreCredentialStore(InMemoryPreferencesDataStore(), PassThroughTestCipher())
        credStore.saveCredentials(
            StoredCredentials(
                deviceToken = "dev-tok-1",
                deviceTokenExpiresAtMs = nowMs + 25L * 24 * 60 * 60 * 1000,
            ),
        ).getOrThrow()
        val gw = gateway(settingsStore, credStore, nowMs)

        server.enqueue(
            MockResponse()
                .setResponseCode(429)
                .addHeader("Retry-After", "73")
                .setBody("""{"error":{"code":"RATE_LIMITED","retryable":true}}"""),
        )
        val outcome = gw.uploadPendingBatch(
            "s-1",
            listOf(
                EventUploadDto(
                    eventId = "e-1",
                    incidentId = "i-1",
                    type = "POSSIBLE_POWER_INTERRUPTION",
                    occurredAt = "2026-12-18T10:00:00Z",
                ),
            ),
        )
        assertEquals(BatchUploadOutcome.RetryableFailure(retryAfterSeconds = 73L, errorCode = "RATE_LIMITED"), outcome)
    }

    @Test
    fun uploadRejectionWithoutApiErrorEnvelopeKeepsEventsRetryable() = runTest {
        val nowMs = 1_700_000_000_000L
        val credStore = KeystoreCredentialStore(InMemoryPreferencesDataStore(), PassThroughTestCipher())
        credStore.saveCredentials(
            StoredCredentials(deviceToken = "dev-tok-1", deviceTokenExpiresAtMs = nowMs + 25L * 24 * 60 * 60 * 1000),
        ).getOrThrow()
        val gw = gateway(SettingsStore(InMemoryPreferencesDataStore()), credStore, nowMs)

        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"message":"Forbidden"}"""))
        val outcome = gw.uploadPendingBatch("s-1", emptyList())

        assertEquals(BatchUploadOutcome.RetryableFailure(retryAfterSeconds = null, errorCode = "INTERNAL"), outcome)
    }

    @Test
    fun setupOnARegisteredShedNeverCreatesASecondOne() = runTest {
        val settingsStore = SettingsStore(InMemoryPreferencesDataStore())
        settingsStore.saveShedRegistration("f-1", "Farm", "s-1", "Shed", "Owner", "u-1", "d-1", "o-1")
        val gw = gateway(settingsStore, KeystoreCredentialStore(InMemoryPreferencesDataStore(), PassThroughTestCipher()))

        val outcome = gw.completeSetupOrRecover("Farm", "Shed", "Owner", "en", "1.0")

        assertEquals(SetupOutcome.ApiFailure(409, "SETUP_ALREADY_COMPLETED"), outcome)
        assertEquals(0, server.requestCount)
    }
}
