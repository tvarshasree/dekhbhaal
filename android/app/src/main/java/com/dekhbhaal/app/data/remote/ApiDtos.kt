package com.dekhbhaal.app.data.remote

import kotlinx.serialization.Serializable

@Serializable
data class AlertPolicyDto(
    val ackTimeoutMin: Int = 5,
    val repeatIntervalMin: Int = 5,
    val maxAttempts: Int = 3,
    val stopEscalationOnChargingResumed: Boolean = false,
)

@Serializable
data class SetupShedRequest(
    val farmName: String,
    val shedName: String,
    val ownerName: String,
    val language: String,
    val appVersion: String,
    val recoverySecret: String,
)

@Serializable
data class SetupShedResponse(
    val farmId: String,
    val shedId: String,
    val userId: String,
    val deviceId: String,
    val deviceToken: String,
    val tokenExpiresAt: String,
    val ownerCredentialId: String,
    val ownerToken: String,
    val ownerTokenExpiresAt: String,
    val deviceRefreshToken: String,
    val deviceRefreshExpiresAt: String,
    val ownerRefreshToken: String,
    val ownerRefreshExpiresAt: String,
    val alertPolicy: AlertPolicyDto? = null,
)

@Serializable
data class RefreshDeviceRequest(
    val refreshToken: String,
    val nextRefreshTokenHash: String,
)

@Serializable
data class RefreshTokenResponse(
    val deviceToken: String? = null,
    val tokenExpiresAt: String? = null,
    val deviceRefreshExpiresAt: String? = null,
    val ownerToken: String? = null,
    val ownerTokenExpiresAt: String? = null,
    val ownerRefreshExpiresAt: String? = null,
)

@Serializable
data class CreatePairingCodeRequest(
    val rank: String,
    val backupOrder: Int? = null,
)

@Serializable
data class CreatePairingCodeResponse(
    val code: String,
    val expiresAt: String,
    val rank: String,
    val backupOrder: Int? = null,
)

@Serializable
data class EventUploadDto(
    val eventId: String,
    val incidentId: String? = null,
    val type: String,
    val occurredAt: String,
    val elapsedRealtimeMs: Long? = null,
    val bootCount: Int? = null,
    val batteryPct: Int? = null,
    val plugTypeBefore: String? = null,
    val detectedLate: Boolean = false,
)

@Serializable
data class EventsBatchRequest(
    val events: List<EventUploadDto>,
)

@Serializable
data class BatchIncidentRefDto(
    val incidentId: String,
    val state: String,
)

@Serializable
data class ApiErrorDetailDto(
    val code: String,
    val message: String? = null,
    val retryable: Boolean = false,
    val requestId: String? = null,
)

@Serializable
data class BatchEventResultDto(
    val eventId: String? = null,
    val status: String,
    val incident: BatchIncidentRefDto? = null,
    val error: ApiErrorDetailDto? = null,
)

@Serializable
data class EventsBatchResponse(
    val results: List<BatchEventResultDto>,
)

@Serializable
data class HeartbeatRequest(
    val monitoringState: String,
    val charging: Boolean,
    val batteryPct: Int? = null,
    val pendingEvents: Int,
    val notificationsEnabled: Boolean,
    val batteryOptimizationExempt: Boolean,
    val deviceTime: String,
)

@Serializable
data class ShedStatusOpenIncidentDto(
    val incidentId: String,
    val state: String,
    val openedAt: String,
)

@Serializable
data class ShedStatusResponse(
    val shedId: String,
    val shedName: String,
    val monitoringState: String,
    val lastHeartbeatAt: String? = null,
    val heartbeatStatus: String,
    val staleAfterMinutes: Int = 45,
    val openIncident: ShedStatusOpenIncidentDto? = null,
)

@Serializable
data class SyncResponse(
    val nextCursor: String? = null,
    val hasMore: Boolean = false,
)

@Serializable
data class ApiErrorEnvelope(
    val error: ApiErrorDetailDto? = null,
)

@Serializable
data class CaretakerJoinRequest(
    val pairingCode: String,
    val name: String,
    val language: String,
    val appVersion: String,
)

@Serializable
data class CaretakerJoinResponse(
    val caretakerId: String,
    val deviceToken: String,
    val tokenExpiresAt: String,
    val deviceRefreshToken: String,
    val deviceRefreshExpiresAt: String,
    val shedId: String,
    val shedName: String,
    val rank: String,
    val backupOrder: Int? = null,
)

@Serializable
data class CaretakerPreferencesRequest(
    val soundMode: String,
    val vibration: Boolean,
    val notificationsEnabled: Boolean,
)

@Serializable
data class RegisterTokenRequest(val fcmToken: String)

@Serializable
data class TestAlertRequest(val caretakerId: String)
