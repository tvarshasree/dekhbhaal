package com.dekhbhaal.app

import android.content.Context
import com.dekhbhaal.app.data.prefs.SettingsStore

/** Manual dependency container. Later milestones add the database, API client and workers. */
class AppContainer(context: Context) {
    val settingsStore = SettingsStore(context.applicationContext)
}
