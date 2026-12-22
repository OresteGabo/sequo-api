package dev.orestegabo.sequo_api.domain.catalog

import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.api.requireApiInput
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.RoleGroups
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import dev.orestegabo.sequo_api.domain.auth.hasAnyRole
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpStatus
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper
import java.math.BigDecimal
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Locale
import java.util.UUID

internal const val ProductLibraryNameLimit = 120
internal const val ProductLibraryImageLimit = 12

class ProductLibraryProblem(val status: HttpStatus, val code: String, message: String) : RuntimeException(message)

internal fun libraryConflict(code: String, message: String): Nothing =
    throw ProductLibraryProblem(HttpStatus.CONFLICT, code, message)

internal fun libraryMissing(): Nothing =
    throw ProductLibraryProblem(HttpStatus.NOT_FOUND, "product_library_not_found", "This Product Library entry was not found.")

internal fun libraryForbidden(): Nothing =
    throw ProductLibraryProblem(HttpStatus.FORBIDDEN, "product_library_forbidden", "This account cannot manage that Product Library entry.")

internal fun libraryRevision(expected: Long?, actual: Long) {
    requireApiInput(expected != null && expected > 0) { "The current revision is required." }
    if (expected != actual) libraryConflict("product_library_stale", "Reload the latest version before saving your changes.")
}

internal fun libraryPage(page: Int, limit: Int) {
    requireApiInput(page in 0..10_000 && limit in 1..100) { "Use a zero-based page and a limit between 1 and 100." }
}

internal fun libraryId(value: String): String {
    val parsed = runCatching { UUID.fromString(value).toString() }.getOrNull()
    requireApiInput(parsed != null && parsed == value.lowercase(Locale.ROOT)) { "Choose a valid Product Library entry." }
    return requireNotNull(parsed)
}

internal fun productLibraryDescription(input: String?, field: String): String? {
    val normalized = input?.replace("\r\n", "\n")?.replace('\r', '\n')?.trim()?.takeIf(String::isNotBlank) ?: return null
    requireApiInput(normalized.length <= 2_000) { "$field cannot exceed 2000 characters." }
    requireApiInput(normalized.none { it.isISOControl() && it != '\n' } &&
        normalized.codePoints().noneMatch { it in 0xD800..0xDFFF }) { "$field must contain valid text." }
    return normalized
}

internal fun libraryAliases(input: List<String>): List<String> {
    requireApiInput(input.size <= 15) { "Use at most 15 aliases." }
    return input.map { ApiInputPolicy.requiredShortText(it, "alias", 120) }
        .onEach { requireApiInput(normalizeProductName(it).isNotBlank()) { "Aliases must contain a letter or number." } }
        .distinctBy(::normalizeProductName)
}

internal fun libraryAliasText(aliases: List<String>): String = aliases.joinToString("\n")
internal fun libraryAliasesFromText(aliases: String): List<String> = aliases.lines().filter(String::isNotBlank)

internal fun libraryBarcode(value: String?): Pair<String?, String?> {
    val raw = ApiInputPolicy.optionalShortText(value, "barcode", 14) ?: return null to null
    requireApiInput(raw.validGtin()) { "Enter an 8-, 12-, 13-, or 14-digit GTIN with a valid check digit." }
    return raw to raw.gtin14Key()
}

internal fun String.gtin14Key(): String = padStart(14, '0')

internal fun String.validGtin(): Boolean {
    if (length !in setOf(8, 12, 13, 14) || any { it !in '0'..'9' } || all { it == '0' }) return false
    val expected = (10 - dropLast(1).reversed().mapIndexed { index, digit -> (digit - '0') * if (index % 2 == 0) 3 else 1 }.sum() % 10) % 10
    return expected == last() - '0'
}

internal fun libraryNetQuantity(quantity: BigDecimal?, unit: ProductPackUnit?): BigDecimal? {
    val clean = quantity?.stripTrailingZeros() ?: return null
    requireApiInput(clean.signum() > 0 && clean <= BigDecimal("1000000") && clean.scale() <= 6) {
        "Enter a positive quantity up to 1,000,000 with at most six decimal places."
    }
    requireApiInput(unit != ProductPackUnit.UNIT || clean.scale() <= 0) { "A count of individual units must be a whole number." }
    return clean
}

internal fun libraryPackCount(count: Int?): Int? {
    requireApiInput(count == null || count in 1..1_000) { "Enter between 1 and 1,000 packages per sale." }
    return count
}

internal fun ProductLibraryItem.packIdentity(): String? {
    val brand = brandId ?: "unbranded".takeIf { unbranded } ?: return null
    val family = familyId ?: return null
    val type = packType ?: return null
    val quantity = netQuantity ?: return null
    val unit = netUnit ?: return null
    val count = packCount ?: return null
    return libraryPackIdentity(family, brand, variant, type, quantity, unit, count)
}

internal fun libraryPackIdentity(
    family: String, brand: String, variant: String?, type: ProductPackType,
    quantity: BigDecimal, unit: ProductPackUnit, count: Int,
): String {
    val form = libraryVariant(variant)
    val (baseQuantity, baseUnit) = libraryBaseAmount(quantity, unit)
    val parts = listOf(family, brand, form, type.name, baseQuantity.stripTrailingZeros().toPlainString(), baseUnit.name, count)
    return libraryDigest(parts.joinToString("|"))
}

internal fun libraryVariant(variant: String?): String =
    variant?.let(::normalizeProductName).orEmpty().ifBlank { "original" }
        .let { if (it == "standard") "original" else it }

internal fun libraryBaseAmount(amount: BigDecimal, unit: ProductPackUnit): Pair<BigDecimal, ProductPackUnit> = when (unit) {
    ProductPackUnit.KG -> amount.movePointRight(3) to ProductPackUnit.G
    ProductPackUnit.L -> amount.movePointRight(3) to ProductPackUnit.ML
    else -> amount to unit
}

internal fun ProductLibraryItem.packSummary(): String? {
    val amount = netQuantity?.stripTrailingZeros()?.toPlainString() ?: return null
    val unit = when (netUnit) {
        ProductPackUnit.ML -> "mL"
        ProductPackUnit.L -> "L"
        ProductPackUnit.G -> "g"
        ProductPackUnit.KG -> "kg"
        ProductPackUnit.UNIT -> "unit"
        null -> return null
    }
    val count = packCount ?: return null
    return if (count > 1) "$count × $amount $unit" else "$amount $unit"
}

internal fun libraryDigest(value: String): String = libraryDigest(value.toByteArray(Charsets.UTF_8))
internal fun libraryDigest(value: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value))

internal fun libraryImageUrl(itemId: String, imageId: String): String = "/api/catalog/packaged-items/$itemId/images/$imageId"
internal fun libraryAdminImageUrl(itemId: String, imageId: String): String = "/api/admin/web/catalog/packaged-items/$itemId/images/$imageId"

internal fun libraryConflictOnConstraint(operation: () -> Unit) {
    try {
        operation()
    } catch (error: DataIntegrityViolationException) {
        libraryConflict("product_library_write_conflict", "Another update saved this identity first. Refresh before trying again.")
    }
}

internal data class LibraryCommand(val key: String, val actor: String, val action: String, val reason: String, val fingerprint: String)
internal data class LibrarySnapshot(val details: Any, val revision: Long)

@Component
internal class ProductLibraryAudit(
    private val changes: ProductLibraryChangeRepository,
    private val json: ObjectMapper,
    private val users: UserRepository,
) {
    fun administrator(actor: Authentication, roles: Set<RoleCode> = RoleGroups.AdminOnly) {
        if (!actor.hasAnyRole(roles)) libraryForbidden()
        activeActor(actor, roles)
    }

    fun activeActor(actor: Authentication, roles: Set<RoleCode>) {
        val user = users.findById(actor.name).orElse(null)
        if (user == null || !user.active || !user.status.canAuthenticate() || user.roles.none(roles::contains)) libraryForbidden()
    }

    fun command(actor: String, action: String, target: String?, key: String, reason: String, body: Any, scope: String = ""): LibraryCommand {
        val validKey = ApiInputPolicy.requiredIdempotencyKey(key)
        val validReason = ApiInputPolicy.requiredLongText(reason, "reason", 500)
        val commandId = libraryDigest("$actor\u0000$scope\u0000$validKey")
        val fingerprint = libraryDigest(json.writeValueAsString(listOf(action, target, validReason, body)))
        return LibraryCommand(commandId, actor, action, validReason, fingerprint)
    }

    fun <T> replay(command: LibraryCommand, type: Class<T>): T? {
        val existing = changes.findById(command.key).orElse(null) ?: return null
        if (existing.fingerprint != command.fingerprint) {
            libraryConflict("product_library_idempotency_conflict", "This request key is already associated with another change.")
        }
        return json.readValue(existing.afterState, type)
    }

    fun record(command: LibraryCommand, target: String, before: LibrarySnapshot?, after: LibrarySnapshot) {
        val entry = ProductLibraryChange(
            command.key, target, command.actor, command.action, command.reason, command.fingerprint,
            before?.revision, after.revision, before?.details?.let { json.writeValueAsString(it) }, json.writeValueAsString(after.details),
        )
        libraryConflictOnConstraint { changes.saveAndFlush(entry) }
    }
}
