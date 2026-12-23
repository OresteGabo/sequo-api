package dev.orestegabo.sequo_api.domain.admin

import dev.orestegabo.sequo.reference.PublicReferenceKind
import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.api.requireApiInput
import dev.orestegabo.sequo_api.domain.catalog.CatalogProductStatus
import dev.orestegabo.sequo_api.domain.catalog.ProductRecord
import dev.orestegabo.sequo_api.domain.commerce.CommerceMerchantRepository
import dev.orestegabo.sequo_api.domain.commerce.CommerceProductRepository
import dev.orestegabo.sequo_api.domain.reference.PublicReferenceRegistry
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Slice
import org.springframework.data.domain.Sort
import org.springframework.data.jpa.domain.Specification
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

data class AdminCatalogListingDto(
    val id: String,
    val publicReference: String,
    val name: String,
    val merchantId: String?,
    val merchantReference: String?,
    val merchantName: String?,
    val status: CatalogProductStatus,
    val priceCfa: Int?,
    val bargainingEnabled: Boolean,
    val outOfStock: Boolean,
)

internal const val MaxCatalogPage = 1000

@Service
class AdminCatalogListingsService(
    private val products: CommerceProductRepository,
    private val merchants: CommerceMerchantRepository,
    private val references: PublicReferenceRegistry,
) {
    @Transactional(readOnly = true)
    fun listings(
        q: String?, merchantId: String?, unassigned: Boolean, includeArchived: Boolean, includeInactive: Boolean, page: Int, limit: Int,
    ): AdminDirectoryPage<AdminCatalogListingDto> {
        val query = ApiInputPolicy.optionalShortText(q, "q", 160)
        val merchant = ApiInputPolicy.optionalIdentifier(merchantId, "merchantId")
        requireApiInput(query != null || merchant != null || unassigned) { "Choose a merchant or enter a product search." }
        requireApiInput(merchant == null || !unassigned) { "Choose either a merchant or products without a merchant." }
        requireApiInput(page in 0..MaxCatalogPage) { "page must be between 0 and $MaxCatalogPage." }
        requireApiInput(limit in 1..100) { "limit must be between 1 and 100." }

        val referencedId = query?.let { references.resolve(PublicReferenceKind.PRODUCT, it) }
        val nameTerm = query?.lowercase()?.replace("!", "!!")?.replace("%", "!%")?.replace("_", "!_")
        val filters = Specification<ProductRecord> { root, _, builder ->
            val merchantField = root.get<String>("merchantId")
            val merchantMatch = when {
                merchant != null -> builder.equal(merchantField, merchant)
                unassigned -> builder.isNull(merchantField)
                else -> null
            }
            val status = root.get<CatalogProductStatus>("status")
            val statusMatch = when {
                includeArchived -> null
                includeInactive -> builder.notEqual(status, CatalogProductStatus.ARCHIVED)
                else -> builder.equal(status, CatalogProductStatus.ACTIVE)
            }
            val searchMatch = when {
                referencedId != null -> builder.equal(root.get<String>("id"), referencedId)
                nameTerm != null -> builder.or(
                    builder.like(builder.lower(root.get("name")), "%$nameTerm%", '!'),
                    builder.equal(root.get<String>("id"), query),
                )
                else -> null
            }
            builder.and(*listOfNotNull(merchantMatch, statusMatch, searchMatch).toTypedArray())
        }
        val paging = PageRequest.of(page, limit, Sort.by("name", "id"))
        val result = products.findBy<ProductRecord, Slice<ProductRecord>>(filters) { it.slice(paging) }
        val merchantIds = result.content.mapNotNull(ProductRecord::merchantId).distinct()
        val merchantNames = merchants.findAllById(merchantIds).associate { it.id to it.name }
        val merchantReferences = merchantIds.associateWith { references.reference(PublicReferenceKind.MERCHANT, it) }
        return AdminDirectoryPage(result.content.map { product ->
            AdminCatalogListingDto(
                id = product.id,
                publicReference = references.reference(PublicReferenceKind.PRODUCT, product.id),
                name = product.name,
                merchantId = product.merchantId,
                merchantReference = merchantReferences[product.merchantId],
                merchantName = merchantNames[product.merchantId],
                status = product.status,
                priceCfa = product.basePriceCfa,
                bargainingEnabled = product.bargainingEnabled,
                outOfStock = product.outOfStock,
            )
        }, result.number, result.size, result.number < MaxCatalogPage && result.hasNext())
    }
}

@RestController
@RequestMapping("/api/admin/web/catalog/listings")
class AdminCatalogListingsController(private val service: AdminCatalogListingsService) {
    @GetMapping
    fun listings(
        authentication: Authentication?,
        @RequestParam(required = false) q: String?,
        @RequestParam(required = false) merchantId: String?,
        @RequestParam(defaultValue = "false") unassigned: Boolean,
        @RequestParam(defaultValue = "false") includeArchived: Boolean,
        @RequestParam(defaultValue = "false") includeInactive: Boolean,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "50") limit: Int,
    ): ResponseEntity<Any> = adminControlRead(authentication) {
        ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(service.listings(q, merchantId, unassigned, includeArchived, includeInactive, page, limit))
    }
}
