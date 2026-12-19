package com.dekhbhaal.app.data.remote

import com.dekhbhaal.app.caretaker.AlertPreferences
import com.dekhbhaal.app.core.KeystoreCipher
import com.dekhbhaal.app.core.KeystoreCredentialStore
import com.dekhbhaal.app.core.StoredCredentials
import com.dekhbhaal.app.data.prefs.InMemoryPreferencesDataStore
import com.dekhbhaal.app.data.prefs.SettingsStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

private class PlainCipher : KeystoreCipher {
    override fun encrypt(plaintext: ByteArray): ByteArray = plaintext
    override fun decrypt(ciphertext: ByteArray): ByteArray = ciphertext
}

class CaretakerGatewayTest {

    private val server = MockWebServer()
    private val settings = SettingsStore(InMemoryPreferencesDataStore())
    private val credentials = KeystoreCredentialStore(InMemoryPreferencesDataStore(), PlainCipher())
    private val gateway = ShedApiGateway(
        settingsStore = settings,
        credentialStore = credentials,
        apiProvider = {
            DekhBhaalApiFactory.create(server.url("/v1/").toString(), allowInsecureLoopbackForTest = true)
        },
        nowMs = { 1_700_000_000_000L },
    )

    @Before
    fun setUp() = server.start()

    @After
    fun tearDown() = server.shutdown()

    private val joinBody = """{"caretakerId":"u-c","deviceId":"d-c","deviceToken":"ct-token",
        "tokenExpiresAt":"2030-01-01T00:00:00Z","deviceRefreshToken":"d-c.secret",
        "deviceRefreshExpiresAt":"2030-03-01T00:00:00Z","shedId":"s-1","shedName":"Shed 1",
        "rank":"BACKUP","backupOrder":2}"""

    private suspend fun join(): JoinOutcome {
        server.enqueue(MockResponse().setResponseCode(201).setBody(joinBody))
        return gateway.joinShed("123456", "Suresh", "hi", "0.1.0")
    }

    @Test
    fun joiningKeepsTheShedCredentialOfTheSamePhone() = runTest {
        credentials.updateCredentials { StoredCredentials(deviceToken = "shed-token") }

        assertTrue(join() is JoinOutcome.Success)

        val stored = credentials.readCredentials().getOrThrow()
        assertEquals("shed-token", stored.deviceToken)
        assertEquals("ct-token", stored.caretakerToken)
        val membership = settings.settings.first().caretaker!!
        assertEquals("Shed 1", membership.shedName)
        assertEquals(2, membership.backupOrder)
    }

    @Test
    fun aRefusedCodeStoresNothing() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(410)
                .setBody("""{"error":{"code":"PAIRING_CODE_EXPIRED","message":"x","retryable":false}}"""),
        )

        val outcome = gateway.joinShed("123456", "Suresh", "en", "0.1.0")

        assertEquals("PAIRING_CODE_EXPIRED", (outcome as JoinOutcome.ApiFailure).errorCode)
        assertNull(credentials.readCredentials().getOrThrow().caretakerToken)
        assertNull(settings.settings.first().caretaker)
    }

    @Test
    fun preferencesAreSentOnlyWhenChangedAndRetriedAfterAFailure() = runTest {
        join()
        server.takeRequest()
        val preferences = AlertPreferences(customSound = true, vibration = false)

        server.enqueue(MockResponse().setResponseCode(500))
        assertTrue(!gateway.syncCaretakerPreferences(preferences, true))
        server.takeRequest()

        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        assertTrue(gateway.syncCaretakerPreferences(preferences, true))
        val sent = server.takeRequest()
        assertEquals("PATCH", sent.method)
        assertEquals("/v1/caretakers/u-c/preferences", sent.path)
        assertEquals("Bearer ct-token", sent.getHeader("Authorization"))
        assertTrue(sent.body.readUtf8().contains("\"soundMode\":\"CUSTOM\""))

        val count = server.requestCount
        assertTrue(gateway.syncCaretakerPreferences(preferences, true))
        assertEquals(count, server.requestCount)
    }

    @Test
    fun thePushTokenIsSentOnceJoinedAndRetriedAfterAFailure() = runTest {
        assertTrue(!gateway.registerPushToken("fcm-1"))
        assertEquals(0, server.requestCount)
        join()
        server.takeRequest()

        server.enqueue(MockResponse().setResponseCode(500))
        assertTrue(!gateway.registerPushToken("fcm-1"))
        server.takeRequest()

        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"registered":true}"""))
        assertTrue(gateway.registerPushToken("fcm-1"))
        val sent = server.takeRequest()
        assertEquals("/v1/devices/register-token", sent.path)
        assertEquals("Bearer ct-token", sent.getHeader("Authorization"))
        assertTrue(sent.body.readUtf8().contains("\"fcmToken\":\"fcm-1\""))

        val count = server.requestCount
        assertTrue(gateway.registerPushToken("fcm-1"))
        assertEquals(count, server.requestCount)
    }

    @Test
    fun eachSoundAndVibrationChoiceHasItsOwnChannel() {
        val ids = listOf(true, false).flatMap { sound ->
            listOf(true, false).map { AlertPreferences(sound, it).channelId }
        }
        assertEquals(4, ids.toSet().size)
        assertNotEquals(AlertPreferences().channelId, "shed_monitoring_status")
    }
}
