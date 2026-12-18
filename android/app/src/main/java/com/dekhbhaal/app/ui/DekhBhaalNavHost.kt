package com.dekhbhaal.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.dekhbhaal.app.caretaker.ui.CaretakerHomeScreen
import com.dekhbhaal.app.core.AppLanguage
import com.dekhbhaal.app.core.LocaleManager
import com.dekhbhaal.app.core.PhoneRole
import com.dekhbhaal.app.data.prefs.AppSettings
import com.dekhbhaal.app.data.prefs.SettingsStore
import com.dekhbhaal.app.setup.LanguageScreen
import com.dekhbhaal.app.setup.RoleScreen
import com.dekhbhaal.app.shed.monitor.ChargingMonitor
import com.dekhbhaal.app.shed.ui.ShedHomeScreen
import kotlinx.coroutines.launch

object Routes {
    const val LANGUAGE = "language"
    const val ROLE = "role"
    const val HOME = "home"
}

/** Start destination for a fresh launch: language first, then role, then the role's home. */
internal fun startRouteFor(settings: AppSettings): String = when {
    settings.language == null -> Routes.LANGUAGE
    settings.role == null -> Routes.ROLE
    else -> Routes.HOME
}

@Composable
fun DekhBhaalNavHost(settingsStore: SettingsStore, chargingMonitor: ChargingMonitor) {
    // Destinations read settingsState.value when they compose, so they always see the latest
    // saved values (the NavHost graph lambdas are not guaranteed to be rebuilt on change).
    val settingsState = settingsStore.settings.collectAsStateWithLifecycle(initialValue = null)
    val current = settingsState.value
    if (current == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }

    // Keep the applied UI language in step with the saved choice (e.g. after reinstall restore).
    LaunchedEffect(current.language) { current.language?.let(LocaleManager::apply) }

    // P0-2: watch charging while this process runs in the Shed role. start() is idempotent, so
    // activity recreation (language switch, rotation) doesn't restart the debounce. P0-3 moves
    // this into a foreground service so monitoring continues when the app is closed.
    LaunchedEffect(current.role) {
        if (current.role == PhoneRole.SHED) chargingMonitor.start() else chargingMonitor.stop()
    }

    val navController = rememberNavController()
    val scope = rememberCoroutineScope()
    // Computed once: later settings changes navigate explicitly instead of rebuilding the graph.
    val startRoute = remember { startRouteFor(current) }

    NavHost(navController = navController, startDestination = startRoute) {
        composable(Routes.LANGUAGE) {
            LanguageScreen(
                initial = settingsState.value?.language ?: LocaleManager.current(),
                onBack = navController.backOrNull(),
                onConfirm = { language: AppLanguage ->
                    scope.launch {
                        settingsStore.setLanguage(language)
                        val hadPrevious = navController.previousBackStackEntry != null
                        if (hadPrevious) {
                            navController.popBackStack()
                        } else {
                            navController.navigate(Routes.ROLE) {
                                popUpTo(Routes.LANGUAGE) { inclusive = true }
                            }
                        }
                        // Applying the locale recreates the activity; navigation state is restored.
                        LocaleManager.apply(language)
                    }
                },
            )
        }
        composable(Routes.ROLE) {
            RoleScreen(
                initial = settingsState.value?.role,
                onBack = navController.backOrNull(),
                onConfirm = { role: PhoneRole ->
                    scope.launch {
                        settingsStore.setRole(role)
                        navController.navigate(Routes.HOME) {
                            popUpTo(navController.graph.id) { inclusive = true }
                        }
                    }
                },
            )
        }
        composable(Routes.HOME) {
            val toLanguage = { navController.navigate(Routes.LANGUAGE) }
            val toRole = { navController.navigate(Routes.ROLE) }
            when (settingsState.value?.role) {
                PhoneRole.CARETAKER -> CaretakerHomeScreen(onChangeLanguage = toLanguage, onChangeRole = toRole)
                else -> ShedHomeScreen(onChangeLanguage = toLanguage, onChangeRole = toRole)
            }
        }
    }
}

private fun NavHostController.backOrNull(): (() -> Unit)? =
    if (previousBackStackEntry != null) ({ popBackStack(); Unit }) else null
