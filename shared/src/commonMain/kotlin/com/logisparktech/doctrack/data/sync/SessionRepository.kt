package com.logisparktech.doctrack.data.sync

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToOneOrNull
import com.logisparktech.doctrack.data.remote.ApiConfig
import com.logisparktech.doctrack.data.remote.Credentials
import com.logisparktech.doctrack.data.remote.LoginResponse
import com.logisparktech.doctrack.data.remote.toEpochMillisOrNull
import com.logisparktech.doctrack.db.DocTrackDatabase
import com.logisparktech.doctrack.domain.model.Account
import com.logisparktech.doctrack.domain.model.SessionState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import com.logisparktech.doctrack.db.AuthSession as DbAuthSession

/**
 * Stores the signed-in account and its API token in the app-private database
 * (Android internal storage with backups disabled / iOS Application Support).
 */
class SessionRepository(private val db: DocTrackDatabase) {
    private val q get() = db.authSessionQueries

    val state: Flow<SessionState> =
        q.select().asFlow().mapToOneOrNull(Dispatchers.IO).map { it.toState() }.distinctUntilChanged()

    suspend fun current(): SessionState = withContext(Dispatchers.IO) { q.select().executeAsOneOrNull().toState() }

    suspend fun credentials(): Credentials? = withContext(Dispatchers.IO) {
        val row = q.select().executeAsOneOrNull() ?: return@withContext null
        val token = row.token ?: return@withContext null
        Credentials(row.serverUrl ?: ApiConfig.DEFAULT_SERVER_URL, token)
    }

    /** The account id of the last session, even if its token has expired. */
    suspend fun lastUserId(): String? = withContext(Dispatchers.IO) { q.select().executeAsOneOrNull()?.userId }

    suspend fun signIn(serverUrl: String, login: LoginResponse) = withContext(Dispatchers.IO) {
        q.signIn(
            serverUrl = serverUrl,
            userId = login.user.id,
            email = login.user.email,
            firstName = login.user.firstName,
            lastName = login.user.lastName,
            token = login.token,
            tokenExpiresAt = login.expiresAt.toEpochMillisOrNull(),
        )
    }

    /** The server rejected the token. Local data stays; the same account signs in again. */
    suspend fun expireToken() = withContext(Dispatchers.IO) { q.expireToken() }

    suspend fun signOut() = withContext(Dispatchers.IO) { q.signOut() }

    suspend fun setLastSync(millis: Long) = withContext(Dispatchers.IO) { q.setLastSync(millis) }
}

private fun DbAuthSession?.toState() = SessionState(
    serverUrl = this?.serverUrl ?: ApiConfig.DEFAULT_SERVER_URL,
    account = this?.userId?.let { Account(it, email.orEmpty(), firstName.orEmpty(), lastName.orEmpty()) },
    hasToken = this?.token != null,
    lastEmail = this?.email,
    lastSyncAt = this?.lastSyncAt,
)
