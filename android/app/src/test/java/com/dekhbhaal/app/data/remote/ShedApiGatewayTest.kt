package com.dekhbhaal.app.data.remote

import com.dekhbhaal.app.core.CredentialScope
import com.dekhbhaal.app.core.KeystoreCredentialStore
import com.dekhbhaal.app.core.KeystoreCipher
import com.dekhbhaal.app.core.StoredCredentials
import com.dekhbhaal.app.data.prefs.InMemoryPreferencesDataStore
import com.dekhbhaal.app.data.prefs.SettingsStore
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
                  "ownerCredentialId":"o-1","ownerToken":"own-tok-1","ownerTokenExpiresAt":"2030-01-01T00:00:00Z"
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
        assertEquals("o-1", settingsStore.settings.first().ownerCredentialId)
    }

    @Test
    fun lostRefreshResponseRetriesSameRefreshOpIdAndKeepsOwnerAndDeviceTokensIndependent() = runTest {
        val nowMs = 1_700_000_000_000L
        val settingsStore = SettingsStore(InMemoryPreferencesDataStore())
        val credStore = KeystoreCredentialStore(InMemoryPreferencesDataStore(), PassThroughTestCipher())
        // Put OWNER token within < 2d lead time so proactive refresh fires; keep DEVICE token healthy (+20d).
        credStore.saveCredentials(
            StoredCredentials(
                deviceToken = "dev-tok-orig",
                deviceTokenExpiresAtMs = nowMs + 20L * 24 * 60 * 60 * 1000,
                ownerToken = "own-tok-0",
                ownerTokenExpiresAtMs = nowMs + 60L * 60 * 1000,
            ),
        ).getOrThrow()

        val gw = gateway(settingsStore, credStore, nowMs)

        // First owner refresh response is lost; retry uses same refreshOpId and previous ownerToken!
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"ownerToken":"own-tok-rotated","ownerTokenExpiresAt":"2030-01-01T00:00:00Z"}""",
            ),
        )
        server.enqueue(
            MockResponse().setResponseCode(201).setBody(
                """{"code":"482913","expiresAt":"2030-01-01T00:15:00Z","rank":"PRIMARY"}""",
            ),
        )

        val fail1 = gw.proactiveRefreshIfNeeded(CredentialScope.OWNER)
        assertTrue(fail1 is RefreshOutcome.TransientFailure)
        val pendingOpId = credStore.readCredentials().getOrThrow().pendingOwnerRefreshOpId
        assertNotNull(pendingOpId)

        val pairing = gw.createPairingCode("s-1", "PRIMARY")
        assertTrue(pairing is PairingCodeOutcome.Success)

        val refreshReq1 = server.takeRequest()
        val refreshReq2 = server.takeRequest()
        val pairingReq = server.takeRequest()

        assertEquals("Bearer own-tok-0", refreshReq1.getHeader("Authorization"))
        assertEquals("Bearer own-tok-0", refreshReq2.getHeader("Authorization"))
        assertEquals(refreshReq1.body.readUtf8(), refreshReq2.body.readUtf8())
        // Pairing request uses refreshed ownerToken, never deviceToken!
        assertEquals("Bearer own-tok-rotated", pairingReq.getHeader("Authorization"))

        val updatedCreds = credStore.readCredentials().getOrThrow()
        assertEquals("dev-tok-orig", updatedCreds.deviceToken)
        assertEquals("own-tok-rotated", updatedCreds.ownerToken)
        assertNull(updatedCreds.pendingOwnerRefreshOpId)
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
