package com.logisparktech.doctrack.data.sync

import com.logisparktech.doctrack.core.localization.EnStrings
import com.logisparktech.doctrack.data.remote.CategoryDto
import com.logisparktech.doctrack.data.remote.CategoryRequest
import com.logisparktech.doctrack.db.DocumentCategories

/** Keys of the categories every install starts with (see DocumentCategory.sq). */
val BUILT_IN_CATEGORY_KEYS = listOf(
    "driving_licence", "passport", "citizenship", "national_id", "vehicle_bluebook", "vehicle_insurance",
    "health_insurance", "life_insurance", "business_registration", "academic_certificates", "bills",
    "subscriptions", "software_licences", "custom_documents",
)

/** Server default categories whose English name differs from ours, mapped to our key. */
private val SERVER_DEFAULT_ALIASES = mapOf(
    "vehicle registration" to "vehicle_bluebook",
    "education certificate" to "academic_certificates",
)

const val FALLBACK_CATEGORY_KEY = "custom_documents"

fun DocumentCategories.isBuiltIn(): Boolean = isDefault != 0L && name in BUILT_IN_CATEGORY_KEYS

/** The name the server knows this category by. Built-ins use their English display name. */
fun DocumentCategories.serverName(): String = if (isBuiltIn()) EnStrings.categoryDisplayName(name) else name

/** Whether a not-yet-linked local category is the same category as [remote]. */
fun DocumentCategories.matches(remote: CategoryDto): Boolean {
    val remoteName = remote.name.trim().lowercase()
    if (isBuiltIn() && remote.isDefault && SERVER_DEFAULT_ALIASES[remoteName] == name) return true
    return serverName().lowercase() == remoteName
}

fun DocumentCategories.toRequest() = CategoryRequest(
    name = serverName(),
    icon = icon,
    color = colorToHex(color),
    isExpiryDateRequired = isExpiryDateRequired != 0L,
)

/** 0xFFRRGGBB -> "#RRGGBB". */
fun colorToHex(color: Long): String = "#" + (color and 0xFFFFFF).toString(16).uppercase().padStart(6, '0')

/** "#RRGGBB" or "#AARRGGBB" -> 0xAARRGGBB (opaque when no alpha). */
fun hexToColor(hex: String, fallback: Long = 0xFF6B7280): Long {
    val digits = hex.trim().removePrefix("#")
    val value = digits.toLongOrNull(16) ?: return fallback
    return when (digits.length) {
        6 -> 0xFF000000 or value
        8 -> value
        else -> fallback
    }
}
