package dev.orestegabo.sequo_api.domain.catalog

import java.math.BigDecimal

enum class ProductLibraryCsvRowStatus { CREATE_DRAFT, UPDATE_DRAFT, SKIP, REVIEW }

data class ProductLibraryCsvIssue(val code: String, val column: String?, val message: String, val fix: String)

data class ProductLibraryCsvExisting(val id: String, val name: String, val status: ProductLibraryStatus, val revision: Long)

data class ProductLibraryCsvPack(
    val name: String,
    val nameFr: String?,
    val category: String,
    val subcategory: String,
    val familyId: String,
    val brandId: String?,
    val brand: String?,
    val unbranded: Boolean,
    val variant: String?,
    val packType: ProductPackType,
    val netQuantity: BigDecimal,
    val netUnit: ProductPackUnit,
    val packCount: Int,
    val barcode: String?,
    val description: String?,
    val descriptionFr: String?,
    val grossWeightGrams: Int?,
    val packSummary: String,
)

internal data class ProductLibraryCsvReviewedRow(
    val line: Int,
    val status: ProductLibraryCsvRowStatus,
    val pack: ProductLibraryCsvPack?,
    val existing: ProductLibraryCsvExisting?,
    val issues: List<ProductLibraryCsvIssue>,
    val write: ProductLibraryItemWrite?,
)
