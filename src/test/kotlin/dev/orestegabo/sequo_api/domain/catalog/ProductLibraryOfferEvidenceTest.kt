package dev.orestegabo.sequo_api.domain.catalog

import dev.orestegabo.sequo_api.domain.platform.ProductCustomizationGroupDto
import dev.orestegabo.sequo_api.domain.platform.ProductCustomizationOptionDto
import dev.orestegabo.sequo_api.domain.platform.ProductOptionType
import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProductLibraryOfferEvidenceTest {
    private val sourceBrand = "11111111-1111-1111-1111-111111111111"

    @Test
    fun verifiedBarcodeRequiresProvenanceAndCannotOverrideRecordedContradictions() {
        val candidate = pack(barcode = "036000291452")
        val generic = offer("Eau")
        val supplied = PackagedOfferLinkEvidence(barcode = "00036000291452")
        val unverified = match(generic, candidate, supplied)
        assertEquals(PackagedOfferLinkDecision.NEAR_MATCH, unverified.decision)
        assertTrue("BARCODE_SOURCE" in unverified.missingFacts)
        assertFalse("BARCODE_VERIFIED_MATCH" in unverified.evidence)

        val verified = supplied.copy(barcodeSource = "Barcode read from the unit sold by this shop")
        val identified = match(generic, candidate, verified)
        assertEquals(PackagedOfferLinkDecision.EXACT, identified.decision)
        assertTrue("BARCODE_VERIFIED_MATCH" in identified.evidence)
        assertTrue(identified.missingFacts.isEmpty())

        val contradictory = match(offer("Bouteille de 1,5 L"), candidate, verified)
        assertEquals(PackagedOfferLinkDecision.CONFLICT, contradictory.decision)
        assertTrue("NET_CONTENT_MISMATCH" in contradictory.codes)
        assertTrue("BARCODE_VERIFIED_MATCH" in contradictory.evidence)
        val withoutFamily = match(offer("Eau", family = null), candidate, verified)
        assertEquals(PackagedOfferLinkDecision.NEAR_MATCH, withoutFamily.decision)
        assertTrue("FAMILY" in withoutFamily.missingFacts)
    }

    @Test
    fun explicitPackDimensionsNeedIndependentEvidenceAndRejectNearCases() {
        val candidate = pack(count = 12)
        val title = "Source A original · 12 × 0,5 L bouteilles"
        val textOnly = match(offer(title), candidate, knownBrands = setOf(sourceBrand))
        assertEquals(PackagedOfferLinkDecision.NEAR_MATCH, textOnly.decision)
        assertTrue("IDENTITY_SOURCE" in textOnly.missingFacts)

        val recordedVolume = offer(title, volume = 500)
        val exact = match(recordedVolume, candidate, knownBrands = setOf(sourceBrand))
        assertEquals(PackagedOfferLinkDecision.EXACT, exact.decision)
        assertTrue(listOf("BRAND_MATCH", "PACK_TYPE_MATCH", "NET_CONTENT_MATCH", "PACK_COUNT_MATCH", "VARIANT_MATCH")
            .all(exact.evidence::contains))
        val single = match(recordedVolume, candidate.copy(packCount = 1), knownBrands = setOf(sourceBrand))
        assertEquals(PackagedOfferLinkDecision.NEAR_MATCH, single.decision)
        assertTrue("PACK_COUNT_MISMATCH" in single.codes)

        val confirmed = PackagedOfferLinkEvidence(
            brandId = sourceBrand, packType = ProductPackType.BOTTLE, netQuantity = BigDecimal("0.5"), netUnit = ProductPackUnit.L,
            packCount = 12, variant = "Original", identitySource = "Identity read from the original case label",
        )
        val combined = match(offer("Eau"), candidate, confirmed)
        assertEquals(PackagedOfferLinkDecision.EXACT, combined.decision)
        assertTrue("REVIEWED_IDENTITY_DETAILS" in combined.evidence)
        val inconsistent = match(offer("Eau 1500 mL"), candidate, confirmed)
        assertEquals(PackagedOfferLinkDecision.CONFLICT, inconsistent.decision)
        assertTrue("AMBIGUOUS_NET_CONTENT" in inconsistent.codes)
    }

    @Test
    fun identityChangingAndRequiredChoicesBlockWhileOptionalPreparationAndCameraRemainEvidence() {
        val confirmedBarcode = PackagedOfferLinkEvidence(barcode = "036000291452", barcodeSource = "Verified on the package")
        val product = offer("Eau")
        val candidate = pack(barcode = "036000291452")
        val safeGroups = listOf(group(ProductOptionType.PREPARATION), group(ProductOptionType.MEASURE, active = false))
        val safe = match(product, candidate, confirmedBarcode, groups = safeGroups, camera = true)
        assertEquals(PackagedOfferLinkDecision.EXACT, safe.decision)
        assertTrue("CAMERA_EVIDENCE_PRESERVED" in safe.evidence)
        assertTrue("OPTIONAL_PREPARATION_PRESERVED" in safe.evidence)

        val unsafe = match(product, candidate, confirmedBarcode,
            groups = safeGroups + group(ProductOptionType.SIZE) + group(ProductOptionType.PREPARATION, minChoices = 1))
        assertEquals(PackagedOfferLinkDecision.CONFLICT, unsafe.decision)
        assertTrue("PACK_OPTIONS_CONFLICT" in unsafe.codes)
        assertTrue("REQUIRED_OPTIONS" in unsafe.codes)
        val duplicateShop = evaluateOfferReviewCandidate(
            candidate, offerReviewFacts(product, product.productReferenceId, emptySet(), confirmedBarcode, emptyList(), false, false),
            shopAlreadyOffersPack = true,
        )
        assertEquals(PackagedOfferLinkDecision.CONFLICT, duplicateShop.decision)
        assertTrue("SHOP_ALREADY_OFFERS_PACK" in duplicateShop.codes)
    }

    @Test
    fun equivalentNamesRequireOneCandidateOrOneVerifiedBarcode() {
        val fields = PackagedOfferLinkEvidence(
            brandId = sourceBrand, packType = ProductPackType.BOTTLE, netQuantity = BigDecimal("500"), netUnit = ProductPackUnit.ML,
            packCount = 1, variant = "Gazeuse", identitySource = "Verified on the selling pack",
        )
        val sparkle = pack(barcode = "036000291452").copy(variant = "Sparkling")
        val alternate = pack().copy(id = "translated-pack", variant = "Gazeuse")
        fun decisions(input: PackagedOfferLinkEvidence) = disambiguateOfferReviewCandidates(
            listOf(sparkle, alternate).map { match(offer("Eau"), it, input) }
        )
        val ambiguous = decisions(fields)
        assertTrue(ambiguous.all { it.decision == PackagedOfferLinkDecision.CONFLICT && "AMBIGUOUS_EXACT_MATCH" in it.codes })

        val verified = decisions(fields.copy(barcode = "036000291452", barcodeSource = "Read on the same pack"))
        assertEquals(sparkle.id, verified.single { it.decision == PackagedOfferLinkDecision.EXACT }.item.id)
        assertTrue("AMBIGUOUS_EXACT_MATCH" in verified.single { it.item.id == alternate.id }.codes)
    }

    private fun offer(name: String, volume: Int? = null, family: String? = "ref-water"): ProductRecord =
        ProductRecord("legacy-offer", merchantId = "fixture-shop", name = name, category = "grocery",
            packageVolumeMl = volume, productReferenceId = family)

    private fun pack(count: Int = 1, barcode: String? = null) = ProductLibraryItemDto(
        id = "exact-pack", familyId = "ref-water", category = "grocery", subcategory = "beverages",
        name = "Source A Water", nameFr = "Eau de source A", brandId = sourceBrand, brand = "Source A", unbranded = false,
        variant = "Original", packType = ProductPackType.BOTTLE, netQuantity = BigDecimal("500"), netUnit = ProductPackUnit.ML,
        packCount = count, barcode = barcode, description = null, descriptionFr = null, imageUrl = "/exact-cover.jpg",
        imageUrls = listOf("/exact-cover.jpg"), status = ProductLibraryStatus.PUBLISHED, revision = 2,
        packSummary = "500 mL", aliases = emptyList(), grossWeightGrams = null,
    )

    private fun group(type: ProductOptionType, minChoices: Int = 0, active: Boolean = true) = ProductCustomizationGroupDto(
        id = "fixture-group", productId = "legacy-offer", name = "Fixture", minChoices = minChoices,
        maxChoices = 1, sortOrder = 0, active = active, type = type,
        options = listOf(ProductCustomizationOptionDto("fixture-option", "Fixture", 0, 0, true)),
    )

    private fun match(
        product: ProductRecord, candidate: ProductLibraryItemDto, evidence: PackagedOfferLinkEvidence? = null,
        knownBrands: Set<String> = emptySet(), groups: List<ProductCustomizationGroupDto> = emptyList(), camera: Boolean = false,
    ): PackagedOfferLinkCandidateDto = evaluateOfferReviewCandidate(
        candidate, offerReviewFacts(product, product.productReferenceId, knownBrands, evidence, groups, camera, camera),
        shopAlreadyOffersPack = false,
    )
}
