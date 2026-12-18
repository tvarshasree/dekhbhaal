package com.dekhbhaal.app.shed.ui

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.dekhbhaal.app.R
import com.dekhbhaal.app.core.ApiErrorMapper
import com.dekhbhaal.app.data.prefs.SettingsStore
import com.dekhbhaal.app.data.remote.PairingCodeOutcome
import com.dekhbhaal.app.data.remote.ShedApiGateway
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class IssuedPairingCode(
    val code: String,
    val expiresAt: String,
    val rank: String,
    val backupOrder: Int?,
)

data class PairingCodeUiState(
    val isCreating: Boolean = false,
    val latestCode: IssuedPairingCode? = null,
    val ownerAuthRequired: Boolean = false,
    @param:StringRes val errorMessageRes: Int? = null,
)

class PairingCodeViewModel(
    private val settingsStore: SettingsStore,
    private val gateway: ShedApiGateway,
) : ViewModel() {

    private val _uiState = MutableStateFlow(PairingCodeUiState())
    val uiState: StateFlow<PairingCodeUiState> = _uiState.asStateFlow()

    fun generatePrimary() = generate(rank = "PRIMARY", backupOrder = null)
    fun generateBackup(order: Int) = generate(rank = "BACKUP", backupOrder = order)

    private fun generate(rank: String, backupOrder: Int?) {
        if (_uiState.value.isCreating) return
        viewModelScope.launch {
            val shedId = settingsStore.settings.first().shedId
            if (shedId.isNullOrBlank()) {
                _uiState.update { it.copy(errorMessageRes = R.string.error_unauthenticated) }
                return@launch
            }
            _uiState.update { it.copy(isCreating = true, errorMessageRes = null, ownerAuthRequired = false) }
            when (val outcome = gateway.createPairingCode(shedId, rank, backupOrder)) {
                is PairingCodeOutcome.Success -> {
                    _uiState.update {
                        it.copy(
                            isCreating = false,
                            latestCode = IssuedPairingCode(
                                code = outcome.response.code,
                                expiresAt = outcome.response.expiresAt,
                                rank = outcome.response.rank,
                                backupOrder = outcome.response.backupOrder,
                            ),
                        )
                    }
                }
                is PairingCodeOutcome.ApiFailure -> {
                    _uiState.update {
                        it.copy(
                            isCreating = false,
                            errorMessageRes = ApiErrorMapper.messageFor(outcome.errorCode),
                        )
                    }
                }
                PairingCodeOutcome.AuthRequired -> {
                    _uiState.update {
                        it.copy(
                            isCreating = false,
                            ownerAuthRequired = true,
                            errorMessageRes = R.string.error_token_expired,
                        )
                    }
                }
                PairingCodeOutcome.KeystoreUnavailable -> {
                    _uiState.update {
                        it.copy(
                            isCreating = false,
                            ownerAuthRequired = true,
                            errorMessageRes = R.string.shed_setup_keystore_error,
                        )
                    }
                }
                is PairingCodeOutcome.NetworkFailure -> {
                    _uiState.update {
                        it.copy(
                            isCreating = false,
                            errorMessageRes = R.string.shed_setup_network_error,
                        )
                    }
                }
            }
        }
    }

    class Factory(
        private val settingsStore: SettingsStore,
        private val gateway: ShedApiGateway,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            PairingCodeViewModel(settingsStore, gateway) as T
    }
}
