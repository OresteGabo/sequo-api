package dev.orestegabo.sequo_api.domain.catalog

import java.math.BigDecimal

enum class SuggestionCompleteness { COMPLETE, INCOMPLETE, NEEDS_REVIEW }
enum class SuggestionIdentityStatus { LEAD, EVIDENCE_BACKED, NEEDS_REVIEW }
enum class SuggestionMarketStatus { NOT_CHECKED, EVIDENCED, INCONCLUSIVE }
enum class SuggestionBarcodeLevel { SINGLE_ITEM, OUTER_PACK }
enum class SuggestionMatchReason { VERIFIED_BARCODE, EXACT_PACK, BARCODE_CONFLICT, SIMILAR_PACK }

data class SuggestionBrand(val researchId: String, val name: String, val aliases: List<String> = emptyList())
data class SuggestionBarcode(val value: String, val level: SuggestionBarcodeLevel)

data class SuggestionEvidence(
    val identityStatus: SuggestionIdentityStatus,
    val marketStatus: SuggestionMarketStatus,
    val confirmedFields: List<String> = emptyList(),
    val marketSourceCount: Int,
    val sourceCount: Int,
)

data class ProductLibrarySuggestion(
    val id: String,
    val name: String,
    val nameFr: String? = null,
    val nameEn: String? = null,
    val brand: SuggestionBrand? = null,
    val unbranded: Boolean? = null,
    val category: String? = null,
    val subcategory: String? = null,
    val familyId: String? = null,
    val variant: String? = null,
    val packagingMaterial: String? = null,
    val packType: ProductPackType? = null,
    val netQuantity: BigDecimal? = null,
    val netUnit: ProductPackUnit? = null,
    val packCount: Int? = null,
    val barcode: SuggestionBarcode? = null,
    val aliases: List<String> = emptyList(),
    val grossWeightGrams: Int? = null,
    val completeness: SuggestionCompleteness,
    val evidence: SuggestionEvidence,
    val missingFields: List<String> = emptyList(),
    val conflictingFields: List<String> = emptyList(),
)

data class SuggestionBrandMatch(val id: String, val name: String)
data class SuggestionItemMatch(
    val id: String,
    val name: String,
    val status: ProductLibraryStatus,
    val revision: Long,
    val reason: SuggestionMatchReason,
)

data class ProductSuggestionMatches(
    val brand: SuggestionBrandMatch? = null,
    val exact: SuggestionItemMatch? = null,
    val near: List<SuggestionItemMatch> = emptyList(),
)

data class ProductSuggestionResult(val suggestion: ProductLibrarySuggestion, val matches: ProductSuggestionMatches)
data class ProductSuggestionPage(
    val datasetRevision: String?,
    val items: List<ProductSuggestionResult>,
    val page: Int,
    val limit: Int,
    val hasMore: Boolean,
)

data class ProductSuggestionDetail(val datasetRevision: String, val item: ProductSuggestionResult)
data class ProductSuggestionSelection(val id: String, val datasetRevision: String)
