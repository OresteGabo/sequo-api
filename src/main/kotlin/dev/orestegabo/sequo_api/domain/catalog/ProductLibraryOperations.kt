package dev.orestegabo.sequo_api.domain.catalog

import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.api.requireApiInput
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.hasAnyRole
import dev.orestegabo.sequo_api.domain.auth.hasMerchantScope
import dev.orestegabo.sequo_api.domain.auth.merchantScopeIds
import dev.orestegabo.sequo_api.domain.commerce.CatalogCategoryRepository
import dev.orestegabo.sequo_api.domain.commerce.CommerceMerchantRepository
import org.springframework.data.domain.PageRequest
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

@Service
class ProductLibraryOperations internal constructor(
    private val brands: ProductLibraryBrandRepository,
    private val brandNames: ProductLibraryBrandNameRepository,
    private val requests: ProductLibraryRequestRepository,
    private val merchants: CommerceMerchantRepository,
    private val categories: CatalogCategoryRepository,
    private val library: ProductLibraryService,
    private val audit: ProductLibraryAudit,
) {
    @Transactional(readOnly = true)
    fun brandPage(actor: Authentication, q: String, page: Int, limit: Int): ProductLibraryPage<ProductLibraryBrandDto> {
        audit.administrator(actor)
        libraryPage(page, limit)
        val query = normalizeProductName(ApiInputPolicy.optionalShortText(q, "q", 160).orEmpty())
        val result = brands.matching("%$query%", PageRequest.of(page, limit))
        return ProductLibraryPage(result.content.map(ProductLibraryBrand::dto), page, limit, result.hasNext())
    }

    @Transactional(readOnly = true)
    fun brandMatches(actor: Authentication, q: String, aliases: List<String>, limit: Int): ProductLibraryBrandMatches {
        audit.administrator(actor)
        requireApiInput(limit in 1..25) { "Use a brand match limit between 1 and 25." }
        val query = normalizeProductName(ApiInputPolicy.requiredShortText(q, "q", ProductLibraryNameLimit))
        requireApiInput(query.isNotBlank()) { "The brand search must contain a letter or number." }
        val lookupNames = (listOf(query) + libraryAliases(aliases).map(::normalizeProductName)).distinct()
        val exact = brands.matchingExactNames(lookupNames).map { brand ->
            val reason = if (normalizeProductName(brand.name) == query) ProductLibraryBrandMatchReason.CANONICAL
                else ProductLibraryBrandMatchReason.ALIAS
            brand.match(reason)
        }.sortedWith(compareBy(ProductLibraryBrandMatch::reason, ProductLibraryBrandMatch::name, ProductLibraryBrandMatch::id))

        val compact = query.replace(" ", "")
        if (exact.size > limit || compact.length < 3) return ProductLibraryBrandMatches(exact.take(limit), exact.size > limit)
        val exactIds = exact.mapTo(mutableSetOf(), ProductLibraryBrandMatch::id)
        val similar = brands.matchingSimilarNames(query, "%$query%", compact, PageRequest.of(0, limit + 1))
            .content.filterNot { it.id in exactIds }.map { it.match(ProductLibraryBrandMatchReason.SIMILAR) }
        val matches = exact + similar
        return ProductLibraryBrandMatches(matches.take(limit), matches.size > limit)
    }

    @Transactional
    fun saveBrand(actor: Authentication, id: String?, input: ProductLibraryBrandWrite): ProductLibraryBrandDto {
        audit.administrator(actor)
        val current = id?.let { brands.lock(libraryId(it)) ?: libraryMissing() }
        val body = if (current == null && input.reason.isNullOrBlank()) input.copy(reason = "") else input
        val suppliedReason = body.reason.orEmpty()
        val reason = if (current == null) suppliedReason.ifEmpty { "Created a Product Library brand." } else suppliedReason
        val command = audit.command(actor.name, if (current == null) "CREATE_BRAND" else "EDIT_BRAND",
            current?.id, input.idempotencyKey, reason, body)
        audit.replay(command, ProductLibraryBrandDto::class.java)?.let { return it }
        current?.let { libraryRevision(input.expectedRevision, it.revision) }

        val name = ApiInputPolicy.requiredShortText(input.name, "name", ProductLibraryNameLimit)
        val normalized = normalizeProductName(name)
        requireApiInput(normalized.isNotBlank()) { "The brand name must contain a letter or number." }
        val aliases = libraryAliases(input.aliases.orEmpty()).filterNot { normalizeProductName(it) == normalized }
        val names = (listOf(name) + aliases).map(::normalizeProductName)
        val matches = brandNames.findAllById(names)
        if (matches.any { it.brandId != current?.id })
            libraryConflict("product_library_brand_duplicate", "A managed brand already uses this name or alias.")
        val before = current?.dto()
        val brand = current ?: ProductLibraryBrand(UUID.randomUUID().toString(), name)
        brand.name = name
        brand.aliases = libraryAliasText(aliases)
        brand.searchText = names.joinToString(" ", prefix = " ", postfix = " ")
        if (current != null) brand.revision += 1
        libraryConflictOnConstraint {
            brands.saveAndFlush(brand)
            val removed = brandNames.findByBrandId(brand.id).filterNot { it.normalizedName in names }
            brandNames.deleteAll(removed)
            val retained = matches.mapTo(mutableSetOf()) { it.normalizedName }
            // Claim each new spelling with an insert so a concurrent write cannot reassign it.
            names.filterNot(retained::contains).sorted().forEach { brandNames.claim(it, brand.id) }
            brandNames.flush()
        }
        val after = brand.dto()
        audit.record(command, brand.id, before?.let { LibrarySnapshot(it, it.revision) }, LibrarySnapshot(after, after.revision))
        return after
    }

    @Transactional(readOnly = true)
    fun merchantRequests(actor: Authentication, merchantId: String?): List<PackRequestDto> {
        val scope = merchantScope(actor, merchantId)
        if (!merchants.existsById(scope)) libraryMissing()
        return requests.findByMerchantIdOrderByCreatedAtDescIdAsc(scope, PageRequest.of(0, 100)).map(ProductLibraryRequest::dto)
    }

    @Transactional
    fun submitRequest(actor: Authentication, merchantId: String?, input: PackRequestWrite): PackRequestDto {
        val scope = merchantScope(actor, merchantId)
        val merchant = merchants.lockForCatalogCreate(scope) ?: libraryMissing()
        val command = audit.command(actor.name, "REQUEST_PACK", null, input.idempotencyKey, "Vendor requested a packaged item.", input, scope)
        audit.replay(command, PackRequestDto::class.java)?.let { return it }
        if (!merchant.canTradeAt(Instant.now())) libraryForbidden()
        val category = ApiInputPolicy.optionalIdentifier(input.category, "category")
        requireApiInput(category == null || categories.findById(category).orElse(null)?.active == true) {
            "Choose an active catalog category."
        }
        val brand = ApiInputPolicy.optionalShortText(input.brand, "brand", ProductLibraryNameLimit)
        requireApiInput(brand == null || input.unbranded != true) { "Enter a brand or mark the item as unbranded." }
        val (barcode, _) = libraryBarcode(input.barcode)
        val name = ApiInputPolicy.requiredShortText(input.name, "name", ProductLibraryNameLimit)
        requireApiInput(normalizeProductName(name).isNotBlank()) { "The product name must contain a letter or number." }
        val request = requests.saveAndFlush(ProductLibraryRequest(
            UUID.randomUUID().toString(), scope, name,
            category, brand, input.unbranded, ApiInputPolicy.optionalShortText(input.variant, "variant", 100), input.packType,
            libraryNetQuantity(input.netQuantity, input.netUnit), input.netUnit, libraryPackCount(input.packCount), barcode,
        ))
        val after = request.dto()
        audit.record(command, request.id, null, LibrarySnapshot(after, after.revision))
        return after
    }

    @Transactional(readOnly = true)
    fun requestPage(actor: Authentication, status: PackRequestStatus?, page: Int, limit: Int): ProductLibraryPage<PackRequestDto> {
        audit.administrator(actor)
        libraryPage(page, limit)
        val result = requests.matching(status, PageRequest.of(page, limit))
        return ProductLibraryPage(result.content.map(ProductLibraryRequest::dto), page, limit, result.hasNext())
    }

    @Transactional
    fun reviewRequest(actor: Authentication, id: String, input: PackRequestReview): PackRequestDto {
        audit.administrator(actor)
        val request = requests.lock(libraryId(id)) ?: libraryMissing()
        val command = audit.command(actor.name, "REVIEW_PACK_REQUEST", request.id, input.idempotencyKey,
            input.reason ?: "Operator reviewed packaged item request.", input)
        audit.replay(command, PackRequestDto::class.java)?.let { return it }
        libraryRevision(input.expectedRevision, request.revision)
        requireApiInput(request.status != PackRequestStatus.RESOLVED) { "This request is already resolved." }
        val message = ApiInputPolicy.optionalLongText(input.message, "message", 500)
        val linkedItemId = when (input.status) {
            PackRequestStatus.NEEDS_DETAILS -> {
                requireApiInput(message != null && input.linkedItemId == null) {
                    "Explain what details the shop should provide."
                }
                null
            }
            PackRequestStatus.RESOLVED -> {
                val itemId = input.linkedItemId
                requireApiInput(itemId != null) { "Select the published pack that resolves this request." }
                library.requireSelectable(requireNotNull(itemId)).id
            }
            PackRequestStatus.PENDING -> {
                requireApiInput(false) { "Choose Needs details or Resolved." }
                null
            }
        }
        val before = request.dto()
        request.status = input.status
        request.linkedItemId = linkedItemId
        request.message = message
        request.revision += 1
        val after = requests.saveAndFlush(request).dto()
        audit.record(command, request.id, LibrarySnapshot(before, before.revision), LibrarySnapshot(after, after.revision))
        return after
    }

    private fun merchantScope(actor: Authentication, requested: String?): String {
        if (!actor.hasAnyRole(productLibraryMerchantRoles)) libraryForbidden()
        audit.activeActor(actor, productLibraryMerchantRoles)
        val merchant = ApiInputPolicy.optionalIdentifier(requested, "merchantId") ?: actor.merchantScopeIds().singleOrNull()
        requireApiInput(merchant != null) { "Choose the shop for this request." }
        if (!actor.hasMerchantScope(requireNotNull(merchant))) libraryForbidden()
        return merchant
    }
}

private val productLibraryMerchantRoles = setOf(RoleCode.MERCHANT_OWNER, RoleCode.MERCHANT_STAFF)

private fun ProductLibraryBrand.dto() = ProductLibraryBrandDto(id, name, libraryAliasesFromText(aliases), revision)

private fun ProductLibraryBrand.match(reason: ProductLibraryBrandMatchReason) =
    ProductLibraryBrandMatch(id, name, libraryAliasesFromText(aliases), reason)

private fun ProductLibraryRequest.dto() = PackRequestDto(
    id, merchantId, name, category, brand, unbranded, variant, packType, netQuantity?.stripTrailingZeros(),
    netUnit, packCount, barcode, status, linkedItemId, message, revision, createdAt,
)
