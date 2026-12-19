package com.dekhbhaal.app.caretaker

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.dekhbhaal.app.DekhBhaalApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** The button on the alarm notification. */
class AlertActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val incidentId = intent.getStringExtra(EXTRA_INCIDENT_ID) ?: return
        // A test is not an incident: stopping the sound is all there is to do.
        if (intent.getBooleanExtra(EXTRA_TEST, false)) {
            NotificationAlertPoster.cancel(context, incidentId)
            return
        }
        val container = (context.applicationContext as DekhBhaalApp).container
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                container.acknowledger.acknowledge(incidentId)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private const val EXTRA_INCIDENT_ID = "incidentId"
        private const val EXTRA_TEST = "test"

        fun intent(context: Context, incidentId: String, test: Boolean): PendingIntent =
            PendingIntent.getBroadcast(
                context,
                incidentId.hashCode(),
                Intent(context, AlertActionReceiver::class.java)
                    .putExtra(EXTRA_INCIDENT_ID, incidentId)
                    .putExtra(EXTRA_TEST, test),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
    }
}
