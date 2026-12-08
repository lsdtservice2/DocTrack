package com.logisparktech.doctrack.core.push

import com.logisparktech.doctrack.core.notification.NotificationNavigator
import com.logisparktech.doctrack.data.remote.ApiException
import com.logisparktech.doctrack.data.remote.DeviceRequest
import com.logisparktech.doctrack.data.remote.DocTrackApi
import com.logisparktech.doctrack.data.sync.SessionRepository
import com.logisparktech.doctrack.data.sync.SyncManager
import com.logisparktech.doctrack.db.DocTrackDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Push messages sent by the DocTrack API through Firebase Cloud Messaging (see its openapi.yaml,
 * "Notifications"). Every push has a notification (title + body) and a string `data` payload:
 *
 * - `type: "DOCUMENT_EXPIRY"` with `documentId` (server ObjectID), `expiryDate` (YYYY-MM-DD) and
 *   `daysLeft`: an expiry reminder. Tapping it opens the document.
 * - `type: "TEST"`: from POST /notifications/test.
 */
object PushPayload {
    const val KEY_TYPE = "type"
    const val KEY_DOCUMENT_ID = "documentId"
    const val KEY_EXPIRY_DATE = "expiryDate"
    const val KEY_DAYS_LEFT = "daysLeft"
    const val TYPE_DOCUMENT_EXPIRY = "DOCUMENT_EXPIRY"
    const val TYPE_TEST = "TEST"
}

/** This install's FCM registration token: null until Firebase provides one, or if Firebase is not set up. */
class PushTokenStore {
    private val _token = MutableStateFlow<String?>(null)
    val token: StateFlow<String?> = _token.asStateFlow()

    fun set(token: String) {
        if (token.isNotBlank()) _token.value = token
    }
}

/** What the backend is told about this install: "android" or "ios". */
data class PushPlatformInfo(val platform: String)

/**
 * Keeps this device registered with the backend: registers the FCM token after sign-in and whenever
 * Firebase rotates it, and removes it on sign-out.
 */
class PushRegistrar(
    private val api: DocTrackApi,
    private val session: SessionRepository,
    private val tokens: PushTokenStore,
    private val platform: PushPlatformInfo,
) {
    enum class Result { REGISTERED, NOTHING_TO_DO, RETRY }

    fun onNewToken(token: String) = tokens.set(token)

    fun start(scope: CoroutineScope) {
        scope.launch {
            combine(tokens.token, session.state) { token, state ->
                token to state.account?.userId?.takeIf { state.isSignedIn }
            }.distinctUntilChanged().collectLatest {
                var wait = 30.seconds
                while (register() == Result.RETRY) {
                    delay(wait)
                    wait = (wait * 2).coerceAtMost(30.minutes)
                }
            }
        }
    }

    /** Registers the current token for the signed-in account. */
    suspend fun register(): Result {
        val token = tokens.token.value ?: return Result.NOTHING_TO_DO
        if (!session.current().isSignedIn) return Result.NOTHING_TO_DO
        return when (retryable { api.registerDevice(DeviceRequest(token, platform.platform)) }) {
            null -> Result.RETRY
            false -> Result.NOTHING_TO_DO
            true -> Result.REGISTERED
        }
    }

    /** Stops pushes to this device for the account that is signing out. Best effort, never blocks for long. */
    suspend fun unregister() {
        val token = tokens.token.value ?: return
        withTimeoutOrNull(5.seconds) { retryable { api.unregisterDevice(token) } }
    }
}

/**
 * Runs an API call: true when it succeeded, false when retrying cannot help (signed out, a 4xx such
 * as an endpoint this server does not have), null when it may work later (offline, 5xx).
 */
internal suspend fun retryable(block: suspend () -> Unit): Boolean? = try {
    block()
    true
} catch (e: CancellationException) {
    throw e
} catch (e: ApiException.Unauthorized) {
    false
} catch (e: ApiException.Http) {
    if (e.status in 400..499) false else null
} catch (e: Exception) {
    null
}

/** Reacts to incoming pushes and to taps on expiry reminders. */
class PushMessageHandler(
    private val db: DocTrackDatabase,
    private val sync: SyncManager,
    private val scope: CoroutineScope,
) {
    /** A push arrived (any state on Android; in the foreground on iOS). */
    fun onMessage(data: Map<String, String>) {
        // The reminder may be about a document edited on another device: refresh before it is opened.
        if (data[PushPayload.KEY_TYPE] == PushPayload.TYPE_DOCUMENT_EXPIRY) sync.requestSync()
    }

    /** The document a push opens when tapped, if any. */
    fun documentToOpen(data: Map<String, String>): String? =
        data[PushPayload.KEY_DOCUMENT_ID]?.takeIf {
            data[PushPayload.KEY_TYPE] == PushPayload.TYPE_DOCUMENT_EXPIRY && it.isNotBlank()
        }

    /** Syncs and waits; for iOS background pushes, which must finish quickly. True when it completed. */
    suspend fun syncNow(): Boolean = withTimeoutOrNull(25.seconds) { sync.syncOnce() } ?: false

    /** Opens a reminder's document, pulling it first if this device does not have it yet. */
    fun openDocument(remoteId: String) {
        if (remoteId.isBlank()) return
        scope.launch { resolveDocument(remoteId)?.let(NotificationNavigator::openDocument) }
    }

    /** The local id of a server document, syncing once if this device does not have it yet. */
    suspend fun resolveDocument(remoteId: String): Long? = localId(remoteId) ?: run {
        syncNow()
        localId(remoteId)
    }

    private suspend fun localId(remoteId: String): Long? = withContext(Dispatchers.IO) {
        db.documentQueries.selectByRemoteId(remoteId).executeAsOneOrNull()?.id
    }
}

/** Reads the string values of a push payload (iOS userInfo / Android extras), ignoring the rest. */
fun Map<*, *>.pushData(): Map<String, String> = buildMap {
    for ((key, value) in this@pushData) {
        if (key is String && value is String) put(key, value)
    }
}
