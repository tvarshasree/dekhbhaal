package com.dekhbhaal.app.shed.ui

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.dekhbhaal.app.BuildConfig
import com.dekhbhaal.app.R
import com.dekhbhaal.app.core.ApiErrorMapper
import com.dekhbhaal.app.core.AppLanguage
import com.dekhbhaal.app.core.SecureCredentialStore
import com.dekhbhaal.app.data.prefs.SettingsStore
import com.dekhbhaal.app.data.remote.ApiEndpointPolicy
import com.dekhbhaal.app.data.remote.SetupOutcome
import com.dekhbhaal.app.data.remote.ShedApiGateway
import com.dekhbhaal.app.shed.sync.ShedWorkScheduler
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ShedSetupUiState(
    val farmName: String = "",
    val shedName: String = "",
    val ownerName: String = "",
    val debugBaseUrl: String = "",
    val allowDebugBaseUrl: Boolean = false, // The server address field stays hidden.
    val isSubmitting: Boolean = false,
    val hasPendingRecovery: Boolean = false,
    @param:StringRes val errorMessageRes: Int? = null,
)

class ShedSetupViewModel(
    private val settingsStore: SettingsStore,
    private val credentialStore: SecureCredentialStore,
    private val gateway: ShedApiGateway,
    private val workScheduler: ShedWorkScheduler,
) : ViewModel() {

    private val _uiState = MutableStateFlow(ShedSetupUiState())
    val uiState: StateFlow<ShedSetupUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            val settings = settingsStore.settings.first()
            val creds = credentialStore.readCredentials().getOrNull()
            _uiState.update {
                it.copy(
                    farmName = it.farmName.ifBlank { settings.farmName.orEmpty() },
                    shedName = it.shedName.ifBlank { settings.shedName.orEmpty() },
                    ownerName = it.ownerName.ifBlank { settings.ownerName.orEmpty() },
                    debugBaseUrl = it.debugBaseUrl.ifBlank { settings.debugApiBaseUrl.orEmpty() },
                    hasPendingRecovery = creds?.pendingSetupRecoverySecret != null,
                )
            }
        }
    }

    fun onFarmNameChanged(value: String) = _uiState.update { it.copy(farmName = value, errorMessageRes = null) }
    fun onShedNameChanged(value: String) = _uiState.update { it.copy(shedName = value, errorMessageRes = null) }
    fun onOwnerNameChanged(value: String) = _uiState.update { it.copy(ownerName = value, errorMessageRes = null) }
    fun onDebugUrlChanged(value: String) = _uiState.update { it.copy(debugBaseUrl = value, errorMessageRes = null) }

    fun submit(onSuccess: () -> Unit) {
        val current = _uiState.value
        if (current.isSubmitting) return
        val farm = current.farmName.trim()
        val shed = current.shedName.trim()
        val owner = current.ownerName.trim()
        if (farm.isEmpty() || shed.isEmpty() || owner.isEmpty()) {
            _uiState.update { it.copy(errorMessageRes = R.string.error_validation_failed) }
            return
        }

        if (BuildConfig.ALLOW_DEBUG_BASE_URL && current.debugBaseUrl.isNotBlank()) {
            val validHttps = runCatching { ApiEndpointPolicy.normalizeHttps(current.debugBaseUrl) }.isSuccess
            if (!validHttps) {
                _uiState.update { it.copy(errorMessageRes = R.string.error_validation_failed) }
                return
            }
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isSubmitting = true, errorMessageRes = null) }
            if (BuildConfig.ALLOW_DEBUG_BASE_URL) {
                settingsStore.setDebugApiBaseUrl(current.debugBaseUrl.takeIf { it.isNotBlank() })
            }
            val lang = (settingsStore.settings.first().language ?: AppLanguage.ENGLISH).tag
            when (val outcome = gateway.completeSetupOrRecover(farm, shed, owner, lang, BuildConfig.VERSION_NAME)) {
                is SetupOutcome.Success -> {
                    workScheduler.ensurePeriodicWork()
                    workScheduler.enqueueOutboxSync()
                    workScheduler.enqueueOpportunisticHeartbeat()
                    _uiState.update { it.copy(isSubmitting = false, hasPendingRecovery = false) }
                    onSuccess()
                }
                is SetupOutcome.ApiFailure -> {
                    _uiState.update {
                        it.copy(
                            isSubmitting = false,
                            errorMessageRes = ApiErrorMapper.messageFor(outcome.errorCode),
                        )
                    }
                }
                is SetupOutcome.NetworkFailure -> {
                    _uiState.update {
                        it.copy(
                            isSubmitting = false,
                            errorMessageRes = R.string.shed_setup_network_error,
                        )
                    }
                }
                SetupOutcome.KeystoreUnavailable -> {
                    _uiState.update {
                        it.copy(
                            isSubmitting = false,
                            errorMessageRes = R.string.shed_setup_keystore_error,
                        )
                    }
                }
            }
        }
    }

    class Factory(
        private val settingsStore: SettingsStore,
        private val credentialStore: SecureCredentialStore,
        private val gateway: ShedApiGateway,
        private val workScheduler: ShedWorkScheduler,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            ShedSetupViewModel(settingsStore, credentialStore, gateway, workScheduler) as T
    }
}
