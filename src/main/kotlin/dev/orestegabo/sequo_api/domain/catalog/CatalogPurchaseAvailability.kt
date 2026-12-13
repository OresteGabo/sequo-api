package dev.orestegabo.sequo_api.domain.catalog

enum class CatalogUnavailabilityCode(val apiCode: String, val description: String) {
    OUT_OF_STOCK("product_out_of_stock", "This product is out of stock."),
    OFFER_UNAVAILABLE("product_unavailable", "Product is unavailable."),
    SELECTION_UNAVAILABLE("product_selection_unavailable", "Select currently available product options."),
}

internal class CatalogPurchaseUnavailable(
    val reason: CatalogUnavailabilityCode,
    val productId: String,
    val optionIds: List<String> = emptyList(),
    val publicMessage: String = reason.description,
) : IllegalArgumentException(publicMessage)
