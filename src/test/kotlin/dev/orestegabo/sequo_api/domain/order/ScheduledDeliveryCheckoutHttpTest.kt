package dev.orestegabo.sequo_api.domain.order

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
import dev.orestegabo.sequo_api.domain.catalog.CatalogProductKind
import dev.orestegabo.sequo_api.domain.catalog.ProductRecord
import dev.orestegabo.sequo_api.domain.commerce.CommerceMerchantRepository
import dev.orestegabo.sequo_api.domain.commerce.CommerceProductRepository
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import dev.orestegabo.sequo_api.domain.payment.PaymentWebhookFixtureConfiguration
import dev.orestegabo.sequo_api.domain.payment.PaymentValidationStatus
import dev.orestegabo.sequo_api.domain.payment.SequoPaymentProviders
import dev.orestegabo.sequo_api.domain.platform.CustomerAddressKind
import dev.orestegabo.sequo_api.domain.platform.CustomerAddressRecord
import dev.orestegabo.sequo_api.domain.platform.CustomerAddressRepository
import dev.orestegabo.sequo_api.domain.store.MerchantNotAcceptingOrders
import dev.orestegabo.sequo_api.domain.subscription.DeliveryBenefitsService
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
import org.springframework.context.ApplicationEventPublisher
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.support.TransactionTemplate

@Import(PaymentWebhookFixtureConfiguration::class)
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.datasource.url=jdbc:h2:mem:scheduled_delivery_checkout_http;DB_CLOSE_DELAY=-1",
        "sequo.cart.straight-line-dispatch-origin=0,0",
        "sequo.customer-benefits.enabled=true",
        "sequo.delivery.zone-id=TEST_ZONE",
        "sequo.delivery.max-distance-km=5",
        "sequo.delivery.modes.express.enabled=true",
        "sequo.delivery.modes.express.eta-min-minutes=30",
        "sequo.delivery.modes.express.eta-max-minutes=60",
        "sequo.delivery.modes.classic.enabled=true",
        "sequo.delivery.modes.classic.eta-min-minutes=90",
        "sequo.delivery.modes.classic.eta-max-minutes=120",
        "sequo.delivery.modes.deferred.enabled=true",
        "sequo.delivery.modes.deferred.eta-min-minutes=1440",
        "sequo.delivery.modes.deferred.eta-max-minutes=2880",
        "sequo.delivery.modes.deferred.weight-fee-cfa-per-kg=100",
        "sequo.delivery.modes.deferred.special-item-fee-cfa=500",
        "sequo.wallets.yas-togo.api-base-url=https://wallet-fixture.sequo.tg",
        "sequo.wallets.yas-togo.api-key=isolated-fixture-key",
        "sequo.wallets.yas-togo.merchant-account-id=isolated-fixture-account",
    ],
)
class ScheduledDeliveryCheckoutHttpTest @Autowired constructor(
    private val users: UserRepository,
    private val memberships: MerchantMembershipRepository,
    private val jwt: JwtService,
    private val merchants: CommerceMerchantRepository,
    private val products: CommerceProductRepository,
    private val addresses: CustomerAddressRepository,
    private val pending: PendingPaymentCheckoutRepository,
    private val legacyOrderController: OrderController,
    private val checkoutPersistence: PendingPaymentCheckoutService,
    private val orders: CustomerOrderRecordRepository,
    private val events: ApplicationEventPublisher,
    private val transaction: TransactionTemplate,
    private val benefits: DeliveryBenefitsService,
) {
    @LocalServerPort private var port = 0
    @MockitoBean(name = "merchantStoreClock") private lateinit var storeClock: Clock
    private val http = HttpClient.newHttpClient()
    private val mapper = ObjectMapper()

    @BeforeEach
    fun resetStoreTime() {
        `when`(storeClock.instant()).thenReturn(Instant.now())
    }

    @Test
    fun scheduledWaiverUsesStrictSubtotalAndOnlyCoversWeightThroughFifteenKilograms() {
        val fixture = fixture()
        val product = product(fixture, price = 50_000, weight = 15_000)
        addToCart(fixture, product)

        val fullPrice = quote(fixture, "DEFERRED")
        assertEquals(1900, fullPrice["deliveryFeeCfa"].asInt())
        assertEquals(400, fullPrice["deliveryOption"]["scheduledPricing"]["distanceFeeCfa"].asInt())
        assertEquals(15_000, fullPrice["deliveryOption"]["scheduledPricing"]["chargedWeightGrams"].asInt())

        patchProduct(fixture, product, """{"basePriceCfa":50001}""")
        val defaultMode = quote(fixture)
        assertEquals(400, defaultMode["deliveryFeeCfa"].asInt())
        assertEquals(0, defaultMode["availableDeliveryModes"].single { it["id"].asText() == "DEFERRED" }["deliveryFeeCfa"].asInt())
        val free = quote(fixture, "DEFERRED")
        assertEquals(0, free["deliveryFeeCfa"].asInt())
        assertEquals(0, free["billableKm"].asInt())

        patchProduct(fixture, product, """{"unitDeliveryWeightGrams":15001}""")
        val stale = call("POST", "/api/orders/checkouts", fixture.customerToken, checkoutBody(fixture, free))
        assertEquals(409, stale.statusCode(), stale.body())
        val excess = quote(fixture, "DEFERRED")
        assertEquals(1, excess["deliveryFeeCfa"].asInt())
        assertEquals(1, excess["deliveryOption"]["scheduledPricing"]["chargedWeightGrams"].asInt())
    }

    @Test
    fun declaredBulkyAndOverTwentyFiveKilogramUnitsAreItemizedAndPersistedAtCheckout() {
        val fixture = fixture()
        val standard = product(fixture, price = 50_001, weight = 25_000)
        val heavy = product(fixture, price = 1000, weight = 25_001)
        val bulky = product(fixture, price = 1000, weight = null)
        addToCart(fixture, standard)
        addToCart(fixture, heavy, quantity = 2)
        val cart = addToCart(fixture, bulky)
        val missingWeightItem = cart["items"].single { it["product"]["id"].asText() == bulky.id }

        val withoutWeight = quote(fixture)
        assertTrue(withoutWeight["availableDeliveryModes"].none { it["id"].asText() == "DEFERRED" })
        val unavailable = withoutWeight["unavailableDeliveryModes"].single()
        assertEquals("DEFERRED", unavailable["id"].asText())
        assertEquals("MISSING_ITEM_WEIGHT", unavailable["reason"].asText())
        assertEquals(listOf(missingWeightItem["id"].asText()), unavailable["cartItemIds"].map { it.asText() })

        val unavailableSelection = call("GET", "/api/cart/quote?addressId=${fixture.addressId}&deliveryMode=DEFERRED", fixture.customerToken)
        assertEquals(400, unavailableSelection.statusCode(), unavailableSelection.body())
        assertEquals("delivery_option_unavailable", mapper.readTree(unavailableSelection.body())["code"].asText())

        assertTrue(patchProduct(fixture, bulky, """{"bulky":true}""")["bulky"].asBoolean())
        val selected = quote(fixture, "DEFERRED")
        assertTrue(selected.path("unavailableDeliveryModes").isMissingNode)
        val breakdown = selected["deliveryOption"]["scheduledPricing"]
        assertEquals(400, breakdown["distanceBaseFeeCfa"].asInt())
        assertEquals(0, breakdown["distanceFeeCfa"].asInt())
        assertEquals(25_000, breakdown["standardWeightGrams"].asInt())
        assertEquals(1000, breakdown["weightFeeCfa"].asInt())
        val specialItems = breakdown["specialItems"].associateBy { it["productId"].asText() }
        assertEquals(setOf(heavy.id, bulky.id), specialItems.keys)
        assertEquals(2, specialItems.getValue(heavy.id)["quantity"].asInt())
        assertTrue(specialItems.values.all { it["unitFeeCfa"].asInt() == 500 })
        assertEquals(2500, selected["deliveryFeeCfa"].asInt())
        deliveredPurchase(fixture, 800_000, Instant.now().minusSeconds(400_000))
        val withPoints = read("GET", "/api/cart/quote?addressId=${fixture.addressId}&deliveryMode=DEFERRED&redeemLoyaltyPoints=true", fixture.customerToken)
        assertEquals(1500, withPoints["deliveryFeeCfa"].asInt())
        assertEquals(40, withPoints["loyaltyPointsApplied"].asInt())

        val response = call("POST", "/api/orders/checkouts", fixture.customerToken, checkoutBody(fixture, quote(fixture, "DEFERRED")))
        assertEquals(202, response.statusCode(), response.body())
        val checkout = mapper.readTree(response.body())
        val saved = pending.findById(checkout["checkoutId"].asText()).orElseThrow()
        val deliveryOption = assertNotNull(mapper.readPendingRequest(saved.requestPayload).deliveryOption)
        val savedBreakdown = assertNotNull(deliveryOption.scheduledPricing)
        assertEquals(2500, mapper.readPricingSnapshot(saved.pricingPayload).delivery.finalDeliveryFeeCfa)
        assertEquals(2, savedBreakdown.specialItems.size)
        assertEquals(400, savedBreakdown.distanceBaseFeeCfa)
        assertEquals(withPoints["totalCfa"].asInt() + 1000, saved.amountCfa)
    }

    @Test
    fun everydayClothesUseEstimatedShippingWeightAndKeepTheirPricePerPiece() {
        val fixture = fixture()
        val trousers = product(fixture, price = 7_000, weight = null).also {
            it.category = "fashion"
            it.subcategory = "Vêtements adultes"
            products.save(it)
        }
        val fabric = product(fixture, price = 8_000, weight = null).also {
            it.category = "fashion"
            it.subcategory = "Tissus au metre"
            products.save(it)
        }
        setStoreTime("2027-01-05T10:00:00Z")
        setWeeklyStoreHours(fixture)
        setStoreTime("2027-01-05T18:00:00Z")

        val storefront = read("GET", "/api/catalog/merchants/${fixture.merchantId}", fixture.customerToken)
        val offers = storefront["products"].associateBy { it["id"].asText() }
        assertEquals("SCHEDULED_ONLY", offers.getValue(trousers.id)["orderingMode"].asText())
        assertEquals("REQUIRES_OPEN_STORE", offers.getValue(fabric.id)["orderingMode"].asText())

        val cart = addToCart(fixture, trousers, quantity = 2)
        assertEquals(14_000, cart["subtotalCfa"].asInt())
        assertEquals(500, cart["items"].single()["unitDeliveryWeightGrams"].asInt())
        val estimatedQuote = quote(fixture, "DEFERRED")
        assertEquals(14_000, estimatedQuote["productTotalCfa"].asInt())
        assertEquals(1_000, estimatedQuote["deliveryOption"]["scheduledPricing"]["standardWeightGrams"].asInt())
        assertNull(products.findById(trousers.id).orElseThrow().unitDeliveryWeightGrams)

        patchProduct(fixture, trousers, """{"unitDeliveryWeightGrams":750}""")
        val actualQuote = quote(fixture, "DEFERRED")
        assertEquals(14_000, actualQuote["productTotalCfa"].asInt())
        assertEquals(1_500, actualQuote["deliveryOption"]["scheduledPricing"]["standardWeightGrams"].asInt())
    }

    @Test
    fun weeklyClosingChangesTheAvailableModeAndRejectsAnOldExpressCheckout() {
        val fixture = fixture()
        val pantry = product(fixture, price = 1000, weight = 1000).also {
            it.category = "grocery"
            it.subcategory = "Pantry"
            products.save(it)
        }
        setStoreTime("2027-01-05T10:00:00Z")
        setWeeklyStoreHours(fixture)
        val cart = addToCart(fixture, pantry)
        val itemId = cart["items"].single()["id"].asText()
        val openQuote = quote(fixture, "EXPRESS")
        assertEquals(setOf("EXPRESS", "CLASSIC", "DEFERRED"), openQuote["availableDeliveryModes"].map { it["id"].asText() }.toSet())

        setStoreTime("2027-01-05T18:00:00Z")
        val storefront = read("GET", "/api/catalog/merchants/${fixture.merchantId}", fixture.customerToken)
        assertEquals("Closed", storefront["openStatus"].asText())
        assertTrue(storefront["scheduledDeliveryOnly"].asBoolean())
        assertTrue(storefront["canAcceptOrders"].asBoolean())
        assertEquals("SCHEDULED_ONLY", storefront["products"].single()["orderingMode"].asText())
        assertTrue(storefront["products"].single()["canAcceptOrders"].asBoolean())

        val stale = call("POST", "/api/orders/checkouts", fixture.customerToken,
            checkoutBody(fixture, openQuote).replace("DEFERRED", "EXPRESS"))
        assertEquals(409, stale.statusCode(), stale.body())
        assertEquals("quote_changed", mapper.readTree(stale.body())["code"].asText())
        assertTrue(pending.findByCustomerIdOrderByCreatedAtDesc(fixture.customerId).isEmpty())
        val staleImplicit = call("POST", "/api/orders/checkouts", fixture.customerToken,
            checkoutBody(fixture, openQuote).replace(",\"deliveryMode\":\"DEFERRED\"", ""))
        assertEquals(409, staleImplicit.statusCode(), staleImplicit.body())

        addToCart(fixture, pantry, quantity = 2)
        val afterHours = quote(fixture)
        assertEquals("DEFERRED", afterHours["deliveryOption"]["id"].asText())
        assertEquals("DEFERRED", afterHours["availableDeliveryModes"].single()["id"].asText())
        val closedOptions = afterHours["unavailableDeliveryModes"].associateBy { it["id"].asText() }
        assertEquals(setOf("EXPRESS", "CLASSIC"), closedOptions.keys)
        assertTrue(closedOptions.values.all {
            it["reason"].asText() == "STORE_CLOSED" && it["cartItemIds"].single().asText() == itemId
        })

        val placed = call("POST", "/api/orders/checkouts", fixture.customerToken, checkoutBody(fixture, afterHours))
        assertEquals(202, placed.statusCode(), placed.body())
        val saved = pending.findByCustomerIdOrderByCreatedAtDesc(fixture.customerId).single()
        assertEquals("DEFERRED", mapper.readPendingRequest(saved.requestPayload).deliveryOption?.id?.name)
    }

    @Test
    fun perishablesRequireAnOpenStoreAndAnExpressOffer() {
        val fixture = fixture()
        val fresh = product(fixture, price = 1500, weight = 1000).also {
            it.category = "grocery"
            it.subcategory = "Produce"
            products.save(it)
        }
        val pantry = product(fixture, price = 1000, weight = 1000)
        setStoreTime("2027-01-05T10:00:00Z")
        setWeeklyStoreHours(fixture)
        addToCart(fixture, pantry)
        val cart = addToCart(fixture, fresh)
        val freshItemId = cart["items"].single { it["product"]["id"].asText() == fresh.id }["id"].asText()

        val openQuote = quote(fixture)
        assertEquals("EXPRESS", openQuote["availableDeliveryModes"].single()["id"].asText())
        assertEquals("EXPRESS", openQuote["deliveryOption"]["id"].asText())
        val product = read("GET", "/api/catalog/products/${fresh.id}", fixture.customerToken)
        assertEquals("EXPRESS_ONLY", product["orderingMode"].asText())
        assertTrue(product["canAcceptOrders"].asBoolean())
        val restrictions = openQuote["unavailableDeliveryModes"].associateBy { it["id"].asText() }
        assertEquals(setOf("CLASSIC", "DEFERRED"), restrictions.keys)
        assertTrue(restrictions.values.all {
            it["reason"].asText() == "ITEMS_NOT_SUPPORTED" && it["cartItemIds"].single().asText() == freshItemId
        })
        val classic = call("GET", "/api/cart/quote?addressId=${fixture.addressId}&deliveryMode=CLASSIC", fixture.customerToken)
        assertEquals(400, classic.statusCode(), classic.body())
        assertEquals("delivery_option_unavailable", mapper.readTree(classic.body())["code"].asText())

        setStoreTime("2027-01-05T18:00:00Z")
        val closedProduct = read("GET", "/api/catalog/products/${fresh.id}", fixture.customerToken)
        assertEquals("REQUIRES_OPEN_STORE", closedProduct["orderingMode"].asText())
        assertTrue(!closedProduct["canAcceptOrders"].asBoolean())
        val blocked = call("GET", "/api/cart/quote?addressId=${fixture.addressId}", fixture.customerToken)
        assertEquals(400, blocked.statusCode(), blocked.body())
        val blockedQuote = mapper.readTree(blocked.body())
        assertEquals("delivery_mode_required", blockedQuote["code"].asText())
        val modes = blockedQuote["details"]["unavailableDeliveryModes"].associateBy { it["id"].asText() }
        assertEquals("STORE_CLOSED", modes.getValue("EXPRESS")["reason"].asText())
        assertEquals("ITEMS_NOT_SUPPORTED", modes.getValue("DEFERRED")["reason"].asText())
        assertEquals(freshItemId, modes.getValue("DEFERRED")["cartItemIds"].single().asText())
        assertTrue(pending.findByCustomerIdOrderByCreatedAtDesc(fixture.customerId).isEmpty())

        setWeeklyStoreHours(fixture, closedDate = "2027-01-05")
        val exception = call("GET", "/api/cart/quote?addressId=${fixture.addressId}&deliveryMode=DEFERRED", fixture.customerToken)
        assertEquals(400, exception.statusCode(), exception.body())
        assertEquals("merchant_not_accepting_orders", mapper.readTree(exception.body())["code"].asText())
    }

    @Test
    fun legacyPickupForAKnownMerchantNeedsOpenHoursAndKeepsExistingReplays() {
        val fixture = fixture()
        setStoreTime("2027-01-05T10:00:00Z")
        setWeeklyStoreHours(fixture)
        fun request(sellerId: String = fixture.merchantId): OrderProcessingRequest {
            val checkoutId = "legacy-pickup-${UUID.randomUUID()}"
            val line = OrderLineRequest("legacy-product", sellerId, "Fixture shop", "Fixture product",
                OrderProductCategory.GenericSealedItem, 1, 1500, photoEvidence = ProductPhotoEvidence.GenericCatalogImage)
            return OrderProcessingRequest(checkoutId, fixture.customerId, OrderServiceLevel.Regular,
                OrderRoute.Pickup, listOf(line), 0.0, paymentProvider = SequoPaymentProviders.YasTogo,
                paymentReference = checkoutId)
        }

        val existing = request()
        val accepted = legacyOrderController.processOrder(fixture.customerId, existing)
        assertEquals(202, accepted.statusCode.value())
        val pendingResult = assertIs<OrderProcessingResult.AwaitingPaymentValidation>(accepted.body)
        assertEquals(0, pendingResult.pricing.delivery.finalDeliveryFeeCfa)

        setStoreTime("2027-01-05T18:00:00Z")
        assertEquals(202, legacyOrderController.processOrder(fixture.customerId, existing).statusCode.value())
        val fresh = request()
        assertFailsWith<MerchantNotAcceptingOrders> {
            legacyOrderController.processOrder(fixture.customerId, fresh)
        }
        assertFailsWith<MerchantNotAcceptingOrders> {
            checkoutPersistence.recordLegacySubmission(fresh, pendingResult)
        }
        assertTrue(pending.findById(fresh.checkoutId).isEmpty)
        assertEquals(202, legacyOrderController.processOrder(fixture.customerId, request("legacy-synthetic-shop")).statusCode.value())
    }

    private fun setStoreTime(time: String) {
        `when`(storeClock.instant()).thenReturn(Instant.parse(time))
    }

    private fun setWeeklyStoreHours(fixture: Fixture, closedDate: String? = null) {
        val path = "/api/merchant/store?merchantId=${fixture.merchantId}"
        val revision = read("GET", path, fixture.vendorToken)["updatedAt"].asText()
        val schedule = (1..7).joinToString(",") { day -> """{"dayOfWeek":$day,"opensAt":"09:00","closesAt":"17:00","closed":false}""" }
        val exceptions = closedDate?.let { """[{"date":"$it","closed":true}]""" } ?: "[]"
        read("PUT", path, fixture.vendorToken, """{"open":true,"acceptingOrders":true,"timezone":"Africa/Lome",
            "openingHours":[$schedule],"temporaryExceptions":$exceptions,"temporaryClosure":null,"closureReason":null,
            "reason":"Checkout fixture",
            "expectedUpdatedAt":"$revision","idempotencyKey":"${UUID.randomUUID()}"}""")
    }

    @Test
    fun loyaltyUsesOneAwardPerCompletedPurchaseAndReservesAndReleasesAReviewedDiscount() {
        val fixture = fixture()
        val now = Instant.now()
        deliveredPurchase(fixture, 4_999, now.minusSeconds(400_000))
        deliveredPurchase(fixture, 5_000, now.minusSeconds(400_000))
        deliveredPurchase(fixture, 20_000, now.minusSeconds(400_000))
        deliveredPurchase(fixture, 10_000, now)
        deliveredPurchase(fixture, 10_000, now.minusSeconds(400_000), testOrder = true)
        val balance = read("GET", "/api/customer/loyalty", fixture.customerToken)
        assertEquals(3, balance["availablePoints"].asInt())
        assertEquals(1, balance["pendingPoints"].asInt())
        assertTrue(!balance.has("pointValueCfa"))

        addToCart(fixture, product(fixture, price = 3_000, weight = 1_000))
        val standard = quote(fixture)
        val discounted = read("GET", "/api/cart/quote?addressId=${fixture.addressId}&redeemLoyaltyPoints=true", fixture.customerToken)
        assertEquals(3, discounted["loyaltyPointsApplied"].asInt())
        assertEquals(standard["totalCfa"].asInt() - 75, discounted["totalCfa"].asInt())

        val checkoutBody = mapOf("addressId" to fixture.addressId, "quoteRevision" to discounted["revision"].asText(), "paymentProvider" to "yas_togo")
        val unmatched = call("POST", "/api/orders/checkouts", fixture.customerToken, mapper.writeValueAsString(checkoutBody))
        assertEquals(409, unmatched.statusCode(), unmatched.body())
        val paid = call("POST", "/api/orders/checkouts", fixture.customerToken, mapper.writeValueAsString(checkoutBody + ("redeemLoyaltyPoints" to true)))
        assertEquals(202, paid.statusCode(), paid.body())
        val checkoutId = mapper.readTree(paid.body())["checkoutId"].asText()
        assertEquals(0, read("GET", "/api/customer/loyalty", fixture.customerToken)["availablePoints"].asInt())

        benefits.release(checkoutId, fixture.customerId)
        assertEquals(3, read("GET", "/api/customer/loyalty", fixture.customerToken)["availablePoints"].asInt())
    }

    private fun deliveredPurchase(fixture: Fixture, subtotal: Int, at: Instant, testOrder: Boolean = false) {
        transaction.executeWithoutResult {
            val id = UUID.randomUUID().toString()
            val reference = if (testOrder) "TEST_NO_FUNDS:$id" else id
            val availableAt = at.plusSeconds(72 * 60 * 60)
            val order = orders.save(CustomerOrderRecord(
                id = id, checkoutId = "checkout-$id", customerId = fixture.customerId,
                serviceLevel = OrderServiceLevel.Regular, route = OrderRoute.FastDelivery,
                fulfillmentPriority = FulfillmentPriority.Standard, requiresConsolidation = false,
                customerFacingStatus = "Delivered", itemSubtotalCfa = subtotal, deliveryFeeCfa = 400, totalCfa = subtotal + 400,
                paymentProvider = "yas_togo", paymentReference = reference, providerReference = id,
                paymentStatus = PaymentValidationStatus.Validated, orderStatus = CustomerOrderStatus.DELIVERED,
                deliveredAt = at, returnWindowEndsAt = availableAt, createdAt = at.minusSeconds(3_600), updatedAt = at,
            ))
            repeat(2) { events.publishEvent(order.deliveryCompletedEvent(at, availableAt)) }
        }
    }

    private data class Fixture(val merchantId: String, val vendorToken: String, val customerToken: String, val addressId: String, val customerId: String)

    private fun fixture(): Fixture {
        val merchant = merchants.save(MerchantRecord(id = "merchant-${UUID.randomUUID()}", name = "Shipping fixture shop"))
        val seller = users.save(User(email = "seller-${UUID.randomUUID()}@fixture.invalid", provider = AuthProvider.EMAIL, roles = mutableSetOf(RoleCode.MERCHANT_OWNER)))
        val sellerId = requireNotNull(seller.id)
        memberships.save(MerchantMembership(userId = sellerId, merchantId = merchant.id, role = RoleCode.MERCHANT_OWNER))
        val vendorToken = jwt.generateAccessToken(UserSession(sellerId, seller.email, AuthProvider.EMAIL, setOf(RoleCode.MERCHANT_OWNER), setOf(merchant.id)))
        val customer = users.save(User(email = "customer-${UUID.randomUUID()}@fixture.invalid", provider = AuthProvider.EMAIL))
        val customerId = requireNotNull(customer.id)
        val customerToken = jwt.generateAccessToken(UserSession(customerId, customer.email, AuthProvider.EMAIL))
        val address = addresses.save(CustomerAddressRecord("address-${UUID.randomUUID()}", customerId,
            CustomerAddressKind.HOME, "Home", "Fixture recipient", "+22890000000", "Lomé", latitude = 0.0, longitude = 0.01))
        return Fixture(merchant.id, vendorToken, customerToken, address.id, customerId)
    }

    private fun product(fixture: Fixture, price: Int, weight: Int?): ProductRecord = products.save(ProductRecord(
        id = "product-${UUID.randomUUID()}", merchantId = fixture.merchantId, name = "Shipping fixture product",
        kind = CatalogProductKind.GenericSealedItem, basePriceCfa = price,
        imageUrl = "https://fixture.invalid/approved.jpg", unitDeliveryWeightGrams = weight,
    ))

    private fun quote(fixture: Fixture, mode: String? = null): JsonNode = read(
        "GET", "/api/cart/quote?addressId=${fixture.addressId}" + (mode?.let { "&deliveryMode=$it" } ?: ""), fixture.customerToken,
    )

    private fun patchProduct(fixture: Fixture, product: ProductRecord, payload: String): JsonNode = read(
        "PATCH", "/api/merchant/catalog/products/${product.id}?merchantId=${fixture.merchantId}", fixture.vendorToken, payload,
    )

    private fun addToCart(fixture: Fixture, product: ProductRecord, quantity: Int = 1): JsonNode = read(
        "PUT", "/api/cart/items", fixture.customerToken, """{"productId":"${product.id}","quantity":$quantity}""",
    )

    private fun checkoutBody(fixture: Fixture, quote: JsonNode): String =
        """{"addressId":"${fixture.addressId}","quoteRevision":"${quote["revision"].asText()}","paymentProvider":"yas_togo","deliveryMode":"DEFERRED"}"""

    private fun read(method: String, path: String, token: String, body: String? = null): JsonNode {
        val response = call(method, path, token, body)
        assertEquals(200, response.statusCode(), response.body())
        return mapper.readTree(response.body())
    }

    private fun call(method: String, path: String, token: String, body: String? = null): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create("http://localhost:$port$path"))
            .header("Authorization", "Bearer $token")
        body?.let { request.header("Content-Type", "application/json") }
        request.method(method, body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody())
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }
}
