package com.logisparktech.doctrack.data.remote

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.get
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

object ApiConfig {
    /** The server the app signs in to and syncs with. It is not shown or editable in the app. */
    const val DEFAULT_SERVER_URL = "http://192.168.1.222:1234/api/v1"
    const val API_PATH = "/api/v1"

    /** Server limit for one attachment (see the API's MaxAttachmentSize). */
    const val MAX_UPLOAD_BYTES = 20L * 1024 * 1024

    /**
     * True when [url] points at the local network (private IPv4, link-local, localhost or .local).
     * Android 17+ then needs the local network permission and iOS asks for local network access.
     */
    fun isLocalNetwork(url: String): Boolean {
        val host = url.substringAfter("://").substringBefore('/').substringBefore(':').lowercase()
        if (host == "localhost" || host.endsWith(".local") || '.' !in host) return true
        val octets = host.split('.').map { it.toIntOrNull() ?: return false }
        if (octets.size != 4) return false
        val (a, b) = octets
        return a == 10 || a == 127 || (a == 172 && b in 16..31) || (a == 192 && b == 168) || (a == 169 && b == 254)
    }
}

/** Where to send authenticated requests: the signed-in account's server and token. */
data class Credentials(val serverUrl: String, val token: String)

/** Thrown for every failed API call, so callers can tell "offline" from "rejected". */
sealed class ApiException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    /** The server could not be reached (no network, wrong address, timeout). */
    class Network(cause: Throwable) : ApiException(cause.message ?: "Network error", cause)

    /** The token is missing, expired or was rejected. The user has to sign in again. */
    class Unauthorized : ApiException("Unauthorized")

    /** The server answered with an error status. */
    class Http(val status: Int, val serverMessage: String, val code: String?) :
        ApiException("HTTP $status: $serverMessage")
}

val ApiJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
    coerceInputValues = true
}

fun createHttpClient(): HttpClient = HttpClient {
    expectSuccess = false
    install(ContentNegotiation) { json(ApiJson) }
    install(HttpTimeout) {
        connectTimeoutMillis = 10_000
        socketTimeoutMillis = 60_000
        requestTimeoutMillis = 120_000 // attachment uploads can be up to 20 MB
    }
}

/**
 * Accepts what people type ("192.168.1.222:1234", "http://host:1234/", "https://api.example.com/api/v1")
 * and returns a base URL ending in /api/v1, or null when it is not a usable address.
 */
fun normalizeServerUrl(input: String): String? {
    var url = input.trim().trimEnd('/')
    if (url.isEmpty() || url.any { it.isWhitespace() }) return null
    if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
        url = "http://$url"
    }
    val host = url.substringAfter("://").substringBefore('/').substringBefore(':')
    if (host.isEmpty()) return null
    if (!url.endsWith(ApiConfig.API_PATH)) url += ApiConfig.API_PATH
    return url
}

/** Thin, typed client for the DocTrack REST API (see the backend's openapi.yaml). */
class DocTrackApi(
    private val client: HttpClient,
    private val credentials: suspend () -> Credentials?,
) {
    // Auth ---------------------------------------------------------------------------------------

    suspend fun login(serverUrl: String, email: String, password: String): LoginResponse =
        requireData(send<LoginResponse>(HttpMethod.Post, "auth/login", serverUrl = serverUrl) {
            contentType(ContentType.Application.Json)
            setBody(LoginRequest(email, password))
        })

    suspend fun register(serverUrl: String, request: RegisterRequest): UserDto =
        requireData(send<UserDto>(HttpMethod.Post, "auth/register", serverUrl = serverUrl) {
            contentType(ContentType.Application.Json)
            setBody(request)
        })

    // Categories ---------------------------------------------------------------------------------

    suspend fun categories(): List<CategoryDto> = send<List<CategoryDto>>(HttpMethod.Get, "categories") ?: emptyList()

    suspend fun createCategory(request: CategoryRequest): CategoryDto =
        requireData(send<CategoryDto>(HttpMethod.Post, "categories") {
            contentType(ContentType.Application.Json)
            setBody(request)
        })

    suspend fun updateCategory(id: String, request: CategoryRequest) {
        send<JsonElement>(HttpMethod.Patch, "categories/$id") {
            contentType(ContentType.Application.Json)
            setBody(request)
        }
    }

    suspend fun deleteCategory(id: String) {
        send<JsonElement>(HttpMethod.Delete, "categories/$id")
    }

    // Documents ----------------------------------------------------------------------------------

    suspend fun documents(includeArchived: Boolean = true): List<DocumentDto> =
        send<List<DocumentDto>>(HttpMethod.Get, "documents?includeArchived=$includeArchived") ?: emptyList()

    suspend fun createDocument(request: DocumentRequest): DocumentDto =
        requireData(send<DocumentDto>(HttpMethod.Post, "documents") {
            contentType(ContentType.Application.Json)
            setBody(request)
        })

    suspend fun updateDocument(id: String, request: DocumentRequest): DocumentDto =
        requireData(send<DocumentDto>(HttpMethod.Patch, "documents/$id") {
            contentType(ContentType.Application.Json)
            setBody(request)
        })

    suspend fun archiveDocument(id: String, archived: Boolean) {
        send<JsonElement>(HttpMethod.Patch, "documents/$id/archive") {
            contentType(ContentType.Application.Json)
            setBody(ArchiveRequest(archived))
        }
    }

    suspend fun deleteDocument(id: String) {
        send<JsonElement>(HttpMethod.Delete, "documents/$id")
    }

    // Attachments --------------------------------------------------------------------------------

    suspend fun attachments(documentId: String): List<AttachmentDto> =
        send<List<AttachmentDto>>(HttpMethod.Get, "documents/$documentId/attachments") ?: emptyList()

    suspend fun uploadAttachment(
        documentId: String,
        fileName: String,
        mimeType: String,
        bytes: ByteArray,
        fileType: String,
    ): AttachmentDto = requireData(send<AttachmentDto>(HttpMethod.Post, "documents/$documentId/attachments") {
        setBody(
            MultiPartFormDataContent(
                formData {
                    append("fileType", fileType)
                    append(
                        "file", bytes,
                        Headers.build {
                            append(HttpHeaders.ContentType, mimeType)
                            append(HttpHeaders.ContentDisposition, "filename=\"${fileName.replace("\"", "")}\"")
                        },
                    )
                },
            ),
        )
    })

    /** A short-lived signed URL for downloading the file itself. */
    suspend fun attachmentUrl(attachmentId: String): String =
        requireData(send<AttachmentAccessDto>(HttpMethod.Get, "attachments/$attachmentId/url")).url

    suspend fun deleteAttachment(attachmentId: String) {
        send<JsonElement>(HttpMethod.Delete, "attachments/$attachmentId")
    }

    // Notifications (Firebase Cloud Messaging) -----------------------------------------------------

    suspend fun registerDevice(request: DeviceRequest) {
        send<JsonElement>(HttpMethod.Post, "notifications/devices") {
            contentType(ContentType.Application.Json)
            setBody(request)
        }
    }

    /** Succeeds even if the token was not registered. */
    suspend fun unregisterDevice(token: String) {
        send<JsonElement>(HttpMethod.Delete, "notifications/devices") {
            contentType(ContentType.Application.Json)
            setBody(UnregisterDeviceRequest(token))
        }
    }

    /** The server's defaults (isDefault = true) until the account saves its own. */
    suspend fun notificationSettings(): NotificationSettingsDto =
        requireData(send<NotificationSettingsDto>(HttpMethod.Get, "notifications/settings"))

    suspend fun updateNotificationSettings(request: UpdateNotificationSettingsRequest): NotificationSettingsDto =
        requireData(send<NotificationSettingsDto>(HttpMethod.Patch, "notifications/settings") {
            contentType(ContentType.Application.Json)
            setBody(request)
        })

    /** Sends a test push to every device of the account. 404 NO_DEVICES, 502 PUSH_SEND_FAILED, 503 PUSH_NOT_CONFIGURED. */
    suspend fun sendTestNotification(): Int =
        send<SendResultDto>(HttpMethod.Post, "notifications/test") {
            contentType(ContentType.Application.Json)
            setBody(JsonObject(emptyMap()))
        }?.sent ?: 0

    /** Downloads from a signed storage URL. No API token is sent to the storage host. */
    suspend fun download(url: String): ByteArray {
        val response = try {
            client.get(url)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ApiException.Network(e)
        }
        if (!response.status.isSuccess()) throw ApiException.Http(response.status.value, "Download failed", null)
        return response.bodyAsBytes()
    }

    // Plumbing -----------------------------------------------------------------------------------

    private fun <T> requireData(value: T?): T =
        value ?: throw ApiException.Http(HttpStatusCode.OK.value, "Response had no data", null)

    /**
     * Sends a request and unwraps the envelope. Authenticated requests use the stored token;
     * login and register pass [serverUrl] explicitly because there is no session yet.
     */
    private suspend inline fun <reified T> send(
        method: HttpMethod,
        path: String,
        serverUrl: String? = null,
        crossinline configure: HttpRequestBuilder.() -> Unit = {},
    ): T? {
        val creds = if (serverUrl == null) credentials() ?: throw ApiException.Unauthorized() else null
        val base = serverUrl ?: creds!!.serverUrl
        val response = try {
            client.request(base.trimEnd('/') + "/" + path) {
                this.method = method
                creds?.let { bearerAuth(it.token) }
                configure()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ApiException.Network(e)
        }
        val text = response.bodyAsText()
        if (response.status == HttpStatusCode.Unauthorized && creds != null) throw ApiException.Unauthorized()
        if (!response.status.isSuccess()) {
            val error = runCatching { ApiJson.decodeFromString<ApiEnvelope<JsonElement>>(text) }.getOrNull()
            throw ApiException.Http(response.status.value, error?.message ?: text.take(200), error?.error)
        }
        val envelope = try {
            ApiJson.decodeFromString<ApiEnvelope<T>>(text)
        } catch (e: Exception) {
            throw ApiException.Http(response.status.value, "Unexpected response: ${e.message}", null)
        }
        if (!envelope.success) throw ApiException.Http(response.status.value, envelope.message, envelope.error)
        return envelope.data
    }
}
