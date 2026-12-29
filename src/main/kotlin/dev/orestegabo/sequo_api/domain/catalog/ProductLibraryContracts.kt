package dev.orestegabo.sequo_api.domain.catalog

import com.fasterxml.jackson.annotation.JsonInclude
import dev.orestegabo.sequo_api.domain.commerce.ProductOrderingMode
import java.math.BigDecimal
import java.time.Instant

data class ProductLibraryPage<T>(val items: List<T>, val page: Int, val limit: Int, val hasMore: Boolean)

enum class ProductLibraryBarcodeStatus { MATCHED, NOT_FOUND, CONFLICT }

data class ProductLibraryBarcodeDto(
    val status: ProductLibraryBarcodeStatus,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val item: ProductLibraryItemDto? = null,
)

data class PackagedItemOffersDto(
    val item: ProductLibraryItemDto,
    val offers: List<PackagedItemOfferDto>,
    val page: Int,
    val limit: Int,
    val hasMore: Boolean,
)

data class PackagedItemOfferDto(
    val productId: String,
    val productPublicReference: String?,
    val merchantId: String,
    val merchantName: String,
    val merchantPublicReference: String?,
    val area: String?,
    val priceCfa: Int?,
    val outOfStock: Boolean,
    val canAcceptOrders: Boolean,
    val orderingMode: ProductOrderingMode?,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val estimatedRestockDate: String? = null,
)

data class ProductLibraryItemDto(
    val id: String,
    val familyId: String?,
    val category: String?,
    val subcategory: String?,
    val name: String,
    val nameFr: String?,
    val brandId: String?,
    val brand: String?,
    val unbranded: Boolean,
    val variant: String?,
    val packType: ProductPackType?,
    val netQuantity: BigDecimal?,
    val netUnit: ProductPackUnit?,
    val packCount: Int?,
    val barcode: String?,
    val description: String?,
    val descriptionFr: String?,
    val imageUrl: String?,
    val imageUrls: List<String>,
    val status: ProductLibraryStatus,
    val revision: Long,
    val packSummary: String?,
    val aliases: List<String>,
    val grossWeightGrams: Int?,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val linkedOfferCount: Long? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val requirements: List<String>? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val images: List<ProductLibraryImageDto>? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val replacementItemId: String? = null,
)

data class ProductLibraryImageDto(
    val id: String, val status: ProductLibraryImageStatus, val imageUrl: String, val cover: Boolean,
    val source: String, val createdAt: Instant,
)

data class ProductLibraryItemWrite(
    val name: String = "",
    val familyId: String? = null,
    val category: String? = null,
    val subcategory: String? = null,
    val nameFr: String? = null,
    val brandId: String? = null,
    val unbranded: Boolean? = null,
    val variant: String? = null,
    val packType: ProductPackType? = null,
    val netQuantity: BigDecimal? = null,
    val netUnit: ProductPackUnit? = null,
    val packCount: Int? = null,
    val barcode: String? = null,
    val description: String? = null,
    val descriptionFr: String? = null,
    val aliases: List<String>? = null,
    val grossWeightGrams: Int? = null,
    val expectedRevision: Long? = null,
    val idempotencyKey: String = "",
    val reason: String? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val suggestion: ProductSuggestionSelection? = null,
)

data class ProductLibraryChangeRequest(
    val expectedRevision: Long? = null,
    val idempotencyKey: String = "",
    val reason: String = "",
    val makeCover: Boolean? = null,
    val imageIds: List<String>? = null,
    val replacementItemId: String? = null,
)

data class ProductLibraryBrandDto(val id: String, val name: String, val aliases: List<String>, val revision: Long)

enum class ProductLibraryBrandMatchReason { CANONICAL, ALIAS, SIMILAR }

data class ProductLibraryBrandMatch(
    val id: String, val name: String, val aliases: List<String>, val reason: ProductLibraryBrandMatchReason,
)

data class ProductLibraryBrandMatches(val items: List<ProductLibraryBrandMatch>, val hasMore: Boolean)

data class ProductLibraryBrandWrite(
    val name: String = "",
    val aliases: List<String>? = null,
    val expectedRevision: Long? = null,
    val idempotencyKey: String = "",
    val reason: String? = null,
)

data class PackRequestWrite(
    val name: String = "",
    val category: String? = null,
    val brand: String? = null,
    val unbranded: Boolean? = null,
    val variant: String? = null,
    val packType: ProductPackType? = null,
    val netQuantity: BigDecimal? = null,
    val netUnit: ProductPackUnit? = null,
    val packCount: Int? = null,
    val barcode: String? = null,
    val idempotencyKey: String = "",
)

data class PackRequestReview(
    val status: PackRequestStatus,
    val linkedItemId: String? = null,
    val message: String? = null,
    val expectedRevision: Long? = null,
    val idempotencyKey: String = "",
    val reason: String? = null,
)

data class PackRequestDto(
    val id: String, val merchantId: String, val name: String, val category: String?,
    val brand: String?, val unbranded: Boolean?, val variant: String?, val packType: ProductPackType?,
    val netQuantity: BigDecimal?, val netUnit: ProductPackUnit?, val packCount: Int?, val barcode: String?,
    val status: PackRequestStatus, val linkedItemId: String?, val message: String?, val revision: Long, val createdAt: Instant,
)
