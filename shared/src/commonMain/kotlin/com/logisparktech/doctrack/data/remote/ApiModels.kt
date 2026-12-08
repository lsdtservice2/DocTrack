package com.logisparktech.doctrack.data.remote

import kotlinx.serialization.Serializable
import kotlin.time.Instant

/** Every DocTrack API response is wrapped in this envelope. `data` is absent on errors. */
@Serializable
data class ApiEnvelope<T>(
    val success: Boolean = false,
    val message: String = "",
    val data: T? = null,
    val error: String? = null,
)

@Serializable
data class LoginRequest(val email: String, val password: String)

@Serializable
data class RegisterRequest(
    val firstName: String,
    val lastName: String,
    val email: String,
    val password: String,
    val phone: String? = null,
)

@Serializable
data class UserDto(
    val id: String,
    val firstName: String = "",
    val lastName: String = "",
    val email: String = "",
    val phone: String? = null,
)

@Serializable
data class LoginResponse(val token: String, val expiresAt: String = "", val user: UserDto)

@Serializable
data class CategoryDto(
    val id: String,
    val userId: String? = null,
    val name: String,
    val icon: String = "",
    val color: String = "",
    val isDefault: Boolean = false,
    val isExpiryDateRequired: Boolean = false,
)

@Serializable
data class CategoryRequest(
    val name: String,
    val icon: String,
    val color: String,
    val isExpiryDateRequired: Boolean,
)

@Serializable
data class DocumentDto(
    val id: String,
    val categoryId: String,
    val name: String,
    val expiryDate: String? = null,
    val documentNumber: String? = null,
    val issuingAuthority: String? = null,
    val issueDate: String? = null,
    val renewalDate: String? = null,
    val description: String? = null,
    val notes: String? = null,
    val renewalInProgress: Boolean = false,
    val isArchived: Boolean = false,
    val createdAt: String? = null,
    val updatedAt: String? = null,
)

/**
 * Body for both create and (full) update. Empty strings clear a field on update; the server
 * treats them as "not set" on create.
 */
@Serializable
data class DocumentRequest(
    val name: String,
    val categoryId: String,
    val expiryDate: String,
    val documentNumber: String,
    val issuingAuthority: String,
    val issueDate: String,
    val renewalDate: String,
    val description: String,
    val notes: String,
    val renewalInProgress: Boolean,
)

@Serializable
data class ArchiveRequest(val isArchived: Boolean)

@Serializable
data class AttachmentDto(
    val id: String,
    val documentId: String = "",
    val fileName: String = "",
    val fileType: String = "IMAGE",
    val mimeType: String = "",
    val fileSizeBytes: Long = 0,
    val createdAt: String? = null,
)

@Serializable
data class AttachmentAccessDto(val id: String, val url: String)

/** Parses the server's RFC 3339 timestamps; null for missing or Go zero-value times. */
fun String?.toEpochMillisOrNull(): Long? {
    if (this.isNullOrBlank() || startsWith("0001-")) return null
    return runCatching { Instant.parse(this).toEpochMilliseconds() }.getOrNull()
}

/** POST /notifications/devices: this install's FCM token. Re-registering moves the token to the caller. */
@Serializable
data class DeviceRequest(
    val token: String,
    /** "android" or "ios". */
    val platform: String,
)

/** DELETE /notifications/devices body. */
@Serializable
data class UnregisterDeviceRequest(val token: String)

/** The account's expiry reminder schedule, used by the server to send reminder pushes. */
@Serializable
data class NotificationSettingsDto(
    /** false = no expiry reminders for this account. */
    val enabled: Boolean = true,
    /** Days before the expiry date, largest first; 0 = on the expiry date. */
    val reminderDays: List<Int> = emptyList(),
    /** Hour of the day (0-23, in [timezone]) from which reminders are sent. */
    val reminderHour: Int = 9,
    /** IANA time zone name, e.g. Asia/Kathmandu. */
    val timezone: String = "",
    /** true while the account still uses the server defaults. */
    val isDefault: Boolean = false,
)

/** PATCH /notifications/settings: only the fields that are set are changed. */
@Serializable
data class UpdateNotificationSettingsRequest(
    val enabled: Boolean? = null,
    /** 1 to 10 values in 0..365. */
    val reminderDays: List<Int>? = null,
    val reminderHour: Int? = null,
    val timezone: String? = null,
)

/** POST /notifications/test result. */
@Serializable
data class SendResultDto(val sent: Int = 0)
