package com.dekhbhaal.app

import android.content.Context
import com.dekhbhaal.app.core.AndroidDeviceStateReader
import com.dekhbhaal.app.core.DeviceStateReader
import com.dekhbhaal.app.data.db.DekhBhaalDatabase
import com.dekhbhaal.app.data.db.ShedIncidentRepository
import com.dekhbhaal.app.data.prefs.SettingsStore
import com.dekhbhaal.app.shed.monitor.AndroidShedServiceController
import com.dekhbhaal.app.shed.monitor.BootRecoveryHandler
import com.dekhbhaal.app.shed.monitor.ChargingMonitor
import com.dekhbhaal.app.shed.monitor.PowerStateReader
import com.dekhbhaal.app.shed.monitor.ShedServiceController

/** Manual dependency container. Later milestones add the API client and workers. */
class AppContainer(context: Context) {
    private val appContext = context.applicationContext

    val settingsStore = SettingsStore(appContext)

    private val database by lazy { DekhBhaalDatabase.create(appContext) }

    val shedIncidentRepository by lazy { ShedIncidentRepository(database) }

    val chargingMonitor by lazy {
        ChargingMonitor(appContext, shedIncidentRepository, PowerStateReader(appContext))
    }

    val serviceController: ShedServiceController by lazy {
        AndroidShedServiceController(appContext, settingsStore)
    }

    val bootRecoveryHandler by lazy {
        BootRecoveryHandler(settingsStore, serviceController)
    }

    val deviceStateReader: DeviceStateReader by lazy {
        AndroidDeviceStateReader(appContext)
    }
}
