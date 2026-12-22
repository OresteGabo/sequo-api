package dev.orestegabo.sequo_api.domain.catalog

import dev.orestegabo.sequo_api.api.requireApiInput
import dev.orestegabo.sequo_api.domain.auth.RoleGroups
import dev.orestegabo.sequo_api.domain.commerce.CatalogRevisionDeserializer
import dev.orestegabo.sequo_api.domain.commerce.CommerceMerchantRepository
import dev.orestegabo.sequo_api.domain.commerce.CommerceProductRepository
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.annotation.JsonDeserialize
import java.time.Instant

data class ApprovePackagedOfferLinkRequest(
    val merchantId: String,
    val productId: String,
    val itemId: String,
    @param:JsonDeserialize(using = CatalogRevisionDeserializer::class)
    val expectedOfferRevision: Long?,
    @param:JsonDeserialize(using = CatalogRevisionDeserializer::class)
    val expectedItemRevision: Long?,
    val evidence: PackagedOfferLinkEvidence? = null,
    val reviewToken: String,
    val reason: String,
    val idempotencyKey: String,
)

data class ReversePackagedOfferLinkRequest(
    val merchantId: String,
    val productId: String,
    val linkId: String,
    @param:JsonDeserialize(using = CatalogRevisionDeserializer::class)
    val expectedOfferRevision: Long?,
    val reason: String,
    val idempotencyKey: String,
)

enum class PackagedOfferLinkAction { LINK, REVERSE }

data class PackagedOfferLinkResult(
    val productId: String,
    val merchantId: String,
    val productLibraryItemId: String?,
    val currentLinkId: String?,
    val revision: Long,
    val auditId: String,
    val action: PackagedOfferLinkAction,
)

private data class ReviewedOfferLinkSnapshot(
    val productId: String,
    val merchantId: String,
    val productLibraryItemId: String?,
    val currentLinkId: String?,
    val requestedItemId: String? = null,
    val requestedItemRevision: Long? = null,
    val evidence: PackagedOfferLinkEvidence? = null,
    val matchCodes: List<String> = emptyList(),
)

@Service
class ProductLibraryOfferLinks internal constructor(
    private val matching: ProductLibraryOfferMatching,
    private val library: ProductLibraryService,
    private val products: CommerceProductRepository,
    private val merchants: CommerceMerchantRepository,
    private val audit: ProductLibraryAudit,
    private val json: ObjectMapper,
) {
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun offers(actor: Authentication, merchantId: String, q: String, page: Int, limit: Int): ProductLibraryPage<PackagedOfferLinkOfferDto> {
        audit.administrator(actor)
        return matching.list(merchantId, q, page, limit)
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun preview(actor: Authentication, request: PackagedOfferLinkPreviewRequest): PackagedOfferLinkPreview {
        audit.administrator(actor)
        return reviewedPreview(actor, request)
    }

    @Transactional
    fun approve(actor: Authentication, request: ApprovePackagedOfferLinkRequest): PackagedOfferLinkResult {
        audit.administrator(actor, RoleGroups.StaffManagers)
        val product = scopedOffer(request.merchantId, request.productId)
        val merchantId = requireNotNull(product.merchantId)
        val itemId = libraryId(request.itemId)
        val command = audit.command(actor.name, "LINK_EXISTING_OFFER", itemId, request.idempotencyKey, request.reason,
            request.copy(merchantId = merchantId, productId = product.id, itemId = itemId), scope(product))
        audit.replay(command, PackagedOfferLinkResult::class.java)?.let { return it }
        verifyOfferRevision(product, request.expectedOfferRevision)
        if (product.productLibraryItemId != null) {
            libraryConflict("packaged_offer_link_already_linked", "This offer already has a Product Library link.")
        }
        requireApiInput(product.status != CatalogProductStatus.ARCHIVED) { "Reopen this archived offer before reviewing a link." }
        val item = library.requireSelectable(itemId)
        requireApiInput(request.expectedItemRevision != null && request.expectedItemRevision > 0) { "Provide the current package revision." }
        if (item.revision != request.expectedItemRevision) {
            libraryConflict("packaged_offer_link_item_stale", "The library package changed. Review the current match before approving.")
        }
        val preview = reviewedPreview(actor, PackagedOfferLinkPreviewRequest(merchantId, product.id, request.evidence))
        if (preview.reviewToken != request.reviewToken) {
            libraryConflict("packaged_offer_link_review_changed", "The match review changed. Run a fresh preview and check the evidence.")
        }
        val candidate = preview.candidates.singleOrNull { it.decision == PackagedOfferLinkDecision.EXACT }
        if (candidate?.item?.id != itemId) {
            libraryConflict("packaged_offer_link_not_exact", "Only a reviewed exact match can be linked.")
        }
        if (products.existsByMerchantIdAndProductLibraryItemIdAndStatusNot(merchantId, itemId, CatalogProductStatus.ARCHIVED)) {
            libraryConflict("packaged_offer_link_duplicate", "This shop already has a current offer for the same package.")
        }
        val before = ReviewedOfferLinkSnapshot(product.id, merchantId, null, null, itemId, item.revision,
            request.evidence, candidate.codes)
        val after = PackagedOfferLinkResult(product.id, merchantId, itemId, command.key,
            product.version + 1, command.key, PackagedOfferLinkAction.LINK)
        return applyChange(product, itemId, command, before, after)
    }

    @Transactional
    fun reverse(actor: Authentication, request: ReversePackagedOfferLinkRequest): PackagedOfferLinkResult {
        audit.administrator(actor, RoleGroups.StaffManagers)
        val product = scopedOffer(request.merchantId, request.productId)
        val merchantId = requireNotNull(product.merchantId)
        requireApiInput(Regex("[0-9a-f]{64}").matches(request.linkId)) { "Choose a reviewed link to reverse." }
        val command = audit.command(actor.name, "REVERSE_EXISTING_OFFER_LINK", null, request.idempotencyKey, request.reason,
            request.copy(merchantId = merchantId, productId = product.id), scope(product))
        audit.replay(command, PackagedOfferLinkResult::class.java)?.let { return it }
        verifyOfferRevision(product, request.expectedOfferRevision)
        val itemId = product.productLibraryItemId
        if (itemId == null || product.reviewedProductLibraryLinkId != request.linkId) {
            libraryConflict("packaged_offer_link_not_reversible", "The reviewed link is no longer active on this offer.")
        }
        val before = ReviewedOfferLinkSnapshot(product.id, merchantId, itemId, request.linkId)
        val after = PackagedOfferLinkResult(product.id, merchantId, null, null,
            product.version + 1, command.key, PackagedOfferLinkAction.REVERSE)
        return applyChange(product, itemId, command, before, after)
    }

    private fun reviewedPreview(actor: Authentication, request: PackagedOfferLinkPreviewRequest): PackagedOfferLinkPreview {
        val preview = matching.preview(request)
        val token = libraryDigest(json.writeValueAsString(listOf(actor.name, request.evidence, preview)))
        return preview.copy(reviewToken = token)
    }

    private fun scopedOffer(rawMerchant: String, rawProduct: String): ProductRecord {
        val merchantId = matching.resolveMerchantId(rawMerchant)
        val productId = matching.resolveProductId(rawProduct)
        merchants.lockForCatalogCreate(merchantId) ?: libraryMissing()
        return products.lockMerchantProduct(productId, merchantId) ?: libraryMissing()
    }

    private fun scope(product: ProductRecord) = "review-existing-offer:${product.merchantId}:${product.id}"

    private fun verifyOfferRevision(product: ProductRecord, expectedRevision: Long?) {
        requireApiInput(expectedRevision != null && expectedRevision >= 0) { "Provide the current offer revision." }
        if (expectedRevision != product.version) {
            libraryConflict("packaged_offer_link_stale", "The seller offer changed. Review its latest version first.")
        }
    }

    private fun applyChange(product: ProductRecord, itemId: String, command: LibraryCommand,
                            before: ReviewedOfferLinkSnapshot, after: PackagedOfferLinkResult): PackagedOfferLinkResult {
        audit.record(command, itemId, LibrarySnapshot(before, product.version), LibrarySnapshot(after, after.revision))
        product.productLibraryItemId = after.productLibraryItemId
        product.reviewedProductLibraryLinkId = after.currentLinkId
        product.updatedAt = Instant.now()
        try {
            products.flush()
        } catch (_: DataIntegrityViolationException) {
            libraryConflict("packaged_offer_link_conflict", "Another catalog change conflicted with this link. Review the offer again.")
        }
        check(product.version == after.revision)
        return after
    }
}

@RestController
@RequestMapping("/api/admin/web/catalog/packaged-offer-links")
class ProductLibraryOfferLinksController(private val links: ProductLibraryOfferLinks) {
    @GetMapping
    fun offers(actor: Authentication, @RequestParam merchantId: String, @RequestParam(defaultValue = "") q: String,
               @RequestParam(defaultValue = "0") page: Int, @RequestParam(defaultValue = "20") limit: Int) =
        privateOfferLinkResponse(links.offers(actor, merchantId, q, page, limit))

    @PostMapping("/preview")
    fun preview(actor: Authentication, @RequestBody request: PackagedOfferLinkPreviewRequest) =
        privateOfferLinkResponse(links.preview(actor, request))

    @PostMapping("/approve")
    fun approve(actor: Authentication, @RequestBody request: ApprovePackagedOfferLinkRequest) =
        privateOfferLinkResponse(links.approve(actor, request))

    @PostMapping("/reverse")
    fun reverse(actor: Authentication, @RequestBody request: ReversePackagedOfferLinkRequest) =
        privateOfferLinkResponse(links.reverse(actor, request))
}

private fun <T : Any> privateOfferLinkResponse(value: T): ResponseEntity<T> =
    ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value)
