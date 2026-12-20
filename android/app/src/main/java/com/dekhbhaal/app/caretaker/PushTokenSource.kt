package com.dekhbhaal.app.caretaker

import android.content.Context
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

fun interface PushTokenSource {
    /** Null if this build has no Firebase configuration or Google cannot be reached. */
    suspend fun token(): String?
}

class FirebasePushTokenSource(private val context: Context) : PushTokenSource {
    override suspend fun token(): String? {
        if (FirebaseApp.getApps(context).isEmpty()) return null
        return suspendCancellableCoroutine { continuation ->
            FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
                continuation.resume(if (task.isSuccessful) task.result else null)
            }
        }
    }
}

/** Drops this phone's push address, so alerts for the old shed can no longer arrive. */
fun deletePushToken(context: Context) {
    if (FirebaseApp.getApps(context).isNotEmpty()) FirebaseMessaging.getInstance().deleteToken()
}
