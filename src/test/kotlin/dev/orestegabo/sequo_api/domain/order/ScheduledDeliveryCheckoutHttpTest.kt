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
import dev.orestegabo.sequo_api.domain.platform.CustomerAddressKind
import dev.orestegabo.sequo_api.domain.platform.CustomerAddressRecord
import dev.orestegabo.sequo_api.domain.platform.CustomerAddressRepository
import dev.orestegabo.sequo_api.domain.subscription.DeliveryBenefitsService
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
import org.springframework.context.ApplicationEventPublisher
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
    private val orders: CustomerOrderRecordRepository,
    private val events: ApplicationEventPublisher,
    private val transaction: TransactionTemplate,
    private val benefits: DeliveryBenefitsService,
) {
    @LocalServerPort private var port = 0
    private val http = HttpClient.newHttpClient()
    private val mapper = ObjectMapper()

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
        addToCart(fixture, bulky)

        assertTrue(quote(fixture)["availableDeliveryModes"].none { it["id"].asText() == "DEFERRED" })
        assertTrue(patchProduct(fixture, bulky, """{"bulky":true}""")["bulky"].asBoolean())
        val selected = quote(fixture, "DEFERRED")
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
