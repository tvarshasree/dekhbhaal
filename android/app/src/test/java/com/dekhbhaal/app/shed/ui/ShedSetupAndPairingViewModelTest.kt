package com.dekhbhaal.app.shed.ui

import com.dekhbhaal.app.R
import com.dekhbhaal.app.core.AppLanguage
import com.dekhbhaal.app.core.KeystoreCipher
import com.dekhbhaal.app.core.KeystoreCredentialStore
import com.dekhbhaal.app.core.PhoneRole
import com.dekhbhaal.app.core.StoredCredentials
import com.dekhbhaal.app.data.prefs.InMemoryPreferencesDataStore
import com.dekhbhaal.app.data.prefs.SettingsStore
import com.dekhbhaal.app.data.remote.DekhBhaalApiFactory
import com.dekhbhaal.app.data.remote.ShedApiGateway
import com.dekhbhaal.app.shed.sync.ShedWorkScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

private class PlainVmCipher : KeystoreCipher {
    override fun encrypt(plaintext: ByteArray): ByteArray = plaintext
    override fun decrypt(ciphertext: ByteArray): ByteArray = ciphertext
}

private class RecordingScheduler : ShedWorkScheduler {
    var outboxCount = 0
    var periodicCount = 0
    var heartbeatCount = 0
    override fun enqueueOutboxSync() { outboxCount++ }
    override fun scheduleDelayedOutboxRetry(delaySeconds: Long) {}
    override fun enqueueOpportunisticHeartbeat() { heartbeatCount++ }
    override fun ensurePeriodicWork() { periodicCount++ }
    override fun cancelAllShedWork() {}
}

@OptIn(ExperimentalCoroutinesApi::class)
class ShedSetupAndPairingViewModelTest {

    private val mainDispatcher = UnconfinedTestDispatcher()
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
        Dispatchers.resetMain()
    }

    @Test
    fun setupViewModelValidatesFieldsRejectsCleartextAndSchedulesWorkOnSuccess() = runBlocking {
        val settingsStore = SettingsStore(InMemoryPreferencesDataStore())
        settingsStore.setLanguage(AppLanguage.ENGLISH)
        settingsStore.setRole(PhoneRole.SHED)
        val credStore = KeystoreCredentialStore(InMemoryPreferencesDataStore(), PlainVmCipher())
        credStore.savePendingSetupRecovery("pending-key", "pending-secret-123456789").getOrThrow()

        val gateway = ShedApiGateway(
            settingsStore = settingsStore,
            credentialStore = credStore,
            apiProvider = { DekhBhaalApiFactory.create(server.url("/v1/").toString(), allowInsecureLoopbackForTest = true) },
        )
        val scheduler = RecordingScheduler()
        val vm = ShedSetupViewModel(settingsStore, credStore, gateway, scheduler)
        withTimeout(2_000) { vm.uiState.first { it.hasPendingRecovery } }

        // Blank fields show validation error without network call.
        var succeeded = false
        vm.submit { succeeded = true }
        assertEquals(R.string.error_validation_failed, vm.uiState.value.errorMessageRes)
        assertFalse(succeeded)

        // Valid inputs + cleartext debug URL fail validation cleanly.
        vm.onFarmNameChanged("Sunrise")
        vm.onShedNameChanged("Shed 1")
        vm.onOwnerNameChanged("Ramesh")
        vm.onDebugUrlChanged("http://insecure.example/v1/")
        vm.submit { succeeded = true }
        assertEquals(R.string.error_validation_failed, vm.uiState.value.errorMessageRes)

        // Clear debug URL -> submit succeeds and schedules periodic/outbox/heartbeat work.
        vm.onDebugUrlChanged("")
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{
                  "farmId":"f-1","shedId":"s-1","userId":"u-1",
                  "deviceId":"d-1","deviceToken":"dev-tok","tokenExpiresAt":"2030-01-01T00:00:00Z",
                  "ownerCredentialId":"o-1","ownerToken":"own-tok","ownerTokenExpiresAt":"2030-01-01T00:00:00Z",
                  "deviceRefreshToken":"d-1.devsecret","deviceRefreshExpiresAt":"2030-02-01T00:00:00Z",
                  "ownerRefreshToken":"o-1.ownsecret","ownerRefreshExpiresAt":"2030-02-01T00:00:00Z"
                }""",
            ),
        )
        vm.submit { succeeded = true }
        withTimeout(5_000) { vm.uiState.first { !it.isSubmitting && !it.hasPendingRecovery } }

        assertTrue(succeeded)
        assertFalse(vm.uiState.value.hasPendingRecovery)
        assertNull(vm.uiState.value.errorMessageRes)
        assertEquals(1, scheduler.periodicCount)
        assertEquals(1, scheduler.outboxCount)
        assertEquals(1, scheduler.heartbeatCount)
    }

    @Test
    fun pairingCodeViewModelCreatesCodesWithOwnerTokenAndFlagsOwnerReauthOn401() = runBlocking {
        val nowMs = 1_700_000_000_000L
        val settingsStore = SettingsStore(InMemoryPreferencesDataStore())
        settingsStore.saveShedRegistration("f-1", "Farm", "s-1", "Shed", "Owner", "u-1", "d-1", "o-1")
        val credStore = KeystoreCredentialStore(InMemoryPreferencesDataStore(), PlainVmCipher())
        credStore.saveCredentials(
            StoredCredentials(
                deviceToken = "dev-tok-1",
                deviceTokenExpiresAtMs = nowMs + 25L * 24 * 60 * 60 * 1000,
                ownerToken = "own-tok-1",
                ownerTokenExpiresAtMs = nowMs + 5L * 24 * 60 * 60 * 1000,
            ),
        ).getOrThrow()

        val gateway = ShedApiGateway(
            settingsStore = settingsStore,
            credentialStore = credStore,
            apiProvider = { DekhBhaalApiFactory.create(server.url("/v1/").toString(), allowInsecureLoopbackForTest = true) },
            nowMs = { nowMs },
        )
        val vm = PairingCodeViewModel(settingsStore, gateway)

        server.enqueue(
            MockResponse().setResponseCode(201).setBody(
                """{"code":"482913","expiresAt":"2030-01-01T00:15:00Z","rank":"BACKUP","backupOrder":1}""",
            ),
        )
        vm.generateBackup(1)
        withTimeout(5_000) { vm.uiState.first { !it.isCreating && it.latestCode != null } }
        assertEquals("482913", vm.uiState.value.latestCode?.code)
        assertEquals(1, vm.uiState.value.latestCode?.backupOrder)
        assertFalse(vm.uiState.value.ownerAuthRequired)

        // Revoked/expired owner token sets ownerAuthRequired = true with localized notice.
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"code":"TOKEN_REVOKED"}}"""))
        vm.generatePrimary()
        withTimeout(5_000) { vm.uiState.first { !it.isCreating && it.ownerAuthRequired } }
        assertTrue(vm.uiState.value.ownerAuthRequired)
        assertEquals(R.string.error_token_expired, vm.uiState.value.errorMessageRes)
    }
}
