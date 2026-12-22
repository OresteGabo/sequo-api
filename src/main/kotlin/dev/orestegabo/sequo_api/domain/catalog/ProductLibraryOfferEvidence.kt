package dev.orestegabo.sequo_api.domain.catalog

import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.api.requireApiInput
import dev.orestegabo.sequo_api.domain.platform.ProductCustomizationGroupDto
import dev.orestegabo.sequo_api.domain.platform.ProductOptionType
import java.math.BigDecimal
import java.util.Locale

internal data class OfferNetContent(val quantity: BigDecimal, val unit: ProductPackUnit) {
    companion object {
        fun from(quantity: BigDecimal, unit: ProductPackUnit): OfferNetContent {
            val (amount, base) = libraryBaseAmount(quantity, unit)
            return OfferNetContent(amount.stripTrailingZeros(), base)
        }
    }
}

internal data class RecordedOfferEvidence(
    val brand: Set<String>,
    val packType: Set<ProductPackType>,
    val netContent: Set<OfferNetContent>,
    val packCount: Set<Int>,
    val variant: Set<String>,
)

internal data class OfferReviewFacts(
    val familyId: String?,
    val category: String?,
    val name: String,
    val brand: Set<String>,
    val packType: Set<ProductPackType>,
    val netContent: Set<OfferNetContent>,
    val packCount: Set<Int>,
    val variant: Set<String>,
    val verifiedBarcode: String?,
    val independentIdentity: Boolean,
    val reviewedIdentityDetails: Boolean,
    val missingSources: List<String>,
    val globalConflicts: List<String>,
    val preservedEvidence: List<String>,
) {
    val missingFacts: List<String>
        get() = buildList {
            if (familyId == null) add("FAMILY")
            if (category == null) add("CATEGORY")
            if (brand.isEmpty()) add("BRAND")
            if (packType.isEmpty()) add("PACK_TYPE")
            if (netContent.isEmpty()) add("NET_CONTENT")
            if (packCount.isEmpty()) add("PACK_COUNT")
            if (variant.isEmpty()) add("VARIANT")
            addAll(missingSources)
        }

    fun exactIdentityKeys(): List<String> {
        val family = familyId ?: return emptyList()
        val knownBrand = brand.singleOrNull() ?: return emptyList()
        val type = packType.singleOrNull() ?: return emptyList()
        val net = netContent.singleOrNull() ?: return emptyList()
        val count = packCount.singleOrNull() ?: return emptyList()
        val knownVariant = variant.singleOrNull() ?: return emptyList()
        return (listOf(knownVariant) + VariantNames[knownVariant].orEmpty()).map {
            libraryPackIdentity(family, knownBrand, it, type, net.quantity, net.unit, count)
        }.distinct()
    }
}

internal fun offerReviewFacts(
    product: ProductRecord,
    familyId: String?,
    recognizedBrands: Set<String>,
    input: PackagedOfferLinkEvidence?,
    groups: List<ProductCustomizationGroupDto>,
    cameraEvidence: Boolean,
    hasLegacyGallery: Boolean,
): OfferReviewFacts {
    val recorded = recordedOfferEvidence(product, recognizedBrands)
    val barcodeSource = ApiInputPolicy.optionalLongText(input?.barcodeSource, "barcodeSource", 300)
    val identitySource = ApiInputPolicy.optionalLongText(input?.identitySource, "identitySource", 300)
    val enteredBrand = input?.brandId?.let(::libraryId)
    requireApiInput(enteredBrand == null || input?.unbranded != true) { "Choose a brand or mark the pack as unbranded." }
    val enteredNetQuantity = libraryNetQuantity(input?.netQuantity, input?.netUnit)
    val enteredNetUnit = input?.netUnit
    requireApiInput((enteredNetQuantity == null) == (enteredNetUnit == null)) { "Enter both the net quantity and unit." }
    val enteredNet = if (enteredNetQuantity != null && enteredNetUnit != null)
        OfferNetContent.from(enteredNetQuantity, enteredNetUnit) else null
    val enteredCount = libraryPackCount(input?.packCount)
    val enteredVariant = ApiInputPolicy.optionalShortText(input?.variant, "variant", 100)?.let {
        requireApiInput(normalizeProductName(it).isNotBlank()) { "The variant must contain a letter or number." }
        offerVariant(it)
    }
    val barcode = libraryBarcode(input?.barcode).second
    val enteredFacts = listOf(enteredBrand, input?.packType, enteredNet, enteredCount, enteredVariant, input?.unbranded?.takeIf { it })
    val reviewedIdentity = identitySource != null && enteredFacts.any { it != null }

    val brandEvidence = enteredBrand ?: "unbranded".takeIf { input?.unbranded == true }
    val brand = recorded.brand + listOfNotNull(brandEvidence.takeIf { reviewedIdentity })
    val type = recorded.packType + listOfNotNull(input?.packType.takeIf { reviewedIdentity })
    val net = recorded.netContent + listOfNotNull(enteredNet.takeIf { reviewedIdentity })
    val count = recorded.packCount + listOfNotNull(enteredCount.takeIf { reviewedIdentity })
    val variant = recorded.variant + listOfNotNull(enteredVariant.takeIf { reviewedIdentity })

    return OfferReviewFacts(
        familyId = familyId,
        category = product.category?.takeIf(String::isNotBlank)?.trim()?.lowercase(Locale.ROOT),
        name = normalizeProductName(product.name),
        brand = brand, packType = type, netContent = net, packCount = count, variant = variant,
        verifiedBarcode = barcode.takeIf { barcodeSource != null },
        independentIdentity = reviewedIdentity || product.packageVolumeMl?.let { it > 0 } == true,
        reviewedIdentityDetails = reviewedIdentity,
        missingSources = buildList {
            if (barcode != null && barcodeSource == null) add("BARCODE_SOURCE")
            if (!reviewedIdentity && enteredFacts.any { it != null }) add("IDENTITY_SOURCE")
        },
        globalConflicts = buildList {
            addAll(reviewedLibraryOptionConflicts(groups))
            if (product.status == CatalogProductStatus.ARCHIVED) add("OFFER_ARCHIVED")
            if (product.productLibraryItemId != null) add("ALREADY_LINKED")
            if (brand.size > 1) add("AMBIGUOUS_BRAND")
            if (type.size > 1) add("AMBIGUOUS_PACK_TYPE")
            if (net.size > 1) add("AMBIGUOUS_NET_CONTENT")
            if (count.size > 1) add("AMBIGUOUS_PACK_COUNT")
            if (variant.size > 1) add("AMBIGUOUS_VARIANT")
        },
        preservedEvidence = buildList {
            if (cameraEvidence) add("CAMERA_EVIDENCE_PRESERVED")
            else if (hasLegacyGallery) add("LEGACY_MEDIA_PRESERVED")
            if (groups.any { it.active && it.type == ProductOptionType.PREPARATION && it.minChoices == 0 }) {
                add("OPTIONAL_PREPARATION_PRESERVED")
            }
        },
    )
}

internal fun evaluateOfferReviewCandidate(
    item: ProductLibraryItemDto,
    facts: OfferReviewFacts,
    shopAlreadyOffersPack: Boolean,
): PackagedOfferLinkCandidateDto {
    val matches = facts.preservedEvidence.toMutableList()
    val mismatches = mutableListOf<String>()
    fun <T> compare(field: String, known: Set<T>, candidate: T?) {
        if (known.isEmpty()) return
        if (candidate == null || candidate !in known) mismatches += "${field}_MISMATCH"
        else if (known.size == 1) matches += "${field}_MATCH"
    }

    val itemBrand = item.brandId ?: "unbranded".takeIf { item.unbranded }
    val candidateQuantity = item.netQuantity
    val candidateUnit = item.netUnit
    val itemNet = if (candidateQuantity != null && candidateUnit != null) OfferNetContent.from(candidateQuantity, candidateUnit) else null
    compare("FAMILY", setOfNotNull(facts.familyId), item.familyId)
    compare("CATEGORY", setOfNotNull(facts.category), item.category?.lowercase(Locale.ROOT))
    compare("BRAND", facts.brand, itemBrand)
    compare("PACK_TYPE", facts.packType, item.packType)
    compare("NET_CONTENT", facts.netContent, itemNet)
    compare("PACK_COUNT", facts.packCount, item.packCount)
    compare("VARIANT", facts.variant, offerVariant(item.variant))

    val candidateBarcode = item.barcode?.takeIf(String::validGtin)?.padStart(14, '0')
    val barcodeMatch = facts.verifiedBarcode != null && facts.verifiedBarcode == candidateBarcode
    if (barcodeMatch) matches += "BARCODE_VERIFIED_MATCH"
    if (facts.verifiedBarcode != null && candidateBarcode != null && !barcodeMatch) mismatches += "BARCODE_MISMATCH"
    if (facts.name in (listOfNotNull(item.name, item.nameFr) + item.aliases).map(::normalizeProductName)) matches += "NAME_MATCH"
    if (facts.reviewedIdentityDetails) matches += "REVIEWED_IDENTITY_DETAILS"

    val blocking = facts.globalConflicts.toMutableList()
    if (item.status != ProductLibraryStatus.PUBLISHED || item.imageUrl == null || item.familyId == null ||
        item.category == null || itemBrand == null || item.packType == null || itemNet == null || item.packCount == null
    ) blocking += "ITEM_UNAVAILABLE"
    if (shopAlreadyOffersPack) blocking += "SHOP_ALREADY_OFFERS_PACK"

    val independentIdentity = facts.independentIdentity && StructuredIdentityFields.all { "${it}_MATCH" in matches }
    val authoritativeClassification = "FAMILY_MATCH" in matches && "CATEGORY_MATCH" in matches
    val missing = facts.missingFacts.toMutableList()
    if (!facts.independentIdentity && facts.missingFacts.none { it in StructuredIdentityFields }) missing += "IDENTITY_SOURCE"
    val decision = when {
        blocking.isNotEmpty() || (barcodeMatch && mismatches.isNotEmpty()) -> PackagedOfferLinkDecision.CONFLICT
        mismatches.isEmpty() && authoritativeClassification && (barcodeMatch || independentIdentity) -> PackagedOfferLinkDecision.EXACT
        else -> PackagedOfferLinkDecision.NEAR_MATCH
    }
    return PackagedOfferLinkCandidateDto(
        item, decision, (blocking + mismatches).distinct(), matches.distinct(),
        if (decision == PackagedOfferLinkDecision.EXACT) emptyList() else missing.distinct(),
    )
}

internal fun disambiguateOfferReviewCandidates(candidates: List<PackagedOfferLinkCandidateDto>): List<PackagedOfferLinkCandidateDto> {
    val exact = candidates.filter { it.decision == PackagedOfferLinkDecision.EXACT }
    if (exact.size <= 1) return candidates
    // A verified, unique barcode on the exact selling pack can resolve equivalent name spellings.
    val verifiedWinner = exact.singleOrNull { "BARCODE_VERIFIED_MATCH" in it.evidence }?.item?.id
    return candidates.map {
        if (it.decision != PackagedOfferLinkDecision.EXACT || it.item.id == verifiedWinner) it
        else it.copy(decision = PackagedOfferLinkDecision.CONFLICT, codes = it.codes + "AMBIGUOUS_EXACT_MATCH")
    }
}

private val StructuredIdentityFields = setOf("BRAND", "PACK_TYPE", "NET_CONTENT", "PACK_COUNT", "VARIANT")

private fun recordedOfferEvidence(product: ProductRecord, recognizedBrands: Set<String>): RecordedOfferEvidence {
    val text = listOfNotNull(product.name, product.detail).joinToString(" ")
    val normalized = normalizeProductName(text)
    val textPackTypes = ProductPackType.entries
        .filterNot { it in setOf(ProductPackType.OTHER, ProductPackType.PACK) }
        .filter { type -> normalizeProductName(type.searchTerms).split(" ").any(normalized::containsOfferPhrase) }.toSet()
    val packageVolumes = NetContentText.findAll(text).map { occurrence ->
        val amount = occurrence.groupValues[1].replace(',', '.').toBigDecimal()
        val unit = ProductPackUnit.valueOf(occurrence.groupValues[2].uppercase(Locale.ROOT))
        OfferNetContent.from(amount, unit)
    }.toSet()
    val structuredVolume = product.packageVolumeMl?.takeIf { it > 0 }?.let {
        OfferNetContent.from(it.toBigDecimal(), ProductPackUnit.ML)
    }
    val packCounts = (CountBefore.findAll(text) + CountAfter.findAll(text)).map { it.groupValues[1].toInt() }.toSet()
    return RecordedOfferEvidence(
        brand = recognizedBrands + listOfNotNull("unbranded".takeIf {
            listOf("unbranded", "sans marque").any(normalized::containsOfferPhrase)
        }),
        packType = textPackTypes,
        netContent = packageVolumes + listOfNotNull(structuredVolume),
        packCount = packCounts + listOfNotNull(1.takeIf {
            listOf("sold individually", "a l unite", "single bottle", "single can").any(normalized::containsOfferPhrase)
        }),
        variant = VariantNames.filterValues { names ->
            names.any(normalized.replace("non gazeuse", "eau plate")::containsOfferPhrase)
        }.keys,
    )
}

private fun String.containsOfferPhrase(phrase: String): Boolean = " $phrase " in " $this "

private fun offerVariant(variant: String?): String {
    val normalized = libraryVariant(variant)
    return VariantNames.entries.firstOrNull { normalized in it.value }?.key ?: normalized
}

private val NetContentText = Regex(
    "(?<![\\p{L}\\p{N}.,])([0-9]{1,7}(?:[.,][0-9]{1,6})?)\\s*(ml|kg|l|g)(?![\\p{L}\\p{N}])",
    RegexOption.IGNORE_CASE,
)
private val CountBefore = Regex(
    "(?<![\\p{L}\\p{N}])(?:pack of|case of|lot de|caisse de|x|×)\\s*([1-9][0-9]{0,3})(?![0-9.,]|\\s*(?:ml|kg|l|g)\\b)",
    RegexOption.IGNORE_CASE,
)
private val CountAfter = Regex(
    "(?<![\\p{L}\\p{N}.,])([1-9][0-9]{0,3})\\s*(?:[x×]|bottles?\\b|bouteilles?\\b|canettes?\\b|cans?\\b|unit[és]s?\\b)",
    RegexOption.IGNORE_CASE,
)

private val VariantNames = mapOf(
    "original" to setOf("original", "standard"),
    "sparkling" to setOf("sparkling", "gazeuse", "petillante"),
    "still" to setOf("still", "eau plate", "non gazeuse"),
    "zero" to setOf("zero"),
    "sugar free" to setOf("sugar free", "sans sucre"),
    "strawberry" to setOf("strawberry", "fraise"),
    "vanilla" to setOf("vanilla", "vanille"),
    "chocolate" to setOf("chocolate", "chocolat"),
    "mango" to setOf("mango", "mangue"),
    "pineapple" to setOf("pineapple", "ananas"),
)
