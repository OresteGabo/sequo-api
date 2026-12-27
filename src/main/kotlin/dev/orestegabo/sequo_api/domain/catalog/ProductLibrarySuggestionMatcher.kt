package dev.orestegabo.sequo_api.domain.catalog

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal

private const val CandidateLimit = 12
private const val NearMatchLimit = 4
private val ExactReasons = setOf(SuggestionMatchReason.VERIFIED_BARCODE, SuggestionMatchReason.EXACT_PACK)
private val NameFields = setOf("name", "nameFr", "nameEn")
private val PackFields = setOf("packType", "netQuantity", "netUnit", "packCount")
private val BrandFields = setOf("brand", "brandStatus", "brandId", "unbranded")

@Component
internal class ProductLibrarySuggestionMatcher(
    private val brands: ProductLibraryBrandRepository,
    private val brandNames: ProductLibraryBrandNameRepository,
    private val items: ProductLibraryItemRepository,
    private val db: NamedParameterJdbcTemplate,
) {
    @Transactional(readOnly = true)
    fun match(suggestions: List<ProductLibrarySuggestion>): Map<String, ProductSuggestionMatches> {
        if (suggestions.isEmpty()) return emptyMap()
        val names = suggestions.associate { row ->
            row.id to row.brand?.let { normalizedNames(listOf(it.name) + it.aliases) }.orEmpty()
        }
        val namesByKey = brandNames.findAllById(names.values.flatten().distinct())
            .associate { it.normalizedName to it.brandId }
        val brandsById = brands.findAllById(namesByKey.values.distinct()).associateBy { it.id }
        val facts = suggestions.map { row ->
            val brand = names.getValue(row.id).mapNotNull(namesByKey::get).distinct().singleOrNull()
            SuggestionMatchFacts(row, brand?.let(brandsById::get))
        }
        val barcodeKeys = facts.mapNotNull { it.barcodeKey }.distinct()
        val identityKeys = facts.mapNotNull { it.identityKey }.distinct()
        val byBarcode = if (barcodeKeys.isEmpty()) emptyMap()
        else items.findByBarcodeKeyIn(barcodeKeys).associateBy { it.barcodeKey }
        val byIdentity = if (identityKeys.isEmpty()) emptyMap()
        else items.findByIdentityKeyIn(identityKeys).associateBy { it.identityKey }
        val primary = (byBarcode.values + byIdentity.values).associateBy { it.id }
        val nearIds = nearCandidateIds(facts)
        val otherIds = nearIds.values.flatten().distinct().filterNot(primary::containsKey)
        val byId = primary + items.findAllById(otherIds).associateBy { it.id }

        return facts.associate { input ->
            val specific = listOfNotNull(byBarcode[input.barcodeKey], byIdentity[input.identityKey])
            val specificIds = specific.mapTo(mutableSetOf()) { it.id }
            val candidates = (specific + nearIds[input.row.id].orEmpty().mapNotNull(byId::get))
                .distinctBy { it.id }.map(input::compare)
            val exact = candidates.singleOrNull { it.reason == SuggestionMatchReason.VERIFIED_BARCODE }
                ?: candidates.singleOrNull { it.reason == SuggestionMatchReason.EXACT_PACK }
            val near = candidates.asSequence().filter { it.id != exact?.id }
                .sortedWith(compareBy<SuggestionItemMatch> { it.reason != SuggestionMatchReason.BARCODE_CONFLICT }
                    .thenBy { it.id !in specificIds }.thenBy { it.name }.thenBy { it.id })
                .take(NearMatchLimit).map {
                    if (it.reason in ExactReasons) it.copy(reason = SuggestionMatchReason.SIMILAR_PACK) else it
                }.toList()
            input.row.id to ProductSuggestionMatches(
                input.brand?.let { SuggestionBrandMatch(it.id, it.name) }, exact, near,
            )
        }
    }

    private fun nearCandidateIds(facts: List<SuggestionMatchFacts>): Map<String, List<String>> {
        val parameters = mutableMapOf<String, Any>("candidateLimit" to CandidateLimit)
        val branches = facts.mapIndexedNotNull { index, input ->
            val family = input.row.familyId
            val brand = input.brand?.id
            if (family == null && brand == null) return@mapIndexedNotNull null
            parameters["suggestion$index"] = input.row.id
            val sameFamily = family?.let {
                parameters["family$index"] = it
                "i.family_id = :family$index"
            } ?: "false"
            val sameBrand = brand?.let {
                parameters["brand$index"] = it
                "i.brand_id = :brand$index"
            } ?: "false"
            val sameTitle = input.names.take(3).mapIndexed { nameIndex, name ->
                val parameter = "name${index}_$nameIndex"
                parameters[parameter] = "%|$name|%"
                "i.search_text like :$parameter"
            }.joinToString(" or ").ifEmpty { "false" }
            val category = input.row.category?.let {
                parameters["category$index"] = it
                "and (i.category = :category$index or i.category is null)"
            }.orEmpty()
            """
                select cast(:suggestion$index as varchar(100)) as suggestion_id, candidate.id
                from (
                    select i.id from product_library_items i
                    where (($sameFamily) and ($sameBrand or $sameTitle)
                           or ($sameBrand) and ($sameTitle)) $category
                    order by case when $sameTitle then 0 else 1 end,
                             case when $sameBrand then 0 else 1 end, i.id
                    limit :candidateLimit
                ) candidate
            """.trimIndent()
        }
        if (branches.isEmpty()) return emptyMap()
        return db.query(branches.joinToString(" union all "), parameters) { row, _ ->
            row.getString("suggestion_id") to row.getString("id")
        }.groupBy({ it.first }, { it.second })
    }
}

private class SuggestionMatchFacts(val row: ProductLibrarySuggestion, val brand: ProductLibraryBrand?) {
    private val sourceNames = listOfNotNull(row.name, row.nameFr, row.nameEn) + row.aliases
    val names = normalizedNames(sourceNames)
    private val measurementNames = normalizedNames(sourceNames.map(::canonicalMeasureInName)).toSet()
    val barcodeKey = row.barcode?.value?.takeIf(String::validGtin)?.gtin14Key()
    private val brandId = brand?.id ?: "unbranded".takeIf { row.unbranded == true }
    private val amount = netContent(row.netQuantity, row.netUnit)
    private val confirmed = row.evidence.confirmedFields.toSet()
    val identityKey: String? = calculateIdentity()

    private fun calculateIdentity(): String? {
        val family = row.familyId ?: return null
        val brand = brandId ?: return null
        val type = row.packType ?: return null
        val net = amount ?: return null
        val count = row.packCount ?: return null
        return libraryPackIdentity(family, brand, row.variant, type, net.quantity, net.unit, count)
    }

    fun compare(item: ProductLibraryItem): SuggestionItemMatch {
        val existingNames = listOfNotNull(item.name, item.nameFr) + libraryAliasesFromText(item.aliases)
        val matchingName = normalizedNames(existingNames.map(::canonicalMeasureInName))
            .any(measurementNames::contains)
        val existingBrand = item.brandId ?: "unbranded".takeIf { item.unbranded }
        val existingAmount = netContent(item.netQuantity, item.netUnit)
        val sourceMaterials = materials(row.packagingMaterial)
        val itemMaterials = materials(item.variant) + materials(item.name, true) + materials(item.nameFr, true)
        val sameMaterial = if (sourceMaterials.isEmpty() && itemMaterials.isEmpty()) {
            row.packagingMaterial == null && row.packType !in MaterialSensitivePacks
        } else {
            "packagingMaterial" in confirmed && sourceMaterials.size == 1 && sourceMaterials == itemMaterials
        }
        val sourceVariant = compareVariant(row.variant)
        val itemVariant = compareVariant(item.variant)
        val barcodeMatches = barcodeKey != null && item.barcodeKey == barcodeKey
        val levelMatches = when (row.barcode?.level) {
            SuggestionBarcodeLevel.SINGLE_ITEM -> row.packCount == 1 && item.packCount == 1
            SuggestionBarcodeLevel.OUTER_PACK -> (row.packCount ?: 0) > 1 && (item.packCount ?: 0) > 1
            null -> false
        }
        val actualBarcode = item.barcode?.takeIf(String::validGtin)?.gtin14Key()
        val contradiction = disagrees(row.category, item.category) || disagrees(row.familyId, item.familyId) ||
            disagrees(brandId, existingBrand) || disagrees(row.packType, item.packType) ||
            disagrees(amount, existingAmount) || disagrees(row.packCount, item.packCount) ||
            disagrees(sourceVariant, itemVariant) ||
            (sourceMaterials.isNotEmpty() && itemMaterials.isNotEmpty() && sourceMaterials != itemMaterials)
        val supported = row.evidence.identityStatus == SuggestionIdentityStatus.EVIDENCE_BACKED &&
            row.completeness != SuggestionCompleteness.NEEDS_REVIEW && row.conflictingFields.isEmpty() &&
            matchingName && confirmed.any(NameFields::contains) && confirmed.containsAll(PackFields) &&
            confirmed.any(BrandFields::contains) &&
            brandId != null && brandId == existingBrand && amount != null && amount == existingAmount &&
            row.packType != null && row.packType == item.packType && row.packCount != null && row.packCount == item.packCount &&
            (row.variant == null || "variant" in confirmed) && sourceVariant == itemVariant && sameMaterial && !contradiction
        val exactPack = supported && row.category != null && row.category == item.category &&
            row.familyId != null && row.familyId == item.familyId
        val reason = when {
            barcodeMatches && (actualBarcode != barcodeKey || !levelMatches || contradiction) -> SuggestionMatchReason.BARCODE_CONFLICT
            barcodeMatches && supported -> SuggestionMatchReason.VERIFIED_BARCODE
            exactPack && disagrees(barcodeKey, actualBarcode) -> SuggestionMatchReason.BARCODE_CONFLICT
            exactPack -> SuggestionMatchReason.EXACT_PACK
            else -> SuggestionMatchReason.SIMILAR_PACK
        }
        return SuggestionItemMatch(item.id, item.name, item.status, item.revision, reason)
    }
}

private fun normalizedNames(values: List<String>): List<String> =
    values.map(::normalizeProductName).filter(String::isNotBlank).distinct()

private val LabelMeasure = Regex("(?i)(?<![\\p{L}\\p{N}])([0-9]+(?:[.,][0-9]+)?)\\s*(ml|cl|l|kg|g)(?![\\p{L}\\p{N}])")

private fun canonicalMeasureInName(value: String): String = LabelMeasure.replace(value) {
    val unit = it.groupValues[2].uppercase()
    val quantity = it.groupValues[1].replace(',', '.').toBigDecimal()
    val measure = if (unit == "CL") OfferNetContent.from(quantity.movePointRight(1), ProductPackUnit.ML)
    else OfferNetContent.from(quantity, ProductPackUnit.valueOf(unit))
    "${measure.quantity.toPlainString()} ${measure.unit}"
}

private fun netContent(quantity: BigDecimal?, unit: ProductPackUnit?): OfferNetContent? =
    if (quantity == null || unit == null) null else OfferNetContent.from(quantity, unit)

private fun <T> disagrees(left: T?, right: T?): Boolean = left != null && right != null && left != right

private val MaterialSensitivePacks = setOf(ProductPackType.BOTTLE, ProductPackType.JAR, ProductPackType.TUB)
private val MaterialTerms = mapOf(
    "glass" to listOf("verre", "glass"), "plastic" to listOf("pet", "plastique", "plastic"),
    "recycled-plastic" to listOf("plastique recycle", "recycled plastic", "rpet"),
    "metal" to listOf("metal", "acier", "aluminium", "steel", "aluminum"),
    "cardboard" to listOf("carton", "cardboard", "paperboard"),
)

private fun materials(value: String?, packContext: Boolean = false): Set<String> {
    val text = " ${normalizeProductName(value.orEmpty())} "
    val matches = MaterialTerms.filterValues { terms -> terms.any { term ->
        if (packContext) " en $term " in text || " $term bottle " in text || " $term jar " in text
        else " $term " in text
    } }.keys
    return if ("recycled-plastic" in matches) matches - "plastic" else matches
}

private fun compareVariant(value: String?): String? {
    val normalized = normalizeProductName(value.orEmpty())
    val materialTerms = MaterialTerms.values.flatten().sortedByDescending(String::length)
    var variant = " $normalized "
    for (term in materialTerms) variant = variant.replace(" en $term ", " ").replace(" $term ", " ")
    return variant.trim().takeIf(String::isNotBlank)?.let(::libraryVariant)
}
