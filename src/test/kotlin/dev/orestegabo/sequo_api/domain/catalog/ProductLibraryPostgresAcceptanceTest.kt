package dev.orestegabo.sequo_api.domain.catalog

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.auth.AuthProvider
import dev.orestegabo.sequo_api.domain.auth.JwtService
import dev.orestegabo.sequo_api.domain.auth.MerchantMembership
import dev.orestegabo.sequo_api.domain.auth.MerchantMembershipRepository
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.User
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import dev.orestegabo.sequo_api.domain.auth.UserSession
import dev.orestegabo.sequo_api.domain.commerce.CommerceMerchantRepository
import dev.orestegabo.sequo_api.domain.commerce.MerchantStorefrontRecord
import dev.orestegabo.sequo_api.domain.commerce.MerchantStorefrontRepository
import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecordRepository
import dev.orestegabo.sequo_api.domain.order.PendingPaymentCheckoutRepository
import dev.orestegabo.sequo_api.domain.order.PendingPaymentCheckoutStatus
import dev.orestegabo.sequo_api.domain.order.ProductPhotoEvidence
import dev.orestegabo.sequo_api.domain.order.readPendingRequest
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import dev.orestegabo.sequo_api.domain.payment.PaymentProcessor
import dev.orestegabo.sequo_api.domain.payment.PaymentValidationResult
import dev.orestegabo.sequo_api.domain.payment.PaymentWebhookEventRepository
import dev.orestegabo.sequo_api.domain.payment.YasTogoPaymentMethod
import dev.orestegabo.sequo_api.domain.platform.CustomerAddressKind
import dev.orestegabo.sequo_api.domain.platform.CustomerAddressRecord
import dev.orestegabo.sequo_api.domain.platform.CustomerAddressRepository
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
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
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@EnabledIfEnvironmentVariable(named = "SEQUO_LIBRARY_ACCEPTANCE_DB_URL", matches = ".+")
@Import(ProductLibraryPostgresAcceptanceTest.FixturePayments::class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "server.address=127.0.0.1",
    "sequo.product-library.suggestions.enabled=true",
    "sequo.cart.straight-line-dispatch-origin=0,0",
    "sequo.customer-benefits.enabled=true",
    "sequo.delivery.zone-id=TEST_ZONE",
    "sequo.delivery.max-distance-km=10",
    "sequo.delivery.modes.deferred.enabled=true",
    "sequo.delivery.modes.deferred.eta-min-minutes=1440",
    "sequo.delivery.modes.deferred.eta-max-minutes=2880",
    "sequo.delivery.modes.deferred.weight-fee-cfa-per-kg=100",
])
class ProductLibraryPostgresAcceptanceTest @Autowired constructor(
    private val jdbc: JdbcTemplate,
    private val users: UserRepository,
    private val jwt: JwtService,
    private val merchants: CommerceMerchantRepository,
    private val storefronts: MerchantStorefrontRepository,
    private val memberships: MerchantMembershipRepository,
    private val addresses: CustomerAddressRepository,
    private val checkouts: PendingPaymentCheckoutRepository,
    private val orders: CustomerOrderRecordRepository,
    private val paymentEvents: PaymentWebhookEventRepository,
) {
    @LocalServerPort private var port = 0

    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
    private val json = ObjectMapper()
    private val adminItems = "/api/admin/web/catalog/packaged-items"
    private val publicItems = "/api/catalog/packaged-items"
    private val merchantProducts = "/api/merchant/catalog/products"

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun disposablePostgres(registry: DynamicPropertyRegistry) = configureProductLibraryAcceptancePostgres(registry)
    }

    @TestConfiguration
    class FixturePayments {
        @Bean
        @Primary
        fun pendingFixturePaymentProcessor() = PaymentProcessor(listOf(YasTogoPaymentMethod(
            validateHandler = { PaymentValidationResult.pending("Synthetic pending checkout.") },
            createHandler = { error("Do not create a payment attempt in acceptance tests.") },
            cancelHandler = { error("Do not cancel a payment in acceptance tests.") },
            refundHandler = { error("Do not refund a payment in acceptance tests.") },
        )))
    }

    @Test
    fun approvedExactPackFlowsFromCatalogThroughTwoShopsToTheSelectedPendingCheckout() {
        assertTrue(jdbc.queryForObject("show server_version", String::class.java).orEmpty().isNotBlank())
        val fixture = fixture()
        verifySuggestionDraft(fixture)
        val brand = brand(fixture.admin, "Épure Test", "source-a")
        val alternateBrand = brand(fixture.admin, "Acceptance Other Source", "source-b")
        post(adminItems, fixture.admin, packWrite(brand, "invalid-category", 1, null) + ("category" to "fashion"))
            .error(400, "invalid_request")

        val bottleDetails = mapOf("name" to "Épure Test Still Spring Water", "nameFr" to "Épure Test Eau de source plate", "variant" to "Plate verre")
        val single = curate(fixture, brand, "single", 1, "012345678905", bottleDetails)
        val exact = get("$adminItems/suggestions?barcode=012345678905", fixture.admin)
            .body(200).path("items").single().path("matches").path("exact")
        assertEquals(single.id, exact.id)
        assertEquals("VERIFIED_BARCODE", exact.path("reason").asText())
        val duplicate = packWrite(brand, "duplicate-suggestion-identity", 1, null) + bottleDetails + mapOf(
            "netQuantity" to 500, "netUnit" to "ML",
            "suggestion" to mapOf("id" to "tgo-pack-fixture-epure-verre-500", "datasetRevision" to "v1-0123456789abcdef"),
        )
        post(adminItems, fixture.admin, duplicate).error(409, "product_library_identity_duplicate")
        val case = curate(fixture, brand, "outer", 12, "10012345678902")
        val other = curate(fixture, alternateBrand, "other-brand", 1, null)
        val retired = curate(fixture, brand, "retired", 6, "20012345678909")
        post("$adminItems/${retired.id}/retire", fixture.reviewer, change(retired, "retire-known-pack")).body(200)
        barcode("20012345678909").assertNoPack("NOT_FOUND")
        barcode("99999999999997").assertNoPack("NOT_FOUND")
        get("$publicItems/barcode?code=012345678904").error(400, "catalog_library_barcode_unsupported")

        for (shop in listOf(fixture.shopA, fixture.shopB)) {
            val chosen = get("$publicItems/barcode?code=00012345678905", shop.actor).body(200).path("item")
            assertEquals(single.id, chosen.id)
            assertEquals(bottleDetails["name"], chosen.path("name").asText())
            assertEquals(bottleDetails["nameFr"], chosen.path("nameFr").asText())
            assertEquals("012345678905", chosen.path("barcode").asText())
        }
        assertEquals(case.id, barcode("10012345678902").path("item").id)
        assertEquals(12, barcode("10012345678902").path("item").path("packCount").asInt())
        assertEquals(other.id, get("$publicItems?q=${encode("Acceptance Other Source")}").body(200).path("items").single().id)

        val offerA = concurrentSingleOffer(fixture.shopA, single)
        val offerB = offer(fixture.shopB, single, "shop-b-single", 975, outOfStock = true)
        val nearCaseOffer = offer(fixture.shopA, case, "shop-a-case", 7_000)
        val nearBrandOffer = offer(fixture.shopB, other, "shop-b-other-brand", 880)
        assertEquals(nearCaseOffer.id, publicOffers(case).single().path("productId").asText())
        assertEquals(nearBrandOffer.id, publicOffers(other).single().path("productId").asText())
        val legacy = post(merchantProducts, fixture.shopA.actor, mapOf(
            "merchantId" to fixture.shopA.id, "name" to "Legacy family water acceptance", "kind" to "GenericSealedItem",
            "productReferenceId" to "ref-water", "basePriceCfa" to 700, "status" to "ACTIVE",
        )).body(200)
        assertEquals("ref-water", legacy.path("productReference").id)
        assertTrue(legacy.path("productLibraryItemId").isMissingNode)

        val expectedCover = image(single.path("imageUrl").asText()).body()
        for ((shop, offer) in listOf(fixture.shopA to offerA, fixture.shopB to offerB)) {
            assertEquals(single.id, offer.path("productLibraryItemId").asText())
            assertEquals("ACTIVE", offer.path("status").asText())
            assertFalse(offer.path("cameraVerified").asBoolean())
            val shared = image(offer.path("imageUrl").asText())
            assertEquals(200, shared.statusCode())
            assertContentEquals(expectedCover, shared.body())
            val gallery = get("$merchantProducts/${offer.id}/gallery?merchantId=${shop.id}", shop.actor).body(200)
            assertEquals("SequoProductLibrary", gallery.path("images").single().path("source").asText())
        }
        val foreign = get("$merchantProducts/${offerA.id}/gallery?merchantId=${fixture.shopA.id}", fixture.shopB.actor)
        assertEquals(403, foreign.statusCode())
        patch(merchantOfferPath(fixture.shopB, offerB), fixture.shopB.actor,
            mapOf("name" to "Different package", "expectedRevision" to offerB.revision)).error(400, "invalid_request")
        patch("$adminItems/${single.id}", fixture.shopB.actor, packWrite(brand, "forbidden-vendor-write", 1, "012345678905"))
            .status(403)

        val initial = publicOffers(single)
        assertEquals(setOf(offerA.id, offerB.id), initial.map { it.path("productId").asText() }.toSet())
        assertEquals(910, initial.first().path("priceCfa").asInt())
        assertEquals(975, initial.last().path("priceCfa").asInt())
        assertFalse(initial.first().path("outOfStock").asBoolean())
        assertTrue(initial.last().path("outOfStock").asBoolean())
        storefronts.saveAndFlush(MerchantStorefrontRecord(fixture.shopA.id, active = false))
        assertEquals(offerB.id, publicOffers(single).single().path("productId").asText())
        get("/api/catalog/products/${offerA.id}").status(404)
        storefronts.deleteById(fixture.shopA.id)

        checkCheckoutUsesCurrentShop(fixture, offerB)
        verifySellerCamera(fixture.shopA)
    }

    private fun verifySuggestionDraft(fixture: Fixture) {
        val suggestions = "$adminItems/suggestions"
        val now = libraryCounts()
        assertEquals(listOf(0L, 0L, 0L), now, "Snapshot activation must leave a fresh library empty.")
        val byFrenchAlias = get("$suggestions?q=${encode("fontaine câline")}", fixture.admin).body(200)
        val byEnglishName = get("$suggestions?q=${encode("still spring")}", fixture.admin).body(200)
        val byBarcode = get("$suggestions?barcode=012345678905", fixture.admin).body(200)
        val revision = byBarcode.path("datasetRevision").asText()
        assertEquals("v1-0123456789abcdef", revision)
        val glass = byBarcode.path("items").single().path("suggestion")
        for (page in listOf(byFrenchAlias, byEnglishName)) {
            assertEquals(glass.id, page.path("items").single().path("suggestion").id)
        }
        assertEquals("012345678905", glass.path("barcode").path("value").asText())
        assertEquals("Verre", glass.path("packagingMaterial").asText())
        assertEquals("SINGLE_ITEM", glass.path("barcode").path("level").asText())
        val carton = get("$suggestions?barcode=10012345678902", fixture.admin).body(200).path("items").single().path("suggestion")
        assertEquals(12, carton.path("packCount").asInt())
        assertEquals("OUTER_PACK", carton.path("barcode").path("level").asText())
        val conflict = get("$suggestions?completeness=NEEDS_REVIEW", fixture.admin).body(200).path("items").single().path("suggestion")
        assertTrue(conflict.path("conflictingFields").any { it.asText() == "barcode" })
        assertTrue(conflict.path("barcode").isMissingNode || conflict.path("barcode").isNull)
        get("$suggestions/${glass.id}?datasetRevision=$revision", fixture.admin).status(200)
        get(suggestions, fixture.shopA.actor).status(403)
        get("/api/admin/web/catalog/packaged-item-imports/template", fixture.admin).status(404)
        assertEquals(now, libraryCounts(), "Search, detail and inactive import must leave the library unchanged.")

        fun reviewed(selectionRevision: String, key: String) = mapOf(
            "name" to "Staff-reviewed glass bottle fixture",
            "suggestion" to mapOf("id" to glass.id, "datasetRevision" to selectionRevision),
            "idempotencyKey" to key,
        )
        val staleDraft = reviewed("v1-aaaaaaaaaaaaaaaa", "acceptance-stale-suggestion")
        post(adminItems, fixture.admin, staleDraft).error(409, "product_library_suggestion_stale")
        assertEquals(now, libraryCounts())

        val reviewed = reviewed(revision, "acceptance-single-suggestion")
        val saved = post(adminItems, fixture.admin, reviewed).body(200)
        assertEquals("DRAFT", saved.path("status").asText())
        assertEquals("Staff-reviewed glass bottle fixture", saved.path("name").asText())
        for (field in listOf("brandId", "barcode", "netQuantity", "grossWeightGrams", "imageUrl")) {
            assertTrue(saved.path(field).isNull || saved.path(field).isMissingNode, field)
        }
        assertEquals(saved, post(adminItems, fixture.admin, reviewed).body(200))
        assertEquals(listOf(1L, 0L, 1L), libraryCounts(), "An explicit save and retry must create one draft and audit event.")
        val audit = jdbc.queryForMap("select actor_id, reason, created_at from product_library_changes where target_id = ?", saved.id)
        assertEquals(fixture.admin.id, audit["actor_id"])
        assertEquals("Created a Product Library draft.", audit["reason"])
        assertTrue(audit["created_at"] != null)
        post("$adminItems/${saved.id}/publish", fixture.reviewer, change(saved, "publish-incomplete-suggestion"))
            .error(409, "product_library_incomplete")
        get("$publicItems/${saved.id}").status(404)
        assertEquals(listOf(1L, 0L, 1L), libraryCounts())
    }

    private fun libraryCounts() = listOf("product_library_items", "product_library_brands", "product_library_changes")
        .map { table -> jdbc.queryForObject("select count(*) from $table", Long::class.java) }

    private fun concurrentSingleOffer(shop: Shop, item: JsonNode): JsonNode {
        val start = CountDownLatch(1)
        val attempts = listOf("concurrent-a", "concurrent-b").map { key ->
            CompletableFuture.supplyAsync {
                check(start.await(10, TimeUnit.SECONDS))
                val request = offerBody(shop, item, key, 910, false)
                key to post(merchantProducts, shop.actor, request)
            }
        }
        start.countDown()
        val responses = attempts.map { it.get(30, TimeUnit.SECONDS) }
        assertEquals(listOf(200, 409), responses.map { it.second.statusCode() }.sorted())
        responses.single { it.second.statusCode() == 409 }.second.error(409, "catalog_library_offer_already_linked")
        val (key, succeeded) = responses.single { it.second.statusCode() == 200 }
        val offer = succeeded.body(200)
        assertEquals(offer, post(merchantProducts, shop.actor, offerBody(shop, item, key, 910, false)).body(200))
        assertEquals(offer.id, get("$merchantProducts?merchantId=${shop.id}", shop.actor).body(200).single().id)
        return offer
    }

    private fun checkCheckoutUsesCurrentShop(fixture: Fixture, original: JsonNode) {
        val cart = "/api/cart/items"
        val checkout = "/api/orders/checkouts"
        val item = mapOf("productId" to original.id, "quantity" to 2)
        put(cart, fixture.buyer, item).error(400, "product_out_of_stock")
        val available = updateOffer(fixture.shopB, original, "outOfStock" to false)
        val selected = put(cart, fixture.buyer, item).body(200)
        assertEquals(1_950, selected.path("subtotalCfa").asInt())
        val selectedLine = selected.path("items").single()
        assertEquals(fixture.shopB.id, selectedLine.path("product").path("merchantId").asText())
        assertEquals(670, selectedLine.path("unitDeliveryWeightGrams").asInt())
        assertEquals(0, selectedLine.path("product").path("productLibraryItem").path("netQuantity").decimalValue()
            .compareTo("0.5".toBigDecimal()))
        assertEquals("L", selectedLine.path("product").path("productLibraryItem").path("netUnit").asText())

        fun quote(): JsonNode = get("/api/cart/quote?addressId=${fixture.addressId}&deliveryMode=DEFERRED", fixture.buyer).body(200)
        fun checkoutBody(quote: JsonNode) = mapOf(
            "addressId" to fixture.addressId, "quoteRevision" to quote.path("revision").asText(),
            "deliveryMode" to "DEFERRED", "paymentProvider" to "yas_togo",
        )
        val beforePrice = quote()
        val scheduledWeight = beforePrice.path("deliveryOption").path("scheduledPricing").path("standardWeightGrams")
        assertEquals(1_340, scheduledWeight.asInt(), beforePrice.toString())
        val repriced = updateOffer(fixture.shopB, available, "basePriceCfa" to 1_025)
        patch(merchantOfferPath(fixture.shopB, available), fixture.shopB.actor,
            mapOf("expectedRevision" to available.revision, "basePriceCfa" to 1_100)).error(409, "catalog_product_stale")
        post(checkout, fixture.buyer, checkoutBody(beforePrice)).error(409, "quote_changed")

        val beforeStock = quote()
        assertEquals(2_050, beforeStock.path("productTotalCfa").asInt())
        val depleted = updateOffer(fixture.shopB, repriced, "outOfStock" to true)
        post(checkout, fixture.buyer, checkoutBody(beforeStock)).error(409, "quote_changed")
        assertEquals("OUT_OF_STOCK", get("/api/cart", fixture.buyer).body(200).path("items").single().path("unavailabilityCode").asText())
        assertTrue(get(checkout, fixture.buyer).body(200).isEmpty)
        updateOffer(fixture.shopB, depleted, "outOfStock" to false)

        val validRequest = checkoutBody(quote())
        val accepted = post(checkout, fixture.buyer, validRequest).body(202)
        val checkoutId = accepted.path("checkoutId").asText()
        assertEquals("AWAITING_WEBHOOK", accepted.path("status").asText())
        assertTrue(accepted.path("orderId").isNull)
        assertEquals(original.id, accepted.path("lines").single().path("productId").asText())
        assertEquals(checkoutId, post(checkout, fixture.buyer, validRequest).body(202).path("checkoutId").asText())
        val stored = checkouts.findById(checkoutId).orElseThrow()
        val line = json.readPendingRequest(stored.requestPayload).lines.single()
        assertEquals(original.id, line.productId)
        assertEquals(fixture.shopB.id, line.sellerId)
        assertEquals(1_025, line.unitPriceCfa)
        assertEquals(2, line.quantity)
        assertEquals(ProductPhotoEvidence.GenericCatalogImage, line.photoEvidence)
        assertEquals(PendingPaymentCheckoutStatus.AWAITING_WEBHOOK, stored.status)
        assertNull(stored.providerReference)
        assertNull(stored.completedAt)
        assertNull(orders.findByCheckoutId(checkoutId))
        assertTrue(paymentEvents.findTop100ByCheckoutIdOrderByReceivedAtDesc(checkoutId).isEmpty())
    }

    private fun verifySellerCamera(shop: Shop) {
        val seller = post(merchantProducts, shop.actor, mapOf(
            "merchantId" to shop.id, "name" to "Prepared fixture item", "category" to "grocery",
            "kind" to "SellerSpecific", "basePriceCfa" to 720, "status" to "ACTIVE",
        )).body(200)
        assertEquals("INACTIVE", seller.path("status").asText())
        val captured = Instant.now().minusSeconds(1).toString()
        val photographed = upload("$merchantProducts/${seller.id}/photos/camera", shop.actor, mapOf(
            "merchantId" to shop.id, "deviceId" to "acceptance-seller-camera",
            "capturedAt" to captured, "expectedRevision" to seller.revision.toString(),
        ), jpeg(Color.BLUE)).body(200)
        assertTrue(photographed.path("cameraVerified").asBoolean())
        post("$merchantProducts/${seller.id}/activate?merchantId=${shop.id}&expectedRevision=${photographed.revision}", shop.actor).status(200)
        val visible = get("/api/catalog/products/${seller.id}").body(200)
        assertTrue(visible.path("cameraVerified").asBoolean())
        assertEquals(captured, visible.path("capturedAtLabel").asText())
        val sellerGallery = get("$merchantProducts/${seller.id}/gallery?merchantId=${shop.id}", shop.actor).body(200)
        assertEquals("LiveCamera", sellerGallery.path("images").single().path("source").asText())
    }

    private fun curate(
        fixture: Fixture, brand: String, key: String, count: Int, code: String?, details: Map<String, Any?> = emptyMap(),
    ): JsonNode {
        val draft = post(adminItems, fixture.admin, packWrite(brand, key, count, code) + details).body(200)
        val path = "$adminItems/${draft.id}"
        assertEquals("DRAFT", draft.path("status").asText())
        get("$publicItems/${draft.id}").status(404)
        code?.let { barcode(it).assertNoPack("NOT_FOUND") }
        val pending = upload("$path/images", fixture.admin, mapOf(
            "expectedRevision" to draft.revision.toString(), "idempotencyKey" to "acceptance-cover-$key",
            "reason" to "Reviewed exact packaging image fixture",
        ), jpeg(Color.GREEN)).body(200)
        val cover = pending.path("images").single()
        val imageId = cover.id
        assertEquals(403, image(cover.path("imageUrl").asText(), fixture.shopA.actor).statusCode())
        assertEquals(404, image("$publicItems/${draft.id}/images/$imageId").statusCode())
        val approved = post("$path/images/$imageId/approve", fixture.reviewer, change(pending, "approve-$key")).body(200)
        assertEquals(404, image("$publicItems/${draft.id}/images/$imageId").statusCode())
        val published = post("$path/publish", fixture.reviewer, change(approved, "publish-$key")).body(200)
        assertEquals("PUBLISHED", published.path("status").asText())
        assertEquals(200, image(published.path("imageUrl").asText()).statusCode())
        return published
    }

    private fun fixture(): Fixture {
        val admin = actor("operator", RoleCode.ADMIN)
        val reviewer = actor("reviewer", RoleCode.STAFF_MANAGER)
        val buyer = actor("buyer", RoleCode.CUSTOMER)
        val address = addresses.saveAndFlush(CustomerAddressRecord(
            "library-acceptance-address", buyer.id, CustomerAddressKind.HOME, "Fixture address", "Synthetic recipient",
            "+22890000000", "Lomé", latitude = 0.0, longitude = 0.01,
        ))
        return Fixture(admin, reviewer, buyer, address.id, shop("a", "Acceptance Shop A"), shop("b", "Acceptance Shop B"))
    }

    private data class Actor(val id: String, val token: String)
    private data class Shop(val id: String, val actor: Actor)
    private data class Fixture(val admin: Actor, val reviewer: Actor, val buyer: Actor, val addressId: String, val shopA: Shop, val shopB: Shop)

    private fun actor(key: String, role: RoleCode, merchantId: String? = null): Actor {
        val user = users.saveAndFlush(User(email = "library-acceptance-$key@sequo.fixture.invalid", provider = AuthProvider.EMAIL,
            roles = mutableSetOf(role)))
        val id = requireNotNull(user.id)
        return Actor(id, jwt.generateAccessToken(UserSession(id, user.email, user.provider, setOf(role), setOfNotNull(merchantId))))
    }

    private fun shop(key: String, label: String): Shop {
        val id = "library-acceptance-shop-$key"
        val actor = actor("owner-$key", RoleCode.MERCHANT_OWNER, id)
        merchants.saveAndFlush(MerchantRecord(id, ownerUserId = actor.id, name = label))
        memberships.saveAndFlush(MerchantMembership(userId = actor.id, merchantId = id, role = RoleCode.MERCHANT_OWNER))
        return Shop(id, actor)
    }

    private fun packWrite(brand: String, key: String, count: Int, code: String?) = mapOf(
        "name" to "Acceptance Spring Water", "nameFr" to "Eau de source — essai", "familyId" to "ref-water",
        "category" to "grocery", "subcategory" to "beverages", "brandId" to brand, "variant" to "Still",
        "packType" to "BOTTLE", "netQuantity" to "0.5".toBigDecimal(), "netUnit" to "L", "packCount" to count,
        "grossWeightGrams" to 640, "barcode" to code, "reason" to "Acceptance packaging review",
        "idempotencyKey" to "acceptance-item-$key",
    )

    private fun brand(actor: Actor, name: String, key: String): String =
        post("/api/admin/web/catalog/packaged-brands", actor, mapOf("name" to name, "reason" to "Synthetic acceptance brand",
            "idempotencyKey" to "acceptance-brand-$key")).body(200).id

    private fun offer(shop: Shop, pack: JsonNode, key: String, price: Int, outOfStock: Boolean = false): JsonNode =
        post(merchantProducts, shop.actor, offerBody(shop, pack, key, price, outOfStock)).body(200)

    private fun offerBody(shop: Shop, pack: JsonNode, key: String, price: Int, outOfStock: Boolean) = mapOf(
        "merchantId" to shop.id, "name" to pack.path("name").asText(), "productLibraryItemId" to pack.id,
        "basePriceCfa" to price, "status" to "ACTIVE", "outOfStock" to outOfStock, "unitDeliveryWeightGrams" to 670,
        "idempotencyKey" to "acceptance-offer-$key",
    )

    private fun updateOffer(shop: Shop, offer: JsonNode, change: Pair<String, Any>): JsonNode =
        patch(merchantOfferPath(shop, offer), shop.actor, mapOf("expectedRevision" to offer.revision, change)).body(200)

    private fun merchantOfferPath(shop: Shop, offer: JsonNode) = "$merchantProducts/${offer.id}?merchantId=${shop.id}"
    private fun publicOffers(pack: JsonNode): List<JsonNode> = get("$publicItems/${pack.id}/offers").body(200).path("offers").toList()
    private fun barcode(code: String): JsonNode = get("$publicItems/barcode?code=$code").body(200)
    private fun JsonNode.assertNoPack(status: String) {
        assertEquals(status, path("status").asText())
        assertTrue(path("item").isMissingNode)
    }

    private fun change(item: JsonNode, key: String) = mapOf("expectedRevision" to item.revision,
        "idempotencyKey" to "acceptance-$key", "reason" to "Acceptance review of package and cover")

    private val JsonNode.id: String get() = path("id").asText().also { check(it.isNotBlank()) }
    private val JsonNode.revision: Long get() = path("revision").asLong()
    private fun get(path: String, actor: Actor? = null) = call("GET", path, actor)
    private fun post(path: String, actor: Actor, body: Map<String, Any?>? = null) = call("POST", path, actor, body)
    private fun patch(path: String, actor: Actor, body: Map<String, Any?>) = call("PATCH", path, actor, body)
    private fun put(path: String, actor: Actor, body: Map<String, Any?>) = call("PUT", path, actor, body)

    private fun call(method: String, path: String, actor: Actor?, body: Map<String, Any?>? = null): HttpResponse<String> {
        val request = request(path, actor)
        if (body != null) request.header("Content-Type", "application/json")
        val publisher = body?.let { HttpRequest.BodyPublishers.ofString(json.writeValueAsString(it)) } ?: HttpRequest.BodyPublishers.noBody()
        return client.send(request.method(method, publisher).build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun image(path: String, actor: Actor? = null): HttpResponse<ByteArray> =
        client.send(request(path, actor).build(), HttpResponse.BodyHandlers.ofByteArray())

    private fun upload(path: String, actor: Actor, params: Map<String, String>, jpeg: ByteArray): HttpResponse<String> {
        val boundary = "sequo-product-library-acceptance"
        val opening = "--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"fixture.jpg\"\r\nContent-Type: image/jpeg\r\n\r\n"
        val bytes = opening.toByteArray() + jpeg + "\r\n--$boundary--\r\n".toByteArray()
        val query = params.entries.joinToString("&") { "${it.key}=${encode(it.value)}" }
        val request = request("$path?$query", actor).header("Content-Type", "multipart/form-data; boundary=$boundary")
            .POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build()
        return client.send(request, HttpResponse.BodyHandlers.ofString())
    }

    private fun request(path: String, actor: Actor?): HttpRequest.Builder =
        HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).timeout(Duration.ofSeconds(20)).apply {
            actor?.let { header("Authorization", "Bearer ${it.token}") }
        }

    private fun jpeg(color: Color): ByteArray = ByteArrayOutputStream().also {
        val image = BufferedImage(36, 20, BufferedImage.TYPE_INT_RGB)
        image.createGraphics().also { graphics ->
            graphics.color = color
            graphics.fillRect(0, 0, image.width, image.height)
            graphics.dispose()
        }
        ImageIO.write(image, "jpeg", it)
    }.toByteArray()

    private fun HttpResponse<String>.status(expected: Int) = assertEquals(expected, statusCode(), body())
    private fun HttpResponse<String>.body(expected: Int): JsonNode {
        status(expected)
        return json.readTree(body())
    }

    private fun HttpResponse<String>.error(expected: Int, code: String) =
        assertEquals(code, body(expected).path("code").asText())

    private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8)
}
