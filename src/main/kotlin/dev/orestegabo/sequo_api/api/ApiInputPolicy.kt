package dev.orestegabo.sequo_api.api

import java.time.Instant

object ApiInputPolicy {
    internal const val MAX_WEBHOOK_BODY_BYTES = 64 * 1024
    private const val MaxEmailLength = 254
    private const val MaxShortTokenLength = 512
    private const val MaxLongTokenLength = 4096
    private const val MaxIdLength = 128
    private const val MaxIdempotencyKeyLength = 128
    private const val MaxShortTextLength = 255
    private const val MaxLongTextLength = 2_000

    private val EmailPattern = Regex("^[A-Za-z0-9.!#\$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+$")
    private val SafeIdentifierPattern = Regex("^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$")
    private val IdempotencyKeyPattern = Regex("^[A-Za-z0-9][A-Za-z0-9._:-]{7,127}$")
    private val LanguageTagPattern = Regex("^[a-zA-Z]{2,3}([_-][a-zA-Z0-9]{2,8}){0,2}$")

    fun normalizedEmail(value: String, field: String = "email"): String {
        requireNoControlChars(value, field)
        val normalized = value.trim().lowercase()
        requireApiInput(normalized.isNotBlank()) { "$field is required." }
        requireApiInput(normalized.length <= MaxEmailLength) { "$field cannot exceed $MaxEmailLength characters." }
        requireApiInput(EmailPattern.matches(normalized)) { "$field must be a valid email address." }
        return normalized
    }

    fun normalizedIdentityEmail(value: String, field: String = "email"): String {
        val normalized = normalizedEmail(value, field)
        val localPart = normalized.substringBefore("@")
        val domain = normalized.substringAfter("@")

        if (domain !in GmailDomains) return normalized

        val canonicalLocalPart = localPart.substringBefore("+").replace(".", "")
        requireApiInput(canonicalLocalPart.isNotBlank()) { "$field must be a valid email address." }
        return "$canonicalLocalPart@gmail.com"
    }

    fun requiredToken(value: String, field: String = "token", maxLength: Int = MaxLongTokenLength): String {
        requireNoControlChars(value, field)
        val normalized = value.trim()
        requireApiInput(normalized.isNotBlank()) { "$field is required." }
        requireApiInput(normalized.length <= maxLength) { "$field cannot exceed $maxLength characters." }
        return normalized
    }

    fun requiredShortToken(value: String, field: String = "token"): String =
        requiredToken(value, field, MaxShortTokenLength)

    fun requiredIdentifier(value: String, field: String): String {
        requireNoControlChars(value, field)
        val normalized = value.trim()
        requireApiInput(normalized.isNotBlank()) { "$field is required." }
        requireApiInput(normalized.length <= MaxIdLength) { "$field cannot exceed $MaxIdLength characters." }
        requireApiInput(SafeIdentifierPattern.matches(normalized)) {
            "$field may contain only letters, numbers, dots, underscores, colons, and dashes."
        }
        return normalized
    }

    fun optionalIdentifier(value: String?, field: String): String? =
        value?.let { optionalShortText(it, field, MaxIdLength) }?.let { requiredIdentifier(it, field) }

    fun requiredIdempotencyKey(value: String, field: String = "idempotencyKey"): String {
        requireNoControlChars(value, field)
        val normalized = value.trim()
        requireApiInput(normalized.isNotBlank()) { "$field is required." }
        requireApiInput(normalized.length <= MaxIdempotencyKeyLength) { "$field cannot exceed $MaxIdempotencyKeyLength characters." }
        requireApiInput(IdempotencyKeyPattern.matches(normalized)) {
            "$field must be 8 to 128 characters and may contain only letters, numbers, dots, underscores, colons, and dashes."
        }
        return normalized
    }

    fun optionalIdempotencyKey(value: String?, field: String = "idempotencyKey"): String? =
        value?.let { optionalShortText(it, field, MaxIdempotencyKeyLength) }?.let { requiredIdempotencyKey(it, field) }

    fun optionalShortText(value: String?, field: String, maxLength: Int = MaxShortTextLength): String? {
        if (value == null) return null
        requireNoControlChars(value, field)
        val normalized = value.trim().takeIf { it.isNotEmpty() } ?: return null
        requireApiInput(normalized.length <= maxLength) { "$field cannot exceed $maxLength characters." }
        return normalized
    }

    fun requiredShortText(value: String, field: String, maxLength: Int = MaxShortTextLength): String {
        return optionalShortText(value, field, maxLength) ?: throw ApiInputException("$field is required.")
    }

    fun optionalLongText(value: String?, field: String, maxLength: Int = MaxLongTextLength): String? =
        optionalShortText(value, field, maxLength)

    fun requiredLongText(value: String, field: String, maxLength: Int = MaxLongTextLength): String {
        return optionalLongText(value, field, maxLength) ?: throw ApiInputException("$field is required.")
    }

    fun optionalLanguageTag(value: String?, field: String = "language"): String? {
        val normalized = optionalShortText(value, field, 32) ?: return null
        requireApiInput(LanguageTagPattern.matches(normalized)) { "$field must be a valid language tag." }
        return normalized
    }

    internal fun evaluationTime(value: Instant?, now: Instant = Instant.now()): Instant {
        if (value == null) return now
        requireApiInput(value in Instant.EPOCH..now) { "Evaluation time must be on or after 1970 and cannot be in the future." }
        return value
    }

    private fun requireNoControlChars(value: String, field: String) {
        requireApiInput(value.none { it.isISOControl() }) { "$field cannot contain control characters." }
        requireApiInput(value.codePoints().noneMatch { it in 0xD800..0xDFFF }) { "$field must contain valid Unicode text." }
    }

    private val GmailDomains = setOf("gmail.com", "googlemail.com")
}
