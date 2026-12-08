package com.logisparktech.doctrack.feature.account

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.outlined.AccountCircle
import androidx.compose.material.icons.outlined.CloudDone
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.CloudSync
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.logisparktech.doctrack.core.calendar.DateFormatter
import com.logisparktech.doctrack.core.common.DateProvider
import com.logisparktech.doctrack.core.localization.Strings
import com.logisparktech.doctrack.core.localization.dateFormatter
import com.logisparktech.doctrack.core.localization.localizeDigits
import com.logisparktech.doctrack.core.localization.strings
import com.logisparktech.doctrack.data.sync.AccountService
import com.logisparktech.doctrack.data.sync.SessionRepository
import com.logisparktech.doctrack.data.sync.SyncManager
import com.logisparktech.doctrack.domain.model.Account
import com.logisparktech.doctrack.domain.model.SyncProblem
import com.logisparktech.doctrack.domain.model.SyncStatus
import com.logisparktech.doctrack.ui.components.ClickableRow
import com.logisparktech.doctrack.ui.components.ConfirmDialog
import com.logisparktech.doctrack.ui.components.SettingsCard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import kotlin.time.Instant

class AccountViewModel(
    session: SessionRepository,
    private val sync: SyncManager,
    private val accounts: AccountService,
    /** Sign-out outlives this screen (it closes as soon as the session ends). */
    private val appScope: CoroutineScope,
) : ViewModel() {
    val account: StateFlow<Account?> =
        session.state.map { it.account }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val status: StateFlow<SyncStatus> =
        sync.status.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SyncStatus())

    private val _signingOut = MutableStateFlow(false)
    val signingOut: StateFlow<Boolean> = _signingOut.asStateFlow()

    fun syncNow() = sync.requestSync()

    fun signOut() {
        if (_signingOut.value) return
        _signingOut.value = true
        appScope.launch {
            try {
                accounts.signOut()
            } finally {
                _signingOut.value = false
            }
        }
    }
}

@Composable
fun AccountSection(viewModel: AccountViewModel = koinViewModel()) {
    val account by viewModel.account.collectAsStateWithLifecycle()
    val status by viewModel.status.collectAsStateWithLifecycle()
    val signingOut by viewModel.signingOut.collectAsStateWithLifecycle()
    val s = strings
    val formatter = dateFormatter
    val timeZone = koinInject<DateProvider>().timeZone()
    var confirmSignOut by remember { mutableStateOf(false) }

    SettingsCard {
        ClickableRow(
            title = account?.displayName.orEmpty(),
            subtitle = account?.email,
            icon = Icons.Outlined.AccountCircle,
            onClick = {},
        )
        Divider()
        ClickableRow(
            title = s.sync,
            subtitle = syncSubtitle(s, status, formatter, timeZone),
            icon = when {
                status.problem == SyncProblem.OFFLINE -> Icons.Outlined.CloudOff
                status.problem != null -> Icons.Outlined.ErrorOutline
                status.pending > 0 || status.running -> Icons.Outlined.CloudSync
                else -> Icons.Outlined.CloudDone
            },
            onClick = viewModel::syncNow,
        ) {
            if (status.running) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            } else {
                TextButton(onClick = viewModel::syncNow) { Text(s.syncNow) }
            }
        }
        Divider()
        ClickableRow(
            title = s.signOut,
            icon = Icons.AutoMirrored.Outlined.Logout,
            onClick = { if (!signingOut) confirmSignOut = true },
        ) {
            if (signingOut) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        }
    }

    if (confirmSignOut) {
        ConfirmDialog(
            title = s.signOutTitle,
            message = if (status.pending > 0) s.signOutUnsyncedMessage(status.pending) + "\n\n" + s.signOutMessage else s.signOutMessage,
            confirmLabel = s.signOut,
            destructive = true,
            onConfirm = {
                confirmSignOut = false
                viewModel.signOut()
            },
            onDismiss = { confirmSignOut = false },
        )
    }
}

private fun syncSubtitle(s: Strings, status: SyncStatus, formatter: DateFormatter, timeZone: TimeZone): String = when {
    status.running -> s.syncing
    status.problem == SyncProblem.OFFLINE -> s.syncOffline
    status.problem == SyncProblem.SERVER_ERROR -> s.syncServerError
    status.problem == SyncProblem.SOME_ITEMS_FAILED -> s.syncSomeFailed
    status.pending > 0 -> s.syncPending(status.pending)
    status.lastSyncAt != null -> {
        val time = Instant.fromEpochMilliseconds(status.lastSyncAt).toLocalDateTime(timeZone)
        val clock = "${time.hour.toString().padStart(2, '0')}:${time.minute.toString().padStart(2, '0')}"
        s.lastSynced("${formatter.format(time.date)} ${localizeDigits(clock, s.language)}")
    }
    else -> s.notSyncedYet
}

@Composable
private fun Divider() = HorizontalDivider(Modifier.padding(start = 56.dp), color = MaterialTheme.colorScheme.outlineVariant)
