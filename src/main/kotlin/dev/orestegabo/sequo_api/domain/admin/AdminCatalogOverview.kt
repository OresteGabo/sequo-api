package dev.orestegabo.sequo_api.domain.admin

import dev.orestegabo.sequo.reference.HumanReference
import dev.orestegabo.sequo.reference.PublicReferenceKind
import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.api.requireApiInput
import dev.orestegabo.sequo_api.domain.catalog.CatalogProductStatus
import dev.orestegabo.sequo_api.domain.catalog.ProductRecord
import dev.orestegabo.sequo_api.domain.commerce.CatalogCategoryRepository
import dev.orestegabo.sequo_api.domain.commerce.CommerceMerchantRepository
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import org.springframework.data.domain.Page
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Sort
import org.springframework.data.jpa.domain.Specification
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.Locale

data class AdminCatalogOverviewDto(
    val shopCount: Long,
    val activeShopCount: Long,
    val listingCount: Long,
    val unassignedListingCount: Long,
    val activeListingCount: Long,
    val availableListingCount: Long,
)

enum class AdminCatalogShopStatus { ACTIVE, NOT_ACTIVE }

data class AdminCatalogShopDto(
    val id: String,
    val name: String,
    val status: String,
    val publicReference: String?,
    val supportReference: String?,
    val listingCount: Long,
    val categories: List<String>,
)

data class AdminCatalogShopPage(
    val items: List<AdminCatalogShopDto>,
    val page: Int,
    val limit: Int,
    val hasNext: Boolean,
    val total: Long,
)

@Service
class AdminCatalogOverviewService(
    private val merchants: CommerceMerchantRepository,
    private val categories: CatalogCategoryRepository,
    private val directory: AdminDirectorySearchService,
    private val db: NamedParameterJdbcTemplate,
) {
    @Transactional(readOnly = true)
    fun overview(): AdminCatalogOverviewDto =
        db.query(
            """
            select shops.*, listings.*
            from (
                select count(*) as shop_count,
                       count(case when status = 'ACTIVE' then 1 end) as active_shop_count
                from merchants
            ) shops
            cross join (
                select count(*) as listing_count,
                       count(case when merchant_id is null then 1 end) as unassigned_listing_count,
                       count(case when status = 'ACTIVE' then 1 end) as active_listing_count,
                       count(case when status = 'ACTIVE' and out_of_stock = false then 1 end) as available_listing_count
                from products
                where status <> 'ARCHIVED'
            ) listings
            """.trimIndent(),
            emptyMap<String, Any>(),
        ) { row, _ ->
            AdminCatalogOverviewDto(
                row.getLong("shop_count"), row.getLong("active_shop_count"), row.getLong("listing_count"),
                row.getLong("unassigned_listing_count"), row.getLong("active_listing_count"), row.getLong("available_listing_count"),
            )
        }.single()

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun shops(q: String?, status: AdminCatalogShopStatus?, category: String?, page: Int, limit: Int): AdminCatalogShopPage {
        requireApiInput(page in 0..MaxCatalogPage) { "page must be between 0 and $MaxCatalogPage." }
        requireApiInput(limit in 1..100) { "limit must be between 1 and 100." }
        val categoryKey = ApiInputPolicy.optionalIdentifier(category, "category")?.lowercase(Locale.ROOT)
        val registeredCategories = categories.findByActiveTrueOrderBySortOrderAsc().associate { it.key.lowercase(Locale.ROOT) to it.key }
        val search = directory.merchantSearchFilters(q)
        if (categoryKey != null && categoryKey !in registeredCategories) return AdminCatalogShopPage(emptyList(), page, limit, false, 0)
        val filters = search.and(shopFilters(status, categoryKey))
        val paging = PageRequest.of(page, limit, Sort.by(Sort.Order.desc("createdAt"), Sort.Order.asc("id")))
        val result = merchants.findBy<MerchantRecord, Page<MerchantRecord>>(filters) { it.page(paging) }
        val ids = result.content.map(MerchantRecord::id)
        val listingCounts = if (ids.isEmpty()) emptyMap() else listingCounts(ids)
        val references = if (ids.isEmpty()) emptyMap() else storedReferences(ids)
        val shopRows = result.content.map { shop ->
            val counts = listingCounts[shop.id].orEmpty()
            val identifiers = references[shop.id]
            AdminCatalogShopDto(
                shop.id, shop.name, shop.status, identifiers?.publicReference, identifiers?.supportReference,
                counts.sumOf { it.count }, counts.mapNotNull { it.category?.let(registeredCategories::get) }.sorted(),
            )
        }
        return AdminCatalogShopPage(shopRows, result.number, result.size, result.number < MaxCatalogPage && result.hasNext(), result.totalElements)
    }

    private fun shopFilters(status: AdminCatalogShopStatus?, category: String?): Specification<MerchantRecord> =
        Specification { shop, query, builder ->
            val state = shop.get<String>("status")
            val statusMatch = when (status) {
                AdminCatalogShopStatus.ACTIVE -> builder.equal(state, "ACTIVE")
                AdminCatalogShopStatus.NOT_ACTIVE -> builder.notEqual(state, "ACTIVE")
                null -> null
            }
            val categoryMatch = category?.let {
                val exists = requireNotNull(query).subquery(Int::class.javaObjectType)
                val listing = exists.from(ProductRecord::class.java)
                exists.select(builder.literal(1)).where(
                    builder.equal(listing.get<String>("merchantId"), shop.get<String>("id")),
                    builder.equal(builder.lower(builder.trim(listing.get<String>("category"))), it),
                    builder.notEqual(listing.get<CatalogProductStatus>("status"), CatalogProductStatus.ARCHIVED),
                )
                builder.exists(exists)
            }
            builder.and(*listOfNotNull(statusMatch, categoryMatch).toTypedArray())
        }

    private data class CategoryListingCount(val merchantId: String, val category: String?, val count: Long)

    private fun listingCounts(ids: List<String>): Map<String, List<CategoryListingCount>> =
        db.query(
            """
            select merchant_id, lower(trim(category)) as category_key, count(*) as listing_count
            from products
            where merchant_id in (:ids) and status <> 'ARCHIVED'
            group by merchant_id, lower(trim(category))
            """.trimIndent(),
            mapOf("ids" to ids),
        ) { row, _ -> CategoryListingCount(row.getString("merchant_id"), row.getString("category_key"), row.getLong("listing_count")) }
            .groupBy(CategoryListingCount::merchantId)

    private data class ShopReferences(val publicReference: String?, val supportReference: String?)

    private fun storedReferences(ids: List<String>): Map<String, ShopReferences> =
        db.query(
            """
            select m.id, public_ref.public_reference, support_ref.support_reference
            from merchants m
            left join public_entity_references public_ref on public_ref.entity_kind = :kind and public_ref.internal_id = m.id
            left join merchant_support_references support_ref on support_ref.merchant_id = m.id
            where m.id in (:ids)
            """.trimIndent(),
            mapOf("ids" to ids, "kind" to PublicReferenceKind.MERCHANT.name),
        ) { row, _ ->
            row.getString("id") to ShopReferences(
                row.getString("public_reference")?.takeIf { HumanReference.isValid(it, PublicReferenceKind.MERCHANT) },
                row.getString("support_reference"),
            )
        }.toMap()
}

@RestController
@RequestMapping("/api/admin/web/catalog")
class AdminCatalogOverviewController(private val catalog: AdminCatalogOverviewService) {
    @GetMapping("/overview")
    fun overview(authentication: Authentication?): ResponseEntity<Any> = adminControlRead(authentication) {
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(catalog.overview())
    }

    @GetMapping("/shops")
    fun shops(
        authentication: Authentication?,
        @RequestParam(required = false) q: String?,
        @RequestParam(required = false) status: AdminCatalogShopStatus?,
        @RequestParam(required = false) category: String?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "50") limit: Int,
    ): ResponseEntity<Any> = adminControlRead(authentication) {
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(catalog.shops(q, status, category, page, limit))
    }
}
