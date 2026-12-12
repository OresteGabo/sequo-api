package dev.orestegabo.sequo_api.domain.store

import dev.orestegabo.sequo_api.api.ApiErrorResponse
import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.domain.auth.AuthService
import dev.orestegabo.sequo_api.domain.auth.MerchantMembershipRepository
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import dev.orestegabo.sequo_api.domain.commerce.CommerceMerchantRepository
import dev.orestegabo.sequo_api.domain.commerce.MerchantStorefrontRecord
import dev.orestegabo.sequo_api.domain.commerce.MerchantStorefrontRepository
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.server.ResponseStatusException
import java.time.Instant
import java.time.temporal.ChronoUnit

data class MerchantStorefrontProfileDto(
    val merchantId: String,
    val name: String,
    val area: String?,
    val description: String?,
    val contactEmail: String?,
    val contactPhone: String?,
    val logoUrl: String?,
    val coverUrl: String?,
    val revision: String,
    val canEdit: Boolean,
)

data class MerchantStorefrontProfileUpdate(
    val name: String,
    val expectedRevision: String,
    val area: String? = null,
    val description: String? = null,
    val contactEmail: String? = null,
    val contactPhone: String? = null,
)

internal class MerchantStorefrontProfileConflict(message: String) : RuntimeException(message)

@Service
class MerchantStorefrontProfileService(
    private val merchants: CommerceMerchantRepository,
    private val storefronts: MerchantStorefrontRepository,
    private val memberships: MerchantMembershipRepository,
    private val users: UserRepository,
    private val auth: AuthService,
) {
    @Transactional(readOnly = true)
    fun read(actor: String, merchantId: String): MerchantStorefrontProfileDto {
        val roles = activeShopRoles(actor, merchantId)
        if (roles.isEmpty()) throw ResponseStatusException(HttpStatus.FORBIDDEN)
        val merchant = merchants.findById(merchantId).orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND) }
        return merchant.toProfile(storefronts.findById(merchantId).orElse(null), RoleCode.MERCHANT_OWNER in roles && merchant.status == "ACTIVE")
    }

    @Transactional
    fun update(actor: String, merchantId: String, request: MerchantStorefrontProfileUpdate): MerchantStorefrontProfileDto {
        val shop = lockForOwnerUpdate(actor, merchantId)
        val name = ApiInputPolicy.requiredShortText(request.name, "name", 160)
        val area = ApiInputPolicy.optionalShortText(request.area, "area", 160)
        val description = publicDescription(request.description)
        val email = request.contactEmail?.takeUnless(String::isBlank)?.let { ApiInputPolicy.normalizedEmail(it, "contactEmail") }
        val phone = request.contactPhone?.takeUnless(String::isBlank)?.let { auth.normalizePhone(it.replace("(", "").replace(")", "")) }
        val revision = ApiInputPolicy.requiredToken(request.expectedRevision, "expectedRevision", 255)
        val current = shop.storefront
        // A retry after a lost response can return the normalized, already-saved values without writing.
        if (shop.merchant.name == name && current?.area == area && current?.description == description &&
            current?.contactEmail == email && current?.contactPhone == phone
        ) return shop.snapshot()
        shop.requireRevision(revision)
        if (shop.merchant.name != name) {
            shop.merchant.name = name
            shop.merchant.updatedAt = nextProfileUpdate(shop.merchant.updatedAt)
        }
        shop.storefrontForUpdate().apply {
            this.area = area
            this.description = description
            contactEmail = email
            contactPhone = phone
        }
        return shop.snapshot()
    }

    @Transactional(propagation = Propagation.MANDATORY)
    internal fun lockForOwnerUpdate(actor: String, merchantId: String): LockedMerchantStorefrontProfile {
        val user = users.lockCheckoutOwner(actor) ?: throw ResponseStatusException(HttpStatus.FORBIDDEN)
        if (!user.active || !user.status.canAuthenticate() || RoleCode.MERCHANT_OWNER !in activeShopRoles(actor, merchantId)) {
            throw ResponseStatusException(HttpStatus.FORBIDDEN)
        }
        // Use the same merchant row lock as the audited Admin rename.
        val merchant = merchants.lockForCatalogCreate(merchantId) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
        if (merchant.status != "ACTIVE") throw ResponseStatusException(HttpStatus.FORBIDDEN)
        return LockedMerchantStorefrontProfile(merchant, storefronts.findById(merchantId).orElse(null), storefronts)
    }

    internal fun canEdit(actor: String, merchant: MerchantRecord): Boolean = merchant.status == "ACTIVE" &&
        users.findById(actor).orElse(null)?.let { it.active && it.status.canAuthenticate() } == true &&
        RoleCode.MERCHANT_OWNER in activeShopRoles(actor, merchant.id)

    private fun activeShopRoles(actor: String, merchantId: String): Set<RoleCode> =
        memberships.findAllByUserIdAndActiveTrue(actor).filter { it.merchantId == merchantId }.map { it.role }.toSet()

    private fun publicDescription(value: String?): String? {
        val text = value?.replace("\r\n", "\n")?.trim()?.takeIf(String::isNotEmpty) ?: return null
        require(text.length <= 1_000 && text.none { it.isISOControl() && it != '\n' }) {
            "description must contain plain text up to 1000 characters."
        }
        return text
    }
}

internal class LockedMerchantStorefrontProfile(
    val merchant: MerchantRecord,
    storefront: MerchantStorefrontRecord?,
    private val storefronts: MerchantStorefrontRepository,
) {
    var storefront: MerchantStorefrontRecord? = storefront
        private set
    val revision get() = merchant.profileRevision(storefront)

    fun requireRevision(expectedRevision: String) {
        if (revision != expectedRevision) throw MerchantStorefrontProfileConflict("The shop profile changed. Refresh and review the current details.")
    }

    fun storefrontForUpdate(): MerchantStorefrontRecord = storefront?.apply {
        updatedAt = nextProfileUpdate(updatedAt)
    } ?: storefronts.save(MerchantStorefrontRecord(merchantId = merchant.id)).also { storefront = it }

    fun snapshot(): MerchantStorefrontProfileDto {
        storefronts.flush()
        return merchant.toProfile(storefront, canEdit = true)
    }
}

private fun nextProfileUpdate(previous: Instant): Instant =
    maxOf(Instant.now().truncatedTo(ChronoUnit.MICROS), previous.plusNanos(1000))

private fun MerchantRecord.profileRevision(storefront: MerchantStorefrontRecord?): String =
    "$id:$version:${storefront?.version ?: "none"}"

private fun MerchantRecord.toProfile(storefront: MerchantStorefrontRecord?, canEdit: Boolean) = MerchantStorefrontProfileDto(
    merchantId = id,
    name = name,
    area = storefront?.area,
    description = storefront?.description,
    contactEmail = storefront?.contactEmail,
    contactPhone = storefront?.contactPhone,
    logoUrl = storefront?.logoAssetId?.let { merchantStorefrontImageUrl(id, "logo", it) },
    coverUrl = storefront?.coverAssetId?.let { merchantStorefrontImageUrl(id, "cover", it) },
    revision = profileRevision(storefront),
    canEdit = canEdit,
)

@RestController
@RequestMapping("/api/merchant/storefront/profile")
class MerchantStorefrontProfileController(private val service: MerchantStorefrontProfileService) {
    @GetMapping
    fun read(@AuthenticationPrincipal actor: String?, @RequestParam merchantId: String): ResponseEntity<MerchantStorefrontProfileDto> =
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.read(requireActor(actor), safeMerchant(merchantId)))

    @PutMapping
    fun update(
        @AuthenticationPrincipal actor: String?,
        @RequestParam merchantId: String,
        @RequestBody request: MerchantStorefrontProfileUpdate,
    ): ResponseEntity<MerchantStorefrontProfileDto> = ResponseEntity.ok().cacheControl(CacheControl.noStore())
        .body(service.update(requireActor(actor), safeMerchant(merchantId), request))

    private fun requireActor(actor: String?) = actor ?: throw ResponseStatusException(HttpStatus.UNAUTHORIZED)

    private fun safeMerchant(merchantId: String) = ApiInputPolicy.requiredIdentifier(merchantId, "merchantId")
}

@RestControllerAdvice
class MerchantStorefrontProfileErrors {
    @ExceptionHandler(MerchantStorefrontProfileConflict::class)
    internal fun conflict(error: MerchantStorefrontProfileConflict): ResponseEntity<ApiErrorResponse> =
        ResponseEntity.status(HttpStatus.CONFLICT).cacheControl(CacheControl.noStore())
            .body(ApiErrorResponse("storefront_profile_conflict", error.message ?: "The shop profile changed."))
}
