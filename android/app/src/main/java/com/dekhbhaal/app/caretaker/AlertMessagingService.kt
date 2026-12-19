package com.dekhbhaal.app.caretaker

import com.dekhbhaal.app.DekhBhaalApp
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.runBlocking

/** Both callbacks arrive on a background thread and must finish their work before returning. */
class AlertMessagingService : FirebaseMessagingService() {
    private val container get() = (application as DekhBhaalApp).container

    override fun onMessageReceived(message: RemoteMessage) {
        runBlocking { container.alertPushHandler.handle(message.data) }
    }

    /** The gateway does nothing unless this phone has joined a shed as a caretaker. */
    override fun onNewToken(token: String) {
        runBlocking { container.apiGateway.registerPushToken(token) }
    }
}
