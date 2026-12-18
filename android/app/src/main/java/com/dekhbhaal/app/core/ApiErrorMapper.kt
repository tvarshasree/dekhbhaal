package com.dekhbhaal.app.core

import androidx.annotation.StringRes
import com.dekhbhaal.app.R

/**
 * Maps API error codes (docs/API_SPEC.md §2) to localized messages.
 * The server's English `message` is never shown to users.
 */
object ApiErrorMapper {

    val messages: Map<String, Int> = mapOf(
        "VALIDATION_FAILED" to R.string.error_validation_failed,
        "UNAUTHENTICATED" to R.string.error_unauthenticated,
        "TOKEN_EXPIRED" to R.string.error_token_expired,
        "TOKEN_ROTATED" to R.string.error_token_rotated,
        "TOKEN_REVOKED" to R.string.error_token_revoked,
        "FORBIDDEN_ROLE" to R.string.error_forbidden_role,
        "NOT_A_MEMBER" to R.string.error_not_a_member,
        "NOT_FOUND" to R.string.error_not_found,
        "PAIRING_CODE_USED" to R.string.error_pairing_code_used,
        "PAIRING_CODE_EXPIRED" to R.string.error_pairing_code_expired,
        "SETUP_ALREADY_COMPLETED" to R.string.error_setup_already_completed,
        "SETUP_RECOVERY_EXPIRED" to R.string.error_setup_recovery_expired,
        "INCIDENT_RESOLVED" to R.string.error_incident_resolved,
        "CONFLICT" to R.string.error_conflict,
        "CURSOR_EXPIRED" to R.string.error_cursor_expired,
        "PAYLOAD_TOO_LARGE" to R.string.error_payload_too_large,
        "RATE_LIMITED" to R.string.error_rate_limited,
        "INTERNAL" to R.string.error_internal,
        "DEPENDENCY_UNAVAILABLE" to R.string.error_dependency_unavailable,
    )

    @StringRes
    fun messageFor(code: String?): Int = messages[code] ?: R.string.error_unknown
}
