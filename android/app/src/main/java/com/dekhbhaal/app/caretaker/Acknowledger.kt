package com.dekhbhaal.app.caretaker

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.dekhbhaal.app.DekhBhaalApp
import com.dekhbhaal.app.data.db.CaretakerIncidentEntity
import com.dekhbhaal.app.data.db.DekhBhaalDatabase
import com.dekhbhaal.app.data.remote.AckOutcome
import java.util.concurrent.TimeUnit

/** Stops the alarm at once and saves the answer on the phone before any network attempt. */
class Acknowledger(
    private val context: Context,
    private val database: DekhBhaalDatabase,
) {
    suspend fun acknowledge(incidentId: String) {
        NotificationAlertPoster.cancel(context, incidentId)
        val dao = database.caretakerAlertDao()
        val incident = dao.incident(incidentId) ?: return
        dao.upsert(incident.copy(localAckState = CaretakerIncidentEntity.ACK_PENDING_UPLOAD))
        val request = OneTimeWorkRequestBuilder<AckUploadWorker>()
            .setInputData(workDataOf(AckUploadWorker.KEY_INCIDENT_ID to incidentId))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context)
            .enqueueUniqueWork("ack-$incidentId", ExistingWorkPolicy.KEEP, request)
    }

    suspend fun markSent(incidentId: String) {
        val dao = database.caretakerAlertDao()
        val incident = dao.incident(incidentId) ?: return
        dao.upsert(
            incident.copy(localAckState = CaretakerIncidentEntity.ACK_SENT, ackAtMs = System.currentTimeMillis()),
        )
    }
}

class AckUploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val incidentId = inputData.getString(KEY_INCIDENT_ID) ?: return Result.failure()
        val container = (applicationContext as DekhBhaalApp).container
        return when (container.apiGateway.acknowledge(incidentId)) {
            AckOutcome.DONE -> {
                container.acknowledger.markSent(incidentId)
                Result.success()
            }
            AckOutcome.RETRY -> Result.retry()
            AckOutcome.REFUSED -> Result.failure()
        }
    }

    companion object {
        const val KEY_INCIDENT_ID = "incidentId"
    }
}
