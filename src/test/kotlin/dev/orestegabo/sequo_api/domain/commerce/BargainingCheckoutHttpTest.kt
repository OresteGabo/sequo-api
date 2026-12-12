package dev.orestegabo.sequo_api.domain.commerce

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.auth.*
import dev.orestegabo.sequo_api.domain.catalog.CatalogProductKind
import dev.orestegabo.sequo_api.domain.catalog.ProductRecord
import dev.orestegabo.sequo_api.domain.order.*
import dev.orestegabo.sequo_api.domain.payment.SequoPaymentProviders
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import dev.orestegabo.sequo_api.domain.platform.CustomerAddressKind
import dev.orestegabo.sequo_api.domain.platform.CustomerAddressRecord
import dev.orestegabo.sequo_api.domain.platform.CustomerAddressRepository
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import kotlin.test.*
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.JdbcTemplate

@org.springframework.context.annotation.Import(dev.orestegabo.sequo_api.domain.payment.PaymentWebhookFixtureConfiguration::class)
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.datasource.url=jdbc:h2:mem:bargaining_checkout_http;DB_CLOSE_DELAY=-1",
        "sequo.cart.straight-line-dispatch-origin=0,0",
        "sequo.wallets.yas-togo.webhook-secret=isolated-fixture-webhook-secret",
        "sequo.wallets.yas-togo.api-base-url=https://fixture.invalid",
        "sequo.wallets.yas-togo.api-key=isolated-fixture-key",
        "sequo.wallets.yas-togo.merchant-account-id=isolated-fixture-account",
    ],
)
class BargainingCheckoutHttpTest @Autowired constructor(
    private val users: UserRepository,
    private val jwt: JwtService,
    private val memberships: MerchantMembershipRepository,
    private val products: CommerceProductRepository,
    private val merchants: CommerceMerchantRepository,
    private val storefronts: MerchantStorefrontRepository,
    private val addresses: CustomerAddressRepository,
    private val pending: PendingPaymentCheckoutRepository,
    private val bargaining: PersistedBargainingService,
    private val legacyOrders: OrderController,
    private val jdbc: JdbcTemplate,
    private val rateLimiter: InMemoryRateLimiter,
) {
    companion object {
        @JvmStatic @org.springframework.test.context.DynamicPropertySource
        fun isolatedPostgres(registry: org.springframework.test.context.DynamicPropertyRegistry) {
            val url = System.getenv("SEQUO_BARGAINING_JOURNEY_TEST_URL") ?: return
            require(url.matches(Regex("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/sequo_task14_[a-z0-9_]+"))) {
                "Use a disposable local bargaining fixture database."
            }
            registry.add("spring.datasource.url") { url }
            registry.add("spring.datasource.username") { "sequo_fixture" }
            registry.add("spring.datasource.password") { "" }
            registry.add("spring.datasource.driver-class-name") { "org.postgresql.Driver" }
            registry.add("spring.jpa.database-platform") { "org.hibernate.dialect.PostgreSQLDialect" }
            registry.add("spring.jpa.hibernate.ddl-auto") { "validate" }
            registry.add("spring.flyway.enabled") { "true" }
        }
    }

    @LocalServerPort private var port = 0
    private val client = HttpClient.newHttpClient()
    private val json = ObjectMapper()

    @org.junit.jupiter.api.BeforeEach
    fun resetRequestBudget() = rateLimiter.resetForTests()

    @Test
    fun separateSessionsCounterAcceptAndCheckoutWithOwnedUnexpiredPrice() {
        val fixture = fixture()
        val stranger = fixture()
        for (token in listOf(fixture.customer.token, fixture.vendor.token, stranger.customer.token, stranger.vendor.token)) {
            assertEquals(200, call("GET", "/api/auth/me", token).statusCode())
        }
        denied(call("GET", "/api/bargaining/threads"))
        denied(call("POST", "/api/bargaining/threads", fixture.vendor.token, """{"productId":"${fixture.productId}","amountCfa":1400}"""))
        denied(call("GET", "/api/bargaining/threads?merchantId=${fixture.merchantId}", fixture.customer.token))
        val initialBody = """{"productId":"${fixture.productId}","amountCfa":1400,"idempotencyKey":"open-${UUID.randomUUID()}"}"""
        val opened = (1..2).map { CompletableFuture.supplyAsync { call("POST", "/api/bargaining/threads", fixture.customer.token, initialBody) } }.map { it.join() }
        opened.forEach { assertEquals(200, it.statusCode(), it.body()) }
        val thread = json.readTree(opened.first().body())
        val id = thread["id"].asText()
        assertEquals(id, json.readTree(opened.last().body())["id"].asText())
        assertEquals(1, thread["offers"].size())
        assertEquals(1, thread["customerAttemptsUsed"].asInt())
        assertEquals(3, thread["maxCustomerAttempts"].asInt())
        assertEquals(3, thread["maxMerchantAttempts"].asInt())
        assertEquals("MERCHANT", thread["nextActor"].asText())
        assertEquals(fixture.productId, read("/api/bargaining/threads?merchantId=${fixture.merchantId}", fixture.vendor.token).single()["productId"].asText())
        denied(call("GET", "/api/bargaining/threads?merchantId=${fixture.merchantId}", stranger.vendor.token))
        denied(call("GET", "/api/bargaining/threads/$id", stranger.customer.token))
        denied(call("GET", "/api/bargaining/threads/$id", stranger.vendor.token))

        val firstOffer = monetaryOffer(thread)
        denied(action(id, stranger.vendor.token, "COUNTER_OFFER", firstOffer, 1600))
        denied(action(id, fixture.customer.token, "COUNTER_OFFER", firstOffer, 1600))
        assertError(action(id, fixture.vendor.token, "COUNTER_OFFER", "stale-offer-id", 1600), 409, "bargaining_offer_stale")
        val counterBody = offerBody("COUNTER_OFFER", firstOffer, 1600, "counter-${UUID.randomUUID()}")
        val counterCalls = (1..2).map { CompletableFuture.supplyAsync { call("POST", "/api/bargaining/threads/$id/offers", fixture.vendor.token, counterBody) } }.map { it.join() }
        counterCalls.forEach { assertEquals(200, it.statusCode(), it.body()) }
        val counter = json.readTree(counterCalls.first().body())
        assertEquals(2, counter["offers"].size())
        assertEquals(1, counter["merchantAttemptsUsed"].asInt())
        assertEquals("CUSTOMER", counter["nextActor"].asText())
        assertError(call("POST", "/api/bargaining/threads/$id/offers", fixture.vendor.token,
            counterBody.replace("1600", "1700")), 409, "bargaining_conflict")
        assertError(action(id, fixture.customer.token, "ACCEPT", firstOffer), 409, "bargaining_offer_stale")
        val acceptBody = offerBody("ACCEPT", monetaryOffer(counter), null, "accept-${UUID.randomUUID()}")
        val accepted = readPost("/api/bargaining/threads/$id/offers", fixture.customer.token, acceptBody)
        assertEquals("ACCEPTED", accepted["status"].asText())
        assertEquals(1600, accepted["acceptedPriceCfa"].asInt())
        assertEquals(Duration.ofHours(24), Duration.between(Instant.parse(accepted["acceptedAt"].asText()), Instant.parse(accepted["expiresAt"].asText())))
        val product = products.findById(fixture.productId).orElseThrow()
        val expiry = bargaining.acceptedPrice(fixture.customer.id, product, id).expiresAt
        assertEquals(1600, bargaining.acceptedPrice(fixture.customer.id, product, id, expiry.minusNanos(1)).unitPriceCfa)
        assertFailsWith<IllegalArgumentException> { bargaining.acceptedPrice(fixture.customer.id, product, id, expiry) }
        assertFailsWith<IllegalArgumentException> { bargaining.acceptedPrice(fixture.customer.id, product, id, expiry.plusNanos(1)) }
        assertLegacyCheckoutClaimsRejected(fixture, id)
        for (reloaded in listOf(readPost("/api/bargaining/threads/$id/offers", fixture.customer.token, acceptBody),
            read("/api/bargaining/threads/$id", fixture.vendor.token))) {
            assertEquals(id, reloaded["id"].asText())
            assertEquals("ACCEPTED", reloaded["status"].asText())
            assertEquals(1600, reloaded["acceptedPriceCfa"].asInt())
            assertEquals(accepted["offers"].map { it["id"].asText() }, reloaded["offers"].map { it["id"].asText() })
            assertTrue(Duration.between(Instant.parse(accepted["expiresAt"].asText()), Instant.parse(reloaded["expiresAt"].asText())).abs() < Duration.ofMillis(1))
        }
        denied(call("PUT", "/api/cart/items", stranger.customer.token,
            """{"productId":"${fixture.productId}","quantity":2,"bargainingThreadId":"$id"}"""))

        val catalogPut = call("PUT", "/api/cart/items", fixture.customer.token, """{"productId":"${fixture.productId}","quantity":1}""")
        assertEquals(200, catalogPut.statusCode(), catalogPut.body())
        val catalogLineId = json.readTree(catalogPut.body())["items"].single()["id"].asText()
        putCart(fixture, id)
        val mixed = read("/api/cart", fixture.customer.token)["items"]
        assertEquals(2, mixed.size())
        assertEquals(2, mixed.map { it["id"].asText() }.toSet().size)
        assertEquals(1, mixed.single { it["id"].asText() == catalogLineId }["quantity"].asInt())
        assertEquals(2, mixed.single { it["bargainingThreadId"].asText() == id }["quantity"].asInt())
        val negotiatedLineId = mixed.single { it["bargainingThreadId"].asText() == id }["id"].asText()
        val changedQuantity = call("PUT", "/api/cart/items/$negotiatedLineId/quantity", fixture.customer.token,
            """{"quantity":3}""")
        assertEquals(200, changedQuantity.statusCode(), changedQuantity.body())
        val changedItems = json.readTree(changedQuantity.body())["items"]
        assertEquals(mixed.map { it["id"].asText() }, changedItems.map { it["id"].asText() })
        assertEquals(1, changedItems.single { it["id"].asText() == catalogLineId }["quantity"].asInt())
        assertEquals(3, changedItems.single { it["bargainingThreadId"].asText() == id }["quantity"].asInt())
        putCart(fixture, id)
        assertEquals(200, call("DELETE", "/api/cart/items/$catalogLineId", fixture.customer.token).statusCode())
        val validQuote = quote(fixture)
        assertEquals(3200, validQuote["productTotalCfa"].asInt())
        assertEquals(3600, validQuote["totalCfa"].asInt())
        val checkoutBody = checkoutBody(fixture, validQuote)
        val submitted = call("POST", "/api/orders/checkouts", fixture.customer.token, checkoutBody)
        assertEquals(202, submitted.statusCode(), submitted.body())
        val checkoutId = json.readTree(submitted.body())["checkoutId"].asText()
        val saved = pending.findById(checkoutId).orElseThrow()
        assertEquals(3600, saved.amountCfa)
        val storedLine = json.readTree(saved.requestPayload)["lines"].single()
        assertEquals(1600, storedLine["negotiatedUnitPriceCfa"].asInt())
        assertEquals(fixture.productId, storedLine["productId"].asText())
        assertEquals(2, storedLine["quantity"].asInt())

        putCart(fixture, id)
        val productEndpoint = "/api/merchant/catalog/products/${fixture.productId}"
        assertEquals(200, call("POST", "$productEndpoint/deactivate?merchantId=${fixture.merchantId}", fixture.vendor.token).statusCode())
        assertFalse(read("/api/cart", fixture.customer.token)["items"].single()["available"].asBoolean())
        assertEquals(200, call("POST", "$productEndpoint/activate?merchantId=${fixture.merchantId}", fixture.vendor.token).statusCode())
        val beforeExpiry = quote(fixture)
        jdbc.update("update bargaining_threads set expires_at = ? where id = ?", java.sql.Timestamp.from(Instant.now().minusSeconds(1)), id)
        val expiredCart = read("/api/cart", fixture.customer.token)
        assertFalse(expiredCart["items"].single()["available"].asBoolean())
        val expiredThread = read("/api/bargaining/threads/$id", fixture.vendor.token)
        assertEquals("EXPIRED", expiredThread.path("status").asText())
        assertEquals(emptySet(), merchantActions(expiredThread))
        assertTrue(expiredThread.path("merchantActions").path("pendingOfferId").isNull)
        assertError(action(id, fixture.customer.token, "ACCEPT", monetaryOffer(counter)), 409, "bargaining_offer_stale")
        assertEquals(400, call("GET", "/api/cart/quote?addressId=${fixture.addressId}", fixture.customer.token).statusCode())
        assertEquals(409, call("POST", "/api/orders/checkouts", fixture.customer.token, checkoutBody(fixture, beforeExpiry)).statusCode())
        assertEquals(1, pending.findByCustomerIdOrderByCreatedAtDesc(fixture.customer.id).size)
        val retry = call("POST", "/api/orders/checkouts", fixture.customer.token, checkoutBody)
        assertEquals(202, retry.statusCode(), retry.body())
        assertEquals(checkoutId, json.readTree(retry.body())["checkoutId"].asText())
        val expiredLineId = expiredCart["items"].single()["id"].asText()
        assertEquals(200, call("DELETE", "/api/cart/items/$expiredLineId", fixture.customer.token).statusCode())
        putCart(fixture, null)
        val reviewedCatalog = quote(fixture)
        assertEquals(4000, reviewedCatalog["productTotalCfa"].asInt())
        assertEquals(4400, reviewedCatalog["totalCfa"].asInt())
        assertEquals(202, call("POST", "/api/orders/checkouts", fixture.customer.token, checkoutBody(fixture, reviewedCatalog)).statusCode())
    }

    @Test
    fun exhaustionCannotBeResetByNewThreadOrReloadAndIsScopedToPartiesAndProduct() {
        val fixture = fixture()
        var state = open(fixture, 1400)
        val id = state["id"].asText()
        for (attempt in 1..3) {
            val counter = action(id, fixture.vendor.token, "COUNTER_OFFER", monetaryOffer(state), 1800 - attempt * 10)
            assertEquals(200, counter.statusCode(), counter.body())
            state = json.readTree(counter.body())
            val rejected = action(id, fixture.customer.token, "REJECT", monetaryOffer(state))
            assertEquals(200, rejected.statusCode(), rejected.body())
            state = json.readTree(rejected.body())
            if (attempt < 3) {
                val next = action(id, fixture.customer.token, "OFFER", null, 1400 + attempt * 10)
                assertEquals(200, next.statusCode(), next.body())
                state = json.readTree(next.body())
            }
        }
        assertEquals("LOCKED_ATTEMPTS_EXHAUSTED", state["status"].asText())
        assertEquals(3, state["customerAttemptsUsed"].asInt())
        assertEquals(3, state["merchantAttemptsUsed"].asInt())
        assertTrue(state["nextActor"].isNull)
        val attempts = state["offers"].size()
        denied(action(id, fixture.customer.token, "OFFER", null, 1500))
        denied(action(id, fixture.vendor.token, "COUNTER_OFFER", monetaryOffer(state), 1700))
        denied(call("POST", "/api/bargaining/threads/$id/offers", fixture.customer.token, """{"amountCfa":1500}"""))
        val reopened = call("POST", "/api/bargaining/threads", fixture.customer.token,
            """{"productId":"${fixture.productId}","amountCfa":1500,"idempotencyKey":"new-key-${UUID.randomUUID()}"}""")
        if (reopened.statusCode() == 200) {
            val retained = json.readTree(reopened.body())
            assertEquals(id, retained["id"].asText())
            assertEquals("LOCKED_ATTEMPTS_EXHAUSTED", retained["status"].asText())
        } else denied(reopened)
        val reloaded = read("/api/bargaining/threads/$id", fixture.customer.token)
        assertEquals(attempts, reloaded["offers"].size())
        assertEquals(1, read("/api/bargaining/threads", fixture.customer.token).size())
        val otherCustomer = account(RoleCode.CUSTOMER)
        assertEquals(200, call("POST", "/api/bargaining/threads", otherCustomer.token,
            """{"productId":"${fixture.productId}","amountCfa":1500,"idempotencyKey":"other-${UUID.randomUUID()}"}""").statusCode())
        val anotherProduct = product(fixture.merchantId)
        assertEquals(200, call("POST", "/api/bargaining/threads", fixture.customer.token,
            """{"productId":"${anotherProduct.id}","amountCfa":1500,"idempotencyKey":"product-${UUID.randomUUID()}"}""").statusCode())
    }

    @Test
    fun disabledOrInactiveProductsRejectNewAndExistingMonetaryActions() {
        val fixture = fixture()
        val thread = open(fixture, 1400)
        val id = thread["id"].asText()
        for (amount in listOf(0, -1, 2000, 2100)) {
            val otherProduct = product(fixture.merchantId)
            denied(call("POST", "/api/bargaining/threads", fixture.customer.token,
                """{"productId":"${otherProduct.id}","amountCfa":$amount}"""))
        }
        val endpoint = "/api/merchant/catalog/products/${fixture.productId}"
        assertEquals(200, call("PATCH", "$endpoint?merchantId=${fixture.merchantId}", fixture.vendor.token, """{"bargainingEnabled":false}""").statusCode())
        denied(action(id, fixture.vendor.token, "COUNTER_OFFER", monetaryOffer(thread), 1600))
        denied(action(id, fixture.vendor.token, "ACCEPT", monetaryOffer(thread)))
        denied(call("POST", "/api/bargaining/threads", fixture.customer.token, """{"productId":"${fixture.productId}","amountCfa":1500}"""))
        assertEquals(1, read("/api/bargaining/threads/$id", fixture.customer.token)["offers"].size())
        assertEquals(200, call("PATCH", "$endpoint?merchantId=${fixture.merchantId}", fixture.vendor.token, """{"bargainingEnabled":true}""").statusCode())
        assertEquals(200, call("POST", "$endpoint/deactivate?merchantId=${fixture.merchantId}", fixture.vendor.token).statusCode())
        denied(action(id, fixture.vendor.token, "COUNTER_OFFER", monetaryOffer(thread), 1600))
    }

    @Test
    fun privateWholeCfaFloorUsesScopedRevisionAndIsOmittedFromBuyerReads() {
        val fixture = fixture()
        val stranger = fixture()
        val inventory = "/api/merchant/catalog/products?merchantId=${fixture.merchantId}"
        val publicProduct = "/api/catalog/products/${fixture.productId}"
        val threads = "/api/bargaining/threads"
        val revision = read(inventory, fixture.vendor.token).single().path("revision").asLong()
        val saved = parse(settings(fixture, revision, "bargainFloorCfa" to 1437))
        val savedRevision = saved.path("revision").asLong()
        assertTrue(savedRevision > revision)
        assertEquals(1437, saved.path("bargainFloorCfa").asInt())
        assertEquals(1437, read(inventory, fixture.vendor.token).single().path("bargainFloorCfa").asInt())

        assertEquals(403, call("GET", inventory, stranger.vendor.token).statusCode())
        assertEquals(403, call("GET", inventory, fixture.customer.token).statusCode())
        val scope = "/api/merchant/catalog/products/${fixture.productId}?merchantId=${fixture.merchantId}"
        assertEquals(403, call("PATCH", scope, stranger.vendor.token, """{"bargainFloorCfa":1}""").statusCode())
        assertEquals(403, call("PATCH", scope, fixture.customer.token, """{"bargainFloorCfa":1}""").statusCode())
        assertError(settings(fixture, revision, "bargainFloorCfa" to 100), 409, "catalog_product_stale")
        assertError(settings(fixture, savedRevision, "bargainFloorCfa" to -1), 400, "invalid_request")
        assertError(settings(fixture, savedRevision, "bargainFloorCfa" to 14.37), 400, "malformed_json")

        val home = parse(call("GET", "/api/catalog/home"))
        val shop = "/api/catalog/merchants/${fixture.merchantId}"
        val publicListings = listOf(
            home.path("products").first { it.path("id").asText() == fixture.productId },
            home.path("merchants").first { it.path("id").asText() == fixture.merchantId }.path("products").single(),
            parse(call("GET", shop)).path("products").single(),
            parse(call("GET", publicProduct)),
            read("/api/catalog/products?merchantId=${fixture.merchantId}&includeArchived=true", fixture.customer.token).single(),
            read("/api/catalog/products?merchantId=${fixture.merchantId}&includeArchived=true", stranger.vendor.token).single(),
        )
        for (listing in publicListings) {
            assertTrue(listing.path("bargainingEnabled").asBoolean())
            assertFalse(listing.hasNonNull("bargainFloorCfa"), listing.toString())
        }

        val belowFloor = assertError(call("POST", threads, fixture.customer.token, proposal(fixture, 1400)), 400, "bargaining_offer_invalid")
        val abovePrice = assertError(call("POST", threads, fixture.customer.token, proposal(fixture, 2000)), 400, "bargaining_offer_invalid")
        assertEquals(belowFloor, abovePrice)
        assertFalse(belowFloor.toString().contains("floor", ignoreCase = true))
        assertFalse(belowFloor.toString().contains("1437"))
        assertTrue(read(threads, fixture.customer.token).isEmpty)
        putCart(fixture, null)
        assertFalse(read("/api/cart", fixture.customer.token).path("items").single().path("product").hasNonNull("bargainFloorCfa"))

        val cleared = parse(settings(fixture, savedRevision, "clearFields" to listOf("bargainFloorCfa")))
        assertTrue(cleared.path("bargainFloorCfa").isNull)
        assertTrue(cleared.path("revision").asLong() > savedRevision)
        assertTrue(cleared.path("bargainingEnabled").asBoolean())
        val first = open(fixture, 1400)
        assertEquals(1, first.path("customerAttemptsUsed").asInt())
        assertFalse(first.has("bargainFloorCfa"))
        assertFalse(read("$threads/${first.path("id").asText()}", fixture.customer.token).has("bargainFloorCfa"))
    }

    @Test
    fun publicBargainingHintAndNewProposalRequireAFeasiblePublishedOffer() {
        val fixture = fixture()
        val inventory = "/api/merchant/catalog/products?merchantId=${fixture.merchantId}"
        val product = "/api/catalog/products/${fixture.productId}"
        val threads = "/api/bargaining/threads"
        val revision = read(inventory, fixture.vendor.token).single().path("revision").asLong()
        val first = open(fixture, 1500)
        val threadId = first.path("id").asText()
        putCart(fixture, null)

        val infeasible = parse(settings(fixture, revision, "bargainFloorCfa" to 2000))
        assertTrue(infeasible.path("bargainingEnabled").asBoolean())
        assertFalse(parse(call("GET", product)).path("bargainingEnabled").asBoolean())
        assertError(call("POST", threads, fixture.customer.token, proposal(fixture, 1500)), 400, "bargaining_unavailable")
        assertError(action(threadId, fixture.vendor.token, "ACCEPT", monetaryOffer(first)), 400, "bargaining_offer_invalid")
        val rejected = parse(action(threadId, fixture.vendor.token, "REJECT", monetaryOffer(first)))
        assertEquals("REJECTED", rejected.path("status").asText())
        assertEquals(2, rejected.path("offers").size())

        val oneFranc = parse(settings(fixture, infeasible.path("revision").asLong(),
            "basePriceCfa" to 1, "clearFields" to listOf("bargainFloorCfa")))
        assertFalse(parse(call("GET", product)).path("bargainingEnabled").asBoolean())
        assertError(call("POST", threads, fixture.customer.token, proposal(fixture, 1)), 400, "bargaining_unavailable")

        val soldOut = parse(settings(fixture, oneFranc.path("revision").asLong(), "basePriceCfa" to 2000, "outOfStock" to true))
        assertFalse(parse(call("GET", product)).path("bargainingEnabled").asBoolean())
        assertError(call("POST", threads, fixture.customer.token, proposal(fixture, 1500)), 400, "product_out_of_stock")

        parse(settings(fixture, soldOut.path("revision").asLong(), "outOfStock" to false))
        val resumed = open(fixture, 1500)
        assertEquals(threadId, resumed.path("id").asText())
        assertEquals(2, resumed.path("customerAttemptsUsed").asInt())
        storefronts.saveAndFlush(MerchantStorefrontRecord(merchantId = fixture.merchantId, active = false))
        assertEquals(404, call("GET", product).statusCode())
        assertError(call("POST", threads, fixture.customer.token, proposal(fixture, 1500)), 400, "bargaining_unavailable")
        assertError(action(threadId, fixture.vendor.token, "ACCEPT", monetaryOffer(resumed)), 400, "bargaining_unavailable")
        val history = read("$threads/$threadId", fixture.customer.token)
        assertFalse(history.path("bargainingEnabled").asBoolean())
        assertEquals("OPEN", history.path("status").asText())
        assertEquals(resumed.path("offers").map { it.path("id") }, history.path("offers").map { it.path("id") })
        assertFalse(read("/api/cart", fixture.customer.token).path("items").single().path("product").path("bargainingEnabled").asBoolean())
    }

    @Test
    fun disablingBargainingFreezesOpenThreadsAndPreservesAnExistingPriceLock() {
        val fixture = fixture()
        val anotherCustomer = account(RoleCode.CUSTOMER)
        val threads = "/api/bargaining/threads"
        val offered = open(fixture, 1500)
        val acceptedId = offered.path("id").asText()
        val accepted = parse(action(acceptedId, fixture.vendor.token, "ACCEPT", monetaryOffer(offered)))
        assertEquals("ACCEPTED", accepted.path("status").asText())
        val secondProposal = proposal(fixture, 1400)
        val second = readPost(threads, anotherCustomer.token, secondProposal)
        val openId = second.path("id").asText()
        val inventory = "/api/merchant/catalog/products?merchantId=${fixture.merchantId}"
        val revision = read(inventory, fixture.vendor.token).single().path("revision").asLong()
        val disabled = parse(settings(fixture, revision, "bargainingEnabled" to false, "bargainFloorCfa" to 1700))

        val paused = readPost(threads, anotherCustomer.token, secondProposal)
        assertEquals(openId, paused.path("id").asText())
        assertEquals("OPEN", paused.path("status").asText())
        assertFalse(paused.path("bargainingEnabled").asBoolean())
        assertEquals(1, paused.path("offers").size())
        assertError(action(openId, fixture.vendor.token, "ACCEPT", monetaryOffer(paused)), 400, "bargaining_unavailable")
        assertError(action(openId, fixture.vendor.token, "COUNTER_OFFER", monetaryOffer(paused), 1800), 400, "bargaining_unavailable")

        val locked = read("$threads/$acceptedId", fixture.customer.token)
        assertFalse(locked.path("bargainingEnabled").asBoolean())
        assertFalse(locked.has("bargainFloorCfa"))
        assertEquals("ACCEPTED", locked.path("status").asText())
        assertEquals(1500, locked.path("acceptedPriceCfa").asInt())
        assertEquals(Instant.parse(accepted.path("expiresAt").asText()).epochSecond, Instant.parse(locked.path("expiresAt").asText()).epochSecond)
        putCart(fixture, acceptedId)
        val reviewed = quote(fixture)
        assertEquals(3000, reviewed.path("productTotalCfa").asInt())
        val submitted = call("POST", "/api/orders/checkouts", fixture.customer.token, checkoutBody(fixture, reviewed))
        assertEquals(202, submitted.statusCode(), submitted.body())
        val checkoutId = json.readTree(submitted.body()).path("checkoutId").asText()
        val line = json.readTree(pending.findById(checkoutId).orElseThrow().requestPayload).path("lines").single()
        assertEquals(1500, line.path("negotiatedUnitPriceCfa").asInt())

        val enabled = parse(settings(fixture, disabled.path("revision").asLong(), "bargainingEnabled" to true))
        assertEquals(1700, enabled.path("bargainFloorCfa").asInt())
        val resumed = read("$threads/$openId", anotherCustomer.token)
        assertTrue(resumed.path("bargainingEnabled").asBoolean())
        assertEquals("MERCHANT", resumed.path("nextActor").asText())
        assertEquals(monetaryOffer(paused), monetaryOffer(resumed))
        assertError(action(openId, fixture.vendor.token, "ACCEPT", monetaryOffer(resumed)), 400, "bargaining_offer_invalid")
        val counter = parse(action(openId, fixture.vendor.token, "COUNTER_OFFER", monetaryOffer(resumed), 1800))
        assertEquals(1, counter.path("customerAttemptsUsed").asInt())
        assertEquals(1, counter.path("merchantAttemptsUsed").asInt())
        assertEquals(2, counter.path("offers").size())

        putCart(fixture, acceptedId)
        parse(settings(fixture, enabled.path("revision").asLong(), "basePriceCfa" to 1499))
        val unavailable = read("/api/cart", fixture.customer.token).path("items").single()
        assertFalse(unavailable.path("available").asBoolean())
        assertFalse(unavailable.hasNonNull("negotiatedUnitPriceCfa"))
        assertEquals(400, call("GET", "/api/cart/quote?addressId=${fixture.addressId}", fixture.customer.token).statusCode())
    }

    @Test
    fun authorizedMerchantReceivesCurrentActionCapabilitiesWithoutChangingTheBuyerView() {
        val fixture = fixture()
        val staff = account(RoleCode.MERCHANT_STAFF, fixture.merchantId)
        val stranger = fixture()
        val buyerThread = open(fixture, 1500)
        val id = buyerThread.path("id").asText()
        val detail = "/api/bargaining/threads/$id"
        val firstOffer = monetaryOffer(buyerThread)

        assertFalse(buyerThread.has("merchantActions"))
        assertFalse(read(detail, fixture.customer.token).has("merchantActions"))
        assertEquals(403, call("GET", detail, stranger.vendor.token).statusCode())
        assertEquals(403, call("GET", "/api/bargaining/threads?merchantId=${fixture.merchantId}", stranger.vendor.token).statusCode())
        assertEquals(403, action(id, stranger.vendor.token, "ACCEPT", firstOffer).statusCode())
        val sellerViews = listOf(
            read(detail, staff.token),
            read(detail, fixture.vendor.token),
            read("/api/bargaining/threads?merchantId=${fixture.merchantId}", fixture.vendor.token).single(),
        )
        for (seller in sellerViews) {
            assertEquals("MERCHANT", seller.path("nextActor").asText())
            assertEquals(firstOffer, seller.path("merchantActions").path("pendingOfferId").asText())
            assertEquals(setOf("ACCEPT", "REJECT", "COUNTER_OFFER", "MESSAGE"), merchantActions(seller))
        }

        val decimal = """{"offerType":"COUNTER_OFFER","amountCfa":1600.5,"expectedOfferId":"$firstOffer"}"""
        assertError(call("POST", "$detail/offers", staff.token, decimal), 400, "malformed_json")
        assertError(action(id, staff.token, "ACCEPT", null), 400, "invalid_request")

        val inventory = "/api/merchant/catalog/products?merchantId=${fixture.merchantId}"
        val revision = read(inventory, fixture.vendor.token).single().path("revision").asLong()
        val raised = parse(settings(fixture, revision, "bargainFloorCfa" to 1600))
        val current = read(detail, staff.token)
        assertEquals(firstOffer, current.path("merchantActions").path("pendingOfferId").asText())
        assertEquals(setOf("REJECT", "COUNTER_OFFER", "MESSAGE"), merchantActions(current))
        assertError(action(id, staff.token, "ACCEPT", firstOffer), 400, "bargaining_offer_invalid")
        assertEquals(1, current.path("offers").size())
        assertFalse(read(detail, fixture.customer.token).has("bargainFloorCfa"))

        val entirelyUnavailable = parse(settings(fixture, raised.path("revision").asLong(), "bargainFloorCfa" to 2000))
        assertEquals(setOf("REJECT", "MESSAGE"), merchantActions(read(detail, staff.token)))
        val disabled = parse(settings(fixture, entirelyUnavailable.path("revision").asLong(), "bargainingEnabled" to false))
        val paused = read(detail, staff.token)
        assertEquals(firstOffer, paused.path("merchantActions").path("pendingOfferId").asText())
        assertEquals(emptySet(), merchantActions(paused))
        assertError(action(id, staff.token, "REJECT", firstOffer), 400, "bargaining_unavailable")

        parse(settings(fixture, disabled.path("revision").asLong(), "bargainingEnabled" to true))
        val rejected = parse(action(id, staff.token, "REJECT", firstOffer))
        assertEquals("REJECTED", rejected.path("status").asText())
        assertEquals(setOf("MESSAGE"), merchantActions(rejected))
        assertTrue(rejected.path("merchantActions").path("pendingOfferId").isNull)
        assertEquals(1, rejected.path("customerAttemptsUsed").asInt())
        assertEquals(0, rejected.path("merchantAttemptsUsed").asInt())
    }

    @Test
    fun simultaneousSellerRepliesApplyOneActionAndExactRetryReturnsTheServerThread() {
        val fixture = fixture()
        val initial = open(fixture, 1400)
        val id = initial.path("id").asText()
        val detail = "/api/bargaining/threads/$id"
        val firstOffer = monetaryOffer(initial)
        val message = """{"offerType":"MESSAGE","message":"Bonjour","idempotencyKey":"note-${UUID.randomUUID()}"}"""
        val withMessage = readPost("$detail/offers", fixture.vendor.token, message)
        assertEquals(firstOffer, withMessage.path("merchantActions").path("pendingOfferId").asText())
        assertEquals(2, withMessage.path("offers").size())
        val replies = listOf(
            offerBody("ACCEPT", firstOffer, null, "concurrent-accept-${UUID.randomUUID()}"),
            offerBody("COUNTER_OFFER", firstOffer, 1600, "concurrent-counter-${UUID.randomUUID()}"),
        )
        val tasks = replies.map { body ->
            CompletableFuture.supplyAsync { body to call("POST", "$detail/offers", fixture.vendor.token, body) }
        }
        val completed = tasks.map { it.join() }
        val (winnerBody, winnerResponse) = completed.single { (_, response) -> response.statusCode() == 200 }
        assertError(completed.single { (_, response) -> response.statusCode() != 200 }.second, 409, "bargaining_offer_stale")
        val winner = parse(winnerResponse)
        val retry = readPost("$detail/offers", fixture.vendor.token, winnerBody)
        assertEquals(winner.path("offers").map { it.path("id") }, retry.path("offers").map { it.path("id") })
        assertEquals(read(detail, fixture.vendor.token), retry)
        assertEquals(3, retry.path("offers").size())
        val reusedKey = json.readTree(winnerBody).path("idempotencyKey").asText()
        assertError(call("POST", "$detail/offers", fixture.vendor.token,
            offerBody("REJECT", firstOffer, null, reusedKey)), 409, "bargaining_conflict")

        if (retry.path("status").asText() == "ACCEPTED") {
            assertEquals(1400, retry.path("acceptedPriceCfa").asInt())
            assertEquals(emptySet(), merchantActions(retry))
            assertTrue(retry.path("merchantActions").path("pendingOfferId").isNull)
            assertEquals(0, retry.path("merchantAttemptsUsed").asInt())
        } else {
            assertEquals("CUSTOMER", retry.path("nextActor").asText())
            assertEquals(1600, retry.path("lastOfferCfa").asInt())
            assertEquals(setOf("MESSAGE"), merchantActions(retry))
            assertEquals(monetaryOffer(retry), retry.path("merchantActions").path("pendingOfferId").asText())
            assertEquals(1, retry.path("merchantAttemptsUsed").asInt())
        }
    }

    @Test
    fun concurrentMerchantRetryKeyCannotApplyDifferentCountersToTwoCustomers() {
        val fixture = fixture()
        val anotherCustomer = account(RoleCode.CUSTOMER)
        val first = open(fixture, 1400)
        val second = readPost("/api/bargaining/threads", anotherCustomer.token,
            """{"productId":"${fixture.productId}","amountCfa":1400,"idempotencyKey":"open-${UUID.randomUUID()}"}""")
        val key = "shared-merchant-retry-${UUID.randomUUID()}"
        val threads = listOf(first, second)
        val responses = threads.map { thread -> CompletableFuture.supplyAsync {
            call("POST", "/api/bargaining/threads/${thread["id"].asText()}/offers", fixture.vendor.token,
                offerBody("COUNTER_OFFER", monetaryOffer(thread), 1600, key))
        } }.map { it.join() }
        assertEquals(1, responses.count { it.statusCode() == 200 }, responses.map { it.statusCode() to it.body() }.toString())
        assertError(responses.single { it.statusCode() != 200 }, 409, "bargaining_conflict")
        val reloaded = threads.map { read("/api/bargaining/threads/${it["id"].asText()}", fixture.vendor.token) }
        assertEquals(1, reloaded.sumOf { it["offers"].count { offer -> offer["offerType"].asText() == "COUNTER_OFFER" } })
        assertEquals(1, reloaded.sumOf { it["merchantAttemptsUsed"].asInt() })
        assertEquals(1, reloaded.count { it["nextActor"].asText() == "MERCHANT" && it["offers"].size() == 1 })
        assertEquals(1, reloaded.count { it["nextActor"].asText() == "CUSTOMER" && it["offers"].size() == 2 })
    }

    private data class Account(val id: String, val token: String)
    private data class Fixture(val customer: Account, val vendor: Account, val merchantId: String, val productId: String, val addressId: String)

    private fun account(role: RoleCode, merchantId: String? = null): Account {
        val user = users.save(User(email = "bargaining-${UUID.randomUUID()}@fixture.invalid", provider = AuthProvider.EMAIL, roles = mutableSetOf(role)))
        val id = requireNotNull(user.id)
        merchantId?.let { memberships.save(MerchantMembership(userId = id, merchantId = it, role = role)) }
        return Account(id, jwt.generateAccessToken(UserSession(id, user.email, AuthProvider.EMAIL, setOf(role), setOfNotNull(merchantId))))
    }

    private fun fixture(): Fixture {
        val merchantId = "merchant-${UUID.randomUUID()}"
        merchants.save(MerchantRecord(id = merchantId, name = "Fixture bargaining merchant"))
        val customer = account(RoleCode.CUSTOMER)
        val vendor = account(RoleCode.MERCHANT_OWNER, merchantId)
        val product = product(merchantId)
        val address = addresses.save(CustomerAddressRecord("address-${UUID.randomUUID()}", customer.id,
            CustomerAddressKind.HOME, "Home", "Fixture recipient", "+22890000000", "Lomé", latitude = 0.0, longitude = 0.01))
        return Fixture(customer, vendor, merchantId, product.id, address.id)
    }

    private fun product(merchantId: String) = products.save(ProductRecord(id = "product-${UUID.randomUUID()}", merchantId = merchantId,
        name = "Fixture sealed item", kind = CatalogProductKind.GenericSealedItem, basePriceCfa = 2000,
        imageUrl = "https://fixture.invalid/approved.jpg", bargainingEnabled = true))

    private fun assertLegacyCheckoutClaimsRejected(fixture: Fixture, acceptedThreadId: String) {
        // The legacy HTTP DTO's sealed photo type has no discriminator. Exercise the real controller
        // with valid typed input so a malformed JSON rejection cannot masquerade as this price guard.
        val line = OrderLineRequest(fixture.productId, fixture.merchantId, "Fixture bargaining merchant",
            "Fixture sealed item", OrderProductCategory.GenericSealedItem, 2, 2000,
            photoEvidence = ProductPhotoEvidence.GenericCatalogImage)
        val negotiatedMessage = "Use the basket quote and checkout endpoints for an accepted negotiated price."
        val claims = listOf(
            line.copy(negotiatedUnitPriceCfa = 1600) to negotiatedMessage,
            line.copy(bargainingLockId = acceptedThreadId) to negotiatedMessage,
            line.copy(negotiatedUnitPriceCfa = 1600, bargainingLockId = acceptedThreadId) to negotiatedMessage,
            line.copy(unitPriceCfa = 1) to "Use the basket quote and checkout endpoints for catalog products.",
        )
        for ((claim, expectedMessage) in claims) {
            val checkoutId = "legacy-negotiated-${UUID.randomUUID()}"
            val request = OrderProcessingRequest(checkoutId, fixture.customer.id, OrderServiceLevel.Regular,
                OrderRoute.FastDelivery, listOf(claim), 1.0, paymentProvider = SequoPaymentProviders.YasTogo,
                paymentReference = checkoutId)
            val error = assertFailsWith<IllegalArgumentException> { legacyOrders.processOrder(fixture.customer.id, request) }
            val response = dev.orestegabo.sequo_api.api.ApiExceptionHandler().illegalArgument(error)
            assertEquals(400, response.statusCode.value())
            assertEquals("invalid_request", response.body?.code)
            assertEquals(expectedMessage, response.body?.message)
            assertNull(pending.findById(checkoutId).orElse(null))
        }
    }

    private fun merchantActions(thread: JsonNode): Set<String> =
        thread.path("merchantActions").path("allowedActions").also { assertTrue(it.isArray) }.map { it.asText() }.toSet()

    private fun settings(fixture: Fixture, revision: Long, vararg fields: Pair<String, Any>): HttpResponse<String> =
        call("PATCH", "/api/merchant/catalog/products/${fixture.productId}?merchantId=${fixture.merchantId}", fixture.vendor.token,
            json.writeValueAsString(mapOf("expectedRevision" to revision) + fields))

    private fun proposal(fixture: Fixture, amount: Int): String =
        """{"productId":"${fixture.productId}","amountCfa":$amount,"idempotencyKey":"open-${UUID.randomUUID()}"}"""

    private fun assertError(response: HttpResponse<String>, status: Int, code: String): JsonNode {
        assertEquals(status, response.statusCode(), response.body())
        return json.readTree(response.body()).also { assertEquals(code, it.path("code").asText(), response.body()) }
    }

    private fun open(fixture: Fixture, amount: Int) = readPost("/api/bargaining/threads", fixture.customer.token,
        """{"productId":"${fixture.productId}","amountCfa":$amount,"idempotencyKey":"open-${UUID.randomUUID()}"}""")
    private fun monetaryOffer(thread: JsonNode): String = thread["offers"].last { it["offerType"].asText() in setOf("OFFER", "COUNTER_OFFER") }["id"].asText()
    private fun offerBody(type: String, expected: String?, amount: Int?, key: String) = json.writeValueAsString(mapOf(
        "offerType" to type, "expectedOfferId" to expected, "amountCfa" to amount, "idempotencyKey" to key))
    private fun action(id: String, token: String, type: String, expected: String?, amount: Int? = null) =
        call("POST", "/api/bargaining/threads/$id/offers", token, offerBody(type, expected, amount, "action-${UUID.randomUUID()}"))
    private fun putCart(fixture: Fixture, threadId: String?) {
        val response = call("PUT", "/api/cart/items", fixture.customer.token, json.writeValueAsString(mapOf(
            "productId" to fixture.productId, "quantity" to 2, "bargainingThreadId" to threadId)))
        assertEquals(200, response.statusCode(), response.body())
    }
    private fun quote(fixture: Fixture) = read("/api/cart/quote?addressId=${fixture.addressId}", fixture.customer.token)
    private fun checkoutBody(fixture: Fixture, quote: JsonNode) =
        """{"addressId":"${fixture.addressId}","quoteRevision":"${quote["revision"].asText()}","paymentProvider":"yas_togo","negotiatedUnitPriceCfa":1,"totalCfa":1}"""
    private fun denied(response: HttpResponse<String>) = assertTrue(response.statusCode() in 400..499, response.body())
    private fun read(path: String, token: String): JsonNode = parse(call("GET", path, token))
    private fun readPost(path: String, token: String, body: String): JsonNode = parse(call("POST", path, token, body))
    private fun parse(response: HttpResponse<String>): JsonNode {
        assertEquals(200, response.statusCode(), response.body())
        return json.readTree(response.body())
    }
    private fun call(method: String, path: String, token: String? = null, body: String? = null): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create("http://localhost:$port$path"))
        token?.let { request.header("Authorization", "Bearer $it") }
        body?.let { request.header("Content-Type", "application/json") }
        request.method(method, body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody())
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }
}
