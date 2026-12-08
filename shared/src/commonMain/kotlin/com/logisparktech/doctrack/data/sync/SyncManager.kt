package com.logisparktech.doctrack.data.sync

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToOne
import com.logisparktech.doctrack.core.common.DateProvider
import com.logisparktech.doctrack.core.storage.FileStorage
import com.logisparktech.doctrack.data.mapper.toDb
import com.logisparktech.doctrack.data.mapper.toLocalDateOrNull
import com.logisparktech.doctrack.data.remote.ApiConfig
import com.logisparktech.doctrack.data.remote.ApiException
import com.logisparktech.doctrack.data.remote.AttachmentDto
import com.logisparktech.doctrack.data.remote.CategoryDto
import com.logisparktech.doctrack.data.remote.DocTrackApi
import com.logisparktech.doctrack.data.remote.DocumentDto
import com.logisparktech.doctrack.data.remote.DocumentRequest
import com.logisparktech.doctrack.data.remote.toEpochMillisOrNull
import com.logisparktech.doctrack.db.DocTrackDatabase
import com.logisparktech.doctrack.db.DocumentCategories
import com.logisparktech.doctrack.db.Documents
import com.logisparktech.doctrack.domain.model.AttachmentType
import com.logisparktech.doctrack.domain.model.SyncProblem
import com.logisparktech.doctrack.domain.model.SyncStatus
import com.logisparktech.doctrack.domain.repository.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.IO
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.minutes

/** Kinds of server records recorded in SyncTombstones. */
object SyncKind {
    const val CATEGORY = "CATEGORY"
    const val DOCUMENT = "DOCUMENT"
    const val ATTACHMENT = "ATTACHMENT"
}

/**
 * Two-way sync between the local database (the source of truth for the UI, so the app works
 * offline) and the DocTrack API.
 *
 * Each run: categories, then documents, then attachments. For each, pending deletions are sent,
 * local changes are pushed, then the server's state is pulled. Conflicts: an unpushed local
 * change wins; otherwise the server's version replaces the local one. Reminders, renewal history
 * and app settings have no server counterpart and stay on the device.
 */
class SyncManager(
    private val db: DocTrackDatabase,
    private val api: DocTrackApi,
    private val session: SessionRepository,
    private val storage: FileStorage,
    private val settings: SettingsRepository,
    private val dateProvider: DateProvider,
) {
    private val mutex = Mutex()
    private val requests = Channel<Unit>(Channel.CONFLATED)
    private val running = MutableStateFlow(false)
    private val problem = MutableStateFlow<SyncProblem?>(null)
    private var started = false

    private val io = Dispatchers.IO
    private val cq get() = db.documentCategoryQueries
    private val dq get() = db.documentQueries
    private val aq get() = db.documentAttachmentQueries
    private val tq get() = db.syncTombstoneQueries

    /** Number of local changes (edits, deletions, files) the server has not received yet. */
    val pendingChanges: Flow<Int> = combine(
        cq.countPushable().asFlow().mapToOne(io),
        dq.countDirty().asFlow().mapToOne(io),
        aq.countPendingUpload().asFlow().mapToOne(io),
        tq.count().asFlow().mapToOne(io),
    ) { categories, documents, attachments, deletions -> (categories + documents + attachments + deletions).toInt() }
        .distinctUntilChanged()

    val status: Flow<SyncStatus> = combine(running, problem, session.state, pendingChanges) { r, p, s, n ->
        SyncStatus(running = r, lastSyncAt = s.lastSyncAt, problem = p, pending = n)
    }

    /** Syncs after sign-in, shortly after local changes, and every few minutes to pick up other devices. */
    @OptIn(FlowPreview::class)
    fun start(scope: CoroutineScope) {
        if (started) return
        started = true
        scope.launch { for (request in requests) syncOnce() }
        scope.launch {
            session.state.map { it.isSignedIn }.distinctUntilChanged().filter { it }.collect { requestSync() }
        }
        scope.launch { pendingChanges.debounce(2_000).filter { it > 0 }.collect { requestSync() } }
        scope.launch {
            while (true) {
                delay(5.minutes)
                requestSync()
            }
        }
    }

    /** Schedules a sync in the background. Requests made while one is waiting are merged. */
    fun requestSync() {
        requests.trySend(Unit)
    }

    /** Runs one full sync and waits for it. Returns true when everything reached the server. */
    suspend fun syncOnce(): Boolean = mutex.withLock { withContext(io) { runSync() } }

    /** Runs [block] while no sync is in progress (used when switching or clearing accounts). */
    suspend fun <T> whilePaused(block: suspend () -> T): T = mutex.withLock { block() }

    private class Report {
        var failures = 0
    }

    /** Runs one item. Item-level failures are counted; going offline or losing the session aborts the run. */
    private inline fun Report.attempt(block: () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException.Network) {
            throw e
        } catch (e: ApiException.Unauthorized) {
            throw e
        } catch (e: Exception) {
            failures++
        }
    }

    private suspend fun runSync(): Boolean {
        if (session.credentials() == null) return false
        running.value = true
        val report = Report()
        return try {
            syncCategories(report)
            syncDocuments(report)
            syncAttachments(report)
            session.setLastSync(dateProvider.nowMillis())
            problem.value = if (report.failures > 0) SyncProblem.SOME_ITEMS_FAILED else null
            report.failures == 0
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException.Unauthorized) {
            // The app returns to the sign-in screen; local data is kept for when the user signs back in.
            session.expireToken()
            problem.value = null
            false
        } catch (e: ApiException.Network) {
            problem.value = SyncProblem.OFFLINE
            false
        } catch (e: Exception) {
            problem.value = SyncProblem.SERVER_ERROR
            false
        } finally {
            running.value = false
        }
    }

    private suspend fun sendDeletions(kind: String, report: Report, alreadyGone: Set<Int>, delete: suspend (String) -> Unit) {
        for (remoteId in tq.selectByKind(kind).executeAsList()) {
            report.attempt {
                try {
                    delete(remoteId)
                } catch (e: ApiException.Http) {
                    if (e.status !in alreadyGone) throw e
                }
                tq.delete(kind, remoteId)
            }
        }
    }

    // Categories ---------------------------------------------------------------------------------

    private suspend fun syncCategories(report: Report) {
        // 409: built-in server categories cannot be deleted; nothing more to do.
        sendDeletions(SyncKind.CATEGORY, report, alreadyGone = setOf(404, 409)) { api.deleteCategory(it) }

        var remote = api.categories()
        linkCategories(remote)

        for (local in cq.selectPushable().executeAsList()) {
            report.attempt {
                val remoteId = local.remoteId
                val linked = remoteId?.let { id -> remote.firstOrNull { it.id == id } }
                when {
                    // Server defaults are read-only; local tweaks (e.g. expiry required) stay on the device.
                    linked?.isDefault == true -> cq.markClean(local.id, local.version)
                    remoteId != null && linked != null -> {
                        try {
                            api.updateCategory(remoteId, local.toRequest())
                        } catch (e: ApiException.Http) {
                            if (e.status == 409) cq.markClean(local.id, local.version) // name taken: keep server's
                            throw e
                        }
                        cq.markClean(local.id, local.version)
                    }
                    else -> {
                        // Never pushed, or deleted on the server while edited here: (re)create it.
                        val created = createCategory(local)
                        cq.linkRemote(created.id, local.id)
                        cq.markClean(local.id, local.version)
                        remote = remote + created
                    }
                }
            }
        }

        remote = api.categories()
        linkCategories(remote)
        for (r in remote) report.attempt { pullCategory(r) }

        // Deleted on the server by another device.
        val remoteIds = remote.map { it.id }.toSet()
        for (local in cq.selectAll().executeAsList()) {
            val remoteId = local.remoteId ?: continue
            if (remoteId in remoteIds || local.dirty != 0L) continue
            if (!local.isBuiltIn()) cq.deleteUnreferenced(local.id, local.id)
            // Still used by documents (or built in): keep it and create it again if needed.
            if (cq.selectById(local.id).executeAsOneOrNull() != null) cq.clearRemoteId(local.id)
        }
    }

    private suspend fun createCategory(local: DocumentCategories): CategoryDto = try {
        api.createCategory(local.toRequest())
    } catch (e: ApiException.Http) {
        if (e.status != 409) throw e
        // Created meanwhile on another device under the same name: use that one.
        api.categories().firstOrNull { r ->
            !r.isDefault && local.matches(r) && cq.selectByRemoteId(r.id).executeAsOneOrNull() == null
        } ?: throw e
    }

    /** Links local categories that have no server id to the server category of the same name. */
    private fun linkCategories(remote: List<CategoryDto>) {
        val locals = cq.selectAll().executeAsList()
        val taken = locals.mapNotNullTo(mutableSetOf()) { it.remoteId }
        // Server defaults first, so a built-in links to the shared default rather than a same-named copy.
        val candidates = remote.sortedBy { !it.isDefault }
        for (local in locals) {
            if (local.remoteId != null) continue
            val match = candidates.firstOrNull { it.id !in taken && local.matches(it) } ?: continue
            cq.linkRemote(match.id, local.id)
            taken += match.id
            if (match.isDefault) cq.markClean(local.id, local.version)
        }
    }

    private fun pullCategory(r: CategoryDto) {
        val local = cq.selectByRemoteId(r.id).executeAsOneOrNull()
        val color = hexToColor(r.color)
        val required = r.isExpiryDateRequired.toDb()
        val icon = r.icon.ifBlank { "folder" }
        when {
            local == null -> {
                // A name clash with an unrelated local category: leave it; its documents use the fallback.
                if (cq.selectByName(r.name).executeAsOneOrNull() == null) {
                    cq.insertFromRemote(r.name, icon, color, r.isDefault.toDb(), required, r.id)
                }
            }
            local.dirty != 0L || r.isDefault -> Unit
            local.isBuiltIn() -> {
                // Name, icon and colour of built-ins are fixed in the app; only the rule syncs.
                if (local.isExpiryDateRequired != required) cq.applyRemoteExpiryRequired(required, local.id)
            }
            local.name != r.name || local.icon != icon || local.color != color || local.isExpiryDateRequired != required ->
                cq.applyRemote(r.name, icon, color, required, local.id)
        }
    }

    // Documents ----------------------------------------------------------------------------------

    private suspend fun syncDocuments(report: Report) {
        sendDeletions(SyncKind.DOCUMENT, report, alreadyGone = setOf(404)) { remoteId ->
            // The server does not delete a document's files with it, so remove them first.
            api.attachments(remoteId).forEach { attachment ->
                try {
                    api.deleteAttachment(attachment.id)
                } catch (e: ApiException.Http) {
                    if (e.status != 404) throw e
                }
            }
            api.deleteDocument(remoteId)
        }

        val categoryRemoteIds = cq.selectAll().executeAsList().mapNotNull { c -> c.remoteId?.let { c.id to it } }.toMap()
        for (doc in dq.selectDirty().executeAsList()) {
            report.attempt { pushDocument(doc, categoryRemoteIds) }
        }

        val remoteDocs = api.documents(includeArchived = true)
        val categoryLocalIds = cq.selectAll().executeAsList().mapNotNull { c -> c.remoteId?.let { it to c.id } }.toMap()
        val fallbackCategory = cq.selectByName(FALLBACK_CATEGORY_KEY).executeAsOneOrNull()?.id
        val reminderDays = settings.current().defaultReminderDays
        for (r in remoteDocs) {
            report.attempt {
                val categoryId = categoryLocalIds[r.categoryId] ?: fallbackCategory ?: error("No category for ${r.id}")
                pullDocument(r, categoryId, reminderDays)
            }
        }

        // Deleted on the server by another device.
        val remoteIds = remoteDocs.map { it.id }.toSet()
        for (local in dq.selectSynced().executeAsList()) {
            if (local.remoteId in remoteIds) continue
            if (local.dirty == 0L) {
                val paths = aq.selectByDocument(local.id).executeAsList().map { it.filePath }
                dq.delete(local.id)
                paths.forEach { storage.deleteAttachment(it) }
            } else {
                // Edited here after it was deleted elsewhere: the edit wins, so it is created again.
                db.transaction {
                    dq.clearRemoteId(local.id)
                    aq.clearRemoteIdsForDocument(local.id)
                }
            }
        }
    }

    private suspend fun pushDocument(doc: Documents, categoryRemoteIds: Map<Long, String>) {
        val categoryRemoteId = categoryRemoteIds[doc.categoryId] ?: error("Category ${doc.categoryId} is not on the server yet")
        val body = doc.toRequest(categoryRemoteId)
        val updated = doc.remoteId?.let { remoteId ->
            try {
                api.updateDocument(remoteId, body)
            } catch (e: ApiException.Http) {
                if (e.status != 404) throw e
                null // deleted on the server meanwhile: create it again below
            }
        }
        val saved = updated ?: run {
            if (doc.remoteId != null) {
                db.transaction {
                    dq.clearRemoteId(doc.id)
                    aq.clearRemoteIdsForDocument(doc.id)
                }
            }
            val created = api.createDocument(body)
            if (dq.selectById(doc.id).executeAsOneOrNull() == null) {
                // Deleted here while the request was in flight: don't leave it on the server.
                api.deleteDocument(created.id)
                return
            }
            dq.setRemoteId(created.id, doc.id)
            // Create ignores renewalInProgress.
            if (body.renewalInProgress) api.updateDocument(created.id, body) else created
        }
        dq.markSynced(saved.updatedAt.toEpochMillisOrNull() ?: doc.updatedAt, doc.id, doc.updatedAt)
    }

    private fun pullDocument(r: DocumentDto, categoryId: Long, reminderDays: List<Int>) {
        val local = dq.selectByRemoteId(r.id).executeAsOneOrNull()
        val updatedAt = r.updatedAt.toEpochMillisOrNull() ?: dateProvider.nowMillis()
        val expiry = r.expiryDate.isoDateOrNull()
        if (local == null) {
            db.transaction {
                dq.insertFromRemote(
                    name = r.name,
                    documentNumber = r.documentNumber.nullIfBlank(),
                    categoryId = categoryId,
                    issuingAuthority = r.issuingAuthority.nullIfBlank(),
                    issueDate = r.issueDate.isoDateOrNull(),
                    expiryDate = expiry,
                    renewalDate = r.renewalDate.isoDateOrNull(),
                    description = r.description.orEmpty(),
                    notes = r.notes.orEmpty(),
                    renewalInProgress = r.renewalInProgress.toDb(),
                    createdAt = r.createdAt.toEpochMillisOrNull() ?: updatedAt,
                    updatedAt = updatedAt,
                    isArchived = r.isArchived.toDb(),
                    remoteId = r.id,
                )
                // Reminders are per device: new documents get this device's defaults.
                if (expiry != null) {
                    val id = dq.lastInsertId().executeAsOne()
                    reminderDays.distinct().forEach { db.documentReminderQueries.insert(id, it.toLong(), 1L) }
                }
            }
        } else if (local.dirty == 0L && local.updatedAt != updatedAt) {
            db.transaction {
                dq.updateFromRemote(
                    name = r.name,
                    documentNumber = r.documentNumber.nullIfBlank(),
                    categoryId = categoryId,
                    issuingAuthority = r.issuingAuthority.nullIfBlank(),
                    issueDate = r.issueDate.isoDateOrNull(),
                    expiryDate = expiry,
                    renewalDate = r.renewalDate.isoDateOrNull(),
                    description = r.description.orEmpty(),
                    notes = r.notes.orEmpty(),
                    renewalInProgress = r.renewalInProgress.toDb(),
                    isArchived = r.isArchived.toDb(),
                    updatedAt = updatedAt,
                    id = local.id,
                )
                val gainedExpiry = local.expiryDate == null && expiry != null
                if (gainedExpiry && db.documentReminderQueries.selectByDocument(local.id).executeAsList().isEmpty()) {
                    reminderDays.distinct().forEach { db.documentReminderQueries.insert(local.id, it.toLong(), 1L) }
                }
            }
        }
    }

    // Attachments --------------------------------------------------------------------------------

    private suspend fun syncAttachments(report: Report) {
        sendDeletions(SyncKind.ATTACHMENT, report, alreadyGone = setOf(404)) { api.deleteAttachment(it) }

        for (attachment in aq.selectPendingUpload().executeAsList()) {
            report.attempt {
                val documentRemoteId = dq.selectById(attachment.documentId).executeAsOneOrNull()?.remoteId ?: return@attempt
                val bytes = storage.readAttachment(attachment.filePath)
                val format = bytes?.let { UploadFormat.detect(it) }
                val isPdf = attachment.fileType == AttachmentType.PDF.name
                if (bytes == null || format == null || bytes.size > ApiConfig.MAX_UPLOAD_BYTES || isPdf != (format == UploadFormat.PDF)) {
                    // The server only accepts JPEG, PNG, WebP and PDF up to 20 MB: keep this file on the device only.
                    aq.markUploadFailed(attachment.id)
                    return@attempt
                }
                val uploaded = try {
                    api.uploadAttachment(
                        documentId = documentRemoteId,
                        fileName = uploadFileName(attachment.fileName, format),
                        mimeType = format.mime,
                        bytes = bytes,
                        fileType = attachment.fileType,
                    )
                } catch (e: ApiException.Http) {
                    if (e.status == 400 || e.status == 413) aq.markUploadFailed(attachment.id)
                    throw e
                }
                if (aq.selectById(attachment.id).executeAsOneOrNull() == null) {
                    api.deleteAttachment(uploaded.id) // removed here during the upload
                } else {
                    aq.setRemoteId(uploaded.id, attachment.id)
                }
            }
        }

        val deletedHere = tq.selectByKind(SyncKind.ATTACHMENT).executeAsList().toSet()
        for (doc in dq.selectSynced().executeAsList()) {
            val documentRemoteId = doc.remoteId
            report.attempt {
                val remote = try {
                    api.attachments(documentRemoteId)
                } catch (e: ApiException.Http) {
                    if (e.status == 404) return@attempt // deleted on the server; handled next run
                    throw e
                }
                for (r in remote) {
                    if (r.id in deletedHere || aq.selectByRemoteId(r.id).executeAsOneOrNull() != null) continue
                    report.attempt { download(doc.id, r) }
                }
                val remoteIds = remote.map { it.id }.toSet()
                for (local in aq.selectByDocument(doc.id).executeAsList()) {
                    if (local.remoteId != null && local.remoteId !in remoteIds) {
                        aq.delete(local.id)
                        storage.deleteAttachment(local.filePath)
                    }
                }
            }
        }
    }

    private suspend fun download(documentId: Long, r: AttachmentDto) {
        val bytes = api.download(api.attachmentUrl(r.id))
        val type = AttachmentType.entries.firstOrNull { it.name == r.fileType } ?: AttachmentType.IMAGE
        val extension = r.fileName.substringAfterLast('.', "").takeIf { it.length in 1..5 }
            ?: UploadFormat.detect(bytes)?.extension ?: "bin"
        val path = storage.saveAttachment(bytes, extension)
        try {
            aq.insertFromRemote(
                documentId = documentId,
                fileName = r.fileName.ifBlank { "attachment.$extension" },
                filePath = path,
                fileType = type.name,
                createdAt = r.createdAt.toEpochMillisOrNull() ?: dateProvider.nowMillis(),
                remoteId = r.id,
            )
        } catch (e: Exception) {
            storage.deleteAttachment(path)
            throw e
        }
    }
}

private fun Documents.toRequest(categoryRemoteId: String) = DocumentRequest(
    name = name,
    categoryId = categoryRemoteId,
    expiryDate = expiryDate.orEmpty(),
    documentNumber = documentNumber.orEmpty(),
    issuingAuthority = issuingAuthority.orEmpty(),
    issueDate = issueDate.orEmpty(),
    renewalDate = renewalDate.orEmpty(),
    description = description,
    notes = notes,
    renewalInProgress = renewalInProgress != 0L,
)

private fun String?.nullIfBlank(): String? = this?.trim()?.ifEmpty { null }

/** Keeps only valid yyyy-MM-dd dates. */
private fun String?.isoDateOrNull(): String? = this?.toLocalDateOrNull()?.toString()

/** File formats the server accepts, detected from content the same way the server does. */
enum class UploadFormat(val mime: String, val extension: String, val extensions: Set<String>) {
    JPEG("image/jpeg", "jpg", setOf("jpg", "jpeg")),
    PNG("image/png", "png", setOf("png")),
    WEBP("image/webp", "webp", setOf("webp")),
    PDF("application/pdf", "pdf", setOf("pdf"));

    companion object {
        fun detect(bytes: ByteArray): UploadFormat? = when {
            bytes.startsWith(0xFF, 0xD8, 0xFF) -> JPEG
            bytes.startsWith(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) -> PNG
            bytes.size >= 12 && bytes.ascii(0, 4) == "RIFF" && bytes.ascii(8, 4) == "WEBP" -> WEBP
            bytes.ascii(0, 5) == "%PDF-" -> PDF
            else -> null
        }

        private fun ByteArray.startsWith(vararg prefix: Int): Boolean =
            size >= prefix.size && prefix.indices.all { this[it] == prefix[it].toByte() }

        private fun ByteArray.ascii(from: Int, length: Int): String =
            if (size < from + length) "" else decodeToString(from, from + length)
    }
}

/** The server checks that the extension matches the content, so make sure it does. */
fun uploadFileName(original: String, format: UploadFormat): String {
    val base = original.substringAfterLast('/').substringAfterLast('\\')
    val extension = base.substringAfterLast('.', "").lowercase()
    val stem = (if ('.' in base) base.substringBeforeLast('.') else base)
        .filter { it.isLetterOrDigit() || it == '_' || it == '-' || it == ' ' }
        .trim().take(80).ifEmpty { "attachment" }
    return if (extension in format.extensions) "$stem.$extension" else "$stem.${format.extension}"
}
