package com.dekhbhaal.app.data.remote

import retrofit2.http.PATCH
import com.dekhbhaal.app.BuildConfig
import com.dekhbhaal.app.data.prefs.AppSettings
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query
import java.util.concurrent.TimeUnit

interface DekhBhaalApi {

    @POST("setup/shed")
    suspend fun setupShed(
        @Header("Idempotency-Key") idempotencyKey: String,
        @Body request: SetupShedRequest,
    ): Response<SetupShedResponse>

    @POST("devices/refresh")
    suspend fun refreshToken(
        @Body request: RefreshDeviceRequest,
    ): Response<RefreshTokenResponse>

    @POST("caretakers/join")
    suspend fun joinShed(@Body request: CaretakerJoinRequest): Response<CaretakerJoinResponse>

    @POST("incidents/{incidentId}/acknowledge")
    suspend fun acknowledge(
        @Header("Authorization") authorization: String,
        @Path("incidentId") incidentId: String,
    ): Response<Unit>

    @POST("devices/register-token")
    suspend fun registerPushToken(
        @Header("Authorization") authorization: String,
        @Body request: RegisterTokenRequest,
    ): Response<Unit>

    @PATCH("caretakers/{caretakerId}/preferences")
    suspend fun updateCaretakerPreferences(
        @Header("Authorization") authorization: String,
        @Path("caretakerId") caretakerId: String,
        @Body request: CaretakerPreferencesRequest,
    ): Response<Unit>

    @POST("sheds/{shedId}/test-alert")
    suspend fun sendTestAlert(
        @Header("Authorization") authorization: String,
        @Path("shedId") shedId: String,
        @Body request: TestAlertRequest,
    ): Response<Unit>

    @POST("sheds/{shedId}/pairing-code")
    suspend fun createPairingCode(
        @Header("Authorization") authorization: String,
        @Path("shedId") shedId: String,
        @Body request: CreatePairingCodeRequest,
    ): Response<CreatePairingCodeResponse>

    @POST("sheds/{shedId}/events/batch")
    suspend fun uploadEventsBatch(
        @Header("Authorization") authorization: String,
        @Path("shedId") shedId: String,
        @Body request: EventsBatchRequest,
    ): Response<EventsBatchResponse>

    @POST("sheds/{shedId}/heartbeat")
    suspend fun postHeartbeat(
        @Header("Authorization") authorization: String,
        @Path("shedId") shedId: String,
        @Body request: HeartbeatRequest,
    ): Response<Unit>

    @GET("sheds/{shedId}/status")
    suspend fun getShedStatus(
        @Header("Authorization") authorization: String,
        @Path("shedId") shedId: String,
    ): Response<ShedStatusResponse>

    @GET("sheds/{shedId}/sync")
    suspend fun syncChanges(
        @Header("Authorization") authorization: String,
        @Path("shedId") shedId: String,
        @Query("cursor") cursor: String? = null,
    ): Response<SyncResponse>
}

object ApiEndpointPolicy {
    fun resolveBaseUrl(settings: AppSettings?): String {
        if (!BuildConfig.ALLOW_DEBUG_BASE_URL) {
            return normalizeHttps(BuildConfig.API_BASE_URL)
        }
        val override = settings?.debugApiBaseUrl?.trim()?.takeIf { it.isNotEmpty() }
        return normalizeHttps(override ?: BuildConfig.API_BASE_URL)
    }

    fun normalizeHttps(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        require(trimmed.startsWith("https://")) {
            "API endpoint must use HTTPS: $trimmed"
        }
        return if (trimmed.endsWith("/")) trimmed else "$trimmed/"
    }
}

object DekhBhaalApiFactory {
    val defaultJson: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(25, TimeUnit.SECONDS)
        .build()

    fun create(
        baseUrl: String,
        client: OkHttpClient = defaultOkHttpClient(),
        allowInsecureLoopbackForTest: Boolean = false,
    ): DekhBhaalApi {
        val validUrl = if (
            allowInsecureLoopbackForTest &&
            (baseUrl.startsWith("http://127.0.0.1") || baseUrl.startsWith("http://localhost"))
        ) {
            if (baseUrl.endsWith("/")) baseUrl else "$baseUrl/"
        } else {
            ApiEndpointPolicy.normalizeHttps(baseUrl)
        }
        return Retrofit.Builder()
            .baseUrl(validUrl)
            .client(client)
            .addConverterFactory(defaultJson.asConverterFactory("application/json".toMediaType()))
            .build()
            .create(DekhBhaalApi::class.java)
    }
}
