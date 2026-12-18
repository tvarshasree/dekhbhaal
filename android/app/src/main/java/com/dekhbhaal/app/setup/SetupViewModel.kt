package com.dekhbhaal.app.setup

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.dekhbhaal.app.core.AppLanguage
import com.dekhbhaal.app.core.PhoneRole
import com.dekhbhaal.app.data.prefs.SettingsStore
import com.dekhbhaal.app.shed.monitor.ShedServiceController
import kotlinx.coroutines.launch

/**
 * ViewModel for onboarding/settings selection screens.
 * Routes role changes through [ShedServiceController] so switching away from SHED
 * stops monitoring atomically without racing service startup.
 */
class SetupViewModel(
    private val settingsStore: SettingsStore,
    private val serviceController: ShedServiceController,
) : ViewModel() {

    fun confirmLanguage(language: AppLanguage, onSaved: () -> Unit) {
        viewModelScope.launch {
            settingsStore.setLanguage(language)
            onSaved()
        }
    }

    fun confirmRole(role: PhoneRole, onSaved: () -> Unit) {
        viewModelScope.launch {
            serviceController.selectRole(role)
            onSaved()
        }
    }

    class Factory(
        private val settingsStore: SettingsStore,
        private val serviceController: ShedServiceController,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            SetupViewModel(settingsStore, serviceController) as T
    }
}
