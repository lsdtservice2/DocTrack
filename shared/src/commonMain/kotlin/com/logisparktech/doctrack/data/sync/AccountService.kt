package com.logisparktech.doctrack.data.sync

import com.logisparktech.doctrack.core.push.PushRegistrar
import com.logisparktech.doctrack.core.storage.FileStorage
import com.logisparktech.doctrack.data.remote.DocTrackApi
import com.logisparktech.doctrack.data.remote.RegisterRequest
import com.logisparktech.doctrack.data.remote.normalizeServerUrl
import com.logisparktech.doctrack.db.DocTrackDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext

class InvalidServerUrlException : IllegalArgumentException("Invalid server address")

/** Signing in, registering and signing out. API errors are thrown as ApiException. */
class AccountService(
    private val api: DocTrackApi,
    private val session: SessionRepository,
    private val sync: SyncManager,
    private val db: DocTrackDatabase,
    private val storage: FileStorage,
    private val push: PushRegistrar? = null,
) {
    suspend fun signIn(serverUrl: String, email: String, password: String) {
        val url = normalizeServerUrl(serverUrl) ?: throw InvalidServerUrlException()
        val login = api.login(url, email.trim().lowercase(), password)
        sync.whilePaused {
            // Data on this device belongs to the previous account: never mix it into another one.
            // (Data from before the first sign-in has no owner and is uploaded to this account.)
            val previous = session.lastUserId()
            if (previous != null && previous != login.user.id) clearLocalData()
            session.signIn(url, login)
        }
        sync.requestSync()
    }

    suspend fun register(
        serverUrl: String,
        firstName: String,
        lastName: String,
        email: String,
        password: String,
        phone: String,
    ) {
        val url = normalizeServerUrl(serverUrl) ?: throw InvalidServerUrlException()
        api.register(
            url,
            RegisterRequest(
                firstName = firstName.trim(),
                lastName = lastName.trim(),
                email = email.trim().lowercase(),
                password = password,
                phone = phone.trim().ifEmpty { null },
            ),
        )
        signIn(url, email, password)
    }

    /** Pushes what it can, then removes the account's data from this device. */
    suspend fun signOut() {
        sync.syncOnce()
        // While the token is still valid: stop this account's pushes to this device.
        push?.unregister()
        sync.whilePaused {
            session.signOut()
            clearLocalData()
        }
    }

    private suspend fun clearLocalData() = withContext(Dispatchers.IO) {
        db.transaction {
            db.documentQueries.deleteAll() // cascades attachments, reminders and renewal history
            db.documentCategoryQueries.deleteNonBuiltIn(BUILT_IN_CATEGORY_KEYS)
            db.documentCategoryQueries.resetBuiltIn()
            db.syncTombstoneQueries.deleteAll()
        }
        storage.listAttachments().forEach { storage.deleteAttachment(it) }
    }
}
