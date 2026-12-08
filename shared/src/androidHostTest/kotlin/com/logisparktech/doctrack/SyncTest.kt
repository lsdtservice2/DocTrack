package com.logisparktech.doctrack

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.logisparktech.doctrack.core.common.DateProvider
import com.logisparktech.doctrack.core.notification.AccountReminderSettings
import com.logisparktech.doctrack.core.notification.NotificationScheduler
import com.logisparktech.doctrack.core.notification.ReminderSyncService
import com.logisparktech.doctrack.core.notification.ScheduledNotification
import com.logisparktech.doctrack.core.push.PushMessageHandler
import com.logisparktech.doctrack.core.push.PushPlatformInfo
import com.logisparktech.doctrack.core.push.PushRegistrar
import com.logisparktech.doctrack.core.push.PushTokenStore
import com.logisparktech.doctrack.core.storage.FileStorage
import com.logisparktech.doctrack.core.storage.newAttachmentName
import com.logisparktech.doctrack.data.remote.ApiEnvelope
import com.logisparktech.doctrack.data.remote.ApiJson
import com.logisparktech.doctrack.data.remote.AttachmentAccessDto
import com.logisparktech.doctrack.data.remote.AttachmentDto
import com.logisparktech.doctrack.data.remote.CategoryDto
import com.logisparktech.doctrack.data.remote.CategoryRequest
import com.logisparktech.doctrack.data.remote.DeviceRequest
import com.logisparktech.doctrack.data.remote.DocTrackApi
import com.logisparktech.doctrack.data.remote.DocumentDto
import com.logisparktech.doctrack.data.remote.DocumentRequest
import com.logisparktech.doctrack.data.remote.LoginRequest
import com.logisparktech.doctrack.data.remote.LoginResponse
import com.logisparktech.doctrack.data.remote.NotificationSettingsDto
import com.logisparktech.doctrack.data.remote.SendResultDto
import com.logisparktech.doctrack.data.remote.UnregisterDeviceRequest
import com.logisparktech.doctrack.data.remote.UpdateNotificationSettingsRequest
import com.logisparktech.doctrack.data.remote.UserDto
import com.logisparktech.doctrack.data.repository.SqlAttachmentRepository
import com.logisparktech.doctrack.data.repository.SqlCategoryRepository
import com.logisparktech.doctrack.data.repository.SqlDocumentRepository
import com.logisparktech.doctrack.data.repository.SqlReminderRepository
import com.logisparktech.doctrack.data.repository.SqlSettingsRepository
import com.logisparktech.doctrack.data.sync.AccountService
import com.logisparktech.doctrack.data.sync.SessionRepository
import com.logisparktech.doctrack.data.sync.SyncManager
import com.logisparktech.doctrack.db.DocTrackDatabase
import com.logisparktech.doctrack.domain.model.AttachmentType
import com.logisparktech.doctrack.domain.model.DocumentInput
import com.logisparktech.doctrack.domain.model.PickedFile
import com.logisparktech.doctrack.domain.model.SyncProblem
import com.logisparktech.doctrack.domain.usecase.AttachmentManager
import com.logisparktech.doctrack.domain.usecase.DeleteDocumentUseCase
import com.logisparktech.doctrack.domain.usecase.PendingAttachment
import com.logisparktech.doctrack.domain.usecase.RenewDocumentUseCase
import com.logisparktech.doctrack.domain.usecase.SaveDocumentUseCase
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.serialization.json.JsonElement
import java.io.IOException
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

private val JPEG = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3, 4, 5)
private val PNG = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 9, 9, 9)
private val GIF = "GIF89a-not-accepted".encodeToByteArray()

/** In-memory stand-in for the DocTrack API, following the real server's rules and response envelope. */
private class FakeDocTrackServer {
    val categories = mutableListOf(
        CategoryDto("def-passport", null, "Passport", "passport", "#2196F3", isDefault = true, isExpiryDateRequired = true),
        CategoryDto("def-national-id", null, "National ID", "id-card", "#9C27B0", isDefault = true, isExpiryDateRequired = false),
        CategoryDto("def-warranty", null, "Warranty", "shield", "#795548", isDefault = true, isExpiryDateRequired = true),
    )
    val documents = linkedMapOf<String, DocumentDto>()
    val attachments = linkedMapOf<String, AttachmentDto>()
    val files = mutableMapOf<String, ByteArray>()
    val requests = mutableListOf<String>()
    var offline = false
    var rejectToken = false
    /** Push devices registered per FCM token, and the account's reminder schedule (/notifications). */
    val devices = linkedMapOf<String, DeviceRequest>()
    var supportsDevices = true
    var reminderSettings = NotificationSettingsDto(true, listOf(30, 7, 1, 0), 9, "Asia/Kathmandu", isDefault = true)
    var testPushes = 0
    var downloadAuthHeaders = mutableListOf<String?>()
    private var ids = 0
    private var clock = 1_800_000_000_000L

    fun newId(prefix: String) = "$prefix-${++ids}"
    fun now(): String {
        clock += 1_000
        return Instant.fromEpochMilliseconds(clock).toString()
    }

    /** Simulates another device editing a document. */
    fun editDocument(id: String, transform: (DocumentDto) -> DocumentDto) {
        documents[id] = transform(documents.getValue(id)).copy(updatedAt = now())
    }

    val engine = MockEngine { request -> handle(request) }

    private suspend fun MockRequestHandleScope.handle(request: HttpRequestData): HttpResponseData {
        if (offline) throw IOException("Network is unreachable")
        if (request.url.host == "files.test") {
            downloadAuthHeaders += request.headers[HttpHeaders.Authorization]
            return respond(files.getValue(request.url.encodedPath.removePrefix("/")), HttpStatusCode.OK)
        }
        val path = request.url.encodedPath.removePrefix("/api/v1/")
        val method = request.method.value
        requests += "$method $path"
        val body = request.body.toByteArray()

        if (path == "auth/login") {
            val login = ApiJson.decodeFromString<LoginRequest>(body.decodeToString())
            val userId = if (login.email == "ram@example.com") "user-1" else "user-2"
            return ok(LoginResponse("token-$userId", "2030-01-01T00:00:00Z", UserDto(userId, "Ram", "Sharma", login.email)))
        }
        val token = request.headers[HttpHeaders.Authorization]
        if (rejectToken || token == null || !token.startsWith("Bearer token-")) return error(401, "Invalid or expired token")

        val parts = path.split('/')
        return when {
            method == "GET" && path == "categories" -> ok(categories.toList())
            method == "POST" && path == "categories" -> {
                val req = ApiJson.decodeFromString<CategoryRequest>(body.decodeToString())
                if (categories.any { !it.isDefault && it.name.equals(req.name, ignoreCase = true) }) return error(409, "exists")
                val created = CategoryDto(newId("cat"), "user-1", req.name, req.icon, req.color, false, req.isExpiryDateRequired)
                categories += created
                ok(created, HttpStatusCode.Created)
            }
            method == "PATCH" && parts[0] == "categories" -> {
                val index = categories.indexOfFirst { it.id == parts[1] }
                if (index < 0) return error(404, "Category not found")
                if (categories[index].isDefault) return error(409, "default")
                val req = ApiJson.decodeFromString<CategoryRequest>(body.decodeToString())
                categories[index] = categories[index].copy(name = req.name, icon = req.icon, color = req.color, isExpiryDateRequired = req.isExpiryDateRequired)
                okEmpty()
            }
            method == "DELETE" && parts[0] == "categories" -> {
                val target = categories.firstOrNull { it.id == parts[1] } ?: return error(404, "Category not found")
                if (target.isDefault) return error(409, "default")
                categories.remove(target)
                okEmpty()
            }
            method == "GET" && path == "documents" -> ok(documents.values.toList())
            method == "POST" && path == "documents" -> {
                val req = ApiJson.decodeFromString<DocumentRequest>(body.decodeToString())
                val category = categories.firstOrNull { it.id == req.categoryId } ?: return error(404, "category not found")
                if (category.isExpiryDateRequired && req.expiryDate.isEmpty()) return error(400, "expiry date is required for this category")
                val time = now()
                // Like the server, create ignores renewalInProgress.
                val created = req.toDto(newId("doc"), time, time).copy(renewalInProgress = false)
                documents[created.id] = created
                ok(created, HttpStatusCode.Created)
            }
            method == "PATCH" && parts[0] == "documents" && parts.size == 2 -> {
                val existing = documents[parts[1]] ?: return error(404, "document not found")
                val req = ApiJson.decodeFromString<DocumentRequest>(body.decodeToString())
                val updated = req.toDto(existing.id, existing.createdAt!!, now())
                documents[existing.id] = updated
                ok(updated)
            }
            method == "DELETE" && parts[0] == "documents" && parts.size == 2 -> {
                documents.remove(parts[1]) ?: return error(404, "document not found")
                okEmpty()
            }
            method == "GET" && parts[0] == "documents" && parts.getOrNull(2) == "attachments" -> {
                if (parts[1] !in documents) return error(404, "document not found")
                ok(attachments.values.filter { it.documentId == parts[1] })
            }
            method == "POST" && parts[0] == "documents" && parts.getOrNull(2) == "attachments" -> {
                if (parts[1] !in documents) return error(404, "document not found")
                val boundary = request.body.contentType!!.parameter("boundary")!!
                val form = parseMultipart(body, boundary)
                val (fileName, bytes) = form.getValue("file")
                val created = AttachmentDto(newId("att"), parts[1], fileName!!, form.getValue("fileType").second.decodeToString(), "image/jpeg", bytes.size.toLong(), now())
                attachments[created.id] = created
                files[created.id] = bytes
                ok(created, HttpStatusCode.Created)
            }
            method == "GET" && parts[0] == "attachments" && parts.getOrNull(2) == "url" -> {
                if (parts[1] !in attachments) return error(404, "Attachment not found")
                ok(AttachmentAccessDto(parts[1], "https://files.test/${parts[1]}"))
            }
            method == "DELETE" && parts[0] == "attachments" -> {
                attachments.remove(parts[1]) ?: return error(404, "Attachment not found")
                files.remove(parts[1])
                okEmpty()
            }
            supportsDevices && method == "POST" && path == "notifications/devices" -> {
                val req = ApiJson.decodeFromString<DeviceRequest>(body.decodeToString())
                if (req.platform !in setOf("android", "ios", "web")) return error(400, "INVALID_PLATFORM")
                devices[req.token] = req
                okEmpty()
            }
            supportsDevices && method == "DELETE" && path == "notifications/devices" -> {
                devices.remove(ApiJson.decodeFromString<UnregisterDeviceRequest>(body.decodeToString()).token)
                okEmpty()
            }
            method == "GET" && path == "notifications/settings" -> ok(reminderSettings)
            method == "PATCH" && path == "notifications/settings" -> {
                val req = ApiJson.decodeFromString<UpdateNotificationSettingsRequest>(body.decodeToString())
                val days = req.reminderDays
                if (days != null && (days.isEmpty() || days.size > 10 || days.any { it !in 0..365 })) {
                    return error(400, "INVALID_REMINDER_DAYS")
                }
                if (req.reminderHour != null && req.reminderHour !in 0..23) return error(400, "INVALID_REMINDER_HOUR")
                reminderSettings = reminderSettings.copy(
                    enabled = req.enabled ?: reminderSettings.enabled,
                    reminderDays = days?.distinct()?.sortedDescending() ?: reminderSettings.reminderDays,
                    reminderHour = req.reminderHour ?: reminderSettings.reminderHour,
                    timezone = req.timezone ?: reminderSettings.timezone,
                    isDefault = false,
                )
                ok(reminderSettings)
            }
            method == "POST" && path == "notifications/test" -> {
                if (devices.isEmpty()) return error(404, "NO_DEVICES")
                testPushes++
                ok(SendResultDto(devices.size))
            }
            else -> error(404, "No route $method $path")
        }
    }

    private fun DocumentRequest.toDto(id: String, createdAt: String, updatedAt: String) = DocumentDto(
        id = id, categoryId = categoryId, name = name, expiryDate = expiryDate.ifEmpty { null },
        documentNumber = documentNumber.ifEmpty { null }, issuingAuthority = issuingAuthority.ifEmpty { null },
        issueDate = issueDate.ifEmpty { null }, renewalDate = renewalDate.ifEmpty { null },
        description = description.ifEmpty { null }, notes = notes.ifEmpty { null },
        renewalInProgress = renewalInProgress, createdAt = createdAt, updatedAt = updatedAt,
    )

    private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")

    private inline fun <reified T> MockRequestHandleScope.ok(data: T, status: HttpStatusCode = HttpStatusCode.OK) =
        respond(ApiJson.encodeToString(ApiEnvelope(success = true, message = "ok", data = data)), status, jsonHeaders)

    private fun MockRequestHandleScope.okEmpty() =
        respond("""{"success":true,"message":"ok","data":null}""", HttpStatusCode.OK, jsonHeaders)

    private fun MockRequestHandleScope.error(status: Int, message: String) =
        respond(ApiJson.encodeToString(ApiEnvelope<JsonElement>(success = false, message = message, error = "ERR")), HttpStatusCode.fromValue(status), jsonHeaders)

    /** name -> (filename, content) */
    private fun parseMultipart(body: ByteArray, boundary: String): Map<String, Pair<String?, ByteArray>> {
        val text = String(body, Charsets.ISO_8859_1)
        return text.split("--$boundary").drop(1).filter { !it.startsWith("--") }.associate { raw ->
            val part = raw.removePrefix("\r\n")
            val headerEnd = part.indexOf("\r\n\r\n")
            val headers = part.substring(0, headerEnd)
            val content = part.substring(headerEnd + 4).removeSuffix("\r\n")
            val name = Regex("""name="?([^";\r\n]+)"?""").find(headers)!!.groupValues[1]
            val fileName = Regex("""filename="([^"]*)"""").find(headers)?.groupValues?.get(1)
            name to (fileName to content.toByteArray(Charsets.ISO_8859_1))
        }
    }
}

private class SyncTestDates : DateProvider {
    var millis = 1_750_000_000_000L
    override fun today() = LocalDate(2025, 6, 15)
    override fun nowMillis() = millis++
    override fun timeZone() = TimeZone.UTC
}

private class SyncTestStorage : FileStorage {
    val files = linkedMapOf<String, ByteArray>()
    override suspend fun saveAttachment(bytes: ByteArray, extension: String) = newAttachmentName(extension).also { files[it] = bytes }
    override suspend fun writeAttachment(relativePath: String, bytes: ByteArray) { files[relativePath] = bytes }
    override suspend fun readAttachment(relativePath: String) = files[relativePath]
    override suspend fun deleteAttachment(relativePath: String) { files.remove(relativePath) }
    override suspend fun listAttachments() = files.keys.toList()
    override fun absoluteAttachmentPath(relativePath: String) = "/mem/$relativePath"
    override suspend fun writeTempFile(name: String, bytes: ByteArray) = "/tmp/$name"
    override suspend fun writeSafetyBackup(bytes: ByteArray) {}
}

private class SyncEnv(
    val server: FakeDocTrackServer = FakeDocTrackServer(),
    client: HttpClient = HttpClient(server.engine) {
        expectSuccess = false
        install(ContentNegotiation) { json(ApiJson) }
    },
) {
    val db = DocTrackDatabase(
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY, Properties().apply { put("foreign_keys", "true") }, DocTrackDatabase.Schema)
    )
    val dates = SyncTestDates()
    val storage = SyncTestStorage()
    val session = SessionRepository(db)
    val pushTokens = PushTokenStore()
    val api = DocTrackApi(client, credentials = { session.credentials() })
    val sync = SyncManager(db, api, session, storage, SqlSettingsRepository(db), dates)
    val push = PushRegistrar(api, session, pushTokens, PushPlatformInfo("android"))
    val settings = SqlSettingsRepository(db)
    val accountReminders = AccountReminderSettings(api, session, settings, dates)
    val pushHandler = PushMessageHandler(db, sync, CoroutineScope(SupervisorJob()))
    val accounts = AccountService(api, session, sync, db, storage, push)
    val documents = SqlDocumentRepository(db, dates)
    val categories = SqlCategoryRepository(db)
    val attachments = SqlAttachmentRepository(db, dates)
    val attachmentManager = AttachmentManager(attachments, storage)
    val save = SaveDocumentUseCase(documents, attachmentManager, categories)
    val delete = DeleteDocumentUseCase(documents, storage)
    val renew = RenewDocumentUseCase(documents)

    suspend fun categoryId(name: String) = categories.getCategories().first { it.name == name }.id
    suspend fun signIn(email: String = "ram@example.com") = accounts.signIn("192.168.1.222:1234", email, "secret123")
    fun row(id: Long) = db.documentQueries.selectById(id).executeAsOne()
}

private fun docInput(name: String, categoryId: Long, expiry: LocalDate?) = DocumentInput(
    name = name, documentNumber = "N-1", categoryId = categoryId, issuingAuthority = "DoTM",
    issueDate = LocalDate(2020, 1, 1), expiryDate = expiry, renewalDate = null,
    description = "desc", notes = "", renewalInProgress = false,
)

class SyncTest {

    @Test
    fun firstSyncUploadsExistingLocalDataAndLinksBuiltInCategories() = runTest {
        val env = SyncEnv()
        val passportDoc = env.save(null, docInput("My passport", env.categoryId("passport"), LocalDate(2030, 1, 1)), listOf(30), emptyList(), emptyList())
        val citizenshipDoc = env.save(
            null, docInput("Citizenship", env.categoryId("citizenship"), LocalDate(2040, 1, 1)), emptyList(),
            listOf(PendingAttachment(PickedFile("front photo.jpeg", JPEG, "image/jpeg"), AttachmentType.FRONT_IMAGE)), emptyList(),
        )

        env.signIn()
        assertTrue(env.sync.syncOnce())

        val server = env.server
        assertEquals(2, server.documents.size)
        // The built-in passport category maps onto the server's shared default...
        assertEquals("def-passport", server.documents.values.single { it.name == "My passport" }.categoryId)
        // ...one the server doesn't have is created as the user's own, under its English name.
        val citizenship = server.categories.single { it.name == "Citizenship Certificate" }
        assertFalse(citizenship.isDefault)
        assertEquals(citizenship.id, server.documents.values.single { it.name == "Citizenship" }.categoryId)
        // Unused built-ins are not uploaded.
        assertEquals(4, server.categories.size)

        val uploaded = server.attachments.values.single()
        assertEquals("FRONT_IMAGE", uploaded.fileType)
        assertEquals("front photo.jpeg", uploaded.fileName)
        assertContentEquals(JPEG, server.files.getValue(uploaded.id))

        assertNotNull(env.row(passportDoc).remoteId)
        assertNotNull(env.row(citizenshipDoc).remoteId)
        assertEquals(0, env.sync.pendingChanges.first())
        assertEquals("http://192.168.1.222:1234/api/v1", env.session.current().serverUrl)
        // Server defaults the app doesn't have show up as categories (displayed by name).
        assertTrue(env.categories.getCategories().any { it.name == "Warranty" && it.isDefault })
    }

    @Test
    fun pullsDocumentsAndFilesCreatedOnAnotherDevice() = runTest {
        val server = FakeDocTrackServer()
        server.categories += CategoryDto("cat-bike", "user-1", "Bike papers", "bike", "#123456", false, true)
        server.documents["doc-x"] = DocumentDto(
            id = "doc-x", categoryId = "cat-bike", name = "Bike bluebook", expiryDate = "2031-05-01",
            issueDate = "2021-05-01", createdAt = "2026-12-01T10:00:00Z", updatedAt = "2026-12-01T10:00:00Z",
        )
        server.attachments["att-x"] = AttachmentDto("att-x", "doc-x", "scan.png", "IMAGE", "image/png", PNG.size.toLong(), "2026-12-01T10:00:00Z")
        server.files["att-x"] = PNG
        val env = SyncEnv(server)

        env.signIn()
        assertTrue(env.sync.syncOnce())

        val doc = env.documents.observeDocuments().first().single()
        assertEquals("Bike bluebook", doc.name)
        assertEquals(LocalDate(2031, 5, 1), doc.expiryDate)
        assertEquals("Bike papers", doc.category.name)
        assertEquals(0xFF123456, doc.category.color)
        // Reminders are per device: pulled documents get this device's defaults.
        assertEquals(6, env.db.documentReminderQueries.selectByDocument(doc.id).executeAsList().size)

        val attachment = env.attachments.getAttachments(doc.id).single()
        assertEquals("scan.png", attachment.fileName)
        assertContentEquals(PNG, env.storage.files.getValue(attachment.filePath))
        // The API token is never sent to the file storage host.
        assertEquals(listOf<String?>(null), server.downloadAuthHeaders)

        // A second sync changes nothing.
        val before = server.requests.count { !it.startsWith("GET") }
        assertTrue(env.sync.syncOnce())
        assertEquals(before, server.requests.count { !it.startsWith("GET") })
        assertEquals(1, env.attachments.getAttachments(doc.id).size)
    }

    @Test
    fun localEditsRenewalsAndDeletionsReachTheServer() = runTest {
        val env = SyncEnv()
        env.signIn()
        val id = env.save(
            null, docInput("Licence", env.categoryId("passport"), LocalDate(2026, 1, 1)), listOf(7),
            listOf(PendingAttachment(PickedFile("a.jpg", JPEG, "image/jpeg"), AttachmentType.IMAGE)), emptyList(),
        )
        assertTrue(env.sync.syncOnce())
        val remoteId = env.row(id).remoteId!!

        env.save(id, docInput("Licence (new)", env.categoryId("passport"), LocalDate(2026, 1, 1)).copy(renewalInProgress = true), listOf(7), emptyList(), emptyList())
        assertEquals(1, env.sync.pendingChanges.first())
        assertTrue(env.sync.syncOnce())
        assertEquals("Licence (new)", env.server.documents.getValue(remoteId).name)
        assertTrue(env.server.documents.getValue(remoteId).renewalInProgress)

        env.renew(id, LocalDate(2026, 1, 1), LocalDate(2036, 1, 1), LocalDate(2025, 12, 20), "")
        assertTrue(env.sync.syncOnce())
        assertEquals("2036-01-01", env.server.documents.getValue(remoteId).expiryDate)
        assertFalse(env.server.documents.getValue(remoteId).renewalInProgress)

        env.delete(id)
        assertEquals(1, env.sync.pendingChanges.first()) // the pending server deletion
        assertTrue(env.sync.syncOnce())
        assertTrue(env.server.documents.isEmpty())
        // The server doesn't cascade, so the app removes the files too.
        assertTrue(env.server.attachments.isEmpty())
        assertEquals(0, env.sync.pendingChanges.first())
    }

    @Test
    fun serverEditsAndDeletionsArePulled() = runTest {
        val env = SyncEnv()
        env.signIn()
        val id = env.save(
            null, docInput("Insurance", env.categoryId("passport"), LocalDate(2027, 3, 1)), listOf(7),
            listOf(PendingAttachment(PickedFile("a.jpg", JPEG, "image/jpeg"), AttachmentType.IMAGE)), emptyList(),
        )
        assertTrue(env.sync.syncOnce())
        val remoteId = env.row(id).remoteId!!

        env.server.editDocument(remoteId) { it.copy(name = "Insurance (renewed)", expiryDate = "2028-03-01") }
        assertTrue(env.sync.syncOnce())
        val updated = env.documents.getDocument(id)!!
        assertEquals("Insurance (renewed)", updated.name)
        assertEquals(LocalDate(2028, 3, 1), updated.expiryDate)
        assertEquals(0, env.sync.pendingChanges.first())

        env.server.documents.remove(remoteId)
        env.server.attachments.clear()
        assertTrue(env.sync.syncOnce())
        assertNull(env.documents.getDocument(id))
        assertTrue(env.storage.files.isEmpty())
    }

    @Test
    fun unsavedLocalEditWinsOverServerDeletion() = runTest {
        val env = SyncEnv()
        env.signIn()
        val id = env.save(null, docInput("Visa", env.categoryId("passport"), LocalDate(2027, 3, 1)), emptyList(), emptyList(), emptyList())
        assertTrue(env.sync.syncOnce())
        val first = env.row(id).remoteId!!

        env.server.documents.remove(first)
        env.save(id, docInput("Visa (edited)", env.categoryId("passport"), LocalDate(2027, 3, 1)), emptyList(), emptyList(), emptyList())
        assertTrue(env.sync.syncOnce())

        val recreated = env.server.documents.values.single()
        assertEquals("Visa (edited)", recreated.name)
        assertEquals(recreated.id, env.row(id).remoteId)
    }

    @Test
    fun expiredSessionKeepsLocalDataUntilTheSameAccountSignsInAgain() = runTest {
        val env = SyncEnv()
        env.signIn()
        val id = env.save(null, docInput("ID", env.categoryId("passport"), LocalDate(2030, 1, 1)), emptyList(), emptyList(), emptyList())
        assertTrue(env.sync.syncOnce())

        env.server.rejectToken = true
        env.save(id, docInput("ID (edited offline)", env.categoryId("passport"), LocalDate(2030, 1, 1)), emptyList(), emptyList(), emptyList())
        assertFalse(env.sync.syncOnce())
        val expired = env.session.current()
        assertTrue(expired.isExpired)
        assertFalse(expired.isSignedIn)
        assertEquals(1L, env.row(id).dirty)

        env.server.rejectToken = false
        env.signIn()
        assertTrue(env.sync.syncOnce())
        assertEquals("ID (edited offline)", env.server.documents.values.single().name)
    }

    @Test
    fun signingInToAnotherAccountClearsThePreviousAccountsData() = runTest {
        val env = SyncEnv()
        env.signIn("ram@example.com")
        env.save(null, docInput("Ram's passport", env.categoryId("passport"), LocalDate(2030, 1, 1)), emptyList(), emptyList(), emptyList())
        assertTrue(env.sync.syncOnce())
        env.server.rejectToken = true
        assertFalse(env.sync.syncOnce())
        env.server.rejectToken = false

        env.server.documents.clear() // the other account has nothing yet
        env.signIn("sita@example.com")
        assertTrue(env.documents.observeDocuments().first().isEmpty())
        assertEquals("user-2", env.session.current().account?.userId)
    }

    @Test
    fun offlineChangesStayPendingAndSyncLater() = runTest {
        val env = SyncEnv()
        env.signIn()
        env.server.offline = true
        env.save(null, docInput("Offline doc", env.categoryId("passport"), LocalDate(2030, 1, 1)), emptyList(), emptyList(), emptyList())

        assertFalse(env.sync.syncOnce())
        val status = env.sync.status.first()
        assertEquals(SyncProblem.OFFLINE, status.problem)
        assertTrue(status.pending > 0)
        assertTrue(env.session.current().isSignedIn) // being offline is not a reason to sign out

        env.server.offline = false
        assertTrue(env.sync.syncOnce())
        assertEquals("Offline doc", env.server.documents.values.single().name)
        assertNull(env.sync.status.first().problem)
    }

    @Test
    fun filesTheServerRejectsStayOnTheDevice() = runTest {
        val env = SyncEnv()
        env.signIn()
        val id = env.save(
            null, docInput("Card", env.categoryId("passport"), LocalDate(2030, 1, 1)), emptyList(),
            listOf(PendingAttachment(PickedFile("card.gif", GIF, "image/gif"), AttachmentType.IMAGE)), emptyList(),
        )
        assertTrue(env.sync.syncOnce())

        assertTrue(env.server.attachments.isEmpty())
        val local = env.db.documentAttachmentQueries.selectByDocument(id).executeAsOne()
        assertEquals(1L, local.uploadFailed)
        assertEquals(0, env.sync.pendingChanges.first())
        // And the next pull doesn't treat the local-only file as deleted on the server.
        assertTrue(env.sync.syncOnce())
        assertEquals(1, env.attachments.getAttachments(id).size)
    }

    @Test
    fun customCategoriesSyncBothWays() = runTest {
        val env = SyncEnv()
        env.signIn()
        val local = env.categories.add("Tax papers", "receipt", 0xFF00AA00, isExpiryDateRequired = false)
        assertTrue(env.sync.syncOnce())
        val remote = env.server.categories.single { it.name == "Tax papers" }
        assertEquals("#00AA00", remote.color)
        assertFalse(remote.isExpiryDateRequired)

        env.categories.update(local, "Taxes", "receipt", 0xFF00AA00, isExpiryDateRequired = true)
        assertTrue(env.sync.syncOnce())
        assertEquals("Taxes", env.server.categories.single { it.id == remote.id }.name)

        env.categories.delete(local)
        assertTrue(env.sync.syncOnce())
        assertTrue(env.server.categories.none { it.id == remote.id })
    }

    @Test
    fun signOutRemovesTheAccountsDataFromTheDevice() = runTest {
        val env = SyncEnv()
        env.signIn()
        env.categories.add("Tax papers", "receipt", 0xFF00AA00)
        env.save(
            null, docInput("Passport", env.categoryId("passport"), LocalDate(2030, 1, 1)), listOf(30),
            listOf(PendingAttachment(PickedFile("p.jpg", JPEG, "image/jpeg"), AttachmentType.IMAGE)), emptyList(),
        )

        env.accounts.signOut()

        assertTrue(env.documents.observeDocuments().first().isEmpty())
        assertTrue(env.storage.files.isEmpty())
        assertEquals(14, env.categories.getCategories().size)
        assertTrue(env.categories.getCategories().all { it.isDefault })
        assertNull(env.session.current().account)
        assertEquals("ram@example.com", env.session.current().lastEmail)
        // Everything was pushed before the device was cleared.
        assertEquals(1, env.server.documents.size)
        assertEquals(1, env.server.attachments.size)
    }

    // Push notifications ---------------------------------------------------------------------------

    @Test
    fun pushTokenIsRegisteredForTheSignedInAccount() = runTest {
        val env = SyncEnv()
        env.pushTokens.set("fcm-token-1")
        assertEquals(PushRegistrar.Result.NOTHING_TO_DO, env.push.register()) // nobody signed in yet

        env.signIn()
        assertEquals(PushRegistrar.Result.REGISTERED, env.push.register())
        assertEquals("android", env.server.devices.getValue("fcm-token-1").platform)

        assertEquals(AccountReminderSettings.TestResult.SENT, env.accountReminders.sendTest())
        assertEquals(1, env.server.testPushes)
    }

    @Test
    fun testNotificationReportsWhenNoDeviceIsRegistered() = runTest {
        val env = SyncEnv()
        env.signIn()
        assertEquals(AccountReminderSettings.TestResult.NO_DEVICES, env.accountReminders.sendTest())
    }

    @Test
    fun newAccountGetsThisDevicesReminderScheduleAndTimeZone() = runTest {
        val env = SyncEnv()
        env.settings.update { it.copy(defaultReminderDays = listOf(0, 60, 7, 7), reminderHour = 8) }
        env.signIn()

        assertEquals(true, env.accountReminders.pull())
        val remote = env.server.reminderSettings
        assertEquals(listOf(60, 7, 0), remote.reminderDays)
        assertEquals(8, remote.reminderHour)
        assertEquals("UTC", remote.timezone)
        assertTrue(remote.enabled)
        assertFalse(remote.isDefault)
    }

    @Test
    fun savedAccountScheduleIsAdoptedOnSignIn() = runTest {
        val env = SyncEnv()
        env.server.reminderSettings = NotificationSettingsDto(true, listOf(14, 3, 0), 18, "UTC", isDefault = false)
        env.signIn()

        assertEquals(true, env.accountReminders.pull())
        val local = env.settings.current()
        assertEquals(listOf(14, 3, 0), local.defaultReminderDays)
        assertEquals(18, local.reminderHour)

        // Reminders turned off for the account: no days on this device either.
        env.server.reminderSettings = env.server.reminderSettings.copy(enabled = false)
        env.accountReminders.pull()
        assertEquals(emptyList(), env.settings.current().defaultReminderDays)
    }

    @Test
    fun signedInDevicesLeaveExpiryRemindersToTheServer() = runTest {
        val env = SyncEnv()
        val scheduler = RecordingScheduler()
        val reminders = ReminderSyncService(
            env.documents, SqlReminderRepository(env.db), env.settings, scheduler, env.dates,
            serverManaged = env.accountReminders.serverManaged,
        )
        env.save(null, docInput("Passport", env.categoryId("passport"), LocalDate(2030, 1, 1)), listOf(30, 7), emptyList(), emptyList())

        reminders.resync()
        assertEquals(2, scheduler.scheduled.size) // signed out: scheduled on the device

        env.signIn()
        reminders.resync()
        assertEquals(emptyList(), scheduler.scheduled) // signed in: the server sends them
        // The upcoming list shows the account's days for every document instead.
        assertEquals(
            AccountReminderSettings.serverReminderDays(env.settings.current().defaultReminderDays),
            reminders.upcoming().first().map { it.daysBefore }.sortedDescending(),
        )
    }

    @Test
    fun signingOutStopsPushesToThisDevice() = runTest {
        val env = SyncEnv()
        env.pushTokens.set("fcm-token-1")
        env.signIn()
        env.push.register()
        assertTrue("fcm-token-1" in env.server.devices)

        realTime { env.accounts.signOut() }
        assertTrue(env.server.devices.isEmpty())
    }

    @Test
    fun pushRegistrationRetriesOfflineAndStopsWhenTheServerHasNoDeviceEndpoint() = runTest {
        val env = SyncEnv()
        env.pushTokens.set("fcm-token-1")
        env.signIn()

        env.server.offline = true
        assertEquals(PushRegistrar.Result.RETRY, env.push.register())
        env.server.offline = false

        env.server.supportsDevices = false
        assertEquals(PushRegistrar.Result.NOTHING_TO_DO, env.push.register())
    }

    @Test
    fun documentAlertForADocumentNotOnThisDeviceYetIsPulledAndOpened() = runTest {
        val env = SyncEnv()
        env.signIn()
        assertTrue(env.sync.syncOnce())
        // Created on another device after this one last synced.
        val time = env.server.now()
        env.server.documents["doc-remote"] = DocumentDto(
            id = "doc-remote", categoryId = "def-passport", name = "Pushed passport",
            expiryDate = "2030-01-01", createdAt = time, updatedAt = time,
        )

        val localId = realTime { env.pushHandler.resolveDocument("doc-remote") }
        assertNotNull(localId)
        assertEquals("Pushed passport", env.row(localId).name)
        assertNull(realTime { env.pushHandler.resolveDocument("doc-unknown") })
    }

    private class RecordingScheduler : NotificationScheduler {
        var scheduled: List<ScheduledNotification> = emptyList()
        override val maxPending = 64
        override suspend fun hasPermission() = true
        override suspend fun replaceAll(notifications: List<ScheduledNotification>) { scheduled = notifications }
    }

    /** Runs [block] on a real dispatcher: the push code's timeouts would expire at once on runTest's virtual clock. */
    private suspend fun <T> realTime(block: suspend () -> T): T = withContext(Dispatchers.Default) { block() }
}

/** A real 1x1 PNG: Cloudinary rejects files that only look like images. */
@OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
private val REAL_PNG = kotlin.io.encoding.Base64.decode(
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg=="
)

/**
 * End-to-end check against a running DocTrack API. Skipped unless DOCTRACK_LIVE_URL is set, e.g.
 * DOCTRACK_LIVE_URL=http://192.168.1.222:1234/api/v1 ./gradlew :shared:testAndroidHostTest --tests '*LiveServerSyncTest*'
 * Registers a throwaway account (the API cannot delete users) and removes the data it creates.
 */
class LiveServerSyncTest {
    @Test
    fun twoDevicesSyncThroughTheRealServer() = runTest(timeout = kotlin.time.Duration.parse("2m")) {
        val url = System.getenv("DOCTRACK_LIVE_URL") ?: return@runTest
        val email = "doctrack-sync-check-${System.currentTimeMillis()}@example.com"
        val password = "SyncCheck-12345"
        val phone = SyncEnv(client = com.logisparktech.doctrack.data.remote.createHttpClient())
        val tablet = SyncEnv(client = com.logisparktech.doctrack.data.remote.createHttpClient())

        phone.accounts.register(url, "Sync", "Check", email, password, "")
        val customCategory = phone.categories.add("Sync check", "key", 0xFF336699, isExpiryDateRequired = false)
        val passportDoc = phone.save(
            null, docInput("Live passport", phone.categoryId("passport"), LocalDate(2031, 2, 3)), listOf(30),
            listOf(PendingAttachment(PickedFile("front.png", REAL_PNG, "image/png"), AttachmentType.FRONT_IMAGE)), emptyList(),
        )
        val customDoc = phone.save(null, docInput("Live custom", customCategory, null), emptyList(), emptyList(), emptyList())
        assertTrue(phone.sync.syncOnce(), "phone push")
        assertEquals(0, phone.sync.pendingChanges.first())

        tablet.accounts.signIn(url, email, password)
        assertTrue(tablet.sync.syncOnce(), "tablet pull")
        val pulled = tablet.documents.observeDocuments().first()
        assertEquals(setOf("Live passport", "Live custom"), pulled.map { it.name }.toSet())
        val pulledPassport = pulled.single { it.name == "Live passport" }
        assertEquals(LocalDate(2031, 2, 3), pulledPassport.expiryDate)
        assertEquals("passport", pulledPassport.category.name)
        assertEquals("Sync check", pulled.single { it.name == "Live custom" }.category.name)
        val file = tablet.attachments.getAttachments(pulledPassport.id).single()
        assertEquals(AttachmentType.FRONT_IMAGE, file.type)
        assertContentEquals(REAL_PNG, tablet.storage.files.getValue(file.filePath))

        tablet.save(
            pulledPassport.id, docInput("Live passport (renewed)", tablet.categoryId("passport"), LocalDate(2041, 2, 3)),
            listOf(30), emptyList(), emptyList(),
        )
        assertTrue(tablet.sync.syncOnce(), "tablet push")
        assertTrue(phone.sync.syncOnce(), "phone pull")
        assertEquals("Live passport (renewed)", phone.documents.getDocument(passportDoc)!!.name)
        assertEquals(LocalDate(2041, 2, 3), phone.documents.getDocument(passportDoc)!!.expiryDate)

        // Clean up everything this test created on the server.
        phone.delete(passportDoc)
        phone.delete(customDoc)
        phone.categories.delete(customCategory)
        assertTrue(phone.sync.syncOnce(), "phone cleanup")
        assertTrue(phone.api.documents().isEmpty())
        assertTrue(phone.api.categories().none { !it.isDefault })
        assertTrue(tablet.sync.syncOnce(), "tablet sees deletions")
        assertTrue(tablet.documents.observeDocuments().first().isEmpty())
    }

    @Test
    fun notificationEndpointsMatchTheRealServer() = runTest(timeout = kotlin.time.Duration.parse("1m")) {
        val url = System.getenv("DOCTRACK_LIVE_URL") ?: return@runTest
        val env = SyncEnv(client = com.logisparktech.doctrack.data.remote.createHttpClient())
        env.accounts.register(url, "Push", "Check", "doctrack-push-check-${System.currentTimeMillis()}@example.com", "PushCheck-12345", "")

        // A made-up token: the server stores it, but FCM would reject a send, so no test push here.
        env.pushTokens.set("doctrack-live-check-${System.currentTimeMillis()}")
        assertEquals(PushRegistrar.Result.REGISTERED, env.push.register())

        assertTrue(env.api.notificationSettings().isDefault)
        env.settings.update { it.copy(defaultReminderDays = listOf(45, 10, 0), reminderHour = 7) }
        assertEquals(true, env.accountReminders.pull())
        val saved = env.api.notificationSettings()
        assertFalse(saved.isDefault)
        assertEquals(listOf(45, 10, 0), saved.reminderDays)
        assertEquals(7, saved.reminderHour)
        assertEquals("UTC", saved.timezone)

        withContext(Dispatchers.Default) { env.push.unregister() }
        assertEquals(AccountReminderSettings.TestResult.NO_DEVICES, env.accountReminders.sendTest())
    }
}
