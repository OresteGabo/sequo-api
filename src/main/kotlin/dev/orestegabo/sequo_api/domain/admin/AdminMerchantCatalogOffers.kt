package dev.orestegabo.sequo_api.domain.admin

import com.fasterxml.jackson.annotation.JsonAnySetter
import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.api.requireApiInput
import dev.orestegabo.sequo_api.domain.catalog.LibraryCommand
import dev.orestegabo.sequo_api.domain.catalog.LibrarySnapshot
import dev.orestegabo.sequo_api.domain.catalog.ProductLibraryAudit
import dev.orestegabo.sequo_api.domain.catalog.ProductLibraryProblem
import dev.orestegabo.sequo_api.domain.catalog.libraryId
import dev.orestegabo.sequo_api.domain.commerce.CatalogWholeNumberDeserializer
import dev.orestegabo.sequo_api.domain.commerce.CommerceService
import dev.orestegabo.sequo_api.domain.commerce.MerchantCatalogCreateConflict
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.annotation.JsonDeserialize

data class AdminMerchantCatalogOfferRequest(
    val productLibraryItemId: String,
    @param:JsonDeserialize(using = CatalogWholeNumberDeserializer::class)
    val basePriceCfa: Int,
    val outOfStock: Boolean? = null,
    val idempotencyKey: String,
) {
    @Suppress("UNUSED_PARAMETER")
    @JsonAnySetter
    fun rejectUnexpectedField(name: String, value: Any?) {
        requireApiInput(false) { "Send only the packaged item, price, stock state, and retry key." }
    }
}

@Service
class AdminMerchantCatalogOffers internal constructor(
    private val commerce: CommerceService,
    private val audit: ProductLibraryAudit,
    private val json: ObjectMapper,
) {
    @Transactional
    fun create(actor: Authentication, merchantId: String, request: AdminMerchantCatalogOfferRequest): JsonNode {
        audit.administrator(actor)
        val shop = ApiInputPolicy.requiredIdentifier(merchantId, "merchantId")
        val item = libraryId(request.productLibraryItemId)
        requireApiInput(request.basePriceCfa > 0) { "Enter a positive price in whole CFA." }
        val outOfStock = request.outOfStock == true
        val command = audit.command(
            actor.name, "CREATE_ASSISTED_OFFER", item, request.idempotencyKey,
            "Created an inactive offer from the Product Library for merchant support.",
            listOf(shop, request.basePriceCfa, outOfStock), "assisted-offer:$shop",
        )
        replay(command)?.let { return it }
        val offer = commerce.createAdminAssistedLibraryOffer(shop, item, request.basePriceCfa, outOfStock, command.key)
        // The shop lock serializes creates. Another request may have finished while this one waited.
        replay(command)?.let { return it }
        val response = json.valueToTree<JsonNode>(offer)
        audit.record(command, item, null, LibrarySnapshot(response, requireNotNull(offer.revision)))
        return response
    }

    private fun replay(command: LibraryCommand): JsonNode? =
        try {
            audit.replay(command, JsonNode::class.java)
        } catch (error: ProductLibraryProblem) {
            if (error.code == "product_library_idempotency_conflict") throw MerchantCatalogCreateConflict()
            throw error
        }
}

@RestController
@RequestMapping("/api/admin/web/merchants/{merchantId}/catalog/offers")
class AdminMerchantCatalogOffersController(private val offers: AdminMerchantCatalogOffers) {
    @PostMapping
    fun create(
        actor: Authentication, @PathVariable merchantId: String, @RequestBody request: AdminMerchantCatalogOfferRequest,
    ): ResponseEntity<JsonNode> =
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(offers.create(actor, merchantId, request))
}
