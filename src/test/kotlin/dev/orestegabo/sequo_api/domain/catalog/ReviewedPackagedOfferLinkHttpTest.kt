package dev.orestegabo.sequo_api.domain.catalog

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.auth.AuthProvider
import dev.orestegabo.sequo_api.domain.auth.JwtService
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.UserSession
import dev.orestegabo.sequo_api.domain.commerce.CommerceMerchantRepository
import dev.orestegabo.sequo_api.domain.order.CustomerOrderLineRecord
import dev.orestegabo.sequo_api.domain.order.CustomerOrderLineRecordRepository
import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecord
import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecordRepository
import dev.orestegabo.sequo_api.domain.order.CustomerOrderStatus
import dev.orestegabo.sequo_api.domain.order.FulfillmentPriority
import dev.orestegabo.sequo_api.domain.order.OrderProductCategory
import dev.orestegabo.sequo_api.domain.order.OrderRoute
import dev.orestegabo.sequo_api.domain.order.OrderServiceLevel
import dev.orestegabo.sequo_api.domain.order.PendingPaymentCheckoutRecord
import dev.orestegabo.sequo_api.domain.order.PendingPaymentCheckoutRepository
import dev.orestegabo.sequo_api.domain.order.PendingPaymentCheckoutStatus
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import dev.orestegabo.sequo_api.domain.payment.PaymentValidationStatus
import dev.orestegabo.sequo_api.support.ensureActiveFixtureActor
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "server.address=127.0.0.1",
    "spring.datasource.url=jdbc:h2:mem:reviewed_packaged_offer_link_http;DB_CLOSE_DELAY=-1",
])
class ReviewedPackagedOfferLinkHttpTest @Autowired constructor(
    private val jdbc: JdbcTemplate,
    private val jwt: JwtService,
    private val merchants: CommerceMerchantRepository,
    private val checkouts: PendingPaymentCheckoutRepository,
    private val orders: CustomerOrderRecordRepository,
    private val orderLines: CustomerOrderLineRecordRepository,
) {
    @LocalServerPort private var port = 0
    private val client = HttpClient.newHttpClient()
    private val json = ObjectMapper()
    private val reviewPath = "/api/admin/web/catalog/packaged-offer-links"
    private val itemPath = "/api/admin/web/catalog/packaged-items"
    private val merchantOfferPath = "/api/merchant/catalog/products"

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun disposablePostgres(registry: DynamicPropertyRegistry) = configureProductLibraryAcceptancePostgres(registry)
    }

    @Test
    fun previewKeepsUnknownWaterAndDifferentPackageCountsOutOfAutomaticLinks() {
        val fixture = fixture()
        val unknown = createOffer(fixture, fixture.shop, fixture.owner, "Eau")
        val described = createOffer(fixture, fixture.shop, fixture.owner, "${fixture.brandName} eau 500 mL à l’unité")
        val caseOffer = createOffer(fixture, fixture.shop, fixture.owner, "${fixture.brandName} eau 500 mL × 12")
        val otherOffer = createOffer(fixture, fixture.otherShop, fixture.otherOwner, "${fixture.brandName} eau 500 mL")
        val originalAudits = auditCount()
        val originalRows = offerRows(fixture)

        val scopedIds = call("GET", "$reviewPath?merchantId=${fixture.shop}", fixture.admin).okJson().path("items")
            .map { it.path("productId").asText() }.toSet()
        assertEquals(setOf(unknown.id, described.id, caseOffer.id), scopedIds)
        val unknownPreview = preview(fixture, unknown.id, fixture.shop, actor = fixture.admin)
        assertTrue(unknownPreview.path("missingFacts").size() > 0)
        val plausible = unknownPreview.path("candidates").filter { candidate ->
            candidate.path("item").path("id").asText() in setOf(fixture.single.id, fixture.large.id, fixture.case.id)
        }
        assertTrue(plausible.count() >= 2, unknownPreview.toString())
        assertTrue(plausible.none { it.path("decision").asText() == "EXACT" }, unknownPreview.toString())

        val singleEvidence = fixture.evidence("0.5", "L", 1)
        val single = preview(fixture, described.id, fixture.shop, singleEvidence)
        assertDecision(single, fixture.single.id, "EXACT")
        assertNotExact(single, fixture.large.id)
        assertNotExact(single, fixture.case.id)
        val caseEvidence = fixture.evidence("500", "ML", 12)
        val case = preview(fixture, caseOffer.id, fixture.shop, caseEvidence)
        assertDecision(case, fixture.case.id, "EXACT")
        assertNotExact(case, fixture.single.id)
        assertTrue(case.path("reviewToken").asText().isNotBlank())

        val wrongMerchant = call("POST", "$reviewPath/preview", fixture.reviewer,
            mapOf("merchantId" to fixture.shop, "productId" to otherOffer.id))
        wrongMerchant.assertError(404, "product_library_not_found")
        assertEquals(403, call("GET", "$reviewPath?merchantId=${fixture.otherShop}", fixture.owner).statusCode())
        assertEquals(403, call("POST", "$reviewPath/preview", fixture.otherOwner,
            mapOf("merchantId" to fixture.shop, "productId" to described.id)).statusCode())
        assertEquals(403, call("POST", "$reviewPath/approve", fixture.admin,
            approval(fixture, caseOffer.id, fixture.case, case, caseEvidence, "admin-not-reviewer")).statusCode())

        assertEquals(originalRows, offerRows(fixture))
        assertEquals(originalAudits, auditCount())

        call("PUT", "$merchantOfferPath/${caseOffer.id}/customizations?merchantId=${fixture.shop}", fixture.owner,
            mapOf("expectedRevision" to caseOffer.revision, "groups" to listOf(optionGroup("Pack choice", "SIZE", "Single bottle"))))
            .okJson()
        val rowsWithOptions = offerRows(fixture)
        val withOptions = preview(fixture, caseOffer.id, fixture.shop, caseEvidence)
        assertDecision(withOptions, fixture.case.id, "CONFLICT")
        assertTrue(withOptions.path("conflicts").map { it.asText() }.containsAll(listOf("PACK_OPTIONS_CONFLICT", "REQUIRED_OPTIONS")))
        call("POST", "$reviewPath/approve", fixture.reviewer,
            approval(fixture, caseOffer.id, fixture.case, withOptions, caseEvidence, "incompatible-options"))
            .assertError(409, "packaged_offer_link_not_exact")
        assertEquals(rowsWithOptions, offerRows(fixture))
        assertEquals(originalAudits, auditCount())
    }

    @Test
    fun reviewedLinkCanBeRetriedAndReversedWithoutTouchingBuyerHistoryOrSellerEvidence() {
        val fixture = fixture()
        val created = createOffer(fixture, fixture.shop, fixture.owner, "${fixture.brandName} eau 500 mL", "SellerSpecific")
        val untouched = createOffer(fixture, fixture.otherShop, fixture.otherOwner, "${fixture.brandName} eau 500 mL")
        val captured = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(10)
        val covered = sellerPhoto(fixture, created, captured, jpeg(31, Color.GREEN), gallery = false)
        val uploaded = sellerPhoto(fixture, covered, captured.plusSeconds(2), jpeg(43, Color.BLUE), gallery = true)
        val activated = call("POST", "$merchantOfferPath/${created.id}/activate?merchantId=${fixture.shop}&expectedRevision=${uploaded.revision}",
            fixture.owner).okJson()
        assertTrue(activated.path("cameraVerified").asBoolean())
        val optionsSaved = call("PUT", "$merchantOfferPath/${created.id}/customizations?merchantId=${fixture.shop}", fixture.owner,
            mapOf("expectedRevision" to activated.revision, "groups" to listOf(optionGroup("Preparation", "PREPARATION", "Serve chilled"))))
        val originalOptions = optionsSaved.okJson()
        val optionsRevision = optionsSaved.headers().firstValue("X-Catalog-Revision").orElseThrow().toLong()
        val publicOptionsPath = "/api/catalog/products/${created.id}/customizations"
        assertEquals(originalOptions, call("GET", publicOptionsPath).okJson())
        val galleryPath = "$merchantOfferPath/${created.id}/gallery?merchantId=${fixture.shop}"
        val originalGallery = call("GET", galleryPath, fixture.owner).okJson()
        val originalCover = bytes("$merchantOfferPath/${created.id}/image?merchantId=${fixture.shop}", fixture.owner).okBytes()
        val sellerGalleryId = originalGallery.path("images").single { !it.path("cover").asBoolean() }.path("id").asText().removePrefix("catalog:")
        val sellerGalleryPath = "$merchantOfferPath/${created.id}/gallery/$sellerGalleryId/image?merchantId=${fixture.shop}"
        val originalSupplement = bytes(sellerGalleryPath, fixture.owner).okBytes()
        val order = historicalOrder(fixture, created.id)
        val snapshot = call("GET", "/api/orders/$order", fixture.buyer).okJson()
        val storedLine = snapshot.path("lines").single()
        assertEquals("Previously purchased water bottle", storedLine.path("productName").asText())
        assertEquals(350, storedLine.path("unitPriceCfa").asInt())
        assertEquals("LIVE_CAMERA_CAPTURE", storedLine.path("photoEvidenceType").asText())
        val otherBuyer = token("${fixture.prefix}-other-buyer", RoleCode.CUSTOMER)
        assertEquals(404, call("GET", "/api/orders/$order", otherBuyer).statusCode())

        val evidence = fixture.evidence("500", "ML", 1)
        val stale = preview(fixture, created.id, fixture.shop, evidence)
        val changed = call("PATCH", "$merchantOfferPath/${created.id}?merchantId=${fixture.shop}", fixture.owner,
            mapOf("expectedRevision" to optionsRevision, "basePriceCfa" to 975)).okJson()
        call("POST", "$reviewPath/approve", fixture.reviewer,
            approval(fixture, created.id, fixture.single, stale, evidence, "stale-price-preview"))
            .assertError(409, "packaged_offer_link_stale")
        val rawBeforeLink = originalOfferFields(created.id)
        val unchanged = originalOfferFields(untouched.id)
        val originalAuditCount = auditCount()
        val reviewed = preview(fixture, created.id, fixture.shop, evidence)
        assertEquals(changed.path("revision").asLong(), reviewed.path("offer").path("revision").asLong())
        assertDecision(reviewed, fixture.single.id, "EXACT")
        assertEquals(originalAuditCount, auditCount())
        val approval = approval(fixture, created.id, fixture.single, reviewed, evidence, "verified-link")
        call("POST", "$reviewPath/approve", fixture.reviewer,
            approval + ("expectedItemRevision" to fixture.single.revision + 1) + ("idempotencyKey" to "stale-pack-preview"))
            .assertError(409, "packaged_offer_link_item_stale")
        call("POST", "$reviewPath/approve", fixture.reviewer,
            approval + ("reviewToken" to stale.path("reviewToken").asText()) + ("idempotencyKey" to "old-review-token"))
            .assertError(409, "packaged_offer_link_review_changed")
        assertEquals(rawBeforeLink, originalOfferFields(created.id))
        assertEquals(originalAuditCount, auditCount())

        val linked = call("POST", "$reviewPath/approve", fixture.reviewer, approval).okJson()
        assertEquals(linked, call("POST", "$reviewPath/approve", fixture.reviewer, approval).okJson())
        assertEquals("LINK", linked.path("action").asText())
        assertEquals(fixture.single.id, linked.path("productLibraryItemId").asText())
        val linkId = linked.path("currentLinkId").asText()
        assertTrue(linkId.isNotBlank())
        assertEquals(originalAuditCount + 1, auditCount())
        assertEquals("LINK_EXISTING_OFFER", auditAction(linked.path("auditId").asText()))
        assertEquals(rawBeforeLink, originalOfferFields(created.id))
        assertEquals(unchanged, originalOfferFields(untouched.id))
        assertContentEquals(originalCover, rawSellerJpeg(created.id, gallery = false))
        assertContentEquals(originalSupplement, rawSellerJpeg(sellerGalleryId, gallery = true))
        assertEquals(snapshot, call("GET", "/api/orders/$order", fixture.buyer).okJson())
        val publicOffer = call("GET", "/api/catalog/products/${created.id}").okJson()
        assertEquals(fixture.single.id, publicOffer.path("productLibraryItemId").asText())
        assertEquals(975, publicOffer.path("priceCfa").asInt())
        assertEquals(originalOptions, call("GET", publicOptionsPath).okJson())
        val listed = call("GET", "/api/catalog/packaged-items/${fixture.single.id}/offers").okJson().path("offers")
        assertEquals(created.id, listed.single().path("productId").asText())
        assertEquals(975, listed.single().path("priceCfa").asInt())

        val revisedOffer = call("PATCH", "$merchantOfferPath/${created.id}?merchantId=${fixture.shop}", fixture.owner,
            mapOf("expectedRevision" to linked.path("revision").asLong(), "basePriceCfa" to 1025)).okJson()
        val revisedOfferFields = originalOfferFields(created.id)
        assertEquals(1025, call("GET", "/api/catalog/packaged-items/${fixture.single.id}/offers").okJson()
            .path("offers").single().path("priceCfa").asInt())
        val undo = mapOf("merchantId" to fixture.shop, "productId" to created.id, "linkId" to linkId,
            "expectedOfferRevision" to revisedOffer.path("revision").asLong(),
            "reason" to "Restoring the seller’s original listing after review", "idempotencyKey" to "reverse-verified-link")
        val reversed = call("POST", "$reviewPath/reverse", fixture.reviewer, undo).okJson()
        assertEquals(reversed, call("POST", "$reviewPath/reverse", fixture.reviewer, undo).okJson())
        assertEquals("REVERSE", reversed.path("action").asText())
        assertTrue(reversed.path("productLibraryItemId").isNull || reversed.path("productLibraryItemId").isMissingNode)
        assertEquals("REVERSE_EXISTING_OFFER_LINK", auditAction(reversed.path("auditId").asText()))
        assertEquals(originalAuditCount + 2, auditCount())
        assertEquals(revisedOfferFields, originalOfferFields(created.id))
        assertEquals(unchanged, originalOfferFields(untouched.id))
        assertEquals(1025, call("GET", "/api/catalog/products/${created.id}").okJson().path("priceCfa").asInt())
        assertEquals(originalOptions, call("GET", publicOptionsPath).okJson())
        val restoredGallery = call("GET", galleryPath, fixture.owner).okJson()
        assertEquals(originalGallery.path("coverId"), restoredGallery.path("coverId"))
        assertEquals(originalGallery.path("images"), restoredGallery.path("images"))
        assertContentEquals(originalCover, bytes("$merchantOfferPath/${created.id}/image?merchantId=${fixture.shop}", fixture.owner).okBytes())
        assertContentEquals(originalSupplement, bytes(sellerGalleryPath, fixture.owner).okBytes())
        assertEquals(snapshot, call("GET", "/api/orders/$order", fixture.buyer).okJson())
        assertTrue(call("GET", "/api/catalog/packaged-items/${fixture.single.id}/offers").okJson().path("offers").isEmpty)
    }

    private data class Pack(val id: String, val revision: Long)
    private data class Offer(val id: String, val revision: Long)

    private data class Fixture(
        val prefix: String,
        val shop: String,
        val otherShop: String,
        val owner: String,
        val otherOwner: String,
        val buyerId: String,
        val buyer: String,
        val admin: String,
        val reviewer: String,
        val brandId: String,
        val brandName: String,
        val familyId: String,
        val single: Pack,
        val large: Pack,
        val case: Pack,
    ) {
        fun evidence(amount: String, unit: String, count: Int): Map<String, Any> = mapOf(
            "brandId" to brandId, "packType" to "BOTTLE", "netQuantity" to amount.toBigDecimal(),
            "netUnit" to unit, "packCount" to count, "variant" to "Still",
            "identitySource" to "Verified against the seller’s physical packaging label",
        )
    }

    private fun fixture(): Fixture {
        val prefix = "review-fixture-${UUID.randomUUID().toString().take(8)}"
        jdbc.update("""
            insert into catalog_categories (category_key, title, support_label, accent_hex, sort_order, active, created_at)
            select 'grocery', 'Grocery', 'Pantry', '#1B8A5A', 20, true, current_timestamp
            where not exists (select 1 from catalog_categories where category_key = 'grocery')
        """.trimIndent())
        val familyId = "$prefix-water"
        jdbc.update("insert into catalog_product_references (id, name, category, aliases, essential) values (?, ?, 'grocery', 'water|eau', true)",
            familyId, "Eau de source $prefix")
        val shop = merchants.saveAndFlush(MerchantRecord("$prefix-s1", name = "Fixture Boutique A")).id
        val otherShop = merchants.saveAndFlush(MerchantRecord("$prefix-s2", name = "Fixture Boutique B")).id
        val admin = token("$prefix-admin", RoleCode.ADMIN)
        val reviewer = token("$prefix-reviewer", RoleCode.STAFF_MANAGER)
        val brandName = "Source Émeraude ${prefix.takeLast(8)}"
        val brandId = call("POST", "/api/admin/web/catalog/packaged-brands", admin,
            mapOf("name" to brandName, "idempotencyKey" to "$prefix-brand", "reason" to "Synthetic packaged water comparison"))
            .okJson().id
        val single = publishWater(prefix, "single", familyId, brandId, "500", 1, admin, reviewer)
        val large = publishWater(prefix, "large", familyId, brandId, "1500", 1, admin, reviewer)
        val case = publishWater(prefix, "case", familyId, brandId, "500", 12, admin, reviewer)
        val buyerId = "$prefix-buyer"
        return Fixture(prefix, shop, otherShop, token("$prefix-owner", RoleCode.MERCHANT_OWNER, shop),
            token("$prefix-other-owner", RoleCode.MERCHANT_OWNER, otherShop), buyerId, token(buyerId, RoleCode.CUSTOMER),
            admin, reviewer, brandId, brandName, familyId, single, large, case)
    }

    private fun publishWater(prefix: String, suffix: String, familyId: String, brandId: String, amount: String,
        count: Int, admin: String, reviewer: String,
    ): Pack {
        val reason = "Synthetic water label reviewed"
        val created = call("POST", itemPath, admin, mapOf(
            "familyId" to familyId, "name" to "Eau de source", "nameFr" to "Eau de source", "subcategory" to "beverages",
            "brandId" to brandId, "packType" to "BOTTLE", "netQuantity" to amount.toBigDecimal(),
            "netUnit" to "ML", "packCount" to count, "variant" to "Still",
            "idempotencyKey" to "$prefix-$suffix-create", "reason" to reason,
        )).okJson()
        val path = "$itemPath/${created.id}"
        val encodedReason = URLEncoder.encode(reason, Charsets.UTF_8)
        val uploaded = multipart("$path/images?expectedRevision=${created.revision}&idempotencyKey=$prefix-$suffix-photo&reason=$encodedReason",
            admin, jpeg(28, Color.GRAY)).okJson()
        val imageId = uploaded.path("images").single().id
        val approved = call("POST", "$path/images/$imageId/approve", reviewer,
            mapOf("expectedRevision" to uploaded.revision, "idempotencyKey" to "$prefix-$suffix-approve", "reason" to reason)).okJson()
        val published = call("POST", "$path/publish", reviewer,
            mapOf("expectedRevision" to approved.revision, "idempotencyKey" to "$prefix-$suffix-publish", "reason" to reason)).okJson()
        return Pack(published.id, published.revision)
    }

    private fun createOffer(fixture: Fixture, shop: String, owner: String, name: String, kind: String = "GenericSealedItem"): Offer {
        val created = call("POST", merchantOfferPath, owner, mapOf("merchantId" to shop, "name" to name, "kind" to kind,
            "status" to "ACTIVE", "category" to "grocery", "subcategory" to "beverages", "basePriceCfa" to 900,
            "productReferenceId" to fixture.familyId, "unitDeliveryWeightGrams" to 570)).okJson()
        return Offer(created.id, created.revision)
    }

    private fun optionGroup(name: String, type: String, option: String): Map<String, Any> =
        mapOf("name" to name, "type" to type, "options" to listOf(mapOf("name" to option)))

    private fun sellerPhoto(fixture: Fixture, offer: Offer, at: Instant, jpeg: ByteArray, gallery: Boolean): Offer {
        val route = if (gallery) "gallery/photos/camera" else "photos/camera"
        val saved = multipart("$merchantOfferPath/${offer.id}/$route?merchantId=${fixture.shop}&capturedAt=$at&deviceId=fixture-camera&expectedRevision=${offer.revision}",
            fixture.owner, jpeg).okJson()
        return Offer(saved.id, saved.revision)
    }

    private fun historicalOrder(fixture: Fixture, productId: String): String {
        val id = "${fixture.prefix}-order"
        val checkoutId = "${fixture.prefix}-checkout"
        val at = Instant.now().minus(1, ChronoUnit.DAYS)
        val paymentReference = "${fixture.prefix}-synthetic-payment"
        checkouts.saveAndFlush(PendingPaymentCheckoutRecord(checkoutId, fixture.buyerId, paymentProvider = "fixture",
            paymentReference = paymentReference, amountCfa = 960, requestPayload = "{}", pricingPayload = "{}",
            status = PendingPaymentCheckoutStatus.COMPLETED, createdAt = at, updatedAt = at))
        orders.saveAndFlush(CustomerOrderRecord(id, checkoutId, customerId = fixture.buyerId, serviceLevel = OrderServiceLevel.Regular,
            route = OrderRoute.FastDelivery, fulfillmentPriority = FulfillmentPriority.Standard, requiresConsolidation = false,
            customerFacingStatus = "Delivered", itemSubtotalCfa = 700, deliveryFeeCfa = 260, totalCfa = 960,
            paymentProvider = "fixture", paymentReference = paymentReference, providerReference = null,
            paymentStatus = PaymentValidationStatus.Validated, orderStatus = CustomerOrderStatus.DELIVERED,
            deliveredAt = at.plusSeconds(600), createdAt = at, updatedAt = at.plusSeconds(600)))
        orderLines.saveAndFlush(CustomerOrderLineRecord("$id-line", id, productId = productId, sellerId = fixture.shop,
            sellerName = "Original seller display name", productName = "Previously purchased water bottle",
            category = OrderProductCategory.Sensitive, quantity = 2, unitPriceCfa = 350, negotiatedUnitPriceCfa = null,
            effectiveUnitPriceCfa = 350, lineTotalCfa = 700, photoEvidenceType = "LIVE_CAMERA_CAPTURE", lineIndex = 0,
            optionLabel = "Single 500 mL bottle", createdAt = at))
        return id
    }

    private fun preview(fixture: Fixture, productId: String, merchantId: String, evidence: Map<String, Any>? = null,
        actor: String = fixture.reviewer,
    ): JsonNode = call("POST", "$reviewPath/preview", actor,
        mapOf("merchantId" to merchantId, "productId" to productId) + (evidence?.let { mapOf("evidence" to it) } ?: emptyMap())).okJson()

    private fun approval(fixture: Fixture, productId: String, item: Pack, review: JsonNode,
        evidence: Map<String, Any>, key: String,
    ): Map<String, Any> = mapOf("merchantId" to fixture.shop, "productId" to productId, "itemId" to item.id,
        "expectedOfferRevision" to review.path("offer").path("revision").asLong(),
        "expectedItemRevision" to item.revision, "evidence" to evidence, "reviewToken" to review.path("reviewToken").asText(),
        "reason" to "Confirmed the exact size and count against the seller label", "idempotencyKey" to key)

    private fun assertDecision(preview: JsonNode, itemId: String, expected: String) {
        val candidate = assertNotNull(preview.path("candidates").singleOrNull { it.path("item").id == itemId }, preview.toString())
        assertEquals(expected, candidate.path("decision").asText(), candidate.toString())
    }

    private fun assertNotExact(preview: JsonNode, itemId: String) {
        val candidate = preview.path("candidates").singleOrNull { it.path("item").id == itemId }
        assertTrue(candidate?.path("decision")?.asText() != "EXACT", preview.toString())
    }

    private fun offerRows(fixture: Fixture) = jdbc.queryForList("""
        select id, merchant_id, name, base_price_cfa, version, product_library_item_id, reviewed_product_library_link_id
        from products where merchant_id in (?, ?) order by id
    """.trimIndent(), fixture.shop, fixture.otherShop)

    private fun originalOfferFields(id: String) = jdbc.queryForMap("""
        select merchant_id, name, category, subcategory, kind, status, base_price_cfa, out_of_stock, option_hint,
        product_reference_id, unit_delivery_weight_grams, camera_verified, captured_at_label, image_url, gallery_selection
        from products where id = ?
    """.trimIndent(), id)

    private fun rawSellerJpeg(id: String, gallery: Boolean): ByteArray = jdbc.query(
        if (gallery) "select jpeg from catalog_gallery_camera_payloads where image_id = ?"
        else "select jpeg from catalog_camera_payloads where product_id = ?",
        { row, _ -> row.getBytes("jpeg") }, id,
    ).single()

    private fun auditCount(): Int = requireNotNull(jdbc.queryForObject("""
        select count(*) from product_library_changes where action in ('LINK_EXISTING_OFFER','REVERSE_EXISTING_OFFER_LINK')
    """.trimIndent(), Int::class.java))

    private fun auditAction(id: String): String? = jdbc.queryForObject(
        "select action from product_library_changes where id = ?", String::class.java, id,
    )

    private fun token(id: String, role: RoleCode, merchant: String? = null): String {
        jdbc.ensureActiveFixtureActor(id, role)
        return jwt.generateAccessToken(UserSession(id, null, AuthProvider.EMAIL, setOf(role), setOfNotNull(merchant)))
    }

    private fun jpeg(width: Int, color: Color): ByteArray = ByteArrayOutputStream().also { out ->
        val image = BufferedImage(width, 20, BufferedImage.TYPE_INT_RGB)
        image.createGraphics().let { graphics ->
            try {
                graphics.color = color
                graphics.fillRect(0, 0, width, image.height)
            } finally {
                graphics.dispose()
            }
        }
        ImageIO.write(image, "jpeg", out)
    }.toByteArray()

    private fun multipart(path: String, actor: String, jpeg: ByteArray): HttpResponse<String> {
        val boundary = "sequo-reviewed-catalog-fixture"
        val prefix = "--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"pack.jpg\"\r\nContent-Type: image/jpeg\r\n\r\n"
        val data = prefix.toByteArray() + jpeg + "\r\n--$boundary--\r\n".toByteArray()
        val request = request(path, actor).header("Content-Type", "multipart/form-data; boundary=$boundary")
            .POST(HttpRequest.BodyPublishers.ofByteArray(data)).build()
        return client.send(request, HttpResponse.BodyHandlers.ofString())
    }

    private fun call(method: String, path: String, actor: String? = null, body: Map<String, Any?>? = null): HttpResponse<String> {
        val request = request(path, actor)
        if (body != null) request.header("Content-Type", "application/json")
        request.method(method, body?.let { HttpRequest.BodyPublishers.ofString(json.writeValueAsString(it)) }
            ?: HttpRequest.BodyPublishers.noBody())
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun bytes(path: String, actor: String): HttpResponse<ByteArray> =
        client.send(request(path, actor).build(), HttpResponse.BodyHandlers.ofByteArray())

    private fun request(path: String, actor: String?): HttpRequest.Builder =
        HttpRequest.newBuilder(URI.create("http://localhost:$port$path")).apply {
            actor?.let { header("Authorization", "Bearer $it") }
        }

    private fun HttpResponse<String>.okJson(): JsonNode {
        assertEquals(200, statusCode(), body())
        return json.readTree(body())
    }

    private fun HttpResponse<ByteArray>.okBytes(): ByteArray {
        assertEquals(200, statusCode())
        return body()
    }

    private fun HttpResponse<String>.assertError(status: Int, code: String) {
        assertEquals(status, statusCode(), body())
        assertEquals(code, json.readTree(body()).path("code").asText(), body())
    }

    private val JsonNode.id: String get() = path("id").asText()
    private val JsonNode.revision: Long get() = path("revision").asLong()
}
