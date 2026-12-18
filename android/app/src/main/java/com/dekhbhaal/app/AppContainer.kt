package com.dekhbhaal.app

import android.content.Context
import com.dekhbhaal.app.data.db.DekhBhaalDatabase
import com.dekhbhaal.app.data.db.ShedIncidentRepository
import com.dekhbhaal.app.data.prefs.SettingsStore
import com.dekhbhaal.app.shed.monitor.ChargingMonitor
import com.dekhbhaal.app.shed.monitor.PowerStateReader

/** Manual dependency container. Later milestones add the API client and workers. */
class AppContainer(context: Context) {
    private val appContext = context.applicationContext

    val settingsStore = SettingsStore(appContext)

    private val database by lazy { DekhBhaalDatabase.create(appContext) }

    val shedIncidentRepository by lazy { ShedIncidentRepository(database) }

    val chargingMonitor by lazy {
        ChargingMonitor(appContext, shedIncidentRepository, PowerStateReader(appContext))
    }
}
