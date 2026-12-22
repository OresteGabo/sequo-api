package dev.orestegabo.sequo_api.domain.catalog

import java.math.BigDecimal

data class PackagedOfferLinkEvidence(
    val brandId: String? = null,
    val unbranded: Boolean? = null,
    val packType: ProductPackType? = null,
    val netQuantity: BigDecimal? = null,
    val netUnit: ProductPackUnit? = null,
    val packCount: Int? = null,
    val variant: String? = null,
    val barcode: String? = null,
    val barcodeSource: String? = null,
    val identitySource: String? = null,
)

data class PackagedOfferLinkPreviewRequest(
    val merchantId: String,
    val productId: String,
    val evidence: PackagedOfferLinkEvidence? = null,
)

data class PackagedOfferLinkOfferDto(
    val productId: String,
    val merchantId: String,
    val merchantName: String,
    val productPublicReference: String?,
    val merchantPublicReference: String?,
    val revision: Long,
    val name: String,
    val category: String?,
    val subcategory: String?,
    val familyId: String?,
    val priceCfa: Int?,
    val outOfStock: Boolean,
    val status: CatalogProductStatus,
    val productLibraryItemId: String?,
    val currentLinkId: String?,
    val packageVolumeMl: Int?,
    val cameraVerified: Boolean,
)

enum class PackagedOfferLinkDecision { EXACT, NEAR_MATCH, CONFLICT }

data class PackagedOfferLinkCandidateDto(
    val item: ProductLibraryItemDto,
    val decision: PackagedOfferLinkDecision,
    val codes: List<String>,
    val evidence: List<String>,
    val missingFacts: List<String>,
)

data class PackagedOfferLinkPreview(
    val offer: PackagedOfferLinkOfferDto,
    val candidates: List<PackagedOfferLinkCandidateDto>,
    val currentLinkId: String?,
    val conflicts: List<String>,
    val missingFacts: List<String>,
    val hasMoreCandidates: Boolean,
    val reviewToken: String? = null,
)
