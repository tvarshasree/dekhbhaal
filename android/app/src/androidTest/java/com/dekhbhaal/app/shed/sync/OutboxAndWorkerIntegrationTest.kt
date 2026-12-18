package com.dekhbhaal.app.shed.sync

import android.content.Context
import android.util.Log
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.dekhbhaal.app.core.DevicePermissionsSnapshot
import com.dekhbhaal.app.core.DeviceStateReader
import com.dekhbhaal.app.core.KeystoreCipher
import com.dekhbhaal.app.core.KeystoreCredentialStore
import com.dekhbhaal.app.core.PhoneRole
import com.dekhbhaal.app.core.StoredCredentials
import com.dekhbhaal.app.data.db.DekhBhaalDatabase
import com.dekhbhaal.app.data.db.EventEntity
import com.dekhbhaal.app.data.db.ShedIncidentRepository
import com.dekhbhaal.app.data.prefs.MonitoringFailureReason
import com.dekhbhaal.app.data.prefs.MonitoringStatus
import com.dekhbhaal.app.data.prefs.SettingsStore
import com.dekhbhaal.app.data.remote.DekhBhaalApiFactory
import com.dekhbhaal.app.data.remote.HeartbeatOutcome
import com.dekhbhaal.app.data.remote.ShedApiGateway
import com.dekhbhaal.app.shed.monitor.EventRecord
import com.dekhbhaal.app.shed.monitor.EventType
import com.dekhbhaal.app.shed.monitor.MonitorEffect
import com.dekhbhaal.app.shed.monitor.PlugType
import com.dekhbhaal.app.shed.monitor.PowerReading
import com.dekhbhaal.app.shed.monitor.ShedServiceController
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File
import java.security.KeyStoreException

private class InstrumentedTestCipher : KeystoreCipher {
    var failRead = false
    override fun encrypt(plaintext: ByteArray): ByteArray = plaintext
    override fun decrypt(ciphertext: ByteArray): ByteArray {
        if (failRead) throw KeyStoreException("simulated Keystore failure")
        return ciphertext
    }
}

private class FakeServiceController(initialRunning: Boolean = false) : ShedServiceController {
    override val serviceRunning = MutableStateFlow(initialRunning)
    override suspend fun startMonitoring() = com.dekhbhaal.app.shed.monitor.MonitoringStartResult.Started
    override suspend fun stopMonitoring() { serviceRunning.value = false }
    override suspend fun selectRole(role: PhoneRole) {}
    override suspend fun reconcileAfterLaunch() {}
}

@RunWith(AndroidJUnit4::class)
class OutboxAndWorkerIntegrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var db: DekhBhaalDatabase
    private lateinit var repo: ShedIncidentRepository
    private lateinit var settingsStore: SettingsStore
    private lateinit var cipher: InstrumentedTestCipher
    private lateinit var credStore: KeystoreCredentialStore
    private lateinit var server: MockWebServer
    private lateinit var testClient: OkHttpClient

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, DekhBhaalDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = ShedIncidentRepository(db)

        val settingsFile = File(tempFolder.newFolder(), "settings.preferences_pb")
        settingsStore = SettingsStore(
            PreferenceDataStoreFactory.create(produceFile = { settingsFile }),
        )
        cipher = InstrumentedTestCipher()
        val credFile = File(tempFolder.newFolder(), "creds.preferences_pb")
        credStore = KeystoreCredentialStore(
            PreferenceDataStoreFactory.create(produceFile = { credFile }),
            cipher,
        )

        val localhostCert = HeldCertificate.Builder()
            .addSubjectAlternativeName("127.0.0.1")
            .addSubjectAlternativeName("localhost")
            .build()
        val serverCerts = HandshakeCertificates.Builder()
            .heldCertificate(localhostCert)
            .build()
        val clientCerts = HandshakeCertificates.Builder()
            .addTrustedCertificate(localhostCert.certificate)
            .build()
        testClient = DekhBhaalApiFactory.defaultOkHttpClient().newBuilder()
            .sslSocketFactory(clientCerts.sslSocketFactory(), clientCerts.trustManager)
            .build()

        server = MockWebServer()
        server.useHttps(serverCerts.sslSocketFactory(), false)
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
        db.close()
    }

    private suspend fun registerShedAndTokens(nowMs: Long) {
        settingsStore.setRole(PhoneRole.SHED, nowMs)
        settingsStore.saveShedRegistration(
            farmId = "f-1",
            farmName = "Test Farm",
            shedId = "s-1",
            shedName = "Test Shed",
            ownerName = "Owner",
            ownerUserId = "u-1",
            deviceId = "d-1",
            ownerCredentialId = "o-1",
        )
        credStore.saveCredentials(
            StoredCredentials(
                deviceToken = "dev-tok-1",
                deviceTokenExpiresAtMs = nowMs + 25L * 24 * 60 * 60 * 1000,
                deviceRefreshToken = "d-1.device-refresh",
                deviceRefreshExpiresAtMs = nowMs + 30L * 24 * 60 * 60 * 1000,
                ownerToken = "own-tok-1",
                ownerTokenExpiresAtMs = nowMs + 6L * 24 * 60 * 60 * 1000,
            ),
        ).getOrThrow()
    }

    private fun buildGateway(nowMs: () -> Long): ShedApiGateway = ShedApiGateway(
        settingsStore = settingsStore,
        credentialStore = credStore,
        apiProvider = {
            DekhBhaalApiFactory.create(server.url("/v1/").toString(), client = testClient)
        },
        nowMs = nowMs,
    )

    @Test
    fun partialBatchAndProcessDeathPreserveIdenticalEventIdsAndMarkOnlyAcceptedOrDuplicateSynced() = runBlocking {
        val nowMs = 1_700_000_000_000L
        registerShedAndTokens(nowMs)

        // Write 3 events into Room outbox.
        repo.openIncident(
            MonitorEffect.OpenIncident(
                incidentId = "inc-1",
                openedAtMs = nowMs - 10_000,
                detectedLate = false,
                event = EventRecord(
                    eventId = "evt-accepted",
                    incidentId = "inc-1",
                    type = EventType.POSSIBLE_POWER_INTERRUPTION,
                    occurredAtMs = nowMs - 10_000,
                    timeZone = "Asia/Kolkata",
                    elapsedRealtimeMs = 1000L,
                    bootCount = 1,
                    batteryPct = 80,
                    plugTypeBefore = PlugType.AC,
                    detectedLate = false,
                ),
            ),
        )
        repo.recordChargingResumed(
            MonitorEffect.RecordChargingResumed(
                incidentId = "inc-1",
                resumedAtMs = nowMs - 5_000,
                plugType = PlugType.AC,
                event = EventRecord(
                    eventId = "evt-rejected",
                    incidentId = "inc-1",
                    type = EventType.CHARGING_RESUMED,
                    occurredAtMs = nowMs - 5_000,
                    timeZone = "Asia/Kolkata",
                    elapsedRealtimeMs = 2000L,
                    bootCount = 1,
                    batteryPct = 79,
                    plugTypeBefore = PlugType.NONE,
                    detectedLate = false,
                ),
            ),
        )

        val processor = OutboxSyncProcessor(settingsStore, repo, buildGateway { nowMs }, nowMs = { nowMs })

        // First server response fails with 503 simulating crash/transient failure before Room marks synced.
        server.enqueue(MockResponse().setResponseCode(503).setBody("""{"error":{"code":"DEPENDENCY_UNAVAILABLE","retryable":true}}"""))
        val retryResult = processor.syncOnce()
        assertTrue(retryResult is OutboxSyncResult.Retry)
        assertEquals(2, repo.pendingEventCount())

        // Retry sends identical eventIds; server marks evt-accepted as duplicate and evt-rejected as rejected.
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"results":[
                  {"eventId":"evt-accepted","status":"duplicate"},
                  {"eventId":"evt-rejected","status":"rejected","error":{"code":"VALIDATION_FAILED"}}
                ]}""",
            ),
        )
        val okResult = processor.syncOnce()
        assertEquals(OutboxSyncResult.Success, okResult)
        assertEquals(0, repo.pendingEventCount())

        val allEvents = db.shedDao().allEvents().associateBy { it.eventId }
        assertEquals(EventEntity.SYNC_SYNCED, allEvents["evt-accepted"]?.syncState)
        assertEquals(EventEntity.SYNC_REJECTED, allEvents["evt-rejected"]?.syncState)
        assertEquals("VALIDATION_FAILED", allEvents["evt-rejected"]?.lastErrorCode)
    }

    @Test
    fun cursorExpired410OfflineExpiryAndKeystoreFailurePreservePendingEventsAndTriggerResync() = runBlocking {
        var nowMs = 1_700_000_000_000L
        registerShedAndTokens(nowMs)

        repo.openIncident(
            MonitorEffect.OpenIncident(
                incidentId = "inc-keep",
                openedAtMs = nowMs - 2000,
                detectedLate = false,
                event = EventRecord(
                    eventId = "evt-keep-pending",
                    incidentId = "inc-keep",
                    type = EventType.POSSIBLE_POWER_INTERRUPTION,
                    occurredAtMs = nowMs - 2000,
                    timeZone = "Asia/Kolkata",
                    elapsedRealtimeMs = 500L,
                    bootCount = 1,
                    batteryPct = 90,
                    plugTypeBefore = PlugType.AC,
                    detectedLate = false,
                ),
            ),
        )

        val processor = OutboxSyncProcessor(settingsStore, repo, buildGateway { nowMs }, nowMs = { nowMs })

        // 1. 410 CURSOR_EXPIRED triggers GET /sync without marking PENDING events REJECTED!
        server.enqueue(MockResponse().setResponseCode(410).setBody("""{"error":{"code":"CURSOR_EXPIRED"}}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"nextCursor":"cur-fresh-99","hasMore":false}"""))

        val resyncOutcome = processor.syncOnce()
        assertEquals(OutboxSyncResult.Retry(delaySeconds = null, resyncTriggered = true), resyncOutcome)
        assertEquals(1, repo.pendingEventCount())
        assertEquals("cur-fresh-99", settingsStore.settings.first().syncCursor)

        val batchReq = server.takeRequest()
        val syncReq = server.takeRequest()
        assertTrue(batchReq.path!!.endsWith("/events/batch"))
        assertTrue(syncReq.path!!.endsWith("/sync"))

        // 2. Offline token expiry / Keystore failure preserves pending events without deleting or rejecting them!
        cipher.failRead = true
        val ksOutcome = processor.syncOnce()
        assertEquals(OutboxSyncResult.AuthPaused("KEYSTORE_UNAVAILABLE"), ksOutcome)
        assertTrue(settingsStore.settings.first().credentialStorageDegraded)
        assertEquals(1, repo.pendingEventCount())
        cipher.failRead = false

        // Advance time past offline deviceToken and refresh-credential expiry (> 30d) -> AuthPaused("REFRESH_TOKEN_EXPIRED"), event STILL preserved!
        nowMs += 31L * 24 * 60 * 60 * 1000
        val expOutcome = processor.syncOnce()
        assertEquals(OutboxSyncResult.AuthPaused("REFRESH_TOKEN_EXPIRED"), expOutcome)
        assertEquals(1, repo.pendingEventCount())

        // Re-authenticate with fresh token -> pending event uploads successfully!
        credStore.updateCredentials {
            it.copy(deviceToken = "dev-tok-reauth", deviceTokenExpiresAtMs = nowMs + 30L * 24 * 60 * 60 * 1000)
        }.getOrThrow()
        server.enqueue(
            MockResponse().setResponseCode(200).setBody("""{"results":[{"eventId":"evt-keep-pending","status":"accepted"}]}"""),
        )
        assertEquals(OutboxSyncResult.Success, processor.syncOnce())
        assertEquals(0, repo.pendingEventCount())
    }

    @Test
    fun workSchedulerDeduplicatesOutboxEnqueuesAndRespects429RetryAfterTiming() = runBlocking {
        val config = Configuration.Builder()
            .setMinimumLoggingLevel(Log.DEBUG)
            .setExecutor(SynchronousExecutor())
            .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, config)
        val wm = WorkManager.getInstance(context)
        val scheduler = AndroidShedWorkScheduler(context)

        // Repeated enqueues keep a single unique work entry (no duplicate workers).
        scheduler.enqueueOutboxSync()
        scheduler.enqueueOutboxSync()
        scheduler.enqueueOutboxSync()
        val uniqueWorks = wm.getWorkInfosForUniqueWork(AndroidShedWorkScheduler.UNIQUE_OUTBOX_WORK).get()
        assertEquals(1, uniqueWorks.size)
        assertEquals(WorkInfo.State.ENQUEUED, uniqueWorks.first().state)

        // 429 Retry-After schedules delayed replacement retry work with requested delay.
        scheduler.scheduleDelayedOutboxRetry(45L)
        val delayedWorks = wm.getWorkInfosForUniqueWork(AndroidShedWorkScheduler.UNIQUE_OUTBOX_RETRY_WORK).get()
        assertEquals(1, delayedWorks.size)
        assertEquals(45_000L, delayedWorks.first().initialDelayMillis)
    }

    @Test
    fun heartbeatProcessorReportsUnavailableWhenServiceFailedToStart() = runBlocking {
        val nowMs = 1_700_000_000_000L
        registerShedAndTokens(nowMs)
        settingsStore.setMonitoringEnabled(true)
        settingsStore.recordMonitoringStatus(MonitoringStatus.START_FAILED, MonitoringFailureReason.FGS_START_NOT_ALLOWED, nowMs)

        val fakeCtrl = FakeServiceController(initialRunning = false)
        val processor = HeartbeatProcessor(
            settingsStore = settingsStore,
            repository = repo,
            serviceController = fakeCtrl,
            deviceStateReader = object : DeviceStateReader {
                override fun read() = DevicePermissionsSnapshot(notificationsEnabled = false, batteryOptimizationExempt = false)
            },
            powerReader = {
                PowerReading(
                    pluggedIn = true,
                    plugType = PlugType.AC,
                    batteryPct = 77,
                    wallTimeMs = nowMs,
                    elapsedRealtimeMs = 1000L,
                    bootCount = 1,
                    timeZone = "Asia/Kolkata",
                )
            },
            gateway = buildGateway { nowMs },
            nowMs = { nowMs },
        )

        server.enqueue(MockResponse().setResponseCode(204))
        val outcome = processor.sendOnce()
        assertEquals(HeartbeatOutcome.Success, outcome)

        val req = server.takeRequest()
        val body = req.body.readUtf8()
        assertTrue(body.contains("\"monitoringState\":\"UNAVAILABLE\""))
        assertTrue(body.contains("\"notificationsEnabled\":false"))
    }
}
