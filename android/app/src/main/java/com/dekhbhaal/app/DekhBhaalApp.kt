package com.dekhbhaal.app

import android.app.Application

class DekhBhaalApp : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }
}
