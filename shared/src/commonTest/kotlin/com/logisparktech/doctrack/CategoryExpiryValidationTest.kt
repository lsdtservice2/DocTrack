package com.logisparktech.doctrack

import com.logisparktech.doctrack.domain.model.DocumentInput
import com.logisparktech.doctrack.domain.usecase.DocumentValidationError
import com.logisparktech.doctrack.domain.usecase.validateDocument
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private fun input(expiry: LocalDate?) = DocumentInput(
    name = "Doc", documentNumber = null, categoryId = 1, issuingAuthority = null, issueDate = null,
    expiryDate = expiry, renewalDate = null, description = "", notes = "", renewalInProgress = false,
)

class CategoryExpiryValidationTest {
    @Test
    fun requiredCategoryRejectsMissingExpiry() {
        assertEquals(setOf(DocumentValidationError.EXPIRY_REQUIRED), validateDocument(input(null), expiryRequired = true))
    }

    @Test
    fun optionalCategoryAllowsMissingExpiry() {
        assertTrue(validateDocument(input(null), expiryRequired = false).isEmpty())
    }

    @Test
    fun providedExpiryAlwaysPasses() {
        assertTrue(validateDocument(input(LocalDate(2030, 1, 1)), expiryRequired = true).isEmpty())
        assertTrue(validateDocument(input(LocalDate(2030, 1, 1)), expiryRequired = false).isEmpty())
    }
}
