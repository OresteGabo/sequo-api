package dev.orestegabo.sequo_api.domain.catalog

import dev.orestegabo.sequo.reference.PublicReferenceKind
import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.api.requireApiInput
import dev.orestegabo.sequo_api.domain.commerce.CommerceMerchantRepository
import dev.orestegabo.sequo_api.domain.commerce.CommerceProductRepository
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import dev.orestegabo.sequo_api.domain.platform.PlatformCommerceService
import dev.orestegabo.sequo_api.domain.reference.PublicReferenceRegistry
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

private const val ReviewCandidateLimit = 24

@Service
class ProductLibraryOfferMatching(
    private val products: CommerceProductRepository,
    private val merchants: CommerceMerchantRepository,
    private val publicReferences: PublicReferenceRegistry,
    private val families: ProductReferenceService,
    private val brands: ProductLibraryBrandRepository,
    private val library: ProductLibraryService,
    private val platformCommerce: PlatformCommerceService,
    private val db: NamedParameterJdbcTemplate,
) {
    fun resolveMerchantId(raw: String): String = resolve(PublicReferenceKind.MERCHANT, raw, "merchantId")
    fun resolveProductId(raw: String): String = resolve(PublicReferenceKind.PRODUCT, raw, "productId")

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun list(merchantId: String, q: String, page: Int, limit: Int): ProductLibraryPage<PackagedOfferLinkOfferDto> {
        libraryPage(page, limit)
        val merchant = merchants.findById(resolveMerchantId(merchantId)).orElse(null) ?: libraryMissing()
        val query = ApiInputPolicy.optionalShortText(q, "q", 160)
        val params = mutableMapOf<String, Any>("merchantId" to merchant.id, "limit" to limit + 1, "offset" to page * limit)
        val search = if (query == null) "" else {
            // Search names inside the merchant scope. A full reference also resolves directly.
            val internalId = publicReferences.resolve(PublicReferenceKind.PRODUCT, query) ?: query
            params["exactId"] = internalId
            params["text"] = "%${normalizeProductName(query).split(' ').filter(String::isNotEmpty).joinToString("%")}%"
            """
            and (p.id = :exactId or
                replace(replace(translate(lower(p.name), 'àâäáãåçéèêëíìîïñóòôöõúùûüýÿ',
                    'aaaaaaceeeeiiiinooooouuuuyy'), 'œ', 'oe'), 'æ', 'ae') like :text)
            """
        }
        val candidates = db.queryForList(
            "select p.id from products p where p.merchant_id = :merchantId " + search +
                " order by p.updated_at desc, p.id limit :limit offset :offset",
            params, String::class.java,
        ).filterNotNull()
        val ids = candidates.take(limit)
        val records = products.findAllById(ids).associateBy { it.id }
        val projections = ids.mapNotNull(records::get)
        val familyIds = families.byIds(projections.mapNotNull { it.productReferenceId })
        val camera = cameraEvidence(projections)
        val merchantRef = publicReferences.findReference(PublicReferenceKind.MERCHANT, merchant.id)
        return ProductLibraryPage(
            projections.map { it.snapshot(merchant, merchantRef, familyIds[it.productReferenceId]?.id, it.id in camera) },
            page, limit, candidates.size > limit,
        )
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun preview(request: PackagedOfferLinkPreviewRequest): PackagedOfferLinkPreview {
        val merchant = merchants.findById(resolveMerchantId(request.merchantId)).orElse(null) ?: libraryMissing()
        val product = products.findByIdAndMerchantId(resolveProductId(request.productId), merchant.id) ?: libraryMissing()
        val familyId = families.get(product.productReferenceId)?.id
        val camera = product.id in cameraEvidence(listOf(product))
        val facts = facts(product, familyId, request.evidence, camera)
        val ids = candidateIds(facts, product.productLibraryItemId)
        val page = library.offerReviewItems(ids.take(ReviewCandidateLimit))
        val currentlyOffered = offeredItemIds(merchant.id, page.map { it.id }, excludedProductId = product.id)
        val candidates = disambiguateOfferReviewCandidates(
            page.map { evaluateOfferReviewCandidate(it, facts, it.id in currentlyOffered) }
        ).sortedWith(compareBy<PackagedOfferLinkCandidateDto> { it.decision.ordinal }
                .thenByDescending { it.evidence.size }.thenBy { it.item.name }.thenBy { it.item.id })
        val merchantRef = publicReferences.findReference(PublicReferenceKind.MERCHANT, merchant.id)
        val ambiguity = if (candidates.none { it.decision == PackagedOfferLinkDecision.EXACT } &&
            candidates.any { "AMBIGUOUS_EXACT_MATCH" in it.codes }) listOf("AMBIGUOUS_EXACT_MATCH") else emptyList()
        return PackagedOfferLinkPreview(
            product.snapshot(merchant, merchantRef, familyId, camera), candidates, product.reviewedProductLibraryLinkId,
            facts.globalConflicts + ambiguity, facts.missingFacts, ids.size > ReviewCandidateLimit,
        )
    }

    private fun facts(product: ProductRecord, familyId: String?, evidence: PackagedOfferLinkEvidence?, camera: Boolean): OfferReviewFacts {
        evidence?.brandId?.let {
            requireApiInput(brands.existsById(libraryId(it))) { "Choose an existing managed brand for the evidence." }
        }
        val recognized = recognizedBrands(product)
        val relatedLegacyMedia = !product.imageUrl.isNullOrBlank() || !product.gallerySelection.isNullOrBlank() ||
            db.queryForList("select id from catalog_images where product_id = :product and moderation_status = 'Approved' limit 1",
                mapOf("product" to product.id), String::class.java).isNotEmpty()
        return offerReviewFacts(product, familyId, recognized, evidence, platformCommerce.customizations(product.id), camera, relatedLegacyMedia)
    }

    private fun resolve(kind: PublicReferenceKind, raw: String, field: String): String {
        val identifier = ApiInputPolicy.requiredIdentifier(raw, field)
        return publicReferences.resolve(kind, identifier) ?: identifier
    }

    private fun ProductRecord.snapshot(
        merchant: MerchantRecord, merchantRef: String?, familyId: String?, cameraEvidence: Boolean,
    ) = PackagedOfferLinkOfferDto(
        productId = id,
        merchantId = merchant.id,
        merchantName = merchant.name,
        productPublicReference = publicReferences.findReference(PublicReferenceKind.PRODUCT, id),
        merchantPublicReference = merchantRef,
        revision = version,
        name = name,
        category = category,
        subcategory = subcategory,
        familyId = familyId,
        priceCfa = basePriceCfa,
        outOfStock = outOfStock,
        status = status,
        productLibraryItemId = productLibraryItemId,
        currentLinkId = reviewedProductLibraryLinkId,
        packageVolumeMl = packageVolumeMl,
        cameraVerified = cameraEvidence,
    )

    private fun recognizedBrands(product: ProductRecord): Set<String> {
        val possibleNames = listOfNotNull(product.name, product.detail).flatMap(::offerBrandPhrases).distinct()
        if (possibleNames.isEmpty()) return emptySet()
        return db.queryForList(
            "select distinct brand_id from product_library_brand_names where normalized_name in (:names)",
            mapOf("names" to possibleNames), String::class.java,
        ).filterNotNull().toSet()
    }

    private fun cameraEvidence(records: List<ProductRecord>): Set<String> {
        if (records.isEmpty()) return emptySet()
        val primaryIds = records.filter { it.cameraVerified && it.imageUrl == catalogProductImagePath(it.id) }.map { it.id }
        val primary = if (primaryIds.isEmpty()) emptyList() else db.queryForList(
            "select product_id from catalog_camera_payloads where product_id in (:ids)",
            mapOf("ids" to primaryIds), String::class.java,
        )
        val gallery = db.query(
            """
            select image.product_id, image.id, image.public_url from catalog_images image
            join catalog_gallery_camera_payloads proof on proof.image_id = image.id
            where image.product_id in (:ids) and image.source = 'SellerLiveCapture'
            """.trimIndent(),
            mapOf("ids" to records.map { it.id }),
        ) { row, _ ->
            val owner = row.getString("product_id")
            owner?.takeIf { row.getString("public_url") == catalogGalleryImagePath(it, row.getString("id")) }
        }
        return (primary + gallery).filterNotNull().toSet()
    }

    private fun offeredItemIds(merchant: String, itemIds: List<String>, excludedProductId: String): Set<String> {
        if (itemIds.isEmpty()) return emptySet()
        return db.queryForList(
            """
            select distinct product_library_item_id from products
            where merchant_id = :merchant and id <> :excluded and product_library_item_id in (:items) and status <> 'ARCHIVED'
            """.trimIndent(),
            mapOf("merchant" to merchant, "excluded" to excludedProductId, "items" to itemIds),
            String::class.java,
        ).filterNotNull().toSet()
    }

    private fun candidateIds(facts: OfferReviewFacts, currentItemId: String?): List<String> {
        val params = mutableMapOf<String, Any>("limit" to ReviewCandidateLimit + 1)
        val candidates = mutableListOf<String>()
        val rank = mutableListOf<String>()
        currentItemId?.let {
            params["current"] = it
            candidates += "i.id = :current"
            rank += "case when i.id = :current then 0 else 1 end"
        }
        facts.verifiedBarcode?.let {
            params["barcode"] = it
            candidates += "i.barcode_key = :barcode"
            rank += "case when i.barcode_key = :barcode then 0 else 1 end"
        }
        val exactKeys = facts.exactIdentityKeys()
        if (exactKeys.isNotEmpty()) {
            params["identities"] = exactKeys
            candidates += "i.identity_key in (:identities)"
            rank += "case when i.identity_key in (:identities) then 0 else 1 end"
        }
        if (facts.familyId != null) {
            params["family"] = facts.familyId
            candidates += "i.family_id = :family"
        } else {
            val words = facts.name.split(' ').filter { it.length >= 3 }.distinct().take(6)
            val named = words.mapIndexed { index, word ->
                params["word$index"] = "%$word%"
                "i.search_text like :word$index"
            }
            if (named.isNotEmpty()) {
                val category = facts.category?.let {
                    params["category"] = it
                    "i.category = :category and "
                }.orEmpty()
                candidates += "($category(${named.joinToString(" or ")}))"
            }
        }
        if (candidates.isEmpty()) return emptyList()
        if (facts.name.isNotBlank()) {
            params["exactName"] = "%|${facts.name}|%"
            rank += "case when i.search_text like :exactName then 0 else 1 end"
        }
        rank += listOf("i.name", "i.id")
        val current = if (currentItemId == null) "" else "or i.id = :current"
        return db.queryForList(
            """
            select i.id from product_library_items i
            where ((i.status = 'PUBLISHED' and i.cover_image_id is not null) $current)
              and (${candidates.joinToString(" or ")})
            order by ${rank.joinToString()} limit :limit
            """.trimIndent(), params, String::class.java,
        ).filterNotNull()
    }
}

private fun offerBrandPhrases(value: String): List<String> {
    val words = normalizeProductName(value).split(' ').filter(String::isNotEmpty).take(100)
    return words.indices.flatMap { first ->
        (first + 1..minOf(first + 8, words.size)).map { end -> words.subList(first, end).joinToString(" ") }
    }.filter { it.length in 2..120 }
}
