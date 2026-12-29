package dev.orestegabo.sequo_api.domain.catalog

import dev.orestegabo.sequo_api.domain.platform.ProductCustomizationQuote
import dev.orestegabo.sequo_api.domain.platform.measuredDeliveryWeightGrams

private const val STANDARD_CLOTHING_WEIGHT_GRAMS = 500
private val ClothingSubcategories = setOf(
    "clothing", "clothes", "vetements", "vetements adultes", "vetements enfants",
    "vetements faciles a enfiler", "chemises", "pantalons", "robes", "t shirts",
)
private val ClothingReferences = setOf("ref-shirt", "ref-tshirt", "ref-jeans", "ref-dress", "ref-trousers")

internal fun ProductRecord.effectiveDeliveryWeightGrams(soldByMeasure: Boolean): Int? {
    unitDeliveryWeightGrams?.let { return it }
    if (bulky || productLibraryItemId != null || soldByMeasure || !category.equals("fashion", ignoreCase = true)) return null

    val type = subcategory?.let(::normalizeProductName).orEmpty()
    val everydayClothing = type in ClothingSubcategories || (type.isEmpty() && productReferenceId in ClothingReferences)
    return STANDARD_CLOTHING_WEIGHT_GRAMS.takeIf { everydayClothing }
}

internal fun ProductRecord.effectiveDeliveryWeightGrams(quote: ProductCustomizationQuote?): Int? =
    quote?.measuredDeliveryWeightGrams() ?: effectiveDeliveryWeightGrams(soldByMeasure = quote?.measurementUnit != null)
