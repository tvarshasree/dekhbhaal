package com.dekhbhaal.app.caretaker.ui

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.dekhbhaal.app.BuildConfig
import com.dekhbhaal.app.R
import com.dekhbhaal.app.caretaker.AlertChannels
import com.dekhbhaal.app.caretaker.AlertPreferences
import com.dekhbhaal.app.caretaker.PushTokenSource
import com.dekhbhaal.app.core.ApiErrorMapper
import com.dekhbhaal.app.core.AppLanguage
import com.dekhbhaal.app.core.ConnectivitySource
import com.dekhbhaal.app.data.db.CaretakerIncidentEntity
import com.dekhbhaal.app.data.prefs.CaretakerMembership
import kotlinx.coroutines.flow.Flow
import com.dekhbhaal.app.data.prefs.SettingsStore
import com.dekhbhaal.app.data.remote.ApiEndpointPolicy
import com.dekhbhaal.app.data.remote.JoinOutcome
import com.dekhbhaal.app.data.remote.ShedApiGateway
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class CaretakerUiState(
    val membership: CaretakerMembership? = null,
    val preferences: AlertPreferences = AlertPreferences(),
    val needsRejoin: Boolean = false,
    val alertsEnabled: Boolean = true,
    val isOnline: Boolean = true,
    val code: String = "",
    val name: String = "",
    val debugBaseUrl: String = "",
    val allowDebugBaseUrl: Boolean = false, // The server address field stays hidden.
    val isJoining: Boolean = false,
    @param:StringRes val joinErrorRes: Int? = null,
    val isSendingTest: Boolean = false,
    @param:StringRes val testResultRes: Int? = null,
    val openAlerts: List<CaretakerIncidentEntity> = emptyList(),
)

class CaretakerViewModel(
    private val settingsStore: SettingsStore,
    private val gateway: ShedApiGateway,
    private val channels: AlertChannels,
    connectivity: ConnectivitySource,
    private val pushToken: PushTokenSource,
    openAlerts: Flow<List<CaretakerIncidentEntity>>,
    private val onAcknowledge: suspend (String) -> Unit,
) : ViewModel() {

    private val local = MutableStateFlow(CaretakerUiState())

    val uiState = combine(local, settingsStore.settings, connectivity.isOnline, openAlerts) { state, settings, online, alerts ->
        state.copy(
            openAlerts = alerts,
            membership = settings.caretaker,
            preferences = settings.alertPreferences,
            needsRejoin = settings.caretakerReauthReason != null,
            isOnline = online,
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, CaretakerUiState())

    fun onCodeChanged(value: String) =
        local.update { it.copy(code = value.filter(Char::isDigit).take(6), joinErrorRes = null) }

    fun onNameChanged(value: String) = local.update { it.copy(name = value.take(100), joinErrorRes = null) }

    fun onDebugUrlChanged(value: String) = local.update { it.copy(debugBaseUrl = value, joinErrorRes = null) }

    /** Re-reads what Android will really do, then tells the server if that or the choice changed. */
    fun refresh() {
        viewModelScope.launch {
            val settings = settingsStore.settings.first()
            if (settings.caretaker == null) return@launch
            channels.apply(settings.alertPreferences)
            val enabled = channels.alertsEnabled(settings.alertPreferences)
            local.update { it.copy(alertsEnabled = enabled) }
            gateway.syncCaretakerPreferences(settings.alertPreferences, enabled)
            pushToken.token()?.let { gateway.registerPushToken(it) }
        }
    }

    fun setPreferences(preferences: AlertPreferences) {
        viewModelScope.launch {
            settingsStore.setAlertPreferences(preferences)
            refresh()
        }
    }

    fun acknowledge(incidentId: String) {
        viewModelScope.launch { onAcknowledge(incidentId) }
    }

    fun sendTestAlert() {
        if (local.value.isSendingTest) return
        local.update { it.copy(isSendingTest = true, testResultRes = null) }
        viewModelScope.launch {
            val accepted = gateway.requestTestAlert()
            local.update {
                it.copy(
                    isSendingTest = false,
                    testResultRes = if (accepted) null else R.string.alert_test_failed,
                )
            }
        }
    }

    fun join(onJoined: () -> Unit) {
        val current = local.value
        if (current.isJoining) return
        val validUrl = !current.allowDebugBaseUrl || current.debugBaseUrl.isBlank() ||
            runCatching { ApiEndpointPolicy.normalizeHttps(current.debugBaseUrl) }.isSuccess
        if (current.code.length != 6 || current.name.isBlank() || !validUrl) {
            local.update { it.copy(joinErrorRes = R.string.error_validation_failed) }
            return
        }
        local.update { it.copy(isJoining = true, joinErrorRes = null) }
        viewModelScope.launch {
            if (current.allowDebugBaseUrl && current.debugBaseUrl.isNotBlank()) {
                settingsStore.setDebugApiBaseUrl(current.debugBaseUrl)
            }
            val settings = settingsStore.settings.first()
            val outcome = gateway.joinShed(
                pairingCode = current.code,
                name = current.name.trim(),
                language = (settings.language ?: AppLanguage.ENGLISH).tag,
                appVersion = BuildConfig.VERSION_NAME,
            )
            val error = when (outcome) {
                is JoinOutcome.Success -> null
                is JoinOutcome.ApiFailure ->
                    if (outcome.errorCode == "NOT_FOUND") {
                        R.string.join_error_code_not_found
                    } else {
                        ApiErrorMapper.messageFor(outcome.errorCode)
                    }
                is JoinOutcome.NetworkFailure -> R.string.shed_setup_network_error
                JoinOutcome.KeystoreUnavailable -> R.string.shed_setup_keystore_error
            }
            local.update { it.copy(isJoining = false, joinErrorRes = error, code = if (error == null) "" else it.code) }
            if (error == null) onJoined()
        }
    }

    class Factory(
        private val settingsStore: SettingsStore,
        private val gateway: ShedApiGateway,
        private val channels: AlertChannels,
        private val connectivity: ConnectivitySource,
        private val pushToken: PushTokenSource,
        private val openAlerts: Flow<List<CaretakerIncidentEntity>>,
        private val onAcknowledge: suspend (String) -> Unit,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            CaretakerViewModel(settingsStore, gateway, channels, connectivity, pushToken, openAlerts, onAcknowledge) as T
    }
}
