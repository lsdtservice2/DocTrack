package com.logisparktech.doctrack.feature.auth

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.logisparktech.doctrack.core.localization.Strings
import com.logisparktech.doctrack.core.localization.strings
import com.logisparktech.doctrack.core.platform.rememberLocalNetworkPermissionRequester
import com.logisparktech.doctrack.data.remote.ApiConfig
import com.logisparktech.doctrack.data.remote.ApiException
import com.logisparktech.doctrack.data.sync.AccountService
import com.logisparktech.doctrack.data.sync.SessionRepository
import com.logisparktech.doctrack.ui.components.DocTrackLogoMark
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

enum class AuthMode { SIGN_IN, REGISTER }
enum class AuthField { EMAIL, PASSWORD, FIRST_NAME, LAST_NAME }
enum class AuthError { INVALID_CREDENTIALS, EMAIL_TAKEN, UNREACHABLE, REJECTED, LOCAL_NETWORK_DENIED }

data class AuthUiState(
    val mode: AuthMode = AuthMode.SIGN_IN,
    val email: String = "",
    val password: String = "",
    val firstName: String = "",
    val lastName: String = "",
    val phone: String = "",
    val loading: Boolean = false,
    val error: AuthError? = null,
    val invalid: Set<AuthField> = emptySet(),
    val sessionExpired: Boolean = false,
)

/** The app always talks to the built-in server; the address is not shown or editable in the app. */
private val SERVER_URL = ApiConfig.DEFAULT_SERVER_URL

private val EMAIL_PATTERN = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")

class AuthViewModel(
    private val accounts: AccountService,
    private val session: SessionRepository,
) : ViewModel() {
    private val _state = MutableStateFlow(AuthUiState())
    val state: StateFlow<AuthUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            val current = session.current()
            _state.update {
                it.copy(email = current.lastEmail.orEmpty(), sessionExpired = current.isExpired)
            }
        }
    }

    /** Edits a field and clears errors that may no longer apply. */
    fun edit(transform: (AuthUiState) -> AuthUiState) = _state.update { transform(it).copy(error = null, invalid = emptySet()) }

    fun setMode(mode: AuthMode) = _state.update { it.copy(mode = mode, error = null, invalid = emptySet()) }

    /** Checks the form, marking invalid fields. True when it can be sent. */
    fun readyToSubmit(): Boolean {
        val s = _state.value
        if (s.loading) return false
        val invalid = validate(s)
        _state.update { it.copy(invalid = invalid, error = null) }
        return invalid.isEmpty()
    }

    /** The user refused the local network permission, so the server cannot be reached. */
    fun localNetworkDenied() = _state.update { it.copy(error = AuthError.LOCAL_NETWORK_DENIED) }

    fun submit() {
        val s = _state.value
        if (s.loading) return
        val invalid = validate(s)
        if (invalid.isNotEmpty()) {
            _state.update { it.copy(invalid = invalid) }
            return
        }
        _state.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            val error = try {
                if (s.mode == AuthMode.SIGN_IN) {
                    accounts.signIn(SERVER_URL, s.email, s.password)
                } else {
                    accounts.register(SERVER_URL, s.firstName, s.lastName, s.email, s.password, s.phone)
                }
                null // the app switches to the main screens once the session is stored
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException.Network) {
                AuthError.UNREACHABLE
            } catch (e: ApiException.Http) {
                when (e.status) {
                    401 -> AuthError.INVALID_CREDENTIALS
                    409 -> AuthError.EMAIL_TAKEN
                    else -> AuthError.REJECTED
                }
            } catch (e: Exception) {
                AuthError.REJECTED
            }
            _state.update { it.copy(loading = false, error = error) }
        }
    }

    private fun validate(s: AuthUiState): Set<AuthField> = buildSet {
        if (!EMAIL_PATTERN.matches(s.email.trim())) add(AuthField.EMAIL)
        if (s.mode == AuthMode.SIGN_IN) {
            if (s.password.isEmpty()) add(AuthField.PASSWORD)
        } else {
            // Same rules as the server (bcrypt only uses the first 72 bytes).
            if (s.password.length < 8 || s.password.encodeToByteArray().size > 72) add(AuthField.PASSWORD)
            if (s.firstName.trim().length !in 2..50) add(AuthField.FIRST_NAME)
            if (s.lastName.trim().length !in 2..50) add(AuthField.LAST_NAME)
        }
    }
}

@Composable
fun AuthScreen(viewModel: AuthViewModel = koinViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val s = strings
    val focus = LocalFocusManager.current
    val register = state.mode == AuthMode.REGISTER
    var passwordVisible by remember { mutableStateOf(false) }
    val requestLocalNetwork = rememberLocalNetworkPermissionRequester { allowed ->
        if (allowed) viewModel.submit() else viewModel.localNetworkDenied()
    }
    val submit = {
        focus.clearFocus()
        if (viewModel.readyToSubmit()) {
            if (ApiConfig.isLocalNetwork(SERVER_URL)) requestLocalNetwork() else viewModel.submit()
        }
    }

    Box(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).systemBarsPadding().imePadding(),
    ) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(Modifier.widthIn(max = 480.dp).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                DocTrackLogoMark(size = 88.dp, contentDescription = s.appName)
                Spacer(Modifier.height(14.dp))
                Text(
                    s.appName,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                )
                Spacer(Modifier.height(20.dp))
                Text(
                    if (register) s.registerTitle else s.signInTitle,
                    style = MaterialTheme.typography.headlineSmall,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    if (register) s.registerSubtitle else s.signInSubtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(20.dp))

                if (state.sessionExpired && !register) {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            s.sessionExpiredMessage,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(14.dp),
                        )
                    }
                    Spacer(Modifier.height(16.dp))
                }

                Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    if (register) {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            AuthTextField(
                                value = state.firstName, onValueChange = { v -> viewModel.edit { it.copy(firstName = v) } },
                                label = s.firstName, error = s.errorNameLength.takeIf { AuthField.FIRST_NAME in state.invalid },
                                enabled = !state.loading, capitalization = KeyboardCapitalization.Words,
                                modifier = Modifier.weight(1f),
                            )
                            AuthTextField(
                                value = state.lastName, onValueChange = { v -> viewModel.edit { it.copy(lastName = v) } },
                                label = s.lastName, error = s.errorNameLength.takeIf { AuthField.LAST_NAME in state.invalid },
                                enabled = !state.loading, capitalization = KeyboardCapitalization.Words,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    AuthTextField(
                        value = state.email, onValueChange = { v -> viewModel.edit { it.copy(email = v) } },
                        label = s.email, error = s.errorEmailInvalid.takeIf { AuthField.EMAIL in state.invalid },
                        enabled = !state.loading, keyboardType = KeyboardType.Email,
                    )
                    if (register) {
                        AuthTextField(
                            value = state.phone, onValueChange = { v -> viewModel.edit { it.copy(phone = v) } },
                            label = "${s.phone} (${s.optional})", error = null,
                            enabled = !state.loading, keyboardType = KeyboardType.Phone,
                        )
                    }
                    AuthTextField(
                        value = state.password, onValueChange = { v -> viewModel.edit { it.copy(password = v) } },
                        label = s.password,
                        error = when {
                            AuthField.PASSWORD !in state.invalid -> null
                            register -> s.errorPasswordLength
                            else -> s.errorPasswordRequired
                        },
                        enabled = !state.loading, keyboardType = KeyboardType.Password,
                        imeAction = ImeAction.Done,
                        onDone = submit,
                        visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                        trailing = {
                            IconButton(onClick = { passwordVisible = !passwordVisible }) {
                                Icon(
                                    if (passwordVisible) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                                    contentDescription = if (passwordVisible) s.hidePassword else s.showPassword,
                                )
                            }
                        },
                    )
                }

                state.error?.let { error ->
                    Spacer(Modifier.height(12.dp))
                    Text(
                        errorText(s, error),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                Spacer(Modifier.height(20.dp))
                Button(onClick = submit, enabled = !state.loading, modifier = Modifier.fillMaxWidth().height(50.dp)) {
                    if (state.loading) {
                        CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                    } else {
                        Text(if (register) s.createAccount else s.signIn)
                    }
                }

                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (register) s.haveAccountPrompt else s.noAccountPrompt,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(
                        onClick = { viewModel.setMode(if (register) AuthMode.SIGN_IN else AuthMode.REGISTER) },
                        enabled = !state.loading,
                    ) { Text(if (register) s.signIn else s.createAccount) }
                }
            }
        }
    }
}

@Composable
private fun AuthTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    error: String?,
    enabled: Boolean,
    modifier: Modifier = Modifier.fillMaxWidth(),
    placeholder: String? = null,
    keyboardType: KeyboardType = KeyboardType.Text,
    capitalization: KeyboardCapitalization = KeyboardCapitalization.None,
    imeAction: ImeAction = ImeAction.Next,
    onDone: () -> Unit = {},
    visualTransformation: VisualTransformation = VisualTransformation.None,
    trailing: (@Composable () -> Unit)? = null,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        placeholder = placeholder?.let { { Text(it) } },
        isError = error != null,
        supportingText = error?.let { { Text(it) } },
        singleLine = true,
        enabled = enabled,
        visualTransformation = visualTransformation,
        trailingIcon = trailing,
        keyboardOptions = KeyboardOptions(
            keyboardType = keyboardType,
            capitalization = capitalization,
            autoCorrectEnabled = false,
            imeAction = imeAction,
        ),
        keyboardActions = KeyboardActions(onDone = { onDone() }),
        modifier = modifier,
    )
}

private fun errorText(s: Strings, error: AuthError): String = when (error) {
    AuthError.INVALID_CREDENTIALS -> s.errorInvalidCredentials
    AuthError.EMAIL_TAKEN -> s.errorEmailTaken
    AuthError.UNREACHABLE -> s.errorServerUnreachable
    AuthError.REJECTED -> s.errorServerRejected
    AuthError.LOCAL_NETWORK_DENIED -> s.errorLocalNetworkDenied
}
