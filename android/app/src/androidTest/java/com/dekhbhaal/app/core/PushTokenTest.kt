package com.dekhbhaal.app.core

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dekhbhaal.app.caretaker.FirebasePushTokenSource
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Needs internet and google-services.json; skipped in a build without the file. */
@RunWith(AndroidJUnit4::class)
class PushTokenTest {

    @Test
    fun googleIssuesAPushToken() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        assumeTrue(context.resources.getIdentifier("google_app_id", "string", context.packageName) != 0)

        val token = withTimeout(30_000) { FirebasePushTokenSource(context).token() }

        assertTrue(!token.isNullOrBlank())
    }
}
