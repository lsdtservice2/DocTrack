package com.logisparktech.doctrack.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import com.logisparktech.doctrack.app.navigation.AppNavigation
import com.logisparktech.doctrack.app.theme.DocTrackTheme
import com.logisparktech.doctrack.core.calendar.DateFormatter
import com.logisparktech.doctrack.core.localization.LocalAppSettings
import com.logisparktech.doctrack.core.localization.LocalCalendarTypeChanger
import com.logisparktech.doctrack.core.localization.LocalDateFormatter
import com.logisparktech.doctrack.core.localization.LocalStrings
import com.logisparktech.doctrack.core.localization.stringsFor
import com.logisparktech.doctrack.domain.model.AppSettings
import com.logisparktech.doctrack.domain.model.CalendarType
import com.logisparktech.doctrack.domain.repository.SettingsRepository
import com.logisparktech.doctrack.data.sync.SessionRepository
import com.logisparktech.doctrack.data.sync.SyncManager
import com.logisparktech.doctrack.feature.auth.AuthScreen
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

/**
 * Root composable shared by Android and iOS. Shows sign-in until an account is connected; after
 * that the app works from the local database (offline too) and syncs in the background.
 */
@Composable
fun App() {
    val settingsRepository = koinInject<SettingsRepository>()
    val sessionRepository = koinInject<SessionRepository>()
    val syncManager = koinInject<SyncManager>()
    val settings by settingsRepository.settings.collectAsState(initial = null)
    val session by sessionRepository.state.collectAsState(initial = null)
    val current: AppSettings = settings ?: run {
        // First frame while the database loads.
        DocTrackTheme(com.logisparktech.doctrack.domain.model.ThemeMode.SYSTEM) {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background))
        }
        return
    }
    val strings = stringsFor(current.language)
    val scope = rememberCoroutineScope()
    val changeCalendar: (CalendarType) -> Unit = { type ->
        scope.launch { settingsRepository.update { it.copy(calendarType = type) } }
    }
    val formatter = remember(strings, current.calendarType) { DateFormatter(strings, current.calendarType) }

    CompositionLocalProvider(
        LocalStrings provides strings,
        LocalDateFormatter provides formatter,
        LocalAppSettings provides current,
        LocalCalendarTypeChanger provides changeCalendar,
    ) {
        DocTrackTheme(current.theme) {
            AppLockGate(enabled = current.biometricLockEnabled) {
                when {
                    session == null -> Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background))
                    session?.isSignedIn == true -> {
                        // Pick up changes made on other devices whenever the app comes back.
                        LifecycleEventEffect(Lifecycle.Event.ON_START) { syncManager.requestSync() }
                        AppNavigation()
                    }
                    else -> AuthScreen()
                }
            }
        }
    }
}
