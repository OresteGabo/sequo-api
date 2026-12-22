package dev.orestegabo.sequo_api.domain.catalog

import dev.orestegabo.sequo_api.api.requireApiInput
import dev.orestegabo.sequo_api.domain.platform.ProductMeasureUnit

private val BeverageSubcategories = setOf("beverages", "beverage", "drinks", "drink", "boissons", "boisson", "water", "eau")
private val FootwearSubcategories = setOf(
    "shoes", "shoe", "footwear", "chaussures", "chaussure", "sneakers", "baskets", "sandals", "sandales",
)
private val FootwearReferences = setOf("ref-sneakers", "ref-sandals")

internal fun ProductReferenceDto.categoryFor(requestedCategory: String?): String {
    requireApiInput(requestedCategory == null || category.equals(requestedCategory, ignoreCase = true)) {
        "This shared product reference belongs to category $category. Choose that category or unlink the reference."
    }
    return category
}

internal fun ProductRecord.validatePackageVolume(referenceId: String? = productReferenceId) {
    val capacity = packageVolumeMl ?: return
    requireApiInput(capacity > 0) { "Package volume must be a positive whole number of millilitres." }
    val beverage = subcategory?.let { normalizeProductName(it) in BeverageSubcategories } == true || referenceId == "ref-water"
    requireApiInput(beverage && (category.equals("grocery", true) || category.equals("food", true))) {
        "Package volume is available for beverages in Grocery or Food."
    }
}

internal fun ProductRecord.validateSellingMeasure(unit: ProductMeasureUnit, referenceId: String? = productReferenceId) {
    requireApiInput(packageVolumeMl == null) {
        "A fixed-volume package is priced per package. Remove package volume to sell by measurement."
    }
    if (!category.equals("fashion", true)) return
    val footwear = referenceId?.let(FootwearReferences::contains) == true ||
        subcategory?.let { normalizeProductName(it) in FootwearSubcategories } == true
    requireApiInput(!footwear) { "Use a shoe size option for footwear." }
    requireApiInput(unit != ProductMeasureUnit.L && unit != ProductMeasureUnit.ML) {
        "Litres and millilitres are unavailable for Fashion products."
    }
}
