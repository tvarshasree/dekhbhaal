package com.dekhbhaal.app

import com.dekhbhaal.app.caretaker.NotificationAlertPoster
import com.dekhbhaal.app.caretaker.FirebasePushTokenSource
import com.dekhbhaal.app.caretaker.PushTokenSource
import com.dekhbhaal.app.caretaker.AlertPushHandler
import com.dekhbhaal.app.caretaker.Acknowledger
import com.dekhbhaal.app.caretaker.deletePushToken
import com.dekhbhaal.app.core.StoredCredentials
import android.app.NotificationManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.dekhbhaal.app.shed.ui.IssuedPairingCode
import kotlinx.coroutines.flow.MutableStateFlow
import com.dekhbhaal.app.caretaker.AlertChannelManager
import android.content.Context
import com.dekhbhaal.app.core.AndroidConnectivityObserver
import com.dekhbhaal.app.core.AndroidDeviceStateReader
import com.dekhbhaal.app.core.ConnectivitySource
import com.dekhbhaal.app.core.DeviceStateReader
import com.dekhbhaal.app.core.KeystoreCredentialStore
import com.dekhbhaal.app.core.SecureCredentialStore
import com.dekhbhaal.app.data.db.DekhBhaalDatabase
import com.dekhbhaal.app.data.db.ShedIncidentRepository
import com.dekhbhaal.app.data.prefs.SettingsStore
import com.dekhbhaal.app.data.remote.ApiEndpointPolicy
import com.dekhbhaal.app.data.remote.DekhBhaalApiFactory
import com.dekhbhaal.app.data.remote.ShedApiGateway
import com.dekhbhaal.app.shed.monitor.AndroidShedServiceController
import com.dekhbhaal.app.shed.monitor.BootRecoveryHandler
import com.dekhbhaal.app.shed.monitor.ChargingMonitor
import com.dekhbhaal.app.shed.monitor.PowerStateReader
import com.dekhbhaal.app.shed.monitor.ShedServiceController
import com.dekhbhaal.app.shed.sync.AndroidShedWorkScheduler
import com.dekhbhaal.app.shed.sync.HeartbeatProcessor
import com.dekhbhaal.app.shed.sync.OutboxSyncProcessor
import com.dekhbhaal.app.shed.sync.ShedWorkScheduler
import kotlinx.coroutines.flow.first

/** Manual dependency container connecting persistence, Keystore credentials, networking, and workers. */
class AppContainer(context: Context) {
    private val appContext = context.applicationContext

    val settingsStore = SettingsStore(appContext)

    val credentialStore: SecureCredentialStore by lazy {
        KeystoreCredentialStore(appContext)
    }

    private val database by lazy { DekhBhaalDatabase.create(appContext) }

    val shedIncidentRepository by lazy { ShedIncidentRepository(database) }

    private val powerStateReader by lazy { PowerStateReader(appContext) }

    val workScheduler: ShedWorkScheduler by lazy {
        AndroidShedWorkScheduler(appContext)
    }

    val connectivityObserver: ConnectivitySource by lazy {
        AndroidConnectivityObserver(appContext)
    }

    val deviceStateReader: DeviceStateReader by lazy {
        AndroidDeviceStateReader(appContext)
    }

    val serviceController: ShedServiceController by lazy {
        AndroidShedServiceController(appContext, settingsStore)
    }

    val bootRecoveryHandler by lazy {
        BootRecoveryHandler(settingsStore, serviceController)
    }

    val alertChannels by lazy { AlertChannelManager(appContext) }

    val acknowledger by lazy { Acknowledger(appContext, database) }

    val openAlerts by lazy {
        database.caretakerAlertDao().observeUnanswered(System.currentTimeMillis() - OPEN_ALERT_WINDOW_MS)
    }

    val pairingCodes = MutableStateFlow<List<IssuedPairingCode>>(emptyList())

    val pushTokenSource: PushTokenSource by lazy { FirebasePushTokenSource(appContext) }

    val alertPushHandler by lazy {
        AlertPushHandler(
            database = database,
            role = { settingsStore.settings.first().role },
            preferences = { settingsStore.settings.first().alertPreferences },
            poster = NotificationAlertPoster(appContext, alertChannels),
            cancel = { NotificationAlertPoster.cancel(appContext, it) },
        )
    }

    private val okHttpClient by lazy { DekhBhaalApiFactory.defaultOkHttpClient() }

    val apiGateway by lazy {
        ShedApiGateway(
            settingsStore = settingsStore,
            credentialStore = credentialStore,
            apiProvider = {
                val current = settingsStore.settings.first()
                DekhBhaalApiFactory.create(ApiEndpointPolicy.resolveBaseUrl(current), okHttpClient)
            },
        )
    }

    val outboxSyncProcessor by lazy {
        OutboxSyncProcessor(
            settingsStore = settingsStore,
            repository = shedIncidentRepository,
            gateway = apiGateway,
        )
    }

    val heartbeatProcessor by lazy {
        HeartbeatProcessor(
            settingsStore = settingsStore,
            repository = shedIncidentRepository,
            serviceController = serviceController,
            deviceStateReader = deviceStateReader,
            powerReader = { powerStateReader.read() },
            gateway = apiGateway,
        )
    }

    val chargingMonitor by lazy {
        ChargingMonitor(
            context = appContext,
            repository = shedIncidentRepository,
            reader = powerStateReader,
            onEventPersisted = {
                workScheduler.enqueueOutboxSync()
                workScheduler.enqueueOpportunisticHeartbeat()
            },
            onTransitionObserved = {
                workScheduler.enqueueOpportunisticHeartbeat()
            },
        )
    }

    /**
     * Removes this phone from its shed or caretaker role. The server has no leave route yet,
     * so the record there remains.
     */
    suspend fun logOut() {
        serviceController.stopMonitoring()
        workScheduler.cancelAllShedWork()
        deletePushToken(appContext)
        appContext.getSystemService(NotificationManager::class.java).cancelAll()
        credentialStore.saveCredentials(StoredCredentials())
        withContext(Dispatchers.IO) { database.clearAllTables() }
        pairingCodes.value = emptyList()
        settingsStore.clearForLogOut()
    }

    private companion object {
        const val OPEN_ALERT_WINDOW_MS = 24L * 60 * 60 * 1000
    }
}
