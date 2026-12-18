package com.dekhbhaal.app.core

import com.dekhbhaal.app.R
import com.dekhbhaal.app.data.prefs.AppSettings
import com.dekhbhaal.app.ui.Routes
import com.dekhbhaal.app.ui.startRouteFor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreTest {

    @Test
    fun languageTagsParse() {
        assertEquals(AppLanguage.HINDI, AppLanguage.fromTag("hi"))
        assertEquals(AppLanguage.HINDI, AppLanguage.fromTag("hi-IN"))
        assertEquals(AppLanguage.ENGLISH, AppLanguage.fromTag("EN"))
        assertNull(AppLanguage.fromTag("fr"))
        assertNull(AppLanguage.fromTag(null))
    }

    @Test
    fun rolesParse() {
        assertEquals(PhoneRole.SHED, PhoneRole.fromName("SHED"))
        assertEquals(PhoneRole.CARETAKER, PhoneRole.fromName("CARETAKER"))
        assertNull(PhoneRole.fromName("shed"))
        assertNull(PhoneRole.fromName(null))
    }

    @Test
    fun startRouteFollowsSetupOrder() {
        assertEquals(Routes.LANGUAGE, startRouteFor(AppSettings(language = null, role = null)))
        assertEquals(Routes.LANGUAGE, startRouteFor(AppSettings(language = null, role = PhoneRole.SHED)))
        assertEquals(Routes.ROLE, startRouteFor(AppSettings(language = AppLanguage.HINDI, role = null)))
        assertEquals(Routes.HOME, startRouteFor(AppSettings(language = AppLanguage.ENGLISH, role = PhoneRole.CARETAKER)))
    }

    /** Every error code in docs/API_SPEC.md §2 must have its own localized message. */
    @Test
    fun everyApiErrorCodeHasAMessage() {
        val specCodes = listOf(
            "VALIDATION_FAILED", "UNAUTHENTICATED", "TOKEN_EXPIRED", "TOKEN_ROTATED", "TOKEN_REVOKED",
            "FORBIDDEN_ROLE", "NOT_A_MEMBER", "NOT_FOUND", "PAIRING_CODE_USED", "SETUP_ALREADY_COMPLETED",
            "SETUP_RECOVERY_EXPIRED", "INCIDENT_RESOLVED", "CONFLICT", "PAIRING_CODE_EXPIRED",
            "CURSOR_EXPIRED", "PAYLOAD_TOO_LARGE", "RATE_LIMITED", "INTERNAL", "DEPENDENCY_UNAVAILABLE",
        )
        val unmapped = specCodes.filter { ApiErrorMapper.messageFor(it) == R.string.error_unknown }
        assertTrue("Unmapped error codes: $unmapped", unmapped.isEmpty())
        assertEquals(R.string.error_unknown, ApiErrorMapper.messageFor("SOMETHING_NEW"))
        assertEquals(R.string.error_unknown, ApiErrorMapper.messageFor(null))
    }
}
