package dev.orestegabo.sequo_api.domain.store

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.auth.*
import dev.orestegabo.sequo_api.domain.catalog.CatalogProductKind
import dev.orestegabo.sequo_api.domain.catalog.ProductRecord
import dev.orestegabo.sequo_api.domain.commerce.*
import dev.orestegabo.sequo_api.domain.order.OrderFulfillmentPersistenceService
import dev.orestegabo.sequo_api.domain.order.OrderLineRequest
import dev.orestegabo.sequo_api.domain.order.OrderProcessingRequest
import dev.orestegabo.sequo_api.domain.order.OrderProcessingResult
import dev.orestegabo.sequo_api.domain.order.OrderProductCategory
import dev.orestegabo.sequo_api.domain.order.OrderRoute
import dev.orestegabo.sequo_api.domain.order.OrderServiceLevel
import dev.orestegabo.sequo_api.domain.order.PendingPaymentCheckoutService
import dev.orestegabo.sequo_api.domain.order.PendingPaymentCheckoutStatus
import dev.orestegabo.sequo_api.domain.order.ProductPhotoEvidence
import dev.orestegabo.sequo_api.domain.order.RegularOrderProcessor
import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecordRepository
import dev.orestegabo.sequo_api.domain.order.PendingPaymentCheckoutRepository
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import dev.orestegabo.sequo_api.domain.payment.PaymentProcessor
import dev.orestegabo.sequo_api.domain.payment.PaymentValidationResult
import dev.orestegabo.sequo_api.domain.payment.SequoPaymentProviders
import dev.orestegabo.sequo_api.domain.payment.YasTogoPaymentMethod
import dev.orestegabo.sequo_api.domain.platform.*
import dev.orestegabo.sequo_api.domain.pricing.DeliveryPricingService
import org.junit.jupiter.api.BeforeEach
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.context.bean.override.mockito.MockitoBean
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import kotlin.test.*

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "spring.datasource.url=jdbc:h2:mem:merchant_store_http;DB_CLOSE_DELAY=-1",
    "sequo.cart.straight-line-dispatch-origin=0,0",
])
class MerchantStoreHttpTest @Autowired constructor(
    private val users: UserRepository, private val jwt: JwtService, private val memberships: MerchantMembershipRepository,
    private val merchants: CommerceMerchantRepository, private val stores: MerchantStoreRepository,
    private val changes: MerchantStoreChangeRepository, private val products: CommerceProductRepository,
    private val addresses: CustomerAddressRepository, private val cart: CustomerCartItemRepository,
    private val pending: PendingPaymentCheckoutRepository, private val orders: CustomerOrderRecordRepository,
    private val checkoutFixture: PendingPaymentCheckoutService, private val fulfillment: OrderFulfillmentPersistenceService,
    private val storefronts: MerchantStorefrontRepository, private val auth: AuthService,
) {
    @LocalServerPort private var port = 0
    @MockitoBean(name = "merchantStoreClock") private lateinit var clock: Clock
    private val client = HttpClient.newHttpClient()
    private val json = ObjectMapper()
    private lateinit var owner: User
    private lateinit var other: User
    private lateinit var admin: User
    private lateinit var customer: User
    private lateinit var firstStaff: User
    private lateinit var secondStaff: User

    @BeforeEach fun fixture() {
        changes.deleteAll(); stores.deleteAll(); cart.deleteAll(); addresses.deleteAll(); products.deleteAll()
        storefronts.deleteAll()
        memberships.deleteAll(); merchants.deleteAll(); users.deleteAll()
        at("2027-01-04T23:59:30Z")
        fun user(name: String, role: RoleCode) = users.save(User(email = "$name@fixture.invalid", name = name, roles = mutableSetOf(role)))
        owner = user("store-owner", RoleCode.MERCHANT_OWNER); other = user("other-owner", RoleCode.MERCHANT_OWNER)
        admin = user("store-admin", RoleCode.ADMIN); customer = user("store-customer", RoleCode.CUSTOMER)
        firstStaff = user("first-store-staff", RoleCode.MERCHANT_STAFF)
        secondStaff = user("second-store-staff", RoleCode.MERCHANT_STAFF)
        merchants.save(MerchantRecord("store-a", ownerUserId = owner.id, name = "Fixture store A"))
        merchants.save(MerchantRecord("store-b", ownerUserId = other.id, name = "Fixture store B"))
        memberships.save(MerchantMembership(userId = requireNotNull(owner.id), merchantId = "store-a", role = RoleCode.MERCHANT_OWNER))
        memberships.save(MerchantMembership(userId = requireNotNull(other.id), merchantId = "store-b", role = RoleCode.MERCHANT_OWNER))
        listOf(firstStaff, secondStaff).forEach { staffUser ->
            memberships.save(MerchantMembership(userId = requireNotNull(staffUser.id), merchantId = "store-a", role = RoleCode.MERCHANT_STAFF))
        }
    }

    @Test fun scopedReadsPreserveUnconfiguredLegacyAndDenyGuessedStoresAndRoles() {
        val empty = tree(call("GET", own, owner))
        assertFalse(empty["configured"].asBoolean()); assertTrue(empty["canAcceptOrders"].asBoolean())
        assertFalse(empty["open"].asBoolean()); assertTrue(empty["timezone"].isNull)
        assertTrue(empty["openingHours"].isEmpty); assertEquals("NOT_CONFIGURED", empty["openStatus"].asText())
        assertEquals(403, call("GET", own, other).statusCode())
        assertEquals(403, call("GET", "/api/merchant/store?merchantId=store-b", owner).statusCode())
        assertEquals(403, call("GET", staff, customer).statusCode())
        assertTrue(call("GET", staff, null).statusCode() in setOf(401,403))
        assertEquals(200, call("GET", staff, admin).statusCode())
    }

    @Test fun merchantAndAdminSharePersistedSettingsWithReplayStaleAndActorHistory() {
        val revision = tree(call("GET", own, owner))["updatedAt"].asText()
        val close = body(revision, "store-close-retry", false)
        val saved = tree(call("PUT", own, owner, close))
        assertFalse(saved["record"]["canAcceptOrders"].asBoolean())
        val after = tree(call("GET", staff, admin))
        assertEquals(owner.id, after["history"][0]["actorUserId"].asText())
        assertEquals(saved["record"]["updatedAt"], after["updatedAt"])
        assertEquals(200, call("PUT", own, owner, close).statusCode())
        assertEquals(1, changes.count())
        assertEquals(409, call("PUT", own, owner, close.replace("Store policy review", "Changed intent")).statusCode())
        assertEquals(409, call("PUT", own, owner, body(revision, "store-stale-retry", true)).statusCode())
        val opened = tree(call("PUT", staff, admin, body(after["updatedAt"].asText(), "store-reopen-retry", true)))
        assertTrue(opened["record"]["canAcceptOrders"].asBoolean())
        assertEquals(admin.id, opened["record"]["history"][0]["actorUserId"].asText())
        assertEquals(2, changes.count())
    }

    @Test fun malformedHoursExceptionsAndIntervalsDoNotPartiallyConfigureStore() {
        val revision = tree(call("GET", own, owner))["updatedAt"].asText()
        val base = body(revision, "invalid-store-change", true)
        val overnight = (1..7).joinToString(",") { """{"dayOfWeek":$it,"opensAt":"22:00","closesAt":"06:00","closed":false}""" }
        val cases = listOf(
            base.replace("\"openingHours\":[]", "\"openingHours\":[$overnight]"),
            base.replace("\"temporaryExceptions\":[]", """"temporaryExceptions":[{"date":"2026-02-31","closed":true}]"""),
            base.replace("\"temporaryClosure\":null", """"temporaryClosure":{"startsAt":"2026-11-08T12:00:00Z","endsAt":"2026-11-08T10:00:00Z"}"""),
        )
        cases.forEach { assertEquals(400, call("PUT", own, owner, it).statusCode()) }
        assertEquals(0, stores.count()); assertEquals(0, changes.count())
    }

    @Test fun staffPauseAndResumeUpdateTheStorefrontAndCheckoutButKeepPaidOrdersFulfillable() {
        products.save(ProductRecord(id = "store-product", merchantId = "store-a", kind = CatalogProductKind.GenericSealedItem,
            category = "electronics", name = "Fixture product", imageUrl = "https://fixture.invalid/product.jpg", basePriceCfa = 2000))
        storefronts.save(MerchantStorefrontRecord(merchantId = "store-a", openStatus = "Open"))
        val paid = alreadyPaidPart()
        addresses.save(CustomerAddressRecord("store-address", requireNotNull(customer.id), CustomerAddressKind.HOME, "Home",
            "Fixture recipient", "+22800000000", "Lome", latitude = 0.0, longitude = .04))
        assertEquals(200, call("PUT", "/api/cart/items", customer, """{"productId":"store-product","quantity":1}""").statusCode())
        assertEquals("Open", publicStatus())
        val quotePath = "/api/cart/quote?addressId=store-address"
        val oldQuote = tree(call("GET", quotePath, customer))
        val revision = tree(call("GET", own, firstStaff))["updatedAt"].asText()
        val paused = tree(call("PUT", own, firstStaff, body(revision, "pause-before-checkout", open = false, accepting = true)))["record"]
        assertEquals("PAUSED", paused["openStatus"].asText())
        assertTrue(paused["acceptingOrders"].asBoolean())
        assertEquals("Closed", publicStatus())
        assertEquals(1, tree(call("GET", "/api/cart", customer))["totalItems"].asInt())
        val pausedQuote = call("GET", quotePath, customer)
        assertEquals(400, pausedQuote.statusCode())
        assertEquals("merchant_not_accepting_orders", json.readTree(pausedQuote.body())["code"].asText())
        val checkout = """{"addressId":"store-address","quoteRevision":"${oldQuote["revision"].asText()}","paymentProvider":"yas_togo"}"""
        val stale = call("POST", "/api/orders/checkouts", customer, checkout)
        assertEquals(409, stale.statusCode())
        assertEquals("quote_changed", json.readTree(stale.body())["code"].asText())
        assertEquals(1, pending.findByCustomerIdOrderByCreatedAtDesc(requireNotNull(customer.id)).size)
        assertEquals(1, orders.findByCustomerIdOrderByCreatedAtDesc(requireNotNull(customer.id)).size)

        val queue = tree(call("GET", "/api/merchant/sub-orders?merchantId=store-a", secondStaff))
        assertEquals(paid, queue.single()["id"].asText())
        assertEquals("MERCHANT_PENDING", queue.single()["status"].asText())
        val accept = tree(call("POST", "/api/merchant/sub-orders/$paid/accept", secondStaff, """{"merchantId":"store-a"}"""))
        assertEquals("ACCEPTED", accept["status"].asText())

        val openButStopped = tree(call("PUT", own, firstStaff, body(paused["updatedAt"].asText(), "accepting-disabled", true, false)))["record"]
        assertTrue(openButStopped["open"].asBoolean())
        assertFalse(openButStopped["canAcceptOrders"].asBoolean())
        assertEquals("NOT_ACCEPTING_ORDERS", openButStopped["openStatus"].asText())
        assertEquals("Closed", publicStatus())
        assertEquals(400, call("GET", quotePath, customer).statusCode())
        tree(call("PUT", own, secondStaff, body(openButStopped["updatedAt"].asText(), "reopen-for-new-quote", true)))
        assertEquals("Open", publicStatus())
        assertNotEquals(oldQuote["revision"], tree(call("GET", quotePath, customer))["revision"])
        assertEquals(409, call("POST", "/api/orders/checkouts", customer, checkout).statusCode())
        assertEquals(1, pending.findByCustomerIdOrderByCreatedAtDesc(requireNotNull(customer.id)).size)
    }

    @Test fun concurrentSavesWithAConfirmedRevisionAllowOneStaffEditorToWin() {
        val revision = tree(call("GET", own, firstStaff))["updatedAt"].asText()
        assertEquals(revision, tree(call("GET", own, secondStaff))["updatedAt"].asText())
        val start = CountDownLatch(1)
        val requests = listOf(firstStaff, secondStaff).mapIndexed { index, actor -> CompletableFuture.supplyAsync {
            start.await()
            call("PUT", own, actor, body(revision, "concurrent-store-$index", open = true, accepting = index == 0))
        } }
        start.countDown()
        val results = requests.map { it.join() }
        assertEquals(listOf(200, 409), results.map { it.statusCode() }.sorted())
        assertEquals("merchant_store_stale_revision", json.readTree(results.single { it.statusCode() == 409 }.body())["code"].asText())
        val winner = if (results[0].statusCode() == 200) firstStaff else secondStaff
        val confirmed = tree(call("GET", own, secondStaff))
        assertEquals(winner.id, confirmed["history"].single()["actorUserId"].asText())
        assertEquals("Store policy review", confirmed["history"].single()["reason"].asText())
        assertEquals(1, changes.count())
    }

    @Test fun weeklyHoursAndDatedOverridesFollowTheShopZoneAndTimedClosureEndsAtTheSavedInstant() {
        var revision = tree(call("GET", own, firstStaff))["updatedAt"].asText()
        // UTC is still Monday, but the shop is on Tuesday shortly before 01:00.
        val weekly = (1..7).joinToString(",") { day ->
            if (day == 2) """{"dayOfWeek":2,"opensAt":"00:30","closesAt":"02:00","closed":false}"""
            else """{"dayOfWeek":$day,"opensAt":"","closesAt":"","closed":true}"""
        }
        fun settings(key: String) = body(revision, key, true).replace("Africa/Lome", "Africa/Douala")
            .replace("\"openingHours\":[]", "\"openingHours\":[$weekly]")
        val scheduled = tree(call("PUT", own, firstStaff, settings("shop-zone-weekly")))["record"]
        assertEquals("OPEN", scheduled["openStatus"].asText())
        assertEquals("Africa/Douala", scheduled["timezone"].asText())
        revision = scheduled["updatedAt"].asText()
        val dated = settings("shop-zone-exception").replace("\"temporaryExceptions\":[]",
            """"temporaryExceptions":[{"date":"2027-01-05","closed":false,"opensAt":"01:00","closesAt":"01:30"}]""")
        val exceptional = tree(call("PUT", own, secondStaff, dated))["record"]
        assertEquals("CLOSED_BY_EXCEPTION", exceptional["openStatus"].asText())
        revision = exceptional["updatedAt"].asText()
        val endsAt = "2027-01-05T00:10:00Z"
        val temporary = settings("shop-zone-closure")
            .replace("\"temporaryExceptions\":[]", """"temporaryExceptions":[{"date":"2027-01-05","closed":false,"opensAt":"01:00","closesAt":"01:30"}]""")
            .replace("\"temporaryClosure\":null", """"temporaryClosure":{"startsAt":"2027-01-04T23:59:00Z","endsAt":"$endsAt","reason":"Fixture maintenance"}""")
        val closed = tree(call("PUT", own, firstStaff, temporary))["record"]
        assertEquals("TEMPORARILY_CLOSED", closed["openStatus"].asText())
        assertEquals(endsAt, closed["temporaryClosure"]["endsAt"].asText())
        at(endsAt)
        val reopened = tree(call("GET", own, firstStaff))
        assertEquals("OPEN", reopened["openStatus"].asText())
        assertTrue(reopened["canAcceptOrders"].asBoolean())
        assertEquals(closed["updatedAt"], reopened["updatedAt"])
        at("2027-01-05T00:30:00Z")
        assertEquals("CLOSED_BY_EXCEPTION", tree(call("GET", own, firstStaff))["openStatus"].asText())
    }

    private val own = "/api/merchant/store?merchantId=store-a"
    private val staff = "/api/admin/web/merchants/store-a/store"
    private fun body(revision: String, key: String, open: Boolean, accepting: Boolean = open) = """{"open":$open,"acceptingOrders":$accepting,"timezone":"Africa/Lome","openingHours":[],"temporaryExceptions":[],"temporaryClosure":null,"closureReason":null,"reason":"Store policy review","expectedUpdatedAt":"$revision","idempotencyKey":"$key"}"""
    private fun call(method: String, path: String, user: User?, body: String? = null): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
        if (user != null) request.header("Authorization", "Bearer " + jwt.generateAccessToken(auth.accountSession(user)))
        if (body != null) request.header("Content-Type", "application/json")
        return client.send(request.method(method, body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString())
    }
    private fun tree(response: HttpResponse<String>): JsonNode { assertEquals(200, response.statusCode(), response.body()); return json.readTree(response.body()) }

    private fun at(instant: String) { `when`(clock.instant()).thenReturn(Instant.parse(instant)) }

    private fun publicStatus() = tree(call("GET", "/api/catalog/home", null))["merchants"]
        .single { it["id"].asText() == "store-a" }["openStatus"].asText()

    private fun alreadyPaidPart(): String {
        val checkout = "paid-store-fixture-${UUID.randomUUID()}"
        val request = OrderProcessingRequest(checkout, requireNotNull(customer.id), OrderServiceLevel.Regular,
            OrderRoute.FastDelivery, listOf(OrderLineRequest("store-product", "store-a", "Fixture store A", "Fixture product",
                OrderProductCategory.GenericSealedItem, 1, 2000, photoEvidence = ProductPhotoEvidence.GenericCatalogImage)),
            3.0, paymentProvider = SequoPaymentProviders.YasTogo, paymentReference = checkout)
        val processor = RegularOrderProcessor(PaymentProcessor(listOf(YasTogoPaymentMethod(validateHandler = {
            PaymentValidationResult.validated(it.paymentReference)
        }))), DeliveryPricingService())
        val paid = assertIs<OrderProcessingResult.AcceptedForFulfillment>(processor.process(request))
        checkoutFixture.recordCartCheckout(request, paid.order.pricing, PendingPaymentCheckoutStatus.COMPLETED, Instant.now())
        return fulfillment.persistAcceptedOrder(request, paid).merchantSubOrders.single().id
    }
}
