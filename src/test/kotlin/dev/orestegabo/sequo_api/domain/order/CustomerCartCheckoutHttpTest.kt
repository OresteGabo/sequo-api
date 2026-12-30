package dev.orestegabo.sequo_api.domain.order

import dev.orestegabo.sequo_api.support.persistentJson
import dev.orestegabo.sequo_api.support.assertPersistentJsonEquals
import dev.orestegabo.sequo_api.support.ensureActiveFixtureActor
import dev.orestegabo.sequo.reference.HumanReference
import dev.orestegabo.sequo.reference.PublicReferenceKind
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import dev.orestegabo.sequo_api.domain.auth.*
import dev.orestegabo.sequo_api.domain.catalog.CatalogProductKind
import dev.orestegabo.sequo_api.domain.catalog.CatalogProductStatus
import dev.orestegabo.sequo_api.domain.catalog.ProductRecord
import dev.orestegabo.sequo_api.domain.catalog.catalogProductImagePath
import dev.orestegabo.sequo_api.domain.commerce.CommerceMerchantRepository
import dev.orestegabo.sequo_api.domain.commerce.CommerceProductRepository
import dev.orestegabo.sequo_api.domain.commerce.CustomerCartItemRecord
import dev.orestegabo.sequo_api.domain.commerce.CustomerCartItemRepository
import dev.orestegabo.sequo_api.domain.commerce.MerchantStorefrontRecord
import dev.orestegabo.sequo_api.domain.commerce.MerchantStorefrontRepository
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import dev.orestegabo.sequo_api.domain.platform.CustomerAddressKind
import dev.orestegabo.sequo_api.domain.platform.CustomerAddressRecord
import dev.orestegabo.sequo_api.domain.platform.CustomerAddressRepository
import dev.orestegabo.sequo_api.domain.platform.PaymentProviderConfigurationRepository
import dev.orestegabo.sequo_api.domain.platform.PaymentProviderConfigurationRecord
import dev.orestegabo.sequo_api.domain.platform.PaymentProviderReadiness
import dev.orestegabo.sequo_api.domain.payment.*
import dev.orestegabo.sequo_api.domain.party.CourierRecord
import dev.orestegabo.sequo_api.domain.settlement.SettlementCourierRecordRepository
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionRepository
import dev.orestegabo.sequo_api.domain.delivery.DeliveryPinRepository
import dev.orestegabo.sequo_api.domain.delivery.MerchantSubOrderRepository
import dev.orestegabo.sequo_api.domain.delivery.MerchantSubOrderStatus
import dev.orestegabo.sequo_api.domain.deliveryrequest.CustomerDeliveryRequestService
import dev.orestegabo.sequo_api.domain.hub.HubLockerStatus
import dev.orestegabo.sequo_api.domain.hub.HubOpeningHourExceptionRecord
import dev.orestegabo.sequo_api.domain.hub.HubOpeningHourExceptionRepository
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.imageio.ImageIO
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@org.springframework.context.annotation.Import(dev.orestegabo.sequo_api.domain.payment.PaymentWebhookFixtureConfiguration::class)
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.datasource.url=jdbc:h2:mem:cart_checkout_http;DB_CLOSE_DELAY=-1",
        "sequo.cart.straight-line-dispatch-origin=0,0",
        "sequo.testing.orders.enabled=true",
        "sequo.delivery.zone-id=TEST_ZONE",
        "sequo.delivery.max-distance-km=10",
        "sequo.delivery.modes.express.enabled=true",
        "sequo.delivery.modes.express.eta-min-minutes=30",
        "sequo.delivery.modes.express.eta-max-minutes=60",
        "sequo.wallets.yas-togo.webhook-secret=isolated-fixture-webhook-secret",
        "sequo.wallets.yas-togo.api-base-url=https://wallet-fixture.sequo.tg",
        "sequo.wallets.yas-togo.api-key=isolated-fixture-key",
        "sequo.wallets.yas-togo.merchant-account-id=isolated-fixture-account",
    ],
)
class CustomerCartCheckoutHttpTest @Autowired constructor(
    private val users: UserRepository,
    private val jwt: JwtService,
    private val products: CommerceProductRepository,
    private val cartItems: CustomerCartItemRepository,
    private val merchants: CommerceMerchantRepository,
    private val storefronts: MerchantStorefrontRepository,
    private val addresses: CustomerAddressRepository,
    private val pending: PendingPaymentCheckoutRepository,
    private val reconciliation: PendingPaymentCheckoutService,
    private val orders: CustomerOrderRecordRepository,
    private val providerConfigurations: PaymentProviderConfigurationRepository,
    private val couriers: SettlementCourierRecordRepository,
    private val deliveryMissions: DeliveryMissionRepository,
    private val deliveryPins: DeliveryPinRepository,
    private val merchantSubOrders: MerchantSubOrderRepository,
    private val memberships: MerchantMembershipRepository,
    private val relayPoints: dev.orestegabo.sequo_api.domain.relay.RelayPointRepository,
    private val relayLockers: dev.orestegabo.sequo_api.domain.hub.RelayLockerRepository,
    private val relayClosures: HubOpeningHourExceptionRepository,
    private val jdbc: org.springframework.jdbc.core.JdbcTemplate,
    private val relayCredentials: dev.orestegabo.sequo_api.domain.relay.RelayPickupCodeRecordRepository,
    private val rateLimiter: dev.orestegabo.sequo_api.domain.auth.InMemoryRateLimiter,
    private val modeEnvironment: org.springframework.core.env.ConfigurableEnvironment,
    private val subscriptions: dev.orestegabo.sequo_api.domain.platform.CustomerSubscriptionRepository,
    private val subscriptionPlans: dev.orestegabo.sequo_api.domain.platform.SubscriptionPlanRepository,
    private val notificationWorker: dev.orestegabo.sequo_api.domain.notification.NotificationOutboxWorker,
    private val friendDeliveryRequests: CustomerDeliveryRequestService,
) {
    companion object {
        @JvmStatic @org.springframework.test.context.DynamicPropertySource
        fun isolatedPostgres(registry: org.springframework.test.context.DynamicPropertyRegistry) {
            val url = System.getenv("SEQUO_RELAY_JOURNEY_TEST_URL") ?: return
            require(url.matches(Regex("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/sequo_task14_[a-z0-9_]+"))) { "Use a disposable local Task 14 fixture database." }
            registry.add("spring.datasource.url") { url }
            registry.add("spring.datasource.username") { "sequo_fixture" }
            registry.add("spring.datasource.password") { "" }
            registry.add("spring.datasource.driver-class-name") { "org.postgresql.Driver" }
            registry.add("spring.jpa.database-platform") { "org.hibernate.dialect.PostgreSQLDialect" }
            registry.add("spring.jpa.hibernate.ddl-auto") { "validate" }
            registry.add("spring.flyway.enabled") { "true" }
        }
    }
    @org.junit.jupiter.api.BeforeEach
    fun resetRequestBudget() { rateLimiter.resetForTests() }

    @LocalServerPort private var port = 0
    private val client = HttpClient.newHttpClient()
    private val json = ObjectMapper()

    @Test
    fun cooperativeCreationAllocatesCodeAndAtomicallySavesAndReplaysMerchantSelection() {
        val suffix = UUID.randomUUID().toString()
        fun account(role: RoleCode): String {
            val user = users.save(User(email = "${role.name.lowercase()}-$suffix@sequo.test", provider = AuthProvider.EMAIL,
                status = UserStatus.ACTIVE, roles = mutableSetOf(role)))
            return jwt.generateAccessToken(UserSession(requireNotNull(user.id), user.email, user.provider, setOf(role), emptySet()))
        }
        val operator = account(RoleCode.ADMIN)
        val customer = account(RoleCode.CUSTOMER)
        val merchantIds = (1..4).map { number ->
            merchants.save(MerchantRecord(id = "cooperative-$suffix-$number", name = "Fixture merchant $number")).id
        }
        val (owner, initial, later, missingFromBatch) = merchantIds
        val path = "/api/admin/cooperatives"
        val create = """{"name":"Étoile $suffix","city":"Lomé","ownerMerchantId":"$owner","memberMerchantIds":["$initial"],"idempotencyKey":"cooperative-$suffix"}"""
        assertEquals(403, call("POST", path, customer, create).statusCode())
        val responses = (1..2).map {
            CompletableFuture.supplyAsync { call("POST", path, operator, create) }
        }.map { it.get(15, TimeUnit.SECONDS) }
        responses.forEach { assertEquals(200, it.statusCode(), it.body()) }
        val record = json.readTree(responses.first().body())
        val id = record["id"].asText()
        val code = record["code"].asText()
        assertTrue(code.matches(Regex("E-[0-9]{6}")))
        assertEquals(id, json.readTree(responses.last().body())["id"].asText())
        assertEquals(code, json.readTree(responses.last().body())["code"].asText())
        assertEquals("Fixture merchant 1", record["members"].single { it["role"].asText() == "OWNER" }["merchantName"].asText())
        assertEquals(initial, record["members"].single { it["role"].asText() == "MEMBER" }["merchantId"].asText())
        assertEquals("PENDING_REVIEW", record["status"].asText())
        assertEquals(409, call("POST", path, operator, create.replace(initial, later)).statusCode())
        assertEquals(400, call("POST", path, operator, create.replace(initial, owner)).statusCode())
        assertEquals(409, call("POST", path, operator, """{"code":"$code","name":"Other merchant group","city":"Lomé","ownerMerchantId":"$owner"}""").statusCode())

        fun approve() = call("POST", "$path/$id/review", operator, """{"status":"APPROVED","reason":"Checked fixture merchants"}""")
        val memberPath = "$path/$id/members"
        assertEquals(200, approve().statusCode())
        val public = read("GET", "/api/cooperatives", customer).single { it["id"].asText() == id }
        assertTrue(public["members"].none { it.hasNonNull("merchantName") })
        assertEquals(403, call("POST", memberPath, customer, """{"merchantIds":["$later"]}""").statusCode())
        assertEquals(400, call("POST", memberPath, operator, """{"merchantIds":["$later","absent-$suffix"]}""").statusCode())
        assertEquals(400, call("POST", memberPath, operator, """{"merchantIds":["$missingFromBatch","$owner"]}""").statusCode())
        val unchanged = read("GET", path, operator).single { it["id"].asText() == id }
        assertEquals("APPROVED", unchanged["status"].asText())
        assertEquals(setOf(owner, initial), unchanged["members"].map { it["merchantId"].asText() }.toSet())

        val batch = """{"merchantIds":["$initial","$later","$missingFromBatch"]}"""
        val added = call("POST", memberPath, operator, batch)
        assertEquals(200, added.statusCode(), added.body())
        assertEquals("PENDING_REVIEW", json.readTree(added.body())["status"].asText())
        assertEquals(200, approve().statusCode())
        val retried = call("POST", memberPath, operator, batch)
        assertEquals(200, retried.statusCode(), retried.body())
        assertEquals("APPROVED", json.readTree(retried.body())["status"].asText())
        assertEquals(400, call("POST", memberPath, operator, """{"merchantId":"$initial"}""").statusCode())
        val creationRetry = call("POST", path, operator, create)
        assertEquals(200, creationRetry.statusCode(), creationRetry.body())
        assertEquals(id, json.readTree(creationRetry.body())["id"].asText())
        assertEquals(1, read("GET", path, operator).count { it["code"].asText() == code })
    }

    @Test
    fun submitConcurrentRetryAndReconciliationPreserveOwnershipDestinationAndPaymentGate() {
        val fixture = fixture()
        val quote = quote(fixture)
        val payload = submitBody(fixture, quote)
        val responses = (1..2).map {
            CompletableFuture.supplyAsync { call("POST", "/api/orders/checkouts", fixture.token, payload) }
        }.map { it.join() }
        responses.forEach { assertEquals(202, it.statusCode(), it.body()) }
        val checkout = json.readTree(responses.first().body())
        val id = checkout["checkoutId"].asText()
        assertEquals(id, json.readTree(responses.last().body())["checkoutId"].asText())
        assertEquals(1, pending.findByCustomerIdOrderByCreatedAtDesc(fixture.userId).size)
        assertNull(orders.findByCheckoutId(id))
        assertEquals(0, read("GET", "/api/cart", fixture.token)["totalItems"].asInt())
        val saved = pending.findById(id).orElseThrow()
        val request = json.readPendingRequest(saved.requestPayload)
        assertEquals(fixture.addressId, request.homeDestination?.addressId)
        assertEquals("Original recipient", request.homeDestination?.recipientName)
        assertEquals(fixture.productId, request.lines.single().productId)
        assertEquals(fixture.productId, checkout["lines"].single()["productId"].asText())
        val reloaded = read("GET", "/api/orders/checkouts/$id", fixture.token)
        assertEquals("AWAITING_WEBHOOK", reloaded["status"].asText())
        assertEquals(fixture.productId, reloaded["lines"].single()["productId"].asText())
        assertEquals(2, request.lines.single().quantity)
        assertEquals(2000, request.lines.single().unitPriceCfa)

        val other = fixture()
        assertEquals(404, call("GET", "/api/orders/checkouts/$id", other.token).statusCode())
        assertEquals(403, call("GET", "/api/orders/checkouts/$id").statusCode())
        assertTrue(read("GET", "/api/orders/checkouts", other.token).none { it["checkoutId"].asText() == id })
        addresses.findById(fixture.addressId).orElseThrow().also {
            it.recipientName = "Changed recipient"
            addresses.save(it)
        }
        assertEquals(202, call("POST", "/api/orders/checkouts", fixture.token, payload).statusCode())
        assertEquals("Original recipient", json.readPendingRequest(pending.findById(id).orElseThrow().requestPayload).homeDestination?.recipientName)

        val now = Instant.now()
        val event = PaymentWebhookAcceptedEvent(
            SequoPaymentProviders.YasTogo, "fixture-event-$id", id, id, "fixture-provider-reference",
            saved.amountCfa, PaymentWebhookProviderStatus.VALIDATED, now, now,
        )
        assertEquals(202, webhook("""{"eventId":"${event.eventId}","checkoutId":"$id","paymentReference":"$id","providerReference":"${event.providerReference}","amountCfa":${saved.amountCfa},"status":"VALIDATED","occurredAt":"$now"}""").statusCode())
        assertTrue(reconciliation.reconcile(event) is PaymentReconciliationResult.Fulfilled)
        assertTrue(reconciliation.reconcile(event) is PaymentReconciliationResult.Fulfilled)
        assertEquals(1, orders.findByCustomerIdOrderByCreatedAtDesc(fixture.userId).size)
        val paid = assertNotNull(orders.findByCheckoutId(id))
        assertEquals(200, call("GET", "/api/orders/${paid.id}", fixture.token).statusCode())
        assertEquals(404, call("GET", "/api/orders/${paid.id}", other.token).statusCode())
        assertEquals("COMPLETED", read("GET", "/api/orders/checkouts/$id", fixture.token)["status"].asText())
        assertEquals(200, call("POST", "/api/orders/checkouts", fixture.token, payload).statusCode())
    }

    @Test
    fun friendDeliveryIsPrivateAndCanOnlyBeUsedByItsBuyerForOneCheckout() {
        val buyer = fixture()
        val recipient = fixture()
        val other = fixture()
        val base = "/api/delivery-requests"
        val recipientId = read("GET", "$base/me", recipient.token)["sequoId"].asText()
        val request = call("POST", base, buyer.token, """{"sequoId":"${recipientId.lowercase()}"}""")
        assertEquals(200, request.statusCode(), request.body())
        val created = json.readTree(request.body())
        val id = created["id"].asText()
        assertEquals("PENDING", created["status"].asText())
        assertTrue(java.time.Instant.parse(created["expiresAt"].asText()).isAfter(Instant.now()))
        assertFalse(created.has("linkToken"))
        assertEquals(id, read("GET", "$base/me", recipient.token)["incoming"].single()["id"].asText())
        assertTrue(read("GET", "$base/me", other.token)["incoming"].isEmpty)
        val quotePath = "/api/cart/quote?deliveryRequestId=$id"
        assertEquals(409, call("GET", quotePath, buyer.token).statusCode())
        assertEquals(404, call("GET", quotePath, other.token).statusCode())
        assertEquals(404, call("POST", "$base/$id/reply", buyer.token, """{"decision":"DECLINE"}""").statusCode())

        val reply = """{"decision":"ACCEPT","recipientName":"Fixture Friend","phoneNumber":"91000000",
            "city":"Lomé","area":"Tokoin","landmark":"Fixture blue gate","directions":"Past the test wall",
            "latitude":6.178,"longitude":1.237}"""
        assertEquals(400, call("POST", "$base/$id/reply", recipient.token,
            reply.replace("6.178", "48.8566").replace("1.237", "2.3522")).statusCode())
        val accepted = call("POST", "$base/$id/reply", recipient.token, reply)
        assertEquals(200, accepted.statusCode(), accepted.body())
        assertEquals("READY", json.readTree(accepted.body())["status"].asText())
        assertEquals(409, call("POST", "$base/$id/reply", recipient.token, reply).statusCode())

        val settings = modeFixtureSettings().also { it["sequo.delivery.max-distance-km"] = 1000.0 }
        modeEnvironment.propertySources.addFirst(org.springframework.core.env.MapPropertySource("friend-delivery-fixture", settings))
        try {
            val quote = read("GET", "$quotePath&deliveryMode=CLASSIC", buyer.token)
            val express = read("GET", "$quotePath&deliveryMode=EXPRESS", buyer.token)
            assertEquals(id, quote["deliveryRequestId"].asText())
            assertEquals("CLASSIC", quote["deliveryOption"]["id"].asText())
            assertFalse(quote.has("distanceMeters"))
            assertFalse(quote.has("billableKm"))
            assertTrue(quote.path("addressId").isNull || quote.path("addressId").isMissingNode)
            // Yas's preparation-only fixture creates a pending checkout, without calling a wallet or confirming payment.
            val bodies = listOf(quote, express).map { option ->
                """{"deliveryRequestId":"$id","deliveryMode":"${option["deliveryOption"]["id"].asText()}","quoteRevision":"${option["revision"].asText()}","paymentProvider":"yas_togo"}"""
            }
            val submitted = bodies.map { body ->
                CompletableFuture.supplyAsync { body to call("POST", "/api/orders/checkouts", buyer.token, body) }
            }.map { it.get(20, TimeUnit.SECONDS) }
            assertEquals(listOf(202, 409), submitted.map { it.second.statusCode() }.sorted(), submitted.map { it.second.body() }.toString())
            val (acceptedBody, acceptedCheckout) = submitted.single { it.second.statusCode() == 202 }
            val checkoutId = json.readTree(acceptedCheckout.body())["checkoutId"].asText()
            val retry = call("POST", "/api/orders/checkouts", buyer.token, acceptedBody)
            assertEquals(202, retry.statusCode(), retry.body())
            assertEquals(checkoutId, json.readTree(retry.body())["checkoutId"].asText())
            assertEquals(1, pending.findByCustomerIdOrderByCreatedAtDesc(buyer.userId).size)
            assertNull(orders.findByCheckoutId(checkoutId))
            val destination = json.readPendingRequest(pending.findById(checkoutId).orElseThrow().requestPayload).homeDestination
            assertEquals("+22891000000", destination?.phoneNumber)
            assertEquals("Fixture blue gate · Past the test wall", destination?.streetHint)
            assertEquals(6.178, destination?.latitude)
            assertEquals("USED", read("GET", "$base/me", buyer.token)["outgoing"].single()["status"].asText())
            assertEquals(409, call("GET", quotePath, buyer.token).statusCode())
            assertEquals(0, jdbc.queryForObject("select count(*) from customer_delivery_requests where id=? and phone_number is not null",
                Int::class.java, id))
            assertEquals(1, read("GET", "/api/customer/addresses", buyer.token).size())
            val summary = read("GET", "/api/orders/checkouts/$checkoutId", buyer.token).toString()
            assertFalse(summary.contains("91000000") || summary.contains("Fixture blue gate"))

            val exported = client.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/account/data-export"))
                .header("Authorization", "Bearer ${buyer.token}").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofByteArray())
            assertEquals(200, exported.statusCode())
            java.util.zip.ZipInputStream(java.io.ByteArrayInputStream(exported.body())).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val contents = zip.readBytes().toString(Charsets.UTF_8)
                    assertFalse(contents.contains("91000000") || contents.contains("Fixture blue gate") || contents.contains("6.178"), entry.name)
                }
            }
        } finally {
            modeEnvironment.propertySources.remove("friend-delivery-fixture")
        }
    }

    @Test
    fun deliveryRequestLinkUsesPrivateReplyAndEnforcesExpiry() {
        val buyer = fixture()
        val base = "/api/delivery-requests"
        val landing = call("GET", "/delivery-request.html")
        assertEquals(200, landing.statusCode())
        val csp = landing.headers().firstValue("Content-Security-Policy").orElseThrow()
        for (directive in listOf("script-src 'self'", "style-src 'self'", "connect-src 'self'", "frame-ancestors 'none'")) {
            assertTrue(directive in csp, directive)
        }
        assertEquals("no-referrer", landing.headers().firstValue("Referrer-Policy").orElseThrow())
        assertTrue("geolocation=(self)" in landing.headers().firstValue("Permissions-Policy").orElseThrow())
        assertEquals(200, call("GET", "/delivery-request.js").statusCode())
        assertEquals(200, call("GET", "/delivery-request.css").statusCode())
        val created = call("POST", base, buyer.token, "{}")
        assertEquals(200, created.statusCode(), created.body())
        val request = json.readTree(created.body())
        val token = request["linkToken"].asText()
        val id = request["id"].asText()
        assertTrue(token.matches(Regex("[A-Za-z0-9_-]{43}")))
        assertFalse(read("GET", "$base/me", buyer.token)["outgoing"].single().has("linkToken"))
        val body = """{"token":"$token"}"""
        val viewed = call("POST", "$base/link/view", body = body)
        assertEquals(200, viewed.statusCode(), viewed.body())
        assertEquals("PENDING", json.readTree(viewed.body())["status"].asText())
        assertFalse(viewed.body().contains(token))
        assertEquals(404, call("POST", "$base/link/view", body = """{"token":"${"A".repeat(43)}"}""").statusCode())
        assertEquals(200, call("POST", "$base/link/reply", body = body.dropLast(1) + ",\"decision\":\"DECLINE\"}").statusCode())
        assertEquals("DECLINED", read("GET", "$base/me", buyer.token)["outgoing"].single()["status"].asText())
        assertEquals(409, call("POST", "$base/link/reply", body = body.dropLast(1) + ",\"decision\":\"DECLINE\"}").statusCode())
        assertEquals(1, jdbc.queryForObject("select count(*) from customer_delivery_requests where id=? and link_token_hash<>?",
            Int::class.java, id, token))

        val second = call("POST", base, buyer.token, "{}")
        assertEquals(200, second.statusCode(), second.body())
        val expiring = json.readTree(second.body())
        val expiredToken = expiring["linkToken"].asText()
        val response = call("POST", "$base/link/reply", body = """{"token":"$expiredToken","decision":"ACCEPT",
            "recipientName":"Temporary Friend","phoneNumber":"91000000","city":"Lomé","area":"Tokoin","landmark":"Test gate",
            "latitude":6.178,"longitude":1.237}""")
        assertEquals(200, response.statusCode(), response.body())
        assertEquals("READY", json.readTree(response.body())["status"].asText())
        jdbc.update("update customer_delivery_requests set expires_at=? where id=?",
            java.sql.Timestamp.from(Instant.now().minusSeconds(10)), expiring["id"].asText())
        val expired = call("POST", "$base/link/view", body = """{"token":"$expiredToken"}""")
        assertEquals("EXPIRED", json.readTree(expired.body())["status"].asText())
        assertFalse(expired.body().contains("91000000") || expired.body().contains("6.178"))
        assertEquals(409, call("GET", "/api/cart/quote?deliveryRequestId=${expiring["id"].asText()}", buyer.token).statusCode())
        assertEquals(409, call("POST", "$base/link/reply", body = """{"token":"$expiredToken","decision":"DECLINE"}""").statusCode())
        friendDeliveryRequests.cleanExpired()
        assertEquals(1, jdbc.queryForObject("select count(*) from customer_delivery_requests where id=? and status='EXPIRED' and phone_number is null and latitude is null",
            Int::class.java, expiring["id"].asText()))
    }

    @Test
    fun changedQuoteRequiresReviewAndRejectedOrderNeverEntersFulfillment() {
        val fixture = fixture()
        val quote = quote(fixture)
        products.findById(fixture.productId).orElseThrow().also {
            it.basePriceCfa = 2200
            products.save(it)
        }
        val changed = call("POST", "/api/orders/checkouts", fixture.token, submitBody(fixture, quote))
        assertEquals(409, changed.statusCode(), changed.body())
        assertEquals("quote_changed", json.readTree(changed.body())["code"].asText())
        assertTrue(pending.findByCustomerIdOrderByCreatedAtDesc(fixture.userId).isEmpty())
        assertEquals(2, read("GET", "/api/cart", fixture.token)["totalItems"].asInt())

        products.findById(fixture.productId).orElseThrow().also {
            it.imageUrl = null
            products.save(it)
        }
        val rejected = call("POST", "/api/orders/checkouts", fixture.token, submitBody(fixture, quote(fixture)))
        assertEquals(422, rejected.statusCode(), rejected.body())
        val id = json.readTree(rejected.body())["checkoutId"].asText()
        assertEquals("FAILED", read("GET", "/api/orders/checkouts/$id", fixture.token)["status"].asText())
        assertNull(orders.findByCheckoutId(id))

        products.findById(fixture.productId).orElseThrow().also {
            it.imageUrl = "https://fixture.invalid/corrected.jpg"
            products.save(it)
        }
        val corrected = call("POST", "/api/orders/checkouts", fixture.token, submitBody(fixture, quote(fixture)))
        assertEquals(202, corrected.statusCode(), corrected.body())
        assertEquals(false, id == json.readTree(corrected.body())["checkoutId"].asText())
    }

    @Test
    fun signedPaymentFixturesExercisePendingRejectionMismatchAndDuplicateSuccess() {
        val fixture = fixture()
        val submitted = call("POST", "/api/orders/checkouts", fixture.token, submitBody(fixture, quote(fixture)))
        assertEquals(202, submitted.statusCode(), submitted.body())
        val checkout = json.readTree(submitted.body())
        val id = checkout["checkoutId"].asText()
        val total = checkout["totalCfa"].asInt()
        fun state() = read("GET", "/api/orders/checkouts/$id", fixture.token)["status"].asText()
        fun event(eventId: String, status: String, amount: Int = total, reference: String = id, currency: String = "XOF"): String =
            """{"eventId":"$eventId","checkoutId":"$id","paymentReference":"$reference","amountCfa":$amount,"currency":"$currency","status":"$status","occurredAt":"2026-11-07T00:00:00Z"}"""

        for (payload in listOf(
            event("pending-$id", "PENDING"),
            event("wrong-amount-$id", "VALIDATED", amount = total + 1),
            event("wrong-reference-$id", "VALIDATED", reference = "wrong-reference"),
        )) {
            val response = webhook(payload)
            assertEquals(202, response.statusCode(), response.body())
            assertEquals("AWAITING_WEBHOOK", state())
            assertNull(orders.findByCheckoutId(id))
        }
        val currency = webhook(event("wrong-currency-$id", "VALIDATED", currency = "USD"))
        assertEquals(400, currency.statusCode(), currency.body())
        assertEquals("AWAITING_WEBHOOK", state())
        val forged = webhook(event("forged-$id", "VALIDATED"), signatureOverride = "00".repeat(32))
        assertEquals(400, forged.statusCode())
        assertNull(orders.findByCheckoutId(id))

        val success = event("success-$id", "VALIDATED")
        assertEquals(202, webhook(success).statusCode())
        assertEquals("COMPLETED", state())
        val duplicate = webhook(success)
        assertEquals(202, duplicate.statusCode(), duplicate.body())
        assertEquals(true, json.readTree(duplicate.body())["duplicate"].asBoolean())
        assertEquals(1, orders.findByCustomerIdOrderByCreatedAtDesc(fixture.userId).size)
        val details = read("GET", "/api/orders/${orders.findByCheckoutId(id)!!.id}", fixture.token)
        assertEquals(1, details["merchantSubOrders"].size())
        assertEquals(2, details["lines"].single()["quantity"].asInt())

        for (terminal in listOf("FAILED", "CANCELLED")) {
            val rejectedFixture = fixture()
            val merchantId = requireNotNull(products.findById(rejectedFixture.productId).orElseThrow().merchantId)
            val merchant = users.saveAndFlush(User(email = "wallet-${UUID.randomUUID()}@fixture.invalid",
                roles = mutableSetOf(RoleCode.MERCHANT_OWNER)))
            val merchantUserId = requireNotNull(merchant.id)
            memberships.saveAndFlush(MerchantMembership(userId = merchantUserId, merchantId = merchantId, role = RoleCode.MERCHANT_OWNER))
            val vendor = jwt.generateAccessToken(UserSession(merchantUserId, merchant.email, AuthProvider.EMAIL,
                setOf(RoleCode.MERCHANT_OWNER), setOf(merchantId)))
            val queue = "/api/merchant/sub-orders?merchantId=$merchantId"
            val rejected = call("POST", "/api/orders/checkouts", rejectedFixture.token, submitBody(rejectedFixture, quote(rejectedFixture)))
            assertEquals(202, rejected.statusCode())
            val failed = json.readTree(rejected.body())
            val failedId = failed["checkoutId"].asText()
            fun callback(status: String) = webhook("""{"eventId":"$status-$failedId","checkoutId":"$failedId","paymentReference":"$failedId","amountCfa":${failed["totalCfa"].asInt()},"currency":"XOF","status":"$status","occurredAt":"2026-11-07T00:00:00Z"}""")
            assertEquals(202, callback(terminal).statusCode())
            val rejectedPath = "/api/orders/checkouts/$failedId"
            assertEquals(terminal, read("GET", rejectedPath, rejectedFixture.token).path("status").asText())
            assertTrue(read("GET", queue, vendor).isEmpty)
            assertEquals(202, callback("VALIDATED").statusCode())
            assertEquals(terminal, read("GET", rejectedPath, rejectedFixture.token).path("status").asText())
            assertNull(orders.findByCheckoutId(failedId))
            assertTrue(read("GET", queue, vendor).isEmpty)
            assertTrue(read("GET", "$queue&history=true", vendor).isEmpty)
        }
    }

    @Test
    fun measuredAmountSurvivesPaymentCheckoutAndOrderSnapshots() {
        val fixture = fixture()
        val product = products.findById(fixture.productId).orElseThrow()
        val merchantId = requireNotNull(product.merchantId)
        val merchant = fixtureToken("measure-seller-${fixture.userId}", RoleCode.MERCHANT_OWNER, merchantId)
        val response = call("PUT", "/api/merchant/catalog/products/${product.id}/customizations?merchantId=$merchantId", merchant,
            """{"groups":[{"name":"Weight","type":"MEASURE","unit":"KG","minChoices":1,"maxChoices":1,"options":[{"name":"0.5 kg","measureAmount":"0.5"}]}]}""")
        assertEquals(200, response.statusCode(), response.body())
        val group = json.readTree(response.body()).single()
        val selection = """[{"groupId":"${group["id"].asText()}","optionIds":["${group["options"].single()["id"].asText()}"]}]"""
        val cart = call("PUT", "/api/cart/items", fixture.token,
            """{"productId":"${product.id}","quantity":2,"selections":$selection}""")
        assertEquals(200, cart.statusCode(), cart.body())
        // Remove the original unconfigured line, which is now correctly unavailable.
        json.readTree(cart.body())["items"].filter { !it["available"].asBoolean() }.forEach {
            assertEquals(200, call("DELETE", "/api/cart/items/${it["id"].asText()}", fixture.token).statusCode())
        }
        val priced = quote(fixture)
        assertEquals(requireNotNull(product.basePriceCfa), priced["productTotalCfa"].asInt())
        val submitted = call("POST", "/api/orders/checkouts", fixture.token, submitBody(fixture, priced))
        assertEquals(202, submitted.statusCode(), submitted.body())
        val checkout = json.readTree(submitted.body())
        val checkoutId = checkout["checkoutId"].asText()
        assertEquals("0.5 kg", checkout["lines"].single()["optionLabel"].asText())
        val event = """{"eventId":"measured-paid-$checkoutId","checkoutId":"$checkoutId","paymentReference":"$checkoutId","amountCfa":${checkout["totalCfa"].asInt()},"currency":"XOF","status":"VALIDATED","occurredAt":"2026-11-07T00:00:00Z"}"""
        assertEquals(202, webhook(event).statusCode())
        val orderId = requireNotNull(orders.findByCheckoutId(checkoutId)).id
        val actual = read("GET", "/api/orders/$orderId", fixture.token)["lines"].single()
        assertEquals("0.5 kg", actual["optionLabel"].asText())
        assertEquals(requireNotNull(product.basePriceCfa) / 2, actual["effectiveUnitPriceCfa"].asInt())
    }

    @Test
    fun providerReadinessExposesConfigurationWithoutCredentialsOrClaimingConnection() {
        providerConfigurations.save(PaymentProviderConfigurationRecord(
            "yas_togo", "Mixx by Yas", "TG", PaymentProviderReadiness.LIVE_READY,
            customerCheckoutEnabled = true,
        ))
        val response = call("GET", "/api/payments/providers")
        assertEquals(200, response.statusCode(), response.body())
        val provider = json.readTree(response.body()).single { it["providerId"].asText() == "yas_togo" }
        assertEquals(true, provider["apiConfigured"].asBoolean())
        assertEquals(false, provider["checkoutConnected"].asBoolean())
        assertEquals(false, response.body().contains("isolated-fixture"))
        assertEquals(false, response.body().contains("fixture.invalid"))
    }

    @Test
    fun apparelPackAndMeasuredSelectionsRemainExactInThePaidMerchantOrder() {
        val customer = fixture()
        assertEquals(200, call("DELETE", "/api/cart", customer.token).statusCode())
        val shop = "demo-v1-shop-essentiels"
        val shirt = "demo-v1-essentiels-91"
        val pack = "demo-v1-essentiels-92"
        val measure = "demo-v1-essentiels-93"
        val vendor = fixtureToken("selling-options-owner", RoleCode.MERCHANT_OWNER, shop)
        merchants.saveAndFlush(MerchantRecord(id = shop, name = "[TEST] Selling options shop"))
        for ((id, category, price) in listOf(Triple(shirt, "fashion", 5000), Triple(pack, "general", 900), Triple(measure, "grocery", 1003))) {
            products.saveAndFlush(ProductRecord(id = id, merchantId = shop, name = "[TEST] $id", category = category,
                kind = CatalogProductKind.GenericSealedItem, basePriceCfa = price, imageUrl = "https://fixture.invalid/test.jpg"))
        }
        fun productPath(id: String) = "/api/merchant/catalog/products/$id?merchantId=$shop"
        fun optionPath(id: String) = "/api/merchant/catalog/products/$id/customizations?merchantId=$shop"
        fun saveOptions(id: String, groups: String, revision: Long = 0): JsonNode {
            val response = call("PUT", optionPath(id), vendor, """{"expectedRevision":$revision,"groups":$groups}""")
            assertEquals(200, response.statusCode(), response.body())
            return json.readTree(response.body())
        }
        fun detail(id: String) = read("GET", "/api/catalog/products/$id/customizations", customer.token)
        fun select(group: JsonNode, choice: String): String {
            val option = group.path("options").single { it.path("name").asText() == choice }
            return """{"groupId":"${group.path("id").asText()}","optionIds":["${option.path("id").asText()}"]}"""
        }
        fun optionQuote(id: String, selections: String) = call("POST", "/api/catalog/products/$id/customizations/quote", customer.token,
            """{"selections":$selections}""")
        fun addToCart(id: String, quantity: Int, selections: String) {
            val response = call("PUT", "/api/cart/items", customer.token,
                """{"productId":"$id","quantity":$quantity,"selections":$selections,"unitPriceCfa":1}""")
            assertEquals(200, response.statusCode(), response.body())
        }
        fun deliveryProperties(id: String, weight: Int, bulky: Boolean) {
            val response = call("PATCH", productPath(id), vendor,
                """{"expectedRevision":0,"unitDeliveryWeightGrams":$weight,"bulky":$bulky}""")
            assertEquals(200, response.statusCode(), response.body())
        }
        deliveryProperties(pack, 3500, true)
        deliveryProperties(measure, 1250, false)
        val apparel = saveOptions(shirt, """[
            {"name":"Taille","type":"SIZE","options":[{"name":"M","priceDeltaCfa":300},{"name":"L","active":false}]},
            {"name":"Couleur","type":"COLOR","sortOrder":1,"options":[{"name":"Bleu","priceDeltaCfa":125}]}
        ]""")
        val packages = saveOptions(pack, """[{"name":"Conditionnement","type":"SIZE","options":[{"name":"Lot de 6","priceDeltaCfa":600}]}]""", 1)
        val invalidAmount = call("PUT", optionPath(measure), vendor,
            """{"expectedRevision":1,"groups":[{"name":"Poids","type":"MEASURE","unit":"KG","options":[{"name":"Invalid","measureAmount":"0.0001"}]}]}""")
        assertEquals(400, invalidAmount.statusCode(), invalidAmount.body())
        val measures = saveOptions(measure, """[{"name":"Poids","type":"MEASURE","unit":"KG","options":[
            {"name":"Demi-sachet","measureAmount":"0.500"},{"name":"Sachet","measureAmount":"1","active":false}]}]""", 1)
        assertEquals(apparel, detail(shirt))
        assertEquals(packages, detail(pack))
        assertEquals(measures, detail(measure))
        val publicProducts = read("GET", "/api/catalog/products?merchantId=$shop", customer.token)
        assertEquals(3500, publicProducts.single { it.path("id").asText() == pack }.path("unitDeliveryWeightGrams").asInt())
        assertTrue(publicProducts.single { it.path("id").asText() == pack }.path("bulky").asBoolean())
        val apparelSelection = "[${select(apparel[0], "M")},${select(apparel[1], "Bleu")}]"
        val packSelection = "[${select(packages.single(), "Lot de 6")}]"
        val measureSelection = "[${select(measures.single(), "Demi-sachet")}]"
        assertEquals(400, optionQuote(shirt, "[${select(apparel[0], "L")},${select(apparel[1], "Bleu")}]").statusCode())
        assertEquals(400, optionQuote(measure, "[${select(measures.single(), "Sachet")}]").statusCode())
        val inventedSelection = """[{"groupId":"${measures[0]["id"].asText()}","optionIds":["0.75"]}]"""
        assertEquals(400, optionQuote(measure, inventedSelection).statusCode())
        val invalidQuantity = call("PUT", "/api/cart/items", customer.token,
            """{"productId":"$measure","quantity":100,"selections":$measureSelection}""")
        assertEquals(400, invalidQuantity.statusCode(), invalidQuantity.body())
        assertEquals(5425, json.readTree(optionQuote(shirt, apparelSelection).body()).path("unitPriceCfa").asInt())
        assertEquals(1500, json.readTree(optionQuote(pack, packSelection).body()).path("unitPriceCfa").asInt())
        val measuredQuote = json.readTree(optionQuote(measure, measureSelection).body())
        assertEquals(502, measuredQuote.path("unitPriceCfa").asInt())
        assertEquals("0.5", measuredQuote.path("measurementAmount").asText())
        assertEquals("KG", measuredQuote.path("measurementUnit").asText())
        addToCart(shirt, 2, apparelSelection)
        addToCart(pack, 1, packSelection)
        val relay = relayFixture()
        val relayQuotePath = "/api/cart/quote?relayPointId=${relay.id}"
        assertEquals("RELAY", read("GET", relayQuotePath, customer.token).path("fulfillmentMode").asText())
        addToCart(measure, 3, measureSelection)
        val cart = read("GET", "/api/cart", customer.token)
        val items = cart.path("items").associateBy { it.path("product").path("id").asText() }
        assertEquals(13856, cart.path("subtotalCfa").asInt())
        assertEquals(3500, items.getValue(pack).path("unitDeliveryWeightGrams").asInt())
        assertEquals(500, items.getValue(measure).path("unitDeliveryWeightGrams").asInt())
        assertEquals("FOOD_OR_GROCERY", items.getValue(measure).path("relayRestriction").asText())
        assertTrue(read("GET", "/api/cart/relay-points", customer.token).isEmpty)
        assertEquals(400, call("GET", relayQuotePath, customer.token).statusCode())
        val before = quote(customer)
        assertEquals(12406, before.path("productTotalCfa").asInt())
        assertEquals(1450, before.path("optionTotalCfa").asInt())
        assertTrue(before.path("testOrderAvailable").asBoolean())
        fun renameGroup(id: String, groups: JsonNode, newName: String, revision: Long): JsonNode {
            val renamed = groups.deepCopy<com.fasterxml.jackson.databind.node.ArrayNode>()
            renamed.forEach { (it as com.fasterxml.jackson.databind.node.ObjectNode).remove("productId") }
            (renamed[0] as com.fasterxml.jackson.databind.node.ObjectNode).put("name", newName)
            return saveOptions(id, json.writeValueAsString(renamed), revision)
        }
        val updatedPackages = renameGroup(pack, packages, "Format", 2)
        assertEquals(packages[0]["id"], updatedPackages[0]["id"])
        assertEquals(packages[0]["options"][0]["id"], updatedPackages[0]["options"][0]["id"])
        fun submit(review: JsonNode) = call("POST", "/api/orders/checkouts", customer.token,
            """{"addressId":"${customer.addressId}","quoteRevision":"${review.path("revision").asText()}","paymentProvider":"yas_togo","testOrder":true}""")
        val staleCheckout = submit(before)
        assertEquals(409, staleCheckout.statusCode(), staleCheckout.body())
        assertEquals("quote_changed", json.readTree(staleCheckout.body()).path("code").asText())
        val latest = quote(customer)
        assertEquals(before.path("totalCfa"), latest.path("totalCfa"))
        assertTrue(before.path("revision") != latest.path("revision"))
        val checkout = submit(latest)
        assertEquals(202, checkout.statusCode(), checkout.body())
        val checkoutId = json.readTree(checkout.body()).path("checkoutId").asText()
        val checkoutRecord = pending.findById(checkoutId).orElseThrow()
        val reviewed = json.readPendingRequest(checkoutRecord.requestPayload).lines.associateBy { it.productId }
        assertEquals(setOf(shirt, pack, measure), reviewed.keys)
        assertEquals(setOf("Taille: M", "Couleur: Bleu"), reviewed.getValue(shirt).optionLabel?.split(", ")?.toSet())
        assertEquals("Format: Lot de 6", reviewed.getValue(pack).optionLabel)
        assertEquals("Demi-sachet (0.5 kg)", reviewed.getValue(measure).optionLabel)
        assertEquals(502, reviewed.getValue(measure).unitPriceCfa)
        assertNull(orders.findByCheckoutId(checkoutId))
        val queue = "/api/merchant/sub-orders?merchantId=$shop"
        assertTrue(read("GET", queue, vendor).isEmpty)
        renameGroup(pack, updatedPackages, "Changed after checkout", 3)
        val measureEdit = measures.deepCopy<com.fasterxml.jackson.databind.node.ArrayNode>()
        val measureGroup = measureEdit[0] as com.fasterxml.jackson.databind.node.ObjectNode
        measureGroup.remove("productId")
        val amount = measureGroup.path("options").single { it.path("name").asText() == "Demi-sachet" } as com.fasterxml.jackson.databind.node.ObjectNode
        amount.put("measureAmount", "0.75")
        saveOptions(measure, json.writeValueAsString(measureEdit), 2)
        assertEquals(752, json.readTree(optionQuote(measure, measureSelection).body()).path("unitPriceCfa").asInt())
        val confirmation = call("POST", "/api/orders/checkouts/$checkoutId/test-payment", customer.token)
        assertEquals(200, confirmation.statusCode(), confirmation.body())
        val paid = read("GET", queue, vendor).single()
        val orderId = paid.path("orderId").asText()
        val customerOrder = read("GET", "/api/orders/$orderId", customer.token)
        assertTrue(customerOrder.path("order").path("testOrder").asBoolean())
        assertEquals(0, jdbc.queryForObject("select count(*) from merchant_payout_accruals where order_id=?", Int::class.java, orderId))
        for (audience in listOf(paid, customerOrder)) {
            val paidLines = audience.path("lines").associateBy { it.path("productId").asText() }
            for ((id, line) in reviewed) {
                val actual = paidLines.getValue(id)
                assertEquals(line.productName, actual.path("productName").asText())
                assertEquals(line.quantity, actual.path("quantity").asInt())
                assertEquals(line.unitPriceCfa, actual.path("unitPriceCfa").asInt())
                assertEquals(line.optionLabel, actual.path("optionLabel").asText())
                assertEquals(line.unitPriceCfa * line.quantity, actual.path("lineTotalCfa").asInt())
            }
        }
        assertEquals("Changed after checkout", detail(pack).single().path("name").asText())
        val paidLines = paid.path("lines").associateBy { it.path("productId").asText() }
        assertEquals(setOf(Triple("SIZE", "Taille", "M"), Triple("COLOR", "Couleur", "Bleu")),
            paidOptionLabels(paidLines.getValue(shirt)))
        assertEquals(setOf(Triple("SIZE", "Format", "Lot de 6")), paidOptionLabels(paidLines.getValue(pack)))
        val paidMeasure = paidLines.getValue(measure)
        assertEquals("0.5", paidMeasure.path("measurementAmount").asText())
        assertEquals("KG", paidMeasure.path("measurementUnit").asText())
        assertEquals(setOf(Triple("MEASURE", "Poids", "Demi-sachet")), paidOptionLabels(paidMeasure))
        assertEquals("HOME_DELIVERY", paid.path("fulfillmentMode").asText())

        fun revisionNow(productId: String): Long = read("GET", "/api/merchant/catalog/products?merchantId=$shop", vendor)
            .single { it.path("id").asText() == productId }.path("revision").asLong()
        saveOptions(shirt, "[]", revisionNow(shirt))
        val renamed = call("PATCH", productPath(shirt), vendor,
            """{"expectedRevision":${revisionNow(shirt)},"name":"Maillot de remplacement","basePriceCfa":7100}""")
        assertEquals(200, renamed.statusCode())
        val catalogShirt = read("GET", "/api/catalog/products/$shirt", customer.token)
        assertEquals("Maillot de remplacement", catalogShirt.path("name").asText())
        assertEquals(7100, catalogShirt.path("priceCfa").asInt())
        assertTrue(detail(shirt).isEmpty)
        assertEquals(200, call("PATCH", productPath(shirt), vendor,
            """{"expectedRevision":${revisionNow(shirt)},"status":"ARCHIVED"}""").statusCode())
        assertEquals(404, call("GET", "/api/catalog/products/$shirt", customer.token).statusCode())
        assertEquals(200, call("PATCH", productPath(measure), vendor,
            """{"expectedRevision":${revisionNow(measure)},"status":"ARCHIVED"}""").statusCode())
        assertEquals(404, call("GET", "/api/catalog/products/$measure", customer.token).statusCode())

        val partId = paid.path("id").asText()
        val partPath = "/api/merchant/sub-orders/$partId?merchantId=$shop"
        val readback = read("GET", partPath, vendor)
        assertEquals(paid.path("publicReference"), readback.path("publicReference"))
        assertEquals(paid.path("lines"), readback.path("lines"))

        // Older paid lines have their original flat labels but no structured packing snapshot.
        assertEquals(1, jdbc.update("update customer_order_lines set packing_snapshot=null where order_id=? and product_id=?", orderId, measure))
        assertEquals(1, jdbc.update("update merchant_sub_orders set response_deadline_at=null, alert_until_at=null where id=?", partId))
        val legacy = read("GET", partPath, vendor)
        assertEquals("LEGACY_UNTIMED", legacy.path("responseState").asText())
        assertTrue(legacy.path("responseDeadlineAt").isNull || legacy.path("responseDeadlineAt").isMissingNode)
        val legacyMeasure = legacy.path("lines").single { it.path("productId").asText() == measure }
        assertEquals(paidMeasure.path("optionLabel"), legacyMeasure.path("optionLabel"))
        assertEquals(paidMeasure.path("unitPriceCfa"), legacyMeasure.path("unitPriceCfa"))
        assertTrue(legacyMeasure.path("measurementAmount").isNull || legacyMeasure.path("measurementAmount").isMissingNode)
        assertTrue(legacyMeasure.path("measurementUnit").isNull || legacyMeasure.path("measurementUnit").isMissingNode)
        assertTrue(paidOptionLabels(legacyMeasure).isEmpty())
        for (action in listOf("accept", "start-preparation", "mark-packed")) {
            val result = call("POST", "/api/merchant/sub-orders/$partId/$action", vendor,
                """{"merchantId":"$shop","packageCount":2}""")
            assertEquals(200, result.statusCode())
        }
        val packed = read("GET", partPath, vendor)
        assertEquals("PACKED_READY", packed.path("status").asText())
        assertEquals(2, packed.path("packageCount").asInt())
        assertEquals(legacy.path("lines"), packed.path("lines"))
    }

    @Test
    fun staleStockAndVariantBlockNewCheckoutButDoNotChangeAnInFlightOrPaidOrder() {
        val customer = fixture()
        assertEquals(200, call("DELETE", "/api/cart", customer.token).statusCode())
        val shop = "demo-v1-shop-tech"
        val product = "demo-v1-tech-94"
        merchants.saveAndFlush(MerchantRecord(id = shop, name = "[TEST] Availability shop"))
        products.saveAndFlush(ProductRecord(id = product, merchantId = shop, name = "[TEST] Fixture offer", category = "general",
            kind = CatalogProductKind.GenericSealedItem, basePriceCfa = 2000, imageUrl = "https://fixture.invalid/test.jpg",
            bargainingEnabled = true, bargainFloorCfa = 1500))
        val vendor = fixtureToken("availability-fixture-owner", RoleCode.MERCHANT_OWNER, shop)
        val productPath = "/api/merchant/catalog/products/$product"
        val public = "/api/catalog/products/$product"
        val optionsPath = "$productPath/customizations?merchantId=$shop"
        val created = call("PUT", optionsPath, vendor, """{"expectedRevision":0,"groups":[{"name":"Format","type":"SIZE","options":[
            {"name":"Medium","priceDeltaCfa":400},{"name":"Large","sortOrder":1}]}]}""")
        assertEquals(200, created.statusCode(), created.body())
        val originalGroups = json.readTree(created.body())
        val group = originalGroups.single()
        val first = group.path("options").single { it.path("name").asText() == "Medium" }.path("id").asText()
        val second = group.path("options").single { it.path("name").asText() == "Large" }.path("id").asText()
        val selected = """[{"groupId":"${group.path("id").asText()}","optionIds":["$first"]}]"""
        val alternate = """[{"groupId":"${group.path("id").asText()}","optionIds":["$second"]}]"""
        fun add(selection: String = selected) = call("PUT", "/api/cart/items", customer.token,
            """{"productId":"$product","quantity":2,"selections":$selection}""")
        fun optionsQuote(selection: String = selected) = call("POST", "$public/customizations/quote", body = """{"selections":$selection}""")
        fun cartLine() = read("GET", "/api/cart", customer.token).path("items").single()
        fun currentRevision() = read("GET", "/api/merchant/catalog/products?merchantId=$shop", vendor).single().path("revision").asLong()
        fun patch(fields: String): JsonNode {
            val result = call("PATCH", "$productPath?merchantId=$shop", vendor,
                """{"expectedRevision":${currentRevision()},$fields}""")
            assertEquals(200, result.statusCode(), result.body())
            return json.readTree(result.body())
        }
        fun setOption(enabled: Boolean) {
            val requested = originalGroups.deepCopy<com.fasterxml.jackson.databind.node.ArrayNode>()
            val editedGroup = requested.single() as com.fasterxml.jackson.databind.node.ObjectNode
            editedGroup.remove("productId")
            val editedOption = editedGroup.path("options").single { it.path("id").asText() == first } as com.fasterxml.jackson.databind.node.ObjectNode
            editedOption.put("active", enabled)
            val update = call("PUT", optionsPath, vendor,
                """{"expectedRevision":${currentRevision()},"groups":${json.writeValueAsString(requested)}}""")
            assertEquals(200, update.statusCode(), update.body())
            assertEquals(first, json.readTree(update.body()).single().path("options").single { it.path("name").asText() == "Medium" }.path("id").asText())
        }
        fun submit(review: JsonNode) = call("POST", "/api/orders/checkouts", customer.token,
            """{"addressId":"${customer.addressId}","quoteRevision":"${review.path("revision").asText()}","paymentProvider":"yas_togo","testOrder":true}""")
        fun error(response: HttpResponse<String>, status: Int, code: String): JsonNode {
            assertEquals(status, response.statusCode(), response.body())
            val body = json.readTree(response.body())
            assertEquals(code, body.path("code").asText())
            return body
        }
        fun unavailable(code: String): JsonNode {
            val line = cartLine()
            assertFalse(line.path("available").asBoolean())
            assertEquals(code, line.path("unavailabilityCode").asText())
            assertTrue(line.path("lineTotalCfa").isNull)
            assertTrue(line.path("unavailableReason").asText().isNotBlank())
            return line
        }

        val added = add()
        assertEquals(200, added.statusCode(), added.body())
        assertEquals(4800, json.readTree(added.body()).path("subtotalCfa").asInt())
        val lineId = cartLine().path("id")
        val initiallyReviewed = quote(customer)
        setOption(false)
        val staleOption = unavailable("SELECTION_UNAVAILABLE")
        assertEquals(lineId, staleOption.path("id"))
        assertEquals(listOf(first), staleOption.path("unavailableOptionIds").map(JsonNode::asText))
        val publicDetail = read("GET", public, customer.token)
        assertFalse(publicDetail.path("customizations").single().path("options").single { it.path("id").asText() == first }.path("active").asBoolean())
        assertEquals(listOf(first), error(optionsQuote(), 400, "product_selection_unavailable").path("details").path("optionIds").map(JsonNode::asText))
        error(add(), 400, "product_selection_unavailable")
        assertEquals(200, optionsQuote(alternate).statusCode())
        val cartQuotePath = "/api/cart/quote?addressId=${customer.addressId}"
        error(call("GET", cartQuotePath, customer.token), 400, "product_selection_unavailable")
        error(submit(initiallyReviewed), 409, "quote_changed")
        assertTrue(read("GET", "/api/orders/checkouts", customer.token).isEmpty)

        setOption(true)
        assertTrue(cartLine().path("available").asBoolean())
        val beforeStock = quote(customer)
        patch(""""outOfStock":true""")
        assertTrue(read("GET", public, customer.token).path("outOfStock").asBoolean())
        assertFalse(read("GET", public, customer.token).path("bargainingEnabled").asBoolean())
        assertEquals(lineId, unavailable("OUT_OF_STOCK").path("id"))
        error(optionsQuote(), 400, "product_out_of_stock")
        error(add(), 400, "product_out_of_stock")
        error(call("GET", cartQuotePath, customer.token), 400, "product_out_of_stock")
        error(call("POST", "/api/bargaining/threads", customer.token,
            """{"productId":"$product","amountCfa":1600,"idempotencyKey":"stock-fixture-bargaining"}"""), 400, "product_out_of_stock")
        error(submit(beforeStock), 409, "quote_changed")
        assertTrue(read("GET", "/api/orders/checkouts", customer.token).isEmpty)
        patch(""""status":"INACTIVE"""")
        assertEquals(404, call("GET", public).statusCode())
        assertTrue(unavailable("OFFER_UNAVAILABLE").path("product").path("outOfStock").asBoolean())
        error(optionsQuote(), 400, "product_unavailable")
        error(add(), 400, "product_unavailable")
        val reactivated = patch(""""status":"ACTIVE"""")
        assertTrue(reactivated.path("outOfStock").asBoolean())
        assertEquals(lineId, unavailable("OUT_OF_STOCK").path("id"))
        patch(""""outOfStock":false""")
        assertTrue(cartLine().path("available").asBoolean())
        assertEquals(lineId, cartLine().path("id"))

        val finalReview = quote(customer)
        val pendingResponse = submit(finalReview)
        assertEquals(202, pendingResponse.statusCode(), pendingResponse.body())
        val checkoutId = json.readTree(pendingResponse.body()).path("checkoutId").asText()
        assertNull(orders.findByCheckoutId(checkoutId))
        patch(""""status":"ARCHIVED","outOfStock":true""")
        val repeat = submit(finalReview)
        assertEquals(202, repeat.statusCode(), repeat.body())
        assertEquals(checkoutId, json.readTree(repeat.body()).path("checkoutId").asText())
        val paid = call("POST", "/api/orders/checkouts/$checkoutId/test-payment", customer.token)
        assertEquals(200, paid.statusCode(), paid.body())
        val order = assertNotNull(orders.findByCheckoutId(checkoutId))
        assertEquals(404, call("GET", public).statusCode())
        val sellerOrder = read("GET", "/api/merchant/sub-orders?merchantId=$shop", vendor).single()
        val customerOrder = read("GET", "/api/orders/${order.id}", customer.token)
        assertTrue(customerOrder.path("order").path("testOrder").asBoolean())
        for (audience in listOf(sellerOrder, customerOrder)) {
            val line = audience.path("lines").single()
            assertEquals(product, line.path("productId").asText())
            assertEquals(2, line.path("quantity").asInt())
            assertEquals(2400, line.path("unitPriceCfa").asInt())
            assertEquals(4800, line.path("lineTotalCfa").asInt())
            assertEquals("Format: Medium", line.path("optionLabel").asText())
            assertTrue(line.path("outOfStock").isMissingNode)
        }
        assertEquals(0, jdbc.queryForObject("select count(*) from merchant_payout_accruals where order_id=?", Int::class.java, order.id))
    }

    @Test
    fun foodRequiredChoicesExtrasAndPrivateNotesSurvivePaidCheckout() {
        val customer = fixture()
        val shop = "demo-v1-shop-bistro"
        val meal = "demo-v1-bistro-91"
        val vendor = fixtureToken("food-preparation-owner", RoleCode.MERCHANT_OWNER, shop)
        merchants.saveAndFlush(MerchantRecord(id = shop, name = "[TEST] Preparation shop"))
        products.saveAndFlush(ProductRecord(id = meal, merchantId = shop, name = "[TEST] Meal", category = "food",
            kind = CatalogProductKind.SellerSpecific, basePriceCfa = 1800))
        val merchantPath = "/api/merchant/catalog/products/$meal"
        val guidance = call("PATCH", "$merchantPath?merchantId=$shop", vendor,
            """{"expectedRevision":0,"optionHint":"Précisez la cuisson souhaitée."}""")
        assertEquals(200, guidance.statusCode(), guidance.body())
        val merchantProduct = json.readTree(guidance.body())
        assertTrue(merchantProduct.path("preparationNotesAllowed").asBoolean())
        val menuBody = """{"expectedRevision":${merchantProduct.path("revision").asLong()},"groups":[
            {"name":"Accompagnement","type":"PREPARATION","minChoices":1,"maxChoices":1,"options":[{"name":"Riz"},{"name":"Attiéké"}]},
            {"name":"Extras","type":"PREPARATION","minChoices":0,"maxChoices":2,"sortOrder":1,"options":[
             {"name":"Plantain","priceDeltaCfa":350},{"name":"Sauce","priceDeltaCfa":50},
             {"name":"Citron","priceDeltaCfa":100},{"name":"Poulet supplémentaire","priceDeltaCfa":500,"active":false}]}
        ]}"""
        val configured = call("PUT", "$merchantPath/customizations?merchantId=$shop", vendor, menuBody)
        assertEquals(200, configured.statusCode(), configured.body())
        val menu = read("GET", "/api/catalog/products/$meal/customizations", customer.token)
        assertEquals(json.readTree(configured.body()), menu)
        val publicMeal = read("GET", "/api/catalog/products?merchantId=$shop", customer.token).single()
        assertTrue(publicMeal.path("preparationNotesAllowed").asBoolean())
        assertEquals("Précisez la cuisson souhaitée.", publicMeal.path("optionHint").asText())
        val base = menu.single { it.path("name").asText() == "Accompagnement" }
        val extras = menu.single { it.path("name").asText() == "Extras" }
        fun select(group: JsonNode, vararg labels: String): String {
            val ids = labels.map { name -> group.path("options").single { it.path("name").asText() == name }.path("id").asText() }
            return """{"groupId":"${group.path("id").asText()}","optionIds":${json.writeValueAsString(ids)}}"""
        }
        val rice = select(base, "Riz")
        val paidExtras = select(extras, "Plantain", "Sauce")
        val configuredChoice = "[$rice,$paidExtras]"
        fun optionQuote(selections: String) = call("POST", "/api/catalog/products/$meal/customizations/quote", customer.token,
            """{"selections":$selections}""")
        assertEquals(400, optionQuote("[$paidExtras]").statusCode())
        assertEquals(400, optionQuote("[$rice,${select(extras, "Poulet supplémentaire")}]").statusCode())
        assertEquals(400, optionQuote("[$rice,${select(extras, "Plantain", "Sauce", "Citron")}]").statusCode())
        val requiredOnly = optionQuote("[$rice]")
        assertEquals(200, requiredOnly.statusCode(), requiredOnly.body())
        assertEquals(1800, json.readTree(requiredOnly.body()).path("unitPriceCfa").asInt())
        val withExtras = optionQuote(configuredChoice)
        assertEquals(200, withExtras.statusCode(), withExtras.body())
        val optionPrice = json.readTree(withExtras.body())
        assertEquals(400, optionPrice.path("optionPriceCfa").asInt())
        assertEquals(2200, optionPrice.path("unitPriceCfa").asInt())

        fun addNote(product: String, note: String, quantity: Int, choices: String = configuredChoice) = call(
            "PUT", "/api/cart/items", customer.token,
            """{"productId":"$product","quantity":$quantity,"selections":$choices,"preparationNote":${json.writeValueAsString(note)}}""",
        )
        val noteA = "Sans oignon, s’il vous plaît"
        val noteB = "Sauce à part"
        val changedNoteB = "Garder la sauce à part"
        val notFood = addNote(customer.productId, noteA, 1, "[]")
        assertEquals(400, notFood.statusCode(), notFood.body())
        assertFalse(notFood.body().contains(noteA))
        assertEquals(200, call("DELETE", "/api/cart", customer.token).statusCode())
        val invalidNotes = listOf("A".repeat(241), "Sans oignon\nDeuxième ligne", "Sans oignon\u2028Deuxième ligne", "Sans oignon\u2029Deuxième ligne")
        invalidNotes.forEach { note ->
            val denied = addNote(meal, note, 1)
            assertEquals(400, denied.statusCode(), denied.body())
            assertFalse(denied.body().contains(note))
            assertFalse(denied.body().contains("Deuxième ligne"))
        }
        assertTrue(read("GET", "/api/cart", customer.token).path("items").isEmpty)
        val plain = addNote(meal, "    ", 1)
        assertEquals(200, plain.statusCode(), plain.body())
        val blankLine = json.readTree(plain.body()).path("items").single()
        assertTrue(blankLine.path("preparationNote").isMissingNode)
        assertEquals(200, call("DELETE", "/api/cart/items/${blankLine.path("id").asText()}", customer.token).statusCode())
        val first = addNote(meal, "  $noteA  ", 2)
        assertEquals(200, first.statusCode(), first.body())
        val firstLine = json.readTree(first.body()).path("items").single()
        assertEquals(noteA, firstLine.path("preparationNote").asText())
        val replay = addNote(meal, noteA, 2)
        assertEquals(200, replay.statusCode(), replay.body())
        assertEquals(firstLine.path("id"), json.readTree(replay.body()).path("items").single().path("id"))
        val second = addNote(meal, noteB, 1)
        assertEquals(200, second.statusCode(), second.body())
        val combined = json.readTree(second.body())
        val linesByNote = combined.path("items").associateBy { it.path("preparationNote").asText() }
        assertEquals(setOf(noteA, noteB), linesByNote.keys)
        assertTrue(linesByNote.getValue(noteA).path("id") != linesByNote.getValue(noteB).path("id"))
        assertEquals(6600, combined.path("subtotalCfa").asInt())
        val firstLineId = firstLine.path("id").asText()
        val quantityReadback = call("PUT", "/api/cart/items/$firstLineId/quantity", customer.token, """{"quantity":2}""")
        assertEquals(200, quantityReadback.statusCode(), quantityReadback.body())
        assertEquals(noteA, json.readTree(quantityReadback.body()).path("items").single { it.path("id").asText() == firstLineId }.path("preparationNote").asText())
        val relayCheckout = call("GET", "/api/cart/quote?relayPointId=${relayFixture().id}", customer.token)
        assertEquals(400, relayCheckout.statusCode(), relayCheckout.body())
        assertFalse(relayCheckout.body().contains(noteA))

        fun submit(review: JsonNode) = call("POST", "/api/orders/checkouts", customer.token,
            """{"addressId":"${customer.addressId}","quoteRevision":"${review.path("revision").asText()}","paymentProvider":"yas_togo","testOrder":true}""")
        val oldQuote = quote(customer)
        val secondLineId = linesByNote.getValue(noteB).path("id").asText()
        assertEquals(200, call("DELETE", "/api/cart/items/$secondLineId", customer.token).statusCode())
        assertEquals(200, addNote(meal, changedNoteB, 1).statusCode())
        val stale = submit(oldQuote)
        assertEquals(409, stale.statusCode(), stale.body())
        assertEquals("quote_changed", json.readTree(stale.body()).path("code").asText())
        val reviewed = quote(customer)
        assertEquals(oldQuote.path("totalCfa"), reviewed.path("totalCfa"))
        assertEquals(5400, reviewed.path("productTotalCfa").asInt())
        assertEquals(1200, reviewed.path("optionTotalCfa").asInt())
        val checkout = submit(reviewed)
        assertEquals(202, checkout.statusCode(), checkout.body())
        val checkoutSummary = json.readTree(checkout.body())
        val checkoutId = checkoutSummary.path("checkoutId").asText()
        assertEquals(setOf(noteA, changedNoteB), checkoutSummary.path("lines").map { it.path("preparationNote").asText() }.toSet())
        val pendingRow = pending.findById(checkoutId).orElseThrow()
        val reviewedLines = json.readPendingRequest(pendingRow.requestPayload).lines
        assertEquals(setOf(noteA, changedNoteB), reviewedLines.map { it.preparationNote }.toSet())
        assertTrue(reviewedLines.all { it.unitPriceCfa == 2200 && it.optionLabel?.split(", ")?.toSet() == setOf("Riz", "Plantain", "Sauce") })
        val queue = "/api/merchant/sub-orders?merchantId=$shop"
        assertTrue(read("GET", queue, vendor).isEmpty)
        val otherCustomer = fixture()
        assertEquals(404, call("GET", "/api/orders/checkouts/$checkoutId", otherCustomer.token).statusCode())

        val revision = configured.headers().firstValue("X-Catalog-Revision").orElseThrow()
        assertEquals(200, call("PUT", "$merchantPath/customizations?merchantId=$shop", vendor,
            """{"expectedRevision":$revision,"groups":[]}""").statusCode())
        assertTrue(read("GET", "/api/catalog/products/$meal/customizations", customer.token).isEmpty)
        val paidReply = call("POST", "/api/orders/checkouts/$checkoutId/test-payment", customer.token)
        assertEquals(200, paidReply.statusCode(), paidReply.body())
        val part = read("GET", queue, vendor).single()
        val orderId = part.path("orderId").asText()
        val partId = part.path("id").asText()
        assertEquals("HOME_DELIVERY", part.path("fulfillmentMode").asText())
        val expectedPacking = setOf(
            Triple("PREPARATION", "Accompagnement", "Riz"),
            Triple("PREPARATION", "Extras", "Plantain"),
            Triple("PREPARATION", "Extras", "Sauce"),
        )
        part.path("lines").forEach { assertEquals(expectedPacking, paidOptionLabels(it)) }
        val otherVendor = fixtureToken("other-food-shop-owner", RoleCode.MERCHANT_OWNER, "other-food-shop")
        val partPath = "/api/merchant/sub-orders/$partId?merchantId=$shop"
        assertEquals(403, call("GET", partPath, otherVendor).statusCode())
        assertEquals(404, call("GET", "/api/orders/$orderId", otherCustomer.token).statusCode())
        val customerOrder = read("GET", "/api/orders/$orderId", customer.token)
        assertTrue(customerOrder.path("order").path("testOrder").asBoolean())
        assertEquals(0, jdbc.queryForObject("select count(*) from merchant_payout_accruals where order_id=?", Int::class.java, orderId))
        for (audience in listOf(part, customerOrder)) {
            val paidLines = audience.path("lines").associateBy { it.path("preparationNote").asText() }
            assertEquals(setOf(noteA, changedNoteB), paidLines.keys)
            for (reviewedLine in reviewedLines) {
                val line = paidLines.getValue(requireNotNull(reviewedLine.preparationNote))
                assertEquals(reviewedLine.optionLabel, line.path("optionLabel").asText())
                assertEquals(reviewedLine.quantity, line.path("quantity").asInt())
                assertEquals(2200, line.path("unitPriceCfa").asInt())
                assertEquals(2200 * reviewedLine.quantity, line.path("lineTotalCfa").asInt())
            }
        }
        val alteredPending = json.readTree(pendingRow.requestPayload)
        alteredPending.path("lines").forEach { line ->
            (line as com.fasterxml.jackson.databind.node.ObjectNode).put("optionLabel", "Fixture pending label")
            line.remove("preparationNote")
            line.remove("packingSnapshot")
        }
        try {
            jdbc.update("update pending_payment_checkouts set request_payload=? where checkout_id=?", json.writeValueAsString(alteredPending), checkoutId)
            assertEquals(part.path("lines"), read("GET", partPath, vendor).path("lines"))
        } finally {
            jdbc.update("update pending_payment_checkouts set request_payload=? where checkout_id=?", pendingRow.requestPayload, checkoutId)
        }
        assertEquals(0, jdbc.queryForObject("select count(*) from notification_outbox where payload like ? or payload like ?",
            Int::class.java, "%$noteA%", "%$changedNoteB%"))
    }

    @Test
    fun longPaidPackingListsKeepSellerScopeAndExcludeBuyerContact() {
        val buyer = fixture()
        assertEquals(200, call("DELETE", "/api/cart", buyer.token).statusCode())
        val buyerAddress = addresses.findById(buyer.addressId).orElseThrow().also {
            it.recipientName = "Fixture private recipient"
            it.streetHint = "Fixture private street"
            addresses.saveAndFlush(it)
        }
        val firstShop = "demo-v1-shop-petits"
        val secondShop = "demo-v1-shop-pas"
        fun vendorFor(shop: String, role: RoleCode): String {
            merchants.saveAndFlush(MerchantRecord(shop, name = "Fixture packing shop"))
            val operator = users.saveAndFlush(User(email = "packing-${UUID.randomUUID()}@fixture.invalid", roles = mutableSetOf(role)))
            val userId = requireNotNull(operator.id)
            memberships.saveAndFlush(MerchantMembership(userId = userId, merchantId = shop, role = role))
            return jwt.generateAccessToken(UserSession(userId, operator.email, AuthProvider.EMAIL, setOf(role), setOf(shop)))
        }
        val firstVendor = vendorFor(firstShop, RoleCode.MERCHANT_OWNER)
        val secondVendor = vendorFor(secondShop, RoleCode.MERCHANT_STAFF)
        val longName = "Emballage artisanal très détaillé ".repeat(4).plus("édition longue")
        fun addProducts(shop: String, indexes: IntRange): Map<String, String> = indexes.associate { index ->
            val productId = "demo-v1-${shop.removePrefix("demo-v1-shop-")}-$index"
            val title = if (index == 71 && shop == firstShop) longName else "Article de préparation $shop $index"
            products.saveAndFlush(ProductRecord(productId, merchantId = shop, name = title, category = "general",
                kind = CatalogProductKind.GenericSealedItem, basePriceCfa = 1300, imageUrl = "https://fixture.invalid/packing.jpg"))
            assertEquals(200, call("PUT", "/api/cart/items", buyer.token, """{"productId":"$productId","quantity":2}""").statusCode())
            productId to title
        }
        val firstProducts = addProducts(firstShop, 71..82)
        val secondProducts = addProducts(secondShop, 71..73)
        val reviewed = quote(buyer)
        assertTrue(reviewed.path("testOrderAvailable").asBoolean())
        val submitted = call("POST", "/api/orders/checkouts", buyer.token,
            """{"addressId":"${buyer.addressId}","quoteRevision":"${reviewed.path("revision").asText()}","paymentProvider":"yas_togo","testOrder":true}""")
        assertEquals(202, submitted.statusCode())
        val checkoutId = json.readTree(submitted.body()).path("checkoutId").asText()
        assertEquals(200, call("POST", "/api/orders/checkouts/$checkoutId/test-payment", buyer.token).statusCode())

        fun packingDetail(shop: String, token: String, expected: Map<String, String>): JsonNode {
            val part = read("GET", "/api/merchant/sub-orders?merchantId=$shop", token).single()
            val detail = read("GET", "/api/merchant/sub-orders/${part.path("id").asText()}?merchantId=$shop", token)
            assertEquals("SEQUO_CONSOLIDATION", detail.path("fulfillmentMode").asText())
            assertEquals(expected, detail.path("lines").associate { it.path("productId").asText() to it.path("productName").asText() })
            assertEquals(expected.size, detail.path("lines").size())
            assertEquals(expected.size * 2600, detail.path("itemSubtotalCfa").asInt())
            assertTrue(detail.path("lines").all { it.path("quantity").asInt() == 2 && it.path("lineTotalCfa").asInt() == 2600 })
            assertEquals(part.path("lines"), detail.path("lines"))
            assertTrue(HumanReference.isValid(detail.path("publicReference").asText(), PublicReferenceKind.MERCHANT_ORDER))
            val serialized = detail.toString()
            for (privateValue in listOf(buyer.userId, buyer.addressId, buyerAddress.recipientName, buyerAddress.phoneNumber, buyerAddress.streetHint.orEmpty())) {
                assertFalse(serialized.contains(privateValue), "Merchant detail disclosed buyer identification or delivery contact")
            }
            for (key in listOf("customerId", "customerReference", "homeDestination", "addressId", "recipientName",
                "phoneNumber", "recipientPhone", "latitude", "longitude", "paymentReference", "providerReference", "pickupCode")) {
                assertFalse(serialized.contains("\"$key\":"), "Merchant detail disclosed $key")
            }
            return detail
        }
        val firstPart = packingDetail(firstShop, firstVendor, firstProducts)
        val secondPart = packingDetail(secondShop, secondVendor, secondProducts)
        assertEquals(firstPart.path("orderReference"), secondPart.path("orderReference"))
        assertTrue(HumanReference.isValid(firstPart.path("orderReference").asText(), PublicReferenceKind.ORDER))
        assertTrue(firstPart.path("publicReference") != secondPart.path("publicReference"))
        val firstPath = "/api/merchant/sub-orders/${firstPart.path("id").asText()}"
        val secondPath = "/api/merchant/sub-orders/${secondPart.path("id").asText()}"
        assertEquals(403, call("GET", firstPath, secondVendor).statusCode())
        assertEquals(403, call("GET", secondPath, firstVendor).statusCode())
        assertEquals(403, call("GET", "$firstPath?merchantId=$secondShop", secondVendor).statusCode())
        assertEquals(403, call("GET", "$firstPath?merchantId=$firstShop", buyer.token).statusCode())
        assertEquals(403, call("GET", "/api/merchant/sub-orders?merchantId=$firstShop&history=true", secondVendor).statusCode())
        for (action in listOf("accept", "start-preparation", "mark-packed")) {
            val result = call("POST", "$firstPath/$action", firstVendor, """{"merchantId":"$firstShop","packageCount":4}""")
            assertEquals(200, result.statusCode())
        }
        val packed = packingDetail(firstShop, firstVendor, firstProducts)
        assertEquals("PACKED_READY", packed.path("status").asText())
        assertEquals(4, packed.path("packageCount").asInt())
        assertEquals(firstPart.path("publicReference"), packed.path("publicReference"))
        assertEquals("MERCHANT_PENDING", packingDetail(secondShop, secondVendor, secondProducts).path("status").asText())
    }

    private fun paidOptionLabels(line: JsonNode): Set<Triple<String, String, String>> = line.path("selectedOptions").mapTo(mutableSetOf()) {
        Triple(it.path("type").asText(), it.path("groupLabel").asText(), it.path("choiceLabel").asText())
    }

    @Test
    fun paidBasketReachesScopedMerchantPreparationAndDispatchWithQuantitiesAndReplaySafeActions() {
        val fixture = fixture()
        val merchantId = requireNotNull(products.findById(fixture.productId).orElseThrow().merchantId)
        val merchant = fixtureToken("preparer-${fixture.userId}", RoleCode.MERCHANT_OWNER, merchantId)
        val otherFixture = fixture()
        val otherMerchantId = requireNotNull(products.findById(otherFixture.productId).orElseThrow().merchantId)
        val otherMerchant = fixtureToken("other-preparer", RoleCode.MERCHANT_STAFF, otherMerchantId)
        val foodId = "food-${fixture.userId}"
        saveFixtureCameraPhoto(ProductRecord(
            id = foodId, merchantId = merchantId, name = "Rice plate", category = "food", basePriceCfa = 1500,
            photoRequired = true,
        ))
        val options = call("PUT", "/api/merchant/catalog/products/$foodId/customizations?merchantId=$merchantId", merchant,
            """{"groups":[{"name":"Side","minChoices":1,"maxChoices":1,"options":[{"name":"Plantain","priceDeltaCfa":500}]}]}""")
        assertEquals(200, options.statusCode(), options.body())
        val group = json.readTree(options.body()).single()
        val selection = """[{"groupId":"${group["id"].asText()}","optionIds":["${group["options"].single()["id"].asText()}"]}]"""
        assertEquals(200, call("PUT", "/api/cart/items", fixture.token,
            """{"productId":"$foodId","quantity":3,"selections":$selection}""").statusCode())
        val submitted = call("POST", "/api/orders/checkouts", fixture.token, submitBody(fixture, quote(fixture)))
        assertEquals(202, submitted.statusCode(), submitted.body())
        val checkout = json.readTree(submitted.body())
        val checkoutId = checkout["checkoutId"].asText()
        val queue = "/api/merchant/sub-orders?merchantId=$merchantId"
        assertEquals(0, read("GET", queue, merchant).size())
        assertEquals(403, call("GET", queue, otherMerchant).statusCode())
        val unpaid = call("POST", "/api/merchant/sub-orders/$checkoutId/accept", merchant, """{"merchantId":"$merchantId"}""")
        assertEquals(404, unpaid.statusCode())
        assertEquals("merchant_sub_order_not_found", json.readTree(unpaid.body()).path("code").asText())
        assertNull(orders.findByCheckoutId(checkoutId))

        val event = """{"eventId":"merchant-paid-$checkoutId","checkoutId":"$checkoutId","paymentReference":"$checkoutId","amountCfa":${checkout["totalCfa"].asInt()},"currency":"XOF","status":"VALIDATED","occurredAt":"2026-11-07T00:00:00Z"}"""
        assertEquals(202, webhook(event).statusCode())
        val queued = read("GET", queue, merchant).single()
        assertEquals("MERCHANT_PENDING", queued["status"].asText())
        assertEquals(setOf(2, 3), queued["lines"].map { it["quantity"].asInt() }.toSet())
        assertEquals("Plantain", queued["lines"].single { it["productId"].asText() == foodId }["optionLabel"].asText())
        assertTrue(Instant.parse(queued["packingDueAt"].asText()).isAfter(Instant.now()))
        val subOrderId = queued["id"].asText()
        val actionPath = "/api/merchant/sub-orders/$subOrderId"
        assertEquals(403, call("GET", "$actionPath?merchantId=$merchantId", otherMerchant).statusCode())
        assertEquals(403, call("POST", "$actionPath/accept", fixture.token, """{"merchantId":"$merchantId"}""").statusCode())
        assertEquals(403, call("POST", "$actionPath/accept", otherMerchant, """{"merchantId":"$merchantId"}""").statusCode())
        val foreignOrder = call("POST", "$actionPath/accept", otherMerchant, """{"merchantId":"$otherMerchantId"}""")
        assertEquals(403, foreignOrder.statusCode())
        assertEquals("merchant_scope_mismatch", json.readTree(foreignOrder.body()).path("code").asText())

        // Read-time server clock is intentionally fresh; all canonical business fields remain strict.
        fun canonicalMerchant(row: JsonNode) = persistentJson(row)
        fun replayAction(action: String, body: String): JsonNode {
            val results = (1..2).map { CompletableFuture.supplyAsync { call("POST", "$actionPath/$action", merchant, body) } }.map { it.join() }
            results.forEach { assertEquals(200, it.statusCode(), it.body()) }
            assertEquals(canonicalMerchant(json.readTree(results.first().body())), canonicalMerchant(json.readTree(results.last().body())))
            return json.readTree(results.first().body())
        }
        assertEquals("ACCEPTED", replayAction("accept", """{"merchantId":"$merchantId"}""")["status"].asText())
        assertEquals("PREPARING", replayAction("start-preparation", """{"merchantId":"$merchantId"}""")["status"].asText())
        val ready = replayAction("mark-packed", """{"merchantId":"$merchantId","packageCount":2}""")
        assertEquals("PACKED_READY", ready["status"].asText())
        assertEquals(2, ready["packageCount"].asInt())
        assertEquals(400, call("POST", "$actionPath/mark-packed", merchant, """{"merchantId":"$merchantId","packageCount":3}""").statusCode())
        val sla = read("GET", "$actionPath/sla?merchantId=$merchantId", merchant)
        assertEquals(queued["packingDueAt"], sla["packingDueAt"])
        val admin = fixtureToken("fixture-operations", RoleCode.ADMIN)
        assertEquals(canonicalMerchant(ready), canonicalMerchant(read("GET", actionPath, admin)))
        assertEquals(403, call("POST", "/api/delivery/missions/dispatch-ready", merchant).statusCode())
        val dispatched = call("POST", "/api/delivery/missions/dispatch-ready", admin)
        assertEquals(200, dispatched.statusCode(), dispatched.body())
        val mission = json.readTree(dispatched.body())["createdMissions"].single { it["merchantSubOrderId"].asText() == subOrderId }
        assertEquals(ready["orderId"].asText(), mission["orderId"].asText())
    }

    @Test
    fun homeJourneyUsesRealRoleAccountsExclusiveAcceptanceProofAndPersistedTracking() {
        val fixture = fixture()
        val savedAddress = addresses.findById(fixture.addressId).orElseThrow().also {
            it.streetHint = "Fixture entrance landmark"
            it.area = "Fixture destination district"
            addresses.save(it)
        }
        val merchantId = requireNotNull(products.findById(fixture.productId).orElseThrow().merchantId)
        val storefront = storefronts.saveAndFlush(MerchantStorefrontRecord(
            merchantId = merchantId, area = "Fixture pickup district", contactPhone = "+22890000001",
        ))
        val merchantUser = users.save(User(email = "merchant-${fixture.userId}@sequo.test", provider = AuthProvider.EMAIL,
            roles = mutableSetOf(RoleCode.MERCHANT_OWNER)))
        memberships.save(MerchantMembership(userId = requireNotNull(merchantUser.id), merchantId = merchantId, role = RoleCode.MERCHANT_OWNER))
        val merchant = jwt.generateAccessToken(UserSession(requireNotNull(merchantUser.id), merchantUser.email,
            AuthProvider.EMAIL, setOf(RoleCode.MERCHANT_OWNER), setOf(merchantId)))
        fun account(role: RoleCode): Pair<String, String> {
            val user = users.save(User(email = "${UUID.randomUUID()}@sequo.test", provider = AuthProvider.EMAIL, roles = mutableSetOf(role)))
            val id = requireNotNull(user.id)
            return id to jwt.generateAccessToken(UserSession(id, user.email, AuthProvider.EMAIL, setOf(role)))
        }
        val (adminId, admin) = account(RoleCode.ADMIN)
        val (riderOneId, riderOne) = account(RoleCode.COURIER)
        val (riderTwoId, riderTwo) = account(RoleCode.COURIER)
        val courierOne = couriers.save(CourierRecord(id = "courier-$riderOneId", userId = riderOneId, workforceType = "FREELANCER", vehicleType = "MOTO"))
        val courierTwo = couriers.save(CourierRecord(id = "courier-$riderTwoId", userId = riderTwoId, workforceType = "FREELANCER", vehicleType = "MOTO"))
        for (token in listOf(fixture.token, merchant, admin, riderOne, riderTwo)) {
            assertEquals(200, call("GET", "/api/auth/me", token).statusCode())
        }
        assertNotNull(users.findById(adminId).orElse(null))
        val submitted = call("POST", "/api/orders/checkouts", fixture.token, submitBody(fixture, quote(fixture)))
        assertEquals(202, submitted.statusCode(), submitted.body())
        val checkout = json.readTree(submitted.body())
        val checkoutId = checkout["checkoutId"].asText()
        assertEquals(202, webhook("""{"eventId":"journey-$checkoutId","checkoutId":"$checkoutId","paymentReference":"$checkoutId","amountCfa":${checkout["totalCfa"].asInt()},"currency":"XOF","status":"VALIDATED","occurredAt":"2026-11-07T00:00:00Z"}""").statusCode())
        val subOrder = read("GET", "/api/merchant/sub-orders?merchantId=$merchantId", merchant).single()
        val subId = subOrder["id"].asText()
        val orderId = subOrder["orderId"].asText()
        fun compareMerchantProgress(status: String) {
            val customer = read("GET", "/api/orders/$orderId", fixture.token)
            val buyerPart = customer["merchantSubOrders"].single()
            val vendorPart = read("GET", "/api/merchant/sub-orders/$subId?merchantId=$merchantId", merchant)
            assertEquals(status, buyerPart["status"].asText())
            assertFalse(customer["orderUnderReview"].asBoolean())
            assertEquals("NOT_RECORDED", customer["refundStatus"].asText())
            val pricing = customer["pricingSnapshot"]
            assertEquals(
                setOf("currency", "itemSubtotalCfa", "serviceFeeTotalCfa", "deliveryBaseFeeCfa",
                    "subscriptionDiscountCfa", "loyaltyDiscountCfa", "referralCreditAppliedCfa",
                    "welcomeCreditAppliedCfa", "customerDeliveryFeeCfa", "totalCfa"),
                pricing.fieldNames().asSequence().toSet(),
            )
            assertEquals(customer["order"]["totalCfa"].asInt(), pricing["totalCfa"].asInt())
            for (field in listOf("id", "merchantId", "publicReference", "status", "acceptedAt", "preparingAt", "packedReadyAt", "handedToCourierAt", "packageCount")) {
                assertEquals(vendorPart[field], buyerPart[field], field)
            }
            for (field in listOf("rejectionReason", "commissionCfa", "commissionRateBps", "merchantNetCfa", "lines", "packingDueAt")) {
                assertFalse(buyerPart.has(field), field)
            }
        }
        compareMerchantProgress("MERCHANT_PENDING")
        assertEquals(200, call("POST", "/api/merchant/sub-orders/$subId/accept", merchant, """{"merchantId":"$merchantId"}""").statusCode())
        compareMerchantProgress("ACCEPTED")
        assertEquals(200, call("POST", "/api/merchant/sub-orders/$subId/start-preparation", merchant, """{"merchantId":"$merchantId"}""").statusCode())
        compareMerchantProgress("PREPARING")
        assertEquals(200, call("POST", "/api/merchant/sub-orders/$subId/mark-packed", merchant, """{"merchantId":"$merchantId","packageCount":2}""").statusCode())
        compareMerchantProgress("PACKED_READY")
        val dispatched = call("POST", "/api/delivery/missions/dispatch-ready", admin)
        assertEquals(200, dispatched.statusCode(), dispatched.body())
        val mission = json.readTree(dispatched.body())["createdMissions"].single { it["orderId"].asText() == orderId }
        val missionId = mission["id"].asText()
        val deliveryCode = mission["deliveryCode"].asText()
        val queuePath = "/api/rider/missions?summary=true"
        assertTrue(read("GET", queuePath, riderOne).none { it["id"].asText() == missionId })
        assertEquals(403, call("GET", "/api/rider/missions/$missionId", riderOne).statusCode())
        assignAndOffer(missionId, admin, courierOne.id)
        val offered = read("GET", "/api/rider/missions/$missionId", riderOne)
        assertTrue(offered["homeDestination"].isNull)
        assertTrue(offered["pickupContactPhone"].isNull)
        val queueOffer = read("GET", queuePath, riderOne).single { it["id"].asText() == missionId }
        assertEquals("OFFERED_TO_COURIER", queueOffer["status"].asText())
        assertEquals("Fixture pickup district", queueOffer["pickupArea"].asText())
        assertEquals("Fixture pickup district", offered["pickupArea"].asText())
        val race = listOf(riderOne, riderTwo).map { token ->
            CompletableFuture.supplyAsync { token to call("POST", "/api/rider/missions/$missionId/accept", token) }
        }.map { it.join() }
        assertEquals(1, race.count { it.second.statusCode() == 200 })
        assertEquals(1, race.count { it.second.statusCode() == 400 })
        val winning = race.single { it.second.statusCode() == 200 }.first
        val losing = race.single { it.second.statusCode() != 200 }.first
        val winningId = if (winning == riderOne) riderOneId else riderTwoId
        val courierId = if (winning == riderOne) courierOne.id else courierTwo.id
        assertEquals(courierId, read("GET", "/api/rider/missions/$missionId", winning)["courierId"].asText())
        assertEquals(200, call("POST", "/api/rider/missions/$missionId/accept", winning).statusCode())
        assertEquals(403, call("GET", "/api/rider/missions/$missionId", losing).statusCode())
        assertEquals(403, call("GET", "/api/admin/web/deliveries", winning).statusCode())

        fun consistentState(expected: String) {
            val customer = read("GET", "/api/orders/$orderId", fixture.token)
            val leg = customer["deliveries"].single { it["deliveryCode"].asText() == deliveryCode }
            assertEquals(expected, leg["status"].asText())
            assertEquals(merchantId, leg["merchantId"].asText())
            assertFalse(leg.has("assignmentReason"))
            assertFalse(leg.has("assignmentWorkforceType"))
            assertTrue(!customer["deliveries"].toString().contains("proofMetadata"))
            assertTrue(!customer["deliveries"].toString().contains("phoneNumber"))
            val operations = read("GET", "/api/admin/web/deliveries", admin)["missions"].single { it["id"].asText() == missionId }
            assertEquals(expected, operations["status"].asText())
        }
        consistentState("ACCEPTED_BY_COURIER")
        val assignedResponse = call("GET", "/api/rider/missions/$missionId", winning)
        assertEquals(200, assignedResponse.statusCode())
        assertEquals("no-store", assignedResponse.headers().firstValue("Cache-Control").orElse(""))
        val assigned = json.readTree(assignedResponse.body())
        assertTrue(assigned["homeDestination"].isNull)
        assertTrue(assigned["pickupContactPhone"].asText() == storefront.contactPhone)
        assertEquals("Fixture pickup district", assigned["pickupArea"].asText())
        assertEquals(2, assigned["packageCount"].asInt())
        val queueResponse = call("GET", queuePath, winning)
        assertEquals(200, queueResponse.statusCode())
        assertEquals("no-store", queueResponse.headers().firstValue("Cache-Control").orElse(""))
        val activeQueueEntry = json.readTree(queueResponse.body()).single { it["id"].asText() == missionId }
        assertEquals("ACCEPTED_BY_COURIER", activeQueueEntry["status"].asText())
        assertTrue(activeQueueEntry["homeDestination"].isNull)
        assertTrue(activeQueueEntry["pickupContactPhone"].isNull)
        assertTrue(activeQueueEntry["dropoffArea"].asText().isNotBlank())
        assertEquals(2, activeQueueEntry["packageCount"].asInt())
        val legacyQueueEntry = read("GET", "/api/rider/missions", winning).single { it["id"].asText() == missionId }
        assertTrue(legacyQueueEntry["homeDestination"].isNull)
        assertTrue(legacyQueueEntry["pickupContactPhone"].isNull)
        assertTrue(read("GET", queuePath, losing).none { it["id"].asText() == missionId })
        val vendorPath = "/api/merchant/sub-orders/$subId?merchantId=$merchantId"
        val pickupPath = "/api/rider/missions/$missionId/pickup/complete"
        val packed = read("GET", vendorPath, merchant)
        assertEquals("PACKED_READY", packed["status"].asText())
        val packageReference = packed.path("publicReference").takeIf { it.isTextual } ?: packed.path("subOrderCode")
        assertTrue(packageReference.isTextual && packageReference.asText().isNotBlank())
        assertEquals(packageReference, assigned["merchantSubOrderReference"])
        val beforeMissionVersion = deliveryMissions.findById(missionId).orElseThrow().version
        val beforeVendorVersion = merchantSubOrders.findById(subId).orElseThrow().version
        val proof = "Merchant handed over two packages"
        val pickupInput = mapOf("proofMetadata" to proof, "receivedPackageCount" to 2, "idempotencyKey" to "pickup-$missionId")
        fun pickupInputBody(input: Map<String, Any>) = json.writeValueAsString(input)
        val pickupBody = pickupInputBody(pickupInput)
        assertPickupRejected("courier_scope_mismatch", call("POST", pickupPath, losing, pickupBody))
        assertPickupRejected("invalid_mission_transition", call("POST", pickupPath, winning,
            pickupInputBody(pickupInput - "proofMetadata")))
        assertPickupRejected("invalid_mission_transition", call("POST", pickupPath, winning,
            pickupInputBody(pickupInput + ("proofMetadata" to " "))))
        for (invalidCount in listOf(0, 1)) {
            assertPickupRejected("pickup_package_count_mismatch", call("POST", pickupPath, winning,
                pickupInputBody(pickupInput + ("receivedPackageCount" to invalidCount))))
        }
        assertEquals(beforeMissionVersion, deliveryMissions.findById(missionId).orElseThrow().version)
        assertNull(deliveryMissions.findById(missionId).orElseThrow().pickupAt)
        assertEquals(beforeVendorVersion, merchantSubOrders.findById(subId).orElseThrow().version)
        assertNull(merchantSubOrders.findById(subId).orElseThrow().handedToCourierAt)
        assertEquals(0, pickupReceiptCount(missionId))

        val pickups = List(2) {
            CompletableFuture.supplyAsync { call("POST", pickupPath, winning, pickupBody) }
        }.map { pending ->
            val response = pending.get(20, TimeUnit.SECONDS)
            assertEquals(200, response.statusCode())
            json.readTree(response.body())
        }
        consistentState("PICKED_UP_FROM_SELLER")
        compareMerchantProgress("HANDED_TO_COURIER")
        val destinationDetail = read("GET", "/api/rider/missions/$missionId", winning)
        val vendorHandoff = read("GET", vendorPath, merchant)
        val observed = read("GET", "/api/merchant/sub-orders/$subId/handoff?merchantId=$merchantId", merchant)
        assertEquals("HOME_DELIVERY", observed["mode"].asText())
        assertEquals("COLLECTED", observed["state"].asText())
        assertEquals(2, observed["packageCount"].asInt())
        assertEquals(vendorHandoff["publicReference"], observed["reference"])
        assertEquals(destinationDetail["publicReference"], observed["deliveryReference"])
        assertEquals(destinationDetail["pickupAt"], observed["collectedAt"])
        assertEquals(setOf("subOrderId", "merchantId", "mode", "state", "packageCount", "reference", "collectedAt", "deliveryReference"),
            observed.fieldNames().asSequence().toSet())
        assertEquals(403, call("GET", "/api/merchant/sub-orders/$subId/handoff?merchantId=$merchantId", fixture.token).statusCode())
        assertEquals("HANDED_TO_COURIER", vendorHandoff["status"].asText())
        assertEquals(2, vendorHandoff["packageCount"].asInt())
        assertEquals(vendorHandoff["handedToCourierAt"], destinationDetail["pickupAt"])
        assertEquals(winningId, destinationDetail["pickupProofActorId"].asText())
        assertEquals(proof, destinationDetail["pickupProofMetadata"].asText())
        pickups.forEach { assertEquals(destinationDetail["pickupAt"], it["pickupAt"]) }
        assertPickupRejected("idempotency_key_conflict", call("POST", pickupPath, winning,
            pickupInputBody(pickupInput + ("proofMetadata" to "Different pickup note"))))
        assertPickupRejected("idempotency_key_conflict", call("POST", pickupPath, winning,
            pickupInputBody(pickupInput + ("receivedPackageCount" to 1))))
        val vendorReplay = call("POST", "/api/merchant/sub-orders/$subId/handoff", merchant, """{"merchantId":"$merchantId"}""")
        assertEquals(200, vendorReplay.statusCode())
        assertEquals(vendorHandoff["handedToCourierAt"], json.readTree(vendorReplay.body())["handedToCourierAt"])
        assertEquals(beforeMissionVersion + 1, deliveryMissions.findById(missionId).orElseThrow().version)
        assertEquals(beforeVendorVersion + 1, merchantSubOrders.findById(subId).orElseThrow().version)
        assertEquals(1, pickupReceiptCount(missionId))
        val destination = destinationDetail["homeDestination"]
        assertEquals(fixture.addressId, destination["addressId"].asText())
        assertTrue(destination["phoneNumber"].asText() == savedAddress.phoneNumber)
        assertTrue(destination["streetHint"].asText() == savedAddress.streetHint)
        assertTrue(destination["latitude"].asDouble() == savedAddress.latitude)
        assertTrue(destination["longitude"].asDouble() == savedAddress.longitude)
        assertTrue(destinationDetail["pickupContactPhone"].isNull)
        val activeDestination = read("GET", "/api/rider/missions", winning).single { it["id"].asText() == missionId }
        assertTrue(activeDestination["homeDestination"].isObject)
        val coarseDestination = read("GET", queuePath, winning).single { it["id"].asText() == missionId }
        assertTrue(coarseDestination["homeDestination"].isNull)
        assertPrivateRiderRead(coarseDestination)
        assertTrue(destinationDetail["deliveryPinRequired"].asBoolean())
        assertTrue(coarseDestination["deliveryPinRequired"].asBoolean())
        assertEquals(403, call("GET", "/api/rider/missions/$missionId", losing).statusCode())
        val completionPath = "/api/rider/missions/$missionId/delivery/complete"
        val olderCompletionPath = "/api/delivery/missions/$missionId/deliver"
        val credentialPath = "/api/delivery/missions/$missionId/delivery-pin"
        val completionKey = "delivery-$missionId"
        val beforeDelivery = deliveryMissions.findById(missionId).orElseThrow()
        fun assertProofRejected(expected: String, response: HttpResponse<String>) {
            assertEquals(400, response.statusCode())
            assertEquals(expected, json.readTree(response.body())["code"].asText())
        }
        fun createManualPin(value: String): String {
            val response = call("POST", credentialPath, admin,
                """{"rawPin":"$value","expiresAt":"${Instant.now().plusSeconds(3600)}"}""")
            assertEquals(200, response.statusCode())
            return json.readTree(response.body())["id"].asText()
        }
        fun settledCourierCredits(): List<Int> = jdbc.queryForList(
            "select amount_cfa from settlement_ledger_entries where source_type = ? and source_id = ? and account = ?",
            Int::class.java, "DeliveryMission", missionId, "CourierPayable",
        ).map { requireNotNull(it) }
        val noteOnly = """{"proofMetadata":"Fixture note is not a recipient credential","idempotencyKey":"$completionKey"}"""
        for (endpoint in listOf(completionPath, olderCompletionPath)) {
            assertProofRejected("delivery_pin_required", call("POST", endpoint, winning, noteOnly))
        }
        val expiredPin = "833207"
        val validPin = "641357"
        val incorrectPin = "791628"
        val expiredId = createManualPin(expiredPin)
        jdbc.update("update delivery_pins set expires_at = ? where id = ?",
            Instant.now().minusSeconds(1).atOffset(java.time.ZoneOffset.UTC), expiredId)
        assertProofRejected("delivery_pin_expired", call("POST", completionPath, winning,
            """{"deliveryPin":"$expiredPin","idempotencyKey":"$completionKey"}"""))
        assertEquals(0, deliveryPins.findById(expiredId).orElseThrow().attemptCount)
        assertNull(deliveryPins.findById(expiredId).orElseThrow().usedAt)
        val validId = createManualPin(validPin)
        assertProofRejected("delivery_proof_contains_pin", call("POST", completionPath, winning,
            """{"deliveryPin":"$validPin","proofMetadata":"Fixture note repeats $validPin","idempotencyKey":"$completionKey"}"""))
        assertEquals(0, deliveryPins.findById(validId).orElseThrow().attemptCount)
        assertProofRejected("invalid_delivery_pin", call("POST", completionPath, winning,
            """{"deliveryPin":"$incorrectPin","idempotencyKey":"$completionKey"}"""))
        val pin = deliveryPins.findFirstByDeliveryMissionIdAndUsedAtIsNullOrderByCreatedAtDesc(missionId)
        assertNotNull(pin)
        assertEquals(1, pin.attemptCount)
        assertProofRejected("courier_scope_mismatch", call("POST", completionPath, losing,
            """{"deliveryPin":"$validPin","idempotencyKey":"other-delivery-$missionId"}"""))
        assertEquals(1, deliveryPins.findById(requireNotNull(pin.id)).orElseThrow().attemptCount)
        consistentState("PICKED_UP_FROM_SELLER")
        val retained = deliveryMissions.findById(missionId).orElseThrow()
        assertEquals(beforeDelivery.courierId, retained.courierId)
        assertEquals(beforeDelivery.version, retained.version)
        assertNull(retained.deliveredAt)
        assertNull(orders.findById(orderId).orElseThrow().returnWindowEndsAt)
        assertTrue(settledCourierCredits().isEmpty())
        val deliveryBody = """{"deliveryPin":"$validPin","idempotencyKey":"$completionKey"}"""
        val completions = listOf(completionPath, olderCompletionPath).map { endpoint ->
            CompletableFuture.supplyAsync { call("POST", endpoint, winning, deliveryBody) }
        }.map { it.join() }
        completions.forEach { assertEquals(200, it.statusCode(), it.body()) }
        consistentState("DELIVERED_TO_CUSTOMER")
        val journeyDetail = read("GET", "/api/delivery/missions/$missionId", admin)
        val journey = journeyDetail["journey"]
        assertTrue(journey["pickup"]["name"].asText().isNotBlank())
        assertTrue(journey["destination"]["area"].asText().contains("Fixture destination district"))
        assertEquals(setOf("area", "name"), journey["destination"].fieldNames().asSequence().toSet())
        val deliveryMilestones = journey["events"].map { it["kind"].asText() to it["at"] }
        assertEquals(
            listOf("CREATED" to journeyDetail["createdAt"], "ASSIGNED" to journeyDetail["assignedAt"],
                "ACCEPTED" to journeyDetail["acceptedAt"], "PICKED_UP" to journeyDetail["pickupAt"],
                "DELIVERED" to journeyDetail["deliveredAt"]),
            deliveryMilestones,
        )
        assertEquals(403, call("GET", "/api/delivery/missions/$missionId", fixture.token).statusCode())
        assertFalse(read("GET", "/api/delivery/missions/$missionId", winning).has("journey"))
        assertProofRejected("idempotency_key_conflict", call("POST", completionPath, winning,
            """{"deliveryPin":"$incorrectPin","idempotencyKey":"$completionKey"}"""))
        assertProofRejected("idempotency_key_conflict", call("POST", olderCompletionPath, winning,
            """{"deliveryPin":"$validPin","proofMetadata":"Changed fixture proof","idempotencyKey":"$completionKey"}"""))
        assertProofRejected("invalid_mission_transition", call("POST", completionPath, winning,
            """{"deliveryPin":"$validPin","idempotencyKey":"stale-delivery-$missionId"}"""))
        val consumed = deliveryPins.findById(requireNotNull(pin.id)).orElseThrow()
        assertEquals(2, consumed.attemptCount)
        val completedMission = deliveryMissions.findById(missionId).orElseThrow()
        assertEquals(winningId, completedMission.dropoffProofActorId)
        assertEquals(completedMission.deliveredAt, consumed.usedAt)
        completions.forEach { assertEquals(completedMission.deliveredAt, Instant.parse(json.readTree(it.body())["deliveredAt"].asText())) }
        val deliveredOrder = orders.findById(orderId).orElseThrow()
        assertEquals(completedMission.deliveredAt, deliveredOrder.deliveredAt)
        assertEquals(requireNotNull(deliveredOrder.deliveredAt).plusSeconds(72 * 3600), deliveredOrder.returnWindowEndsAt)
        for (type in listOf("DELIVERED", "RETURN_WINDOW_OPENED")) {
            assertEquals(1, jdbc.queryForObject("select count(*) from order_events where order_id = ? and event_type = ?",
                Int::class.java, orderId, type))
        }
        assertTrue(completedMission.courierFeeCfa > 0)
        assertEquals(listOf(completedMission.courierFeeCfa), settledCourierCredits())
        val history = read("GET", "/api/rider/missions", winning).single { it["id"].asText() == missionId }
        assertEquals("DELIVERED_TO_CUSTOMER", history["status"].asText())
        assertTrue(history["homeDestination"].isNull)
        assertTrue(history["pickupContactPhone"].isNull)
        val historicalDetail = read("GET", "/api/rider/missions/$missionId", winning)
        assertTrue(historicalDetail["homeDestination"].isNull)
        assertTrue(historicalDetail["pickupContactPhone"].isNull)
        val historySummary = read("GET", queuePath, winning).single { it["id"].asText() == missionId }
        for (closed in listOf(history, historicalDetail, historySummary)) {
            assertPrivateRiderRead(closed)
            assertEquals("CUSTOMER_ADDRESS", closed["destinationType"].asText())
            assertEquals(completedMission.deliveredAt, Instant.parse(closed["deliveredAt"].asText()))
            assertEquals(assigned["publicReference"], closed["publicReference"])
        }
        assertEquals(403, call("GET", "/api/rider/missions/$missionId", losing).statusCode())
        assertTrue(read("GET", queuePath, losing).none { it["id"].asText() == missionId })
        assertEquals("DELIVERED", read("GET", "/api/orders/$orderId", fixture.token)["order"]["orderStatus"].asText())
        assertEquals(400, call("POST", "/api/rider/missions/$missionId/pickup/complete", winning,
            """{"proofMetadata":"Stale pickup attempt","idempotencyKey":"stale-$missionId"}""").statusCode())
        assertEquals(404, call("GET", "/api/orders/$orderId", fixture().token).statusCode())
    }

    @Test
    fun riderPickupRejectsASubOrderThatIsNoLongerPacked() {
        val journey = paidPickedUp(autoPickup = false)
        assignAndOffer(journey.missionId, journey.admin, journey.courierId)
        val riderPath = "/api/rider/missions/${journey.missionId}"
        assertEquals(200, call("POST", "$riderPath/accept", journey.rider).statusCode())
        // A pre-existing dispatch can become stale while a device still displays its pickup screen.
        val stale = merchantSubOrders.findById(journey.subOrderId).orElseThrow()
        stale.status = MerchantSubOrderStatus.PREPARING
        stale.packedReadyAt = null
        val partVersion = merchantSubOrders.saveAndFlush(stale).version
        val missionVersion = deliveryMissions.findById(journey.missionId).orElseThrow().version

        assertPickupRejected("merchant_pickup_not_ready", call("POST", "$riderPath/pickup/complete", journey.rider,
            """{"proofMetadata":"Fixture pickup attempt","receivedPackageCount":2,"idempotencyKey":"stale-${journey.missionId}"}"""))
        val part = read("GET", "/api/merchant/sub-orders/${journey.subOrderId}?merchantId=${journey.vendorId}", journey.vendor)
        assertEquals("PREPARING", part["status"].asText())
        assertTrue(part["handedToCourierAt"].isNull)
        assertEquals(partVersion, merchantSubOrders.findById(journey.subOrderId).orElseThrow().version)
        val mission = read("GET", riderPath, journey.rider)
        assertEquals("ACCEPTED_BY_COURIER", mission["status"].asText())
        assertEquals(journey.courierId, mission["courierId"].asText())
        assertTrue(mission["pickupAt"].isNull)
        assertEquals(missionVersion, deliveryMissions.findById(journey.missionId).orElseThrow().version)
        assertEquals(0, pickupReceiptCount(journey.missionId))
    }

    @Test
    fun reportedLegacyHandoffKeepsItsTimestampWhenTheRiderRetriesAfterALostResponse() {
        val journey = paidPickedUp(autoPickup = false)
        assignAndOffer(journey.missionId, journey.admin, journey.courierId)
        val riderPath = "/api/rider/missions/${journey.missionId}"
        val vendorPath = "/api/merchant/sub-orders/${journey.subOrderId}"
        assertEquals(200, call("POST", "$riderPath/accept", journey.rider).statusCode())
        val handedOff = call("POST", "$vendorPath/handoff", journey.vendor, """{"merchantId":"${journey.vendorId}"}""")
        assertEquals(409, handedOff.statusCode())
        val legacyPart = merchantSubOrders.findById(journey.subOrderId).orElseThrow()
        legacyPart.status = MerchantSubOrderStatus.HANDED_TO_COURIER
        legacyPart.handedToCourierAt = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS)
        merchantSubOrders.saveAndFlush(legacyPart)
        val before = read("GET", "$vendorPath?merchantId=${journey.vendorId}", journey.vendor)
        assertEquals("HANDED_TO_COURIER", before["status"].asText())
        assertTrue(before["handedToCourierAt"].isTextual)
        val vendorVersion = merchantSubOrders.findById(journey.subOrderId).orElseThrow().version
        val missionVersion = deliveryMissions.findById(journey.missionId).orElseThrow().version

        val pickupPath = "$riderPath/pickup/complete"
        val proof = "Fixture pickup note after Vendor handoff"
        val key = "pickup-${journey.missionId}"
        val body = """{"proofMetadata":"$proof","receivedPackageCount":2,"idempotencyKey":"$key"}"""
        val committed = CompletableFuture<Int>()
        val releaseResponse = CountDownLatch(1)
        val responseProxy = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        responseProxy.createContext("/pickup") { exchange ->
            try {
                committed.complete(call("POST", pickupPath, journey.rider, body).statusCode())
                releaseResponse.await(20, TimeUnit.SECONDS)
            } catch (failure: Exception) {
                committed.completeExceptionally(failure)
            } finally {
                exchange.close()
            }
        }
        responseProxy.start()
        try {
            val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${responseProxy.address.port}/pickup"))
                .POST(HttpRequest.BodyPublishers.noBody()).build()
            val response = client.sendAsync(request, HttpResponse.BodyHandlers.discarding())
            assertEquals(200, committed.get(20, TimeUnit.SECONDS))
            assertFailsWith<TimeoutException> { response.get(50, TimeUnit.MILLISECONDS) }
            response.cancel(true)
        } finally {
            releaseResponse.countDown()
            responseProxy.stop(0)
        }

        val stored = read("GET", riderPath, journey.rider)
        val replay = call("POST", pickupPath, journey.rider, body)
        assertEquals(200, replay.statusCode())
        val replayed = json.readTree(replay.body())
        assertEquals("PICKED_UP_FROM_SELLER", stored["status"].asText())
        assertEquals(journey.courierId, stored["courierId"].asText())
        assertEquals(stored["pickupAt"], replayed["pickupAt"])
        assertEquals(proof, replayed["pickupProofMetadata"].asText())
        val legacyReplay = call("POST", pickupPath, journey.rider, """{"proofMetadata":"$proof","idempotencyKey":"$key"}""")
        assertEquals(200, legacyReplay.statusCode())
        assertEquals(stored["pickupAt"], json.readTree(legacyReplay.body())["pickupAt"])
        val after = read("GET", "$vendorPath?merchantId=${journey.vendorId}", journey.vendor)
        assertEquals(before["handedToCourierAt"], after["handedToCourierAt"])
        assertEquals("HANDED_TO_COURIER", after["status"].asText())
        assertEquals(2, after["packageCount"].asInt())
        assertEquals(vendorVersion, merchantSubOrders.findById(journey.subOrderId).orElseThrow().version)
        assertEquals(missionVersion + 1, deliveryMissions.findById(journey.missionId).orElseThrow().version)
        assertEquals(1, pickupReceiptCount(journey.missionId))
    }

    @Test
    fun riderPickupRecordsTheMissingTimestampForAnOlderVendorHandoff() {
        val journey = paidPickedUp(autoPickup = false)
        assignAndOffer(journey.missionId, journey.admin, journey.courierId)
        val riderPath = "/api/rider/missions/${journey.missionId}"
        assertEquals(200, call("POST", "$riderPath/accept", journey.rider).statusCode())
        val legacy = merchantSubOrders.findById(journey.subOrderId).orElseThrow()
        legacy.status = MerchantSubOrderStatus.HANDED_TO_COURIER
        assertNull(legacy.handedToCourierAt)
        val vendorVersion = merchantSubOrders.saveAndFlush(legacy).version

        val pickup = call("POST", "$riderPath/pickup/complete", journey.rider,
            """{"proofMetadata":"Proof for an older handoff","receivedPackageCount":2,"idempotencyKey":"pickup-${journey.missionId}"}""")
        assertEquals(200, pickup.statusCode())
        val rider = read("GET", riderPath, journey.rider)
        val vendor = read("GET", "/api/merchant/sub-orders/${journey.subOrderId}?merchantId=${journey.vendorId}", journey.vendor)
        assertEquals("PICKED_UP_FROM_SELLER", rider["status"].asText())
        assertEquals("HANDED_TO_COURIER", vendor["status"].asText())
        assertTrue(vendor["handedToCourierAt"].isTextual)
        assertEquals(rider["pickupAt"], vendor["handedToCourierAt"])
        assertEquals(vendorVersion + 1, merchantSubOrders.findById(journey.subOrderId).orElseThrow().version)
    }

    @Test
    fun delayedAssignmentDoesNotExpireFreshOfferAndExpiredOfferKeepsRecipientPrivate() {
        val journey = paidPickedUp(autoPickup = false)
        val missionId = journey.missionId
        val path = "/api/rider/missions/$missionId"
        val courierUserId = read("GET", "/api/auth/me", journey.rider)["id"].asText()
        val courierId = requireNotNull(couriers.findByUserId(courierUserId)).id
        assertEquals(200, call("POST", "/api/delivery/missions/$missionId/assign", journey.admin,
            """{"courierId":"$courierId"}""").statusCode())
        val waiting = deliveryMissions.findById(missionId).orElseThrow()
        waiting.assignedAt = Instant.now().minusSeconds(3600)
        waiting.updatedAt = requireNotNull(waiting.assignedAt)
        deliveryMissions.saveAndFlush(waiting)
        assertEquals(200, call("POST", "/api/delivery/missions/$missionId/offer", journey.admin).statusCode())
        val queuePath = "/api/rider/missions?summary=true"

        fun expireAt(evaluatedAt: Instant): JsonNode {
            val response = call("POST", "/api/delivery/missions/expire-stale", journey.admin,
                """{"evaluatedAt":"$evaluatedAt","offerTimeoutMinutes":20,"pickupTimeoutMinutes":1440,"limit":100}""")
            assertEquals(200, response.statusCode(), "Expiry response code: ${json.readTree(response.body()).path("code").asText()}")
            return json.readTree(response.body())
        }
        val future = call("POST", "/api/delivery/missions/expire-stale", journey.admin,
            """{"evaluatedAt":"${Instant.now().plusSeconds(1200)}"}""")
        assertEquals(400, future.statusCode())
        assertTrue(expireAt(Instant.now()).none { it["id"].asText() == missionId })
        assertTrue(read("GET", queuePath, journey.rider).any {
            it["id"].asText() == missionId && it["status"].asText() == "OFFERED_TO_COURIER"
        })
        val agedOffer = deliveryMissions.findById(missionId).orElseThrow()
        agedOffer.updatedAt = Instant.now().minusSeconds(1201)
        deliveryMissions.saveAndFlush(agedOffer)
        assertTrue(expireAt(Instant.now()).any { it["id"].asText() == missionId })
        val expiredQueueEntry = read("GET", queuePath, journey.rider).single { it["id"].asText() == missionId }
        assertEquals("PROBLEM_REPORTED", expiredQueueEntry["status"].asText())
        assertTrue(expiredQueueEntry["homeDestination"].isNull)
        val expiredDetail = read("GET", path, journey.rider)
        assertEquals("PROBLEM_REPORTED", expiredDetail["status"].asText())
        assertTrue(expiredDetail["homeDestination"].isNull)
        assertTrue(expiredDetail["acceptedAt"].isNull)
        val beforeRejectedClaim = deliveryMissions.findById(missionId).orElseThrow()
        assertEquals(400, call("POST", "$path/accept", journey.rider).statusCode())
        val afterRejectedClaim = deliveryMissions.findById(missionId).orElseThrow()
        assertEquals(beforeRejectedClaim.version, afterRejectedClaim.version)
        assertEquals(courierId, afterRejectedClaim.courierId)
        assertNull(afterRejectedClaim.acceptedAt)
        val dispatchDetail = read("GET", "/api/delivery/missions/$missionId", journey.admin)
        assertEquals(expiredDetail["status"], dispatchDetail["status"])
        assertEquals(expiredDetail["courierId"], dispatchDetail["courierId"])
        assertTrue(dispatchDetail["acceptedAt"].isNull)
    }

    @Test
    fun approvedTwoMerchantGroupingRequiresSequoReceiptsAndCreatesOneFinalDispatch() {
        val customer = fixture()
        val second = fixture()
        val merchantIds = listOf(customer, second).map { requireNotNull(products.findById(it.productId).orElseThrow().merchantId) }
        fun account(role: RoleCode, merchantId: String? = null): Pair<String, String> {
            val user = users.save(User(email = "grouped-${UUID.randomUUID()}@fixture.invalid", provider = AuthProvider.EMAIL, roles = mutableSetOf(role)))
            val id = requireNotNull(user.id)
            if (merchantId != null) memberships.save(MerchantMembership(userId = id, merchantId = merchantId, role = role))
            return id to jwt.generateAccessToken(UserSession(id, user.email, AuthProvider.EMAIL, setOf(role), setOfNotNull(merchantId)))
        }
        val merchantAccounts = merchantIds.map { account(RoleCode.MERCHANT_OWNER, it) }
        val (operatorId, operator) = account(RoleCode.ADMIN)
        val riderAccounts = (1..2).map { account(RoleCode.COURIER) }
        val courierRecords = riderAccounts.map { (id, _) -> couriers.save(CourierRecord("courier-$id", userId = id, workforceType = "FREELANCER", vehicleType = "MOTO")) }
        for (token in merchantAccounts.map { it.second } + riderAccounts.map { it.second } + operator) {
            assertEquals(200, call("GET", "/api/auth/me", token).statusCode())
        }
        assertEquals(200, call("PUT", "/api/cart/items", customer.token, """{"productId":"${second.productId}","quantity":3}""").statusCode())
        val submitted = call("POST", "/api/orders/checkouts", customer.token, submitBody(customer, quote(customer)))
        assertEquals(202, submitted.statusCode(), submitted.body())
        val checkout = json.readTree(submitted.body()); val checkoutId = checkout["checkoutId"].asText()
        assertEquals(202, webhook("""{"eventId":"grouped-$checkoutId","checkoutId":"$checkoutId","paymentReference":"$checkoutId","amountCfa":${checkout["totalCfa"].asInt()},"currency":"XOF","status":"VALIDATED","occurredAt":"${Instant.now()}"}""").statusCode())
        val orderId = requireNotNull(orders.findByCheckoutId(checkoutId)?.id)
        val parts = merchantIds.mapIndexed { index, merchantId ->
            read("GET", "/api/merchant/sub-orders?merchantId=$merchantId", merchantAccounts[index].second).single { it["orderId"].asText() == orderId }
        }
        assertEquals(listOf(2, 3), parts.map { it["lines"].single()["quantity"].asInt() })
        val cooperativeCreate = call("POST", "/api/admin/cooperatives", operator,
            """{"code":"COOP-${UUID.randomUUID()}","name":"Two fixture merchants","city":"Lomé","ownerMerchantId":"${merchantIds.first()}"}""")
        assertEquals(200, cooperativeCreate.statusCode(), cooperativeCreate.body())
        val cooperativeId = json.readTree(cooperativeCreate.body())["id"].asText()
        val memberAdded = call("POST", "/api/admin/cooperatives/$cooperativeId/members", operator,
            """{"merchantId":"${merchantIds.last()}"}""")
        assertEquals(200, memberAdded.statusCode(), memberAdded.body())
        val reviewPath = "/api/admin/cooperatives/$cooperativeId/review"
        val review = """{"status":"APPROVED","reason":"SEQUO validated both fixture merchants"}"""
        for (token in listOf(customer.token, merchantAccounts.first().second, riderAccounts.first().second)) {
            assertEquals(403, call("POST", reviewPath, token, review).statusCode())
        }
        val manifestId = "grouped-$orderId"
        val path = "/api/consolidations/$manifestId"
        val groupBody = """{"manifestId":"$manifestId","orderId":"$orderId","cooperativeId":"$cooperativeId","customerId":"${second.userId}","sellerPackages":[{"subOrderId":"forged-sub-order","merchantId":"forged-merchant","packageCount":99,"ready":true,"collected":true}]}"""
        assertEquals(400, call("POST", "/api/consolidations", operator, groupBody).statusCode())
        for (token in listOf(customer.token, merchantAccounts.first().second, riderAccounts.first().second)) {
            assertEquals(403, call("POST", "/api/consolidations", token, groupBody).statusCode())
        }
        val secondPartId = parts.last()["id"].asText()
        assertEquals(403, call("GET", "/api/merchant/sub-orders/$secondPartId", merchantAccounts.first().second).statusCode())
        assertEquals(403, call("POST", "/api/merchant/sub-orders/$secondPartId/accept", merchantAccounts.first().second,
            """{"merchantId":"${merchantIds.last()}"}""").statusCode())
        val foreignPart = call("POST", "/api/merchant/sub-orders/$secondPartId/accept", merchantAccounts.first().second,
            """{"merchantId":"${merchantIds.first()}"}""")
        assertEquals(403, foreignPart.statusCode())
        assertEquals("merchant_scope_mismatch", json.readTree(foreignPart.body()).path("code").asText())
        val firstHandoffPath = "/api/merchant/sub-orders/${parts.first()["id"].asText()}/handoff?merchantId=${merchantIds.first()}"
        for ((index, part) in parts.withIndex()) {
            val subId = part["id"].asText(); val merchantId = merchantIds[index]; val token = merchantAccounts[index].second
            for (action in listOf("accept", "start-preparation", "mark-packed")) {
                val count = if (action == "mark-packed") ",\"packageCount\":${index + 1}" else ""
                val response = call("POST", "/api/merchant/sub-orders/$subId/$action", token, """{"merchantId":"$merchantId"$count}""")
                assertEquals(200, response.statusCode(), response.body())
            }
            val waiting = read("GET", firstHandoffPath, merchantAccounts.first().second)
            assertEquals("WAITING_FOR_CONSOLIDATION", waiting["state"].asText())
            assertEquals("SEQUO_CONSOLIDATION", waiting["mode"].asText())
            assertEquals(1, waiting["packageCount"].asInt())
            if (index == 0) {
                assertEquals("WAITING_FOR_OTHER_PACKAGES", waiting["reasonCode"].asText())
                val tracking = read("GET", "/api/orders/$orderId", customer.token)
                assertEquals("ACCEPTED_FOR_FULFILLMENT", tracking["order"]["orderStatus"].asText())
                assertEquals(setOf("PACKED_READY", "MERCHANT_PENDING"), tracking["merchantSubOrders"].map { it["status"].asText() }.toSet())
                assertTrue(tracking["deliveries"].isEmpty)
                assertFalse(tracking["orderUnderReview"].asBoolean())
            } else assertFalse(waiting.hasNonNull("reasonCode"))
        }
        assertEquals(400, call("POST", "/api/consolidations", operator, groupBody).statusCode())
        val awaitingApproval = readPost("/api/delivery/missions/dispatch-ready?limit=200", operator)
        assertTrue(awaitingApproval["createdMissions"].none { it["orderId"].asText() == orderId })
        assertEquals(2, awaitingApproval["skippedSubOrders"].count {
            it["orderId"].asText() == orderId && it["reason"].asText() == "awaiting_consolidation_approval"
        })
        val rejected = call("POST", reviewPath, operator, """{"status":"REJECTED","reason":"Second merchant needs verification"}""")
        assertEquals(200, rejected.statusCode(), rejected.body())
        assertEquals("REJECTED", json.readTree(rejected.body())["status"].asText())
        assertEquals(400, call("POST", "/api/consolidations", operator, groupBody).statusCode())
        val approved = call("POST", reviewPath, operator, review)
        assertEquals(200, approved.statusCode(), approved.body())
        assertEquals(operatorId, json.readTree(approved.body())["reviewedByUserId"].asText())
        assertEquals(listOf("REJECTED", "APPROVED"), json.readTree(approved.body())["history"].map { it["action"].asText() })
        assertTrue(json.readTree(approved.body())["history"].all { it["actorUserId"].asText() == operatorId })
        val repeatedReview = call("POST", reviewPath, operator, review)
        assertEquals(200, repeatedReview.statusCode(), repeatedReview.body())
        assertPersistentJsonEquals(json.readTree(approved.body()), json.readTree(repeatedReview.body()))
        val grouped = call("POST", "/api/consolidations", operator, groupBody)
        assertEquals(200, grouped.statusCode(), grouped.body())
        val manifest = json.readTree(grouped.body())
        val uiRetry = call("POST", "/api/consolidations", operator,
            """{"manifestId":"retry-$manifestId","orderId":"$orderId","cooperativeId":"$cooperativeId"}""")
        assertEquals(200, uiRetry.statusCode(), uiRetry.body())
        assertEquals(manifestId, json.readTree(uiRetry.body())["manifestId"].asText())
        assertPersistentJsonEquals(manifest, json.readTree(uiRetry.body()))
        assertEquals(customer.userId, manifest["customerId"].asText())
        assertEquals(operatorId, manifest["approvedByUserId"].asText())
        assertEquals(parts.map { it["id"].asText() }.toSet(), manifest["sellerPackages"].map { it["subOrderId"].asText() }.toSet())
        assertEquals(setOf(1, 2), manifest["sellerPackages"].map { it["packageCount"].asInt() }.toSet())
        assertTrue(manifest["sellerPackages"].all { !it["collected"].asBoolean() })
        val ownReadyPath = "$path/seller-packages/${parts.first()["id"].asText()}/ready"
        val ownReady = call("POST", ownReadyPath, merchantAccounts.first().second, """{"merchantId":"${merchantIds.first()}"}""")
        assertEquals(200, ownReady.statusCode(), ownReady.body())
        val ownAcknowledgement = json.readTree(ownReady.body())
        assertEquals(merchantIds.first(), ownAcknowledgement["sellerPackages"].single()["merchantId"].asText())
        assertFalse(ownAcknowledgement.has("customerId"))
        assertFalse(ownAcknowledgement.has("history"))
        assertEquals(400, call("POST", "$path/seller-packages/$secondPartId/ready", merchantAccounts.first().second,
            """{"merchantId":"${merchantIds.first()}"}""").statusCode())
        assertEquals(403, call("POST", "$path/seller-packages/$secondPartId/ready", merchantAccounts.first().second,
            """{"merchantId":"${merchantIds.last()}"}""").statusCode())
        assertEquals(403, call("GET", path, second.token).statusCode())
        assertEquals("GroupedSequo", read("GET", "/api/orders/$orderId", customer.token)["order"]["route"].asText())
        val finalPath = "$path/dispatch-final-package"
        val finalBody = """{"customerDeliveryFeeCfa":1,"courierFeeCfa":400}"""
        assertEquals(400, call("POST", finalPath, operator, finalBody).statusCode())
        assertEquals(400, call("POST", "$path/transitions", operator, """{"event":"SequoCollectsAllPackages"}""").statusCode())
        assertEquals(400, call("POST", "$path/transitions", operator, """{"event":"SequoCreatesFinalPackage","finalPackageId":"sealed-$orderId"}""").statusCode())
        val dispatch = readPost("/api/delivery/missions/dispatch-ready?limit=200", operator)
        val collections = dispatch["createdMissions"].filter { it["orderId"].asText() == orderId }.associateBy { it["merchantSubOrderId"].asText() }
        assertEquals(2, collections.size)
        val customerOrderPath = "/api/orders/$orderId"
        fun verifyInProgress(deliveryCode: String, status: String): JsonNode {
            val tracking = read("GET", customerOrderPath, customer.token)
            val order = tracking["order"]
            assertEquals("ACCEPTED_FOR_FULFILLMENT", order["orderStatus"].asText())
            assertTrue(order["deliveredAt"].isNull)
            assertTrue(order["returnWindowEndsAt"].isNull)
            return tracking["deliveries"].single { it["deliveryCode"].asText() == deliveryCode }.also {
                assertEquals(status, it["status"].asText())
                assertTrue(it["deliveredAt"].isNull)
            }
        }

        val fixtureSiteSettings = mapOf<String, Any>(
            "name" to "Fixture consolidation receiving counter",
            "street-address" to "Fixture receiving street",
            "neighborhood" to "Fixture receiving area",
            "city" to "Fixture city",
            "landmark" to "Fixture counter",
            "latitude" to 0.015,
            "longitude" to 0.025,
        )
        fun withReceivingSite(properties: Map<String, Any> = fixtureSiteSettings, verify: () -> Unit) {
            val sourceName = "rider-consolidation-receiving-site-fixture"
            val settings = properties.mapKeys { (key, _) -> "sequo.consolidation.receiving-site.$key" }
            modeEnvironment.propertySources.addFirst(org.springframework.core.env.MapPropertySource(sourceName, settings))
            try {
                verify()
            } finally {
                modeEnvironment.propertySources.remove(sourceName)
            }
        }

        for ((index, part) in parts.withIndex()) {
            val subId = part["id"].asText(); val mission = requireNotNull(collections[subId]); val missionId = mission["id"].asText()
            val deliveryCode = mission["deliveryCode"].asText()
            val rider = riderAccounts[index].second; val receiptPath = "$path/seller-packages/$subId/collected"
            val riderPath = "/api/rider/missions/$missionId"
            val receipt = """{"metadata":"SEQUO operator received merchant ${index + 1} packages"}"""
            assertEquals("SEQUO_CONSOLIDATION", mission["destinationType"].asText())
            assertEquals(400, call("POST", receiptPath, operator, receipt).statusCode())
            assertEquals(200, call("POST", "/api/delivery/missions/$missionId/assign", operator, """{"courierId":"${courierRecords[index].id}"}""").statusCode())
            assertEquals(200, call("POST", "/api/delivery/missions/$missionId/offer", operator).statusCode())
            withReceivingSite {
                assertTrue(read("GET", riderPath, rider)["consolidationReceipt"].isNull)
            }
            assertEquals(200, call("POST", "$riderPath/accept", rider).statusCode())
            assertTrue(read("GET", riderPath, rider)["consolidationReceipt"].isNull)
            assertEquals(400, call("POST", receiptPath, operator, receipt).statusCode())
            val pickup = """{"proofMetadata":"Merchant ${index + 1} released its package","idempotencyKey":"collection-$missionId"}"""
            repeat(2) { assertEquals(200, call("POST", "/api/rider/missions/$missionId/pickup/complete", rider, pickup).statusCode()) }
            val inTransit = read("GET", path, operator)
            assertFalse(inTransit["sellerPackages"].single { it["subOrderId"].asText() == subId }["collected"].asBoolean())
            assertEquals("ReadyForSequoPickup", inTransit["status"].asText())
            assertEquals(riderAccounts[index].first, inTransit["history"].single { it["action"].asText() == "COURIER_PICKUP:$subId" }["actorUserId"].asText())
            val riderRead = read("GET", "/api/rider/missions/$missionId", rider)
            assertEquals("MERCHANT", riderRead["pickupSource"].asText())
            assertEquals("SEQUO consolidation", riderRead["dropoffName"].asText())
            assertTrue(riderRead["homeDestination"].isNull)
            val waitingReceipt = riderRead["consolidationReceipt"]
            assertTrue(waitingReceipt["awaitingOperationsReceipt"].asBoolean())
            assertEquals(riderRead["merchantSubOrderReference"], waitingReceipt["packageReference"])
            assertTrue(waitingReceipt["packageReference"].isTextual)
            assertTrue(waitingReceipt["receivingSite"].isNull)
            val beforeReceipt = verifyInProgress(deliveryCode, "PICKED_UP_FROM_SELLER")
            assertEquals("On the way to SEQUO consolidation", beforeReceipt["currentStep"].asText())
            withReceivingSite {
                val site = read("GET", riderPath, rider)["consolidationReceipt"]["receivingSite"]
                assertTrue(site["streetAddress"].asText() == fixtureSiteSettings["street-address"])
                assertTrue(site["neighborhood"].asText() == fixtureSiteSettings["neighborhood"])
                assertTrue(site["landmark"].asText() == fixtureSiteSettings["landmark"])
                assertEquals(0.015, site["latitude"].asDouble())
                assertEquals(0.025, site["longitude"].asDouble())
                val summary = read("GET", "/api/rider/missions?summary=true", rider).single { it["id"].asText() == missionId }
                assertTrue(summary["consolidationReceipt"].isNull)
                assertEquals(403, call("GET", riderPath, riderAccounts[1 - index].second).statusCode())
            }
            assertEquals(400, call("POST", receiptPath, operator, """{"metadata":" "}""").statusCode())
            assertEquals("PICKED_UP_FROM_SELLER", read("GET", riderPath, rider)["status"].asText())
            val unsupportedDelivery = call("POST", "/api/rider/missions/$missionId/delivery/complete", rider,
                """{"proofMetadata":"Cannot act as customer handoff","idempotencyKey":"wrong-final-$missionId"}""")
            assertEquals(400, unsupportedDelivery.statusCode())
            assertEquals("unsupported_delivery_destination", json.readTree(unsupportedDelivery.body())["code"].asText())
            for (token in listOf(rider, merchantAccounts[index].second, customer.token)) assertEquals(403, call("POST", receiptPath, token, receipt).statusCode())
            repeat(2) { assertEquals(200, call("POST", receiptPath, operator, receipt).statusCode()) }
            val receiptEvent = read("GET", path, operator)["history"].single { it["action"].asText() == "SEQUO_RECEIPT:$subId" }
            withReceivingSite {
                val receiptJourney = read("GET", "/api/delivery/missions/$missionId", operator)["journey"]
                val receiptMilestone = receiptJourney["events"].last()
                assertEquals("RECEIVED_BY_SEQUO", receiptMilestone["kind"].asText())
                assertEquals(receiptEvent["createdAt"], receiptMilestone["at"])
                assertEquals("SEQUO", receiptMilestone["place"]["name"].asText())
                assertEquals(fixtureSiteSettings["name"], receiptJourney["destination"]["name"].asText())
                assertFalse(receiptJourney.toString().contains("Fixture receiving street"))
            }
            val collected = read("GET", "/api/rider/missions/$missionId", rider)
            assertEquals("HANDED_TO_SEQUO", collected["status"].asText())
            assertEquals(operatorId, deliveryMissions.findById(missionId).orElseThrow().dropoffProofActorId)
            val received = verifyInProgress(deliveryCode, "HANDED_TO_SEQUO")
            assertEquals(merchantIds[index], received["merchantId"].asText())
            assertFalse(received.has("assignmentReason"))
            assertEquals("Received by SEQUO for consolidation", received["currentStep"].asText())
            assertEquals(collected["updatedAt"], received["updatedAt"])
            val summaryPath = "/api/rider/missions?summary=true"
            val receiptHistory = read("GET", summaryPath, rider).single { it["id"].asText() == missionId }
            for (closed in listOf(collected, receiptHistory)) {
                assertPrivateRiderRead(closed)
                assertEquals("SEQUO_CONSOLIDATION", closed["destinationType"].asText())
                assertEquals(received["updatedAt"], closed["updatedAt"])
                assertEquals(riderRead["publicReference"], closed["publicReference"])
            }
            val otherRider = riderAccounts[1 - index].second
            assertEquals(403, call("GET", riderPath, otherRider).statusCode())
            assertTrue(read("GET", summaryPath, otherRider).none { it["id"].asText() == missionId })
            withReceivingSite {
                val confirmed = read("GET", riderPath, rider)["consolidationReceipt"]
                assertFalse(confirmed["awaitingOperationsReceipt"].asBoolean())
                assertEquals(waitingReceipt["packageReference"], confirmed["packageReference"])
                assertTrue(confirmed["receivingSite"].isNull)
            }
            assertEquals(400, call("POST", finalPath, operator, finalBody).statusCode())
        }
        val custody = read("GET", path, operator)
        assertEquals("InSequoCustody", custody["status"].asText())
        assertTrue(custody["sellerPackages"].all { it["collected"].asBoolean() })
        assertEquals(2, custody["history"].count { it["action"].asText().startsWith("SEQUO_RECEIPT:") && it["actorUserId"].asText() == operatorId })
        assertEquals(200, call("POST", "$path/transitions", operator, """{"event":"SequoCreatesFinalPackage","finalPackageId":"sealed-$orderId"}""").statusCode())
        val finalDispatches = (1..2).map { CompletableFuture.supplyAsync { call("POST", finalPath, operator, finalBody) } }.map { it.join() }
        finalDispatches.forEach { assertEquals(200, it.statusCode(), it.body()) }
        val finalResults = finalDispatches.map { json.readTree(it.body()) }
        val finalMissionId = finalResults.first()["mission"]["id"].asText()
        val finalDeliveryCode = finalResults.first()["mission"]["deliveryCode"].asText()
        val pendingFinal = verifyInProgress(finalDeliveryCode, "CREATED")
        assertFalse(pendingFinal.has("merchantId"))
        val reloadedCustomer = read("GET", "/api/orders", customer.token).single { it["order"]["id"].asText() == orderId }
        assertEquals(2, reloadedCustomer["deliveries"].count { it["status"].asText() == "HANDED_TO_SEQUO" })
        assertEquals("ACCEPTED_FOR_FULFILLMENT", reloadedCustomer["order"]["orderStatus"].asText())
        assertEquals(setOf(finalMissionId), finalResults.map { it["mission"]["id"].asText() }.toSet())
        assertEquals(setOf(false, true), finalResults.map { it["alreadyDispatched"].asBoolean() }.toSet())
        assertEquals(3, deliveryMissions.findByOrderIdOrderByCreatedAtAsc(orderId).size)
        val emptyDispatchRetry = call("POST", finalPath, operator, "{}")
        assertEquals(200, emptyDispatchRetry.statusCode(), emptyDispatchRetry.body())
        assertEquals(finalMissionId, json.readTree(emptyDispatchRetry.body())["mission"]["id"].asText())
        assertTrue(json.readTree(emptyDispatchRetry.body())["alreadyDispatched"].asBoolean())
        val reloaded = read("GET", path, operator)
        assertEquals("Dispatched", reloaded["status"].asText())
        assertEquals(1, reloaded["history"].count { it["action"].asText() == "FINAL_DISPATCH" && it["actorUserId"].asText() == operatorId })
        assertEquals(operatorId, reloaded["history"].single { it["action"].asText() == "SequoCreatesFinalPackage" }["actorUserId"].asText())
        val rider = riderAccounts.first().second
        val finalRoute = "/api/rider/missions/$finalMissionId"
        val handoffPath = "$path/final-package-handoff"
        val finalCourierId = courierRecords.first().id
        val physicalProof = "Fixture operator checked the sealed package and the assigned rider."
        fun dispatchFinalRider(stage: String): JsonNode {
            assignAndOffer(finalMissionId, operator, finalCourierId, "$finalMissionId-$stage")
            val offer = read("GET", finalRoute, rider)
            assertTrue(offer["operatorPickupRequired"].asBoolean())
            assertTrue(offer["pickupReference"].isNull)
            assertEquals(200, call("POST", "$finalRoute/accept", rider).statusCode())
            return read("GET", handoffPath, operator)
        }
        fun handoffBody(assignment: JsonNode, courierId: String = finalCourierId, proof: String = physicalProof): String =
            json.writeValueAsString(mapOf("courierId" to courierId, "assignmentAttempt" to assignment["assignmentAttempt"].asLong(), "proofMetadata" to proof))
        fun verifyStoredSequoCustody() {
            val current = read("GET", handoffPath, operator)
            assertEquals("SEQUO", current["holder"].asText())
            assertTrue(current["pickupAt"].isNull)
        }
        verifyStoredSequoCustody()
        val firstAssignment = dispatchFinalRider("initial")
        assertEquals(finalMissionId, firstAssignment["missionId"].asText())
        assertEquals(finalCourierId, firstAssignment["courierId"].asText())
        val finalRead = read("GET", finalRoute, rider)
        assertEquals("SEQUO_CONSOLIDATION", finalRead["pickupSource"].asText())
        assertEquals("SEQUO consolidation", finalRead["pickupName"].asText())
        assertTrue(finalRead["operatorPickupRequired"].asBoolean())
        assertEquals(reloaded["packageReference"], finalRead["pickupReference"])
        assertEquals(reloaded["packageReference"], firstAssignment["packageReference"])
        assertEquals(1, finalRead["packageCount"].asInt())
        assertTrue(finalRead["homeDestination"].isNull)
        assertTrue(finalRead["pickupContactPhone"].isNull)
        assertTrue(finalRead["pickupArea"].isNull)
        assertTrue(finalRead["pickupSite"].isNull)
        verifyInProgress(finalDeliveryCode, "ACCEPTED_BY_COURIER")
        withReceivingSite {
            assertTrue(read("GET", finalRoute, rider)["pickupSite"].isNull)
        }
        withReceivingSite(fixtureSiteSettings + ("use-for-final-pickup" to true)) {
            val site = read("GET", finalRoute, rider)["pickupSite"]
            assertTrue(site["streetAddress"].asText() == fixtureSiteSettings["street-address"])
            assertEquals(0.015, site["latitude"].asDouble())
        }
        val finalQueue = read("GET", "/api/rider/missions?summary=true", rider).single { it["id"].asText() == finalMissionId }
        assertTrue(finalQueue["pickupReference"].isNull)
        assertEquals(403, call("GET", finalRoute, riderAccounts.last().second).statusCode())
        for (actor in listOf(customer.token, rider, merchantAccounts.first().second)) {
            assertEquals(403, call("GET", handoffPath, actor).statusCode())
            assertEquals(403, call("POST", handoffPath, actor, handoffBody(firstAssignment)).statusCode())
        }
        assertEquals(400, call("POST", handoffPath, operator, handoffBody(firstAssignment, proof = " ")).statusCode())
        assertEquals(409, call("POST", handoffPath, operator, handoffBody(firstAssignment, courierId = courierRecords.last().id)).statusCode())
        val unsupportedPickup = call("POST", "$finalRoute/pickup/complete", rider,
            """{"proofMetadata":"Fixture generic pickup cannot release SEQUO custody"}""")
        assertEquals(400, unsupportedPickup.statusCode())
        assertEquals("pickup_operator_confirmation_required", json.readTree(unsupportedPickup.body())["code"].asText())
        assertEquals(400, call("POST", "/api/delivery/missions/$finalMissionId/pickup", rider,
            """{"proofMetadata":"Fixture legacy pickup cannot release SEQUO custody"}""").statusCode())
        verifyStoredSequoCustody()

        assertEquals(204, call("POST", "$finalRoute/cancel", rider,
            """{"assignmentAttempt":${firstAssignment["assignmentAttempt"].asLong()},"reason":"Fixture rider unavailable"}""").statusCode())
        verifyStoredSequoCustody()
        dispatchFinalRider("released")
        assertEquals(409, call("POST", handoffPath, operator, handoffBody(firstAssignment)).statusCode())
        val finalPickupIssue = call("POST", "$finalRoute/problem", rider,
            """{"reason":"Fixture operator unable to hand over yet"}""")
        assertEquals(200, finalPickupIssue.statusCode())
        val finalIncident = json.readTree(finalPickupIssue.body())["incident"]
        assertEquals("SEQUO", finalIncident["holder"].asText())
        assertTrue(finalIncident["canResolveBeforePickup"].asBoolean())
        verifyStoredSequoCustody()
        assertEquals(200, call("POST", "/api/delivery/missions/$finalMissionId/resolve-problem", operator,
            """{"action":"REQUEUE_FOR_DISPATCH","reason":"Fixture counter available again"}""").statusCode())
        val confirmedAssignment = dispatchFinalRider("recovered")
        val finalTrackingPath = "/api/consolidations/$manifestId/tracking"
        val finalBuyerLeg = read("GET", finalTrackingPath, customer.token)["tracking"]
        assertEquals("ACCEPTED_BY_COURIER", finalBuyerLeg["status"].asText())
        assertFalse(finalBuyerLeg.has("assignmentReason"))
        assertFalse(finalBuyerLeg.has("assignmentWorkforceType"))
        assertTrue(read("GET", finalTrackingPath, operator)["tracking"]["assignmentReason"].isTextual)
        assertEquals(403, call("GET", finalTrackingPath, second.token).statusCode())
        val physicalHandoff = handoffBody(confirmedAssignment)
        val handoffs = (1..2).map {
            CompletableFuture.supplyAsync { call("POST", handoffPath, operator, physicalHandoff) }
        }.map { it.join() }
        assertTrue(handoffs.all { it.statusCode() == 200 })
        val recordedHandoff = read("GET", handoffPath, operator)
        assertEquals("RIDER", recordedHandoff["holder"].asText())
        assertTrue(recordedHandoff["pickupAt"].isTextual)
        handoffs.forEach { assertEquals(recordedHandoff["pickupAt"], json.readTree(it.body())["pickupAt"]) }
        assertEquals(409, call("POST", handoffPath, operator, handoffBody(confirmedAssignment, proof = "Changed fixture proof")).statusCode())
        val handoffHistory = read("GET", path, operator)["history"].filter { it["action"].asText() == "FINAL_HANDOFF" }
        assertEquals(1, handoffHistory.size)
        assertEquals(operatorId, handoffHistory.single()["actorUserId"].asText())
        val finalDestination = read("GET", "/api/rider/missions/$finalMissionId", rider)
        assertEquals("PICKED_UP_FROM_SELLER", finalDestination["status"].asText())
        assertEquals(operatorId, finalDestination["pickupProofActorId"].asText())
        assertEquals(recordedHandoff["pickupAt"], finalDestination["pickupAt"])
        assertTrue(finalDestination["pickupReference"].isNull)
        assertEquals(customer.addressId, finalDestination["homeDestination"]["addressId"].asText())
        verifyInProgress(finalDeliveryCode, "PICKED_UP_FROM_SELLER")
        val issued = call("POST", "$customerOrderPath/deliveries/$finalDeliveryCode/delivery-pin", customer.token)
        assertEquals(200, issued.statusCode())
        val pin = json.readTree(issued.body()).path("pin").asText()
        assertTrue(pin.matches(Regex("[0-9]{6}")))
        val handoffRetry = CompletableFuture.supplyAsync { call("POST", handoffPath, operator, physicalHandoff) }
        val completed = call("POST", "/api/rider/missions/$finalMissionId/delivery/complete", rider,
            """{"deliveryPin":"$pin","idempotencyKey":"final-delivery-$finalMissionId"}""")
        assertEquals(200, completed.statusCode(), completed.body())
        val concurrentRetry = handoffRetry.join()
        assertEquals(200, concurrentRetry.statusCode())
        assertEquals(recordedHandoff["pickupAt"], json.readTree(concurrentRetry.body())["pickupAt"])
        val completedTracking = read("GET", customerOrderPath, customer.token)
        assertEquals("DELIVERED", completedTracking["order"]["orderStatus"].asText())
        assertTrue(completedTracking["order"]["deliveredAt"].isTextual)
        assertTrue(completedTracking["order"]["returnWindowEndsAt"].isTextual)
        assertEquals(2, completedTracking["deliveries"].count { it["status"].asText() == "HANDED_TO_SEQUO" })
        assertEquals("DELIVERED_TO_CUSTOMER", completedTracking["deliveries"]
            .single { it["deliveryCode"].asText() == finalDeliveryCode }["status"].asText())
        assertEquals("DELIVERED_TO_CUSTOMER", read("GET", "/api/consolidations/$manifestId/tracking", customer.token)["tracking"]["status"].asText())
        val handedToCustomer = read("GET", handoffPath, operator)
        assertEquals("CUSTOMER", handedToCustomer["holder"].asText())
        assertEquals(recordedHandoff["pickupAt"], handedToCustomer["pickupAt"])
        val addedMerchant = merchants.save(MerchantRecord(id = "new-member-${UUID.randomUUID()}", name = "Additional fixture merchant"))
        val changedMembership = call("POST", "/api/admin/cooperatives/$cooperativeId/members", operator,
            """{"merchantId":"${addedMerchant.id}"}""")
        assertEquals(200, changedMembership.statusCode(), changedMembership.body())
        val pendingReview = read("GET", "/api/admin/cooperatives", operator).single { it["id"].asText() == cooperativeId }
        assertEquals("PENDING_REVIEW", pendingReview["status"].asText())
        assertTrue(pendingReview["reviewedByUserId"].isNull)
        assertEquals(2, pendingReview["history"].size())
        assertTrue(read("GET", "/api/cooperatives", customer.token).none { it["id"].asText() == cooperativeId })
        // Opt-in redacted acceptance evidence from this actual local HTTP journey, never runtime code.
        System.getenv("SEQUO_RELEASE_EVIDENCE_PATH")?.let { filename ->
            val target = java.nio.file.Path.of(filename).toAbsolutePath().normalize()
            require(target.toString().matches(Regex("/(private/)?tmp/sequo-task28-[A-Za-z0-9._-]+\\.json"))) {
                "Acceptance evidence must use a task-owned local temporary JSON file."
            }
            java.nio.file.Files.writeString(target, json.writeValueAsString(mapOf(
                "evidenceKind" to "AUTOMATED_LOCAL_HTTP_FIXTURE", "stagingVerified" to false,
                "releaseId" to System.getenv("SEQUO_RELEASE_ID"), "sourceRevision" to System.getenv("SEQUO_SOURCE_REVISION"),
                "orderId" to orderId, "checkoutId" to checkoutId, "customerId" to customer.userId,
                "merchantIds" to merchantIds, "merchantActorIds" to merchantAccounts.map { it.first },
                "riderActorIds" to riderAccounts.map { it.first }, "adminActorId" to operatorId,
                "manifestId" to manifestId, "finalMissionId" to finalMissionId,
                "finalOrderState" to "DELIVERED", "finalDeliveryState" to "DELIVERED_TO_CUSTOMER",
                "deviceJourneysVerified" to false, "providerPaymentVerified" to false,
            )), java.nio.file.StandardOpenOption.CREATE_NEW)
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SEQUO_RELAY_JOURNEY_TEST_URL", matches = ".+")
    fun migratedWaxFabricGetsRelayQuoteAndGroceriesStillRequireHomeDelivery() {
        val customer = fixture()
        val site = relayFixture()
        val wax = "pagne-wax-6-yards"
        val grocery = "tomato-onion-basket"
        val cartPath = "/api/cart"
        val pointsPath = "$cartPath/relay-points"
        val quotePath = "$cartPath/quote?relayPointId=${site.id}"

        // The seed cleanup hides untouched listings. Simulate seller publication in this disposable fixture.
        for (productId in listOf(wax, grocery)) {
            assertEquals(404, call("GET", "/api/catalog/products/$productId", customer.token).statusCode())
            val product = products.findById(productId).orElseThrow()
            assertEquals(CatalogProductStatus.INACTIVE, product.status)
            product.status = CatalogProductStatus.ACTIVE
            products.saveAndFlush(product)
        }

        assertEquals("fashion", read("GET", "/api/catalog/products/$wax", customer.token)["category"].asText())
        val references = read("GET", "/api/catalog/product-references?q=Pagne%20wax%206%20yards", customer.token)
        val reference = references.single { it["name"].asText() == "Pagne wax 6 yards" }
        assertEquals("fashion", reference["category"].asText())
        assertEquals("grocery", read("GET", "/api/catalog/products/$grocery", customer.token)["category"].asText())

        assertEquals(200, call("DELETE", cartPath, customer.token).statusCode())
        fun addProduct(id: String): JsonNode {
            val response = call("PUT", "$cartPath/items", customer.token, """{"productId":"$id","quantity":1}""")
            assertEquals(200, response.statusCode(), response.body())
            return json.readTree(response.body())["items"].single { it["product"]["id"].asText() == id }
        }

        assertFalse(addProduct(wax).hasNonNull("relayRestriction"))
        assertTrue(read("GET", pointsPath, customer.token).any { it["id"].asText() == site.id })
        val relayQuote = read("GET", quotePath, customer.token)
        assertEquals("RELAY", relayQuote["fulfillmentMode"].asText())
        assertEquals(site.id, relayQuote["relayPointId"].asText())
        assertEquals(17_500, relayQuote["productTotalCfa"].asInt())

        assertEquals("FOOD_OR_GROCERY", addProduct(grocery)["relayRestriction"].asText())
        assertTrue(read("GET", pointsPath, customer.token).isEmpty)
        assertEquals(400, call("GET", quotePath, customer.token).statusCode())
    }

    @Test
    fun relaySelectionPersistsThroughPaidDispatchAndAtomicDeposit() {
        val site = relayFixture()
        val other = relayFixture()
        val cart = fixture()
        assertTrue(read("GET", "/api/cart/relay-points", cart.token).any { it["id"].asText() == site.id })
        relayPoints.findById(site.id).orElseThrow().also { it.latitude = null; relayPoints.save(it) }
        assertFalse(read("GET", "/api/cart/relay-points", cart.token).any { it["id"].asText() == site.id })
        relayPoints.findById(site.id).orElseThrow().also { it.latitude = 0.0; relayPoints.save(it) }
        relayLockers.findById(site.slotId).orElseThrow().also { it.status = dev.orestegabo.sequo_api.domain.hub.HubLockerStatus.MAINTENANCE; relayLockers.save(it) }
        assertFalse(read("GET", "/api/cart/relay-points", cart.token).any { it["id"].asText() == site.id })
        relayLockers.findById(site.slotId).orElseThrow().also { it.status = dev.orestegabo.sequo_api.domain.hub.HubLockerStatus.AVAILABLE; relayLockers.save(it) }
        for (category in listOf("food", "perishable", "sensitive", "grocery", "pharmacy")) {
            products.findById(cart.productId).orElseThrow().also { it.category = category; products.save(it) }
            assertTrue(read("GET", "/api/cart/relay-points", cart.token).isEmpty)
            assertEquals(400, call("GET", "/api/cart/quote?addressId=${cart.addressId}&relayPointId=${site.id}", cart.token).statusCode())
        }
        products.findById(cart.productId).orElseThrow().also { it.category = null; products.save(it) }
        val reviewed = read("GET", "/api/cart/quote?addressId=${cart.addressId}&relayPointId=${site.id}", cart.token)
        assertEquals("RELAY", reviewed["fulfillmentMode"].asText())
        assertEquals(site.id, reviewed["relayPointId"].asText())
        assertEquals(2224, reviewed["distanceMeters"].asInt())
        val unavailableBody = """{"addressId":"${cart.addressId}","relayPointId":"${site.id}","quoteRevision":"${reviewed["revision"].asText()}","paymentProvider":"yas_togo"}"""
        relayPoints.findById(site.id).orElseThrow().also { it.status = "INACTIVE"; relayPoints.save(it) }
        assertFalse(read("GET", "/api/cart/relay-points", cart.token).any { it["id"].asText() == site.id })
        assertEquals(409, call("POST", "/api/orders/checkouts", cart.token, unavailableBody).statusCode())
        assertTrue(pending.findByCustomerIdOrderByCreatedAtDesc(cart.userId).isEmpty())
        relayPoints.findById(site.id).orElseThrow().also { it.status = "ACTIVE"; relayPoints.save(it) }
        val journey = paidPickedUp(site.id)
        val riderRead = read("GET", "/api/rider/missions/${journey.missionId}", journey.rider)
        assertEquals(site.id, riderRead["relayDestination"]["id"].asText())
        assertEquals(site.id, riderRead["relayPointId"].asText())
        val parcelReference = riderRead["relayParcelReference"].textValue()
        assertTrue(!parcelReference.isNullOrBlank())
        val storedSite = relayPoints.findById(site.id).orElseThrow()
        assertTrue(riderRead["relayDestination"]["latitude"].asDouble() == storedSite.latitude)
        assertTrue(riderRead["relayDestination"]["longitude"].asDouble() == storedSite.longitude)
        assertTrue(riderRead["relayDestination"]["landmark"].asText() == storedSite.landmark)
        val relayQueueEntry = read("GET", "/api/rider/missions?summary=true", journey.rider)
            .single { it["id"].asText() == journey.missionId }
        assertEquals(site.id, relayQueueEntry["relayDestination"]["id"].asText())
        assertTrue(relayQueueEntry["relayParcelReference"].isNull)
        assertEquals(storedSite.name, relayQueueEntry["dropoffName"].asText())
        assertTrue(relayQueueEntry["dropoffArea"].asText() == "${storedSite.neighborhood}, ${storedSite.city}")
        assertTrue(riderRead["homeDestination"].isNull)
        assertEquals("PointDeRelai", read("GET", "/api/orders/${journey.orderId}", journey.customer.token)["order"]["route"].asText())
        val key = "deposit-${journey.missionId}"
        fun deposit(relay: String = site.id, slot: String = "SLOT-1",
            proof: String = "Operator accepted staged parcel", retryKey: String = key,
        ) = json.createObjectNode().put("relayPointId", relay).put("lockerCode", slot)
            .put("proofMetadata", proof).put("idempotencyKey", retryKey).toString()
        val path = "/api/rider/missions/${journey.missionId}/relay-deposit"
        fun reject(code: String, body: String = deposit(), token: String = journey.rider) {
            val result = call("POST", path, token, body)
            assertEquals(400, result.statusCode())
            assertEquals(code, json.readTree(result.body())["code"].asText())
        }
        reject("relay_destination_mismatch", deposit(relay = other.id))
        reject("relay_slot_required", deposit(slot = ""))
        reject("relay_slot_unavailable", deposit(slot = "unknown"))
        reject("relay_deposit_proof_required", deposit(proof = "  "))
        val otherCourier = users.save(User(
            email = "${UUID.randomUUID()}@fixture.invalid", provider = AuthProvider.EMAIL,
            roles = mutableSetOf(RoleCode.COURIER),
        ))
        val otherRider = jwt.generateAccessToken(UserSession(
            requireNotNull(otherCourier.id), null, AuthProvider.EMAIL, setOf(RoleCode.COURIER),
        ))
        reject("courier_scope_mismatch", token = otherRider)
        assertEquals(403, call("GET", "/api/rider/missions/${journey.missionId}", otherRider).statusCode())
        assertEquals(400, call("POST", "/api/delivery/missions/${journey.missionId}/relay-deposit", journey.rider,
            """{"proofMetadata":"Legacy unscoped deposit","idempotencyKey":"old-key"}""").statusCode())

        fun setSlotStatus(status: HubLockerStatus) {
            relayLockers.findById(site.slotId).orElseThrow().also { it.status = status; relayLockers.save(it) }
        }
        fun setGridActive(active: Boolean) {
            jdbc.update("update relay_locker_grids set active=? where id=?", active, site.id)
        }
        setSlotStatus(HubLockerStatus.OCCUPIED)
        reject("relay_slot_occupied")
        setSlotStatus(HubLockerStatus.MAINTENANCE)
        reject("relay_slot_unavailable")
        setSlotStatus(HubLockerStatus.AVAILABLE)
        setGridActive(false)
        val availablePoints = read("GET", "/api/cart/relay-points", cart.token).map { it["id"].asText() }
        assertFalse(site.id in availablePoints)
        assertTrue(other.id in availablePoints)
        reject("relay_slot_unavailable")
        setGridActive(true)
        val legacyParcelId = "legacy-custody-${UUID.randomUUID()}"
        jdbc.update("""
            insert into relay_parcels (id, relay_point_id, locker_id, category, status, created_at, updated_at, version)
            values (?, ?, ?, 'GeneralGoods', 'DEPOSITED', current_timestamp, current_timestamp, 0)
        """.trimIndent(), legacyParcelId, other.id, site.slotId)
        try {
            assertFalse(read("GET", "/api/cart/relay-points", cart.token).any { it["id"].asText() == site.id })
            reject("relay_slot_occupied")
        } finally {
            jdbc.update("delete from relay_parcels where id=?", legacyParcelId)
        }
        relayPoints.findById(site.id).orElseThrow().also { it.status = "INACTIVE"; relayPoints.save(it) }
        reject("relay_site_unavailable")
        relayPoints.findById(site.id).orElseThrow().also { it.status = "ACTIVE"; relayPoints.save(it) }
        val closure = relayClosures.save(HubOpeningHourExceptionRecord(
            relayPointId = site.id, exceptionDate = LocalDate.now(ZoneId.of("Africa/Lome")), isClosed = true,
        ))
        reject("relay_site_closed")
        relayClosures.deleteById(requireNotNull(closure.id))
        assertTrue(read("GET", "/api/relay/parcels?relayPointId=${site.id}", site.operator)
            .none { it["deliveryMissionId"].asText() == journey.missionId })
        assertEquals("PICKED_UP_FROM_SELLER", deliveryMissions.findById(journey.missionId).orElseThrow().status.name)

        val committed = CompletableFuture<HttpResponse<String>>()
        val releaseResponse = CountDownLatch(1)
        val responseProxy = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        responseProxy.createContext("/deposit") { exchange ->
            try {
                committed.complete(call("POST", path, journey.rider, deposit()))
                releaseResponse.await(20, TimeUnit.SECONDS)
            } catch (failure: Exception) {
                committed.completeExceptionally(failure)
            } finally {
                exchange.close()
            }
        }
        responseProxy.start()
        try {
            val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${responseProxy.address.port}/deposit"))
                .POST(HttpRequest.BodyPublishers.noBody()).build()
            val response = client.sendAsync(request, HttpResponse.BodyHandlers.discarding())
            val receipt = committed.get(20, TimeUnit.SECONDS)
            val error = if (receipt.statusCode() != 200) json.readTree(receipt.body()).path("code").asText() else null
            assertEquals(200, receipt.statusCode(), error)
            assertFailsWith<TimeoutException> { response.get(50, TimeUnit.MILLISECONDS) }
            response.cancel(true)
        } finally {
            releaseResponse.countDown()
            responseProxy.stop(0)
        }
        val recorded = read("GET", "/api/rider/missions/${journey.missionId}", journey.rider)
        assertEquals("DEPOSITED_AT_RELAY", recorded["status"].asText())
        assertEquals(parcelReference, recorded["relayParcelReference"].asText())
        val historyPath = "/api/rider/missions?summary=true"
        val depositHistory = read("GET", historyPath, journey.rider).single { it["id"].asText() == journey.missionId }
        for (closed in listOf(recorded, depositHistory)) {
            assertPrivateRiderRead(closed)
            assertTrue(closed["relayDestination"].isNull)
            assertEquals(storedSite.name, closed["dropoffName"].asText())
            assertEquals("RELAY_POINT", closed["destinationType"].asText())
            assertEquals(recorded["relayDepositedAt"], closed["relayDepositedAt"])
        }
        setGridActive(false)
        val retries = (1..2).map { CompletableFuture.supplyAsync { call("POST", path, journey.rider, deposit()) } }
        retries.forEach {
            val response = it.join()
            assertEquals(200, response.statusCode())
            val replay = json.readTree(response.body())
            assertEquals(recorded["relayDepositedAt"], replay["relayDepositedAt"])
            assertEquals(parcelReference, replay["relayParcelReference"].asText())
        }
        reject("relay_deposit_conflict", deposit(slot = "changed-slot"))
        reject("relay_deposit_conflict", deposit(proof = "Changed proof"))
        reject("relay_deposit_conflict", deposit(retryKey = "different-$key"))
        assertEquals(HubLockerStatus.OCCUPIED, relayLockers.findById(site.slotId).orElseThrow().status)
        val parcels = read("GET", "/api/relay/parcels?relayPointId=${site.id}", site.operator)
        val parcel = parcels.single { it["deliveryMissionId"].asText() == journey.missionId }
        assertEquals(journey.orderId, parcel["orderId"].asText())
        assertEquals(site.slotId, parcel["lockerId"].asText())
        assertEquals("Deposited", parcel["status"].asText())
        assertEquals(403, call("GET", "/api/relay/parcels/${parcel["id"].asText()}", other.operator).statusCode())
        val tracking = read("GET", "/api/orders/${journey.orderId}", journey.customer.token)["deliveries"].single()
        assertEquals(site.id, tracking["relayDestination"]["id"].asText())
        assertEquals("DEPOSITED_AT_RELAY", tracking["status"].asText())
        assertFalse(tracking["relayDepositedAt"].isNull)
        val ops = read("GET", "/api/delivery/missions/${journey.missionId}", journey.admin)
        assertEquals(tracking["relayDestination"], ops["relayDestination"])
        val depositEvent = ops["journey"]["events"].last()
        assertEquals("RECEIVED_AT_RELAY", depositEvent["kind"].asText())
        assertEquals(ops["relayDepositedAt"], depositEvent["at"])
        assertEquals(tracking["relayDestination"]["name"], depositEvent["place"]["name"])
        assertFalse(ops["journey"]["events"].any { it["kind"].asText() == "COLLECTED_AT_RELAY" })
        assertFalse(read("GET", "/api/cart/relay-points", cart.token).any { it["id"].asText() == site.id })
        val parcelId = parcel["id"].asText()
        assertEquals(parcelReference, parcel["publicReference"].asText())
        assertEquals(recorded["relayDepositedAt"], parcel["depositedAt"])
        assertEquals(1, read("GET", "/api/relay/parcels/$parcelId", site.operator)["history"]
            .count { it["type"].asText() == "Deposit" })
        assertEquals(1, jdbc.queryForObject("select count(*) from relay_pickup_codes where relay_parcel_id=?", Int::class.java, parcelId))
        val ready = read("GET", "/api/orders/${journey.orderId}/relay-pickups", journey.customer.token).single()
        assertEquals("READY", ready["credentialState"].asText())
        assertFalse(recorded.has("numericCode"))
        assertFalse(recorded.has("qrNonce"))
        assertEquals(200, call("POST", "/api/relay/parcels/$parcelId/pickup-code", site.operator,
            """{"codeId":"code-$parcelId","rawNumericCode":"123456","identityCheckRequired":true,"expiresAt":"${Instant.now().plusSeconds(3600)}"}""").statusCode())
        assertEquals(200, call("POST", "/api/relay/parcels/$parcelId/release", site.operator,
            """{"relayPointId":"${site.id}","rawNumericCode":"123456","identityDocumentMatched":true,"eventId":"release-$parcelId","idempotencyKey":"release-$parcelId"}""").statusCode())
        assertEquals(dev.orestegabo.sequo_api.domain.hub.HubLockerStatus.AVAILABLE, relayLockers.findById(site.slotId).orElseThrow().status)
        assertFalse(read("GET", "/api/cart/relay-points", cart.token).any { it["id"].asText() == site.id })
        setGridActive(true)
        assertTrue(read("GET", "/api/cart/relay-points", cart.token).any { it["id"].asText() == site.id })
        val releaseHistory = read("GET", historyPath, journey.rider).single { it["id"].asText() == journey.missionId }
        assertPrivateRiderRead(releaseHistory)
        assertEquals("RELEASED_BY_RELAY", releaseHistory["status"].asText())
        val collection = read("GET", "/api/delivery/missions/${journey.missionId}", journey.admin)["journey"]["events"].last()
        val releasedParcel = read("GET", "/api/relay/parcels/$parcelId", site.operator)
        assertEquals("COLLECTED_AT_RELAY", collection["kind"].asText())
        assertEquals(releasedParcel["pickedUpAt"], collection["at"])
        assertEquals(depositEvent["place"], collection["place"])
        assertEquals(depositHistory["relayDepositedAt"], releaseHistory["relayDepositedAt"])
        assertTrue(Instant.parse(releaseHistory["deliveredAt"].asText()).isAfter(Instant.parse(releaseHistory["relayDepositedAt"].asText())))
        assertEquals(depositHistory["publicReference"], releaseHistory["publicReference"])
        assertTrue(read("GET", historyPath, otherRider).none { it["id"].asText() == journey.missionId })
    }

    @Test
    fun relayCollectionRequiresCurrentAssignedSiteOperatorAndKeepsCustomerCredentialSeparate() {
        val site = relayFixture()
        val journey = paidPickedUp(site.id)
        val parcelId = depositForRiderCollection(site, journey)
        val parcelPath = "/api/relay/parcels/$parcelId"
        val reservationPath = "$parcelPath/rider-pickup-mission"
        val customerPath = "/api/orders/${journey.orderId}/relay-pickups"
        val approval = """{"customerApproved":true,"reason":"Customer agreed to rider delivery to their saved destination."}"""
        val originalCode = read("GET", customerPath, journey.customer.token).single()
        val originalCredential = requireNotNull(relayCredentials.findFirstByRelayParcelIdOrderByCreatedAtDesc(parcelId))
        val oldSlot = relayLockers.findById(site.slotId).orElseThrow().status
        val beforeOrder = read("GET", "/api/orders/${journey.orderId}", journey.customer.token)["order"]
        for (actor in listOf(site.operator, journey.rider, journey.customer.token)) {
            assertEquals(403, call("POST", reservationPath, actor, approval).statusCode())
        }
        assertEquals(400, call("POST", reservationPath, journey.admin, approval.replace("true", "false")).statusCode())
        val firstReservation = call("POST", reservationPath, journey.admin, approval)
        assertEquals(200, firstReservation.statusCode(), firstReservation.body())
        val obsoleteMission = json.readTree(firstReservation.body())["id"].asText()
        val replay = call("POST", reservationPath, journey.admin, approval)
        assertEquals(obsoleteMission, json.readTree(replay.body())["id"].asText())
        assertEquals(200, call("POST", "/api/delivery/missions/$obsoleteMission/cancel", journey.admin,
            """{"reason":"Replace an uncollected outbound reservation."}""").statusCode())
        val reservation = call("POST", reservationPath, journey.admin, approval)
        assertEquals(200, reservation.statusCode(), reservation.body())
        val outbound = json.readTree(reservation.body())
        val missionId = outbound["id"].asText()
        assertTrue(missionId != obsoleteMission && missionId != journey.missionId)
        assertEquals("CREATED", outbound["status"].asText())
        assertEquals(0, outbound["customerDeliveryFeeCfa"].asInt())
        assertEquals(oldSlot, relayLockers.findById(site.slotId).orElseThrow().status)
        val held = read("GET", parcelPath, site.operator)
        assertEquals("Deposited", held["status"].asText())
        assertTrue(held["riderPickup"]["customerReleaseBlocked"].asBoolean())
        assertFalse(held["riderPickup"]["canReleaseToRider"].asBoolean())
        val suppressed = read("GET", customerPath, journey.customer.token).single()
        assertEquals("UNAVAILABLE", suppressed["credentialState"].asText())
        assertTrue(suppressed["numericCode"].isNull && suppressed["qrNonce"].isNull && suppressed["qrModules"].isEmpty)
        assertEquals(400, call("POST", "$customerPath/$parcelId/credential", journey.customer.token).statusCode())
        assertEquals(400, call("POST", "$parcelPath/release", site.operator,
            """{"relayPointId":"${site.id}","rawQrNonce":"${originalCode["qrNonce"].asText()}","identityDocumentMatched":true,"eventId":"customer-$parcelId","idempotencyKey":"customer-$parcelId"}""").statusCode())
        val untouchedCredential = relayCredentials.findById(originalCredential.id).orElseThrow()
        assertNull(untouchedCredential.usedAt)
        assertEquals(originalCredential.attemptCount, untouchedCredential.attemptCount)
        val disposition = """{"eventId":"change-$parcelId","idempotencyKey":"change-$parcelId","metadata":"Fixture change of disposition."}"""
        assertEquals(400, call("POST", "$parcelPath/problem", site.operator, disposition).statusCode())
        assertPickupRejected("parcel_reserved_for_rider",
            call("POST", "$parcelPath/return-to-seller", journey.admin, disposition))

        assignAndOffer(missionId, journey.admin, journey.courierId)
        val riderPath = "/api/rider/missions/$missionId"
        assertEquals(200, call("POST", "$riderPath/accept", journey.rider).statusCode())
        val heldIssue = call("POST", "$riderPath/problem", journey.rider,
            """{"reasonCode":"RELAY_UNAVAILABLE","idempotencyKey":"relay-counter-$missionId"}""")
        assertEquals(200, heldIssue.statusCode())
        val relayIncident = json.readTree(heldIssue.body())["incident"]
        assertEquals("RELAY", relayIncident["holder"].asText())
        assertTrue(relayIncident["canResolveBeforePickup"].asBoolean())
        assertEquals("Deposited", read("GET", parcelPath, site.operator)["status"].asText())
        assertEquals(200, call("POST", "/api/delivery/missions/$missionId/resolve-problem", journey.admin,
            """{"action":"REQUEUE_FOR_DISPATCH","reason":"Fixture relay counter is ready again"}""").statusCode())
        assignAndOffer(missionId, journey.admin, journey.courierId, "after-relay-counter-issue-$missionId")
        assertEquals(200, call("POST", "$riderPath/accept", journey.rider).statusCode())
        val assigned = read("GET", riderPath, journey.rider)
        assertEquals("RELAY_POINT", assigned["pickupSource"].asText())
        assertTrue(assigned["operatorPickupRequired"].asBoolean())
        assertEquals(held["publicReference"], assigned["pickupReference"])
        val storedSite = relayPoints.findById(site.id).orElseThrow()
        assertTrue(storedSite.name == assigned["pickupName"].asText())
        assertTrue(storedSite.landmark == assigned["pickupSite"]["landmark"].asText())
        assertTrue(storedSite.latitude == assigned["pickupSite"]["latitude"].asDouble())
        assertTrue(assigned["homeDestination"].isNull)
        val expectedHandoff = read("GET", parcelPath, site.operator)["riderPickup"]
        assertTrue(expectedHandoff["canReleaseToRider"].asBoolean())
        assertEquals(journey.courierId, expectedHandoff["courierId"].asText())
        val staleAttempt = expectedHandoff["assignmentAttempt"].asLong()
        assertTrue(staleAttempt > 0)
        assertEquals(204, call("POST", "$riderPath/cancel", journey.rider,
            """{"assignmentAttempt":$staleAttempt,"reason":"Dispatch will reoffer this uncollected route."}""").statusCode())
        assertFalse(read("GET", parcelPath, site.operator)["riderPickup"]["canReleaseToRider"].asBoolean())
        assignAndOffer(missionId, journey.admin, journey.courierId, "second-$missionId")
        assertEquals(200, call("POST", "$riderPath/accept", journey.rider).statusCode())
        val attempt = read("GET", parcelPath, site.operator)["riderPickup"]["assignmentAttempt"].asLong()
        assertTrue(attempt > staleAttempt)
        val proof = "Fixture physical relay handoff"
        fun handoff(courier: String = journey.courierId, version: Long = attempt, note: String = proof) =
            """{"missionId":"$missionId","courierId":"$courier","assignmentAttempt":$version,"proofMetadata":"$note","idempotencyKey":"operator-$parcelId"}"""
        val transferPath = "$parcelPath/release-to-rider"
        assertEquals(403, call("POST", transferPath, relayFixture().operator, handoff()).statusCode())
        assertEquals(403, call("POST", transferPath, journey.admin, handoff()).statusCode())
        assertEquals(403, call("POST", transferPath, journey.rider, handoff()).statusCode())
        assertEquals(409, call("POST", transferPath, site.operator, handoff(courier = "other-fixture-courier")).statusCode())
        assertEquals(409, call("POST", transferPath, site.operator, handoff(version = staleAttempt)).statusCode())
        assertEquals(400, call("POST", transferPath, site.operator, handoff(note = " ")).statusCode())
        val generic = call("POST", "$riderPath/pickup/complete", journey.rider,
            """{"proofMetadata":"Unverified rider note","idempotencyKey":"generic-$parcelId"}""")
        assertPickupRejected("pickup_operator_confirmation_required", generic)
        assertEquals("Deposited", read("GET", parcelPath, site.operator)["status"].asText())
        assertEquals(oldSlot, relayLockers.findById(site.slotId).orElseThrow().status)

        val concurrent = (1..2).map {
            CompletableFuture.supplyAsync { call("POST", transferPath, site.operator, handoff()) }
        }.map { it.join() }
        assertTrue(concurrent.all { it.statusCode() == 200 })
        val receipts = concurrent.map { json.readTree(it.body()) }
        assertEquals(receipts[0]["eventId"], receipts[1]["eventId"])
        assertEquals(receipts[0]["parcel"]["collectedAt"], receipts[1]["parcel"]["collectedAt"])
        assertTrue(receipts.all { it["pickupCode"].isNull })
        assertEquals(409, call("POST", transferPath, site.operator, handoff(note = "Different proof on replay.")).statusCode())
        val transferred = read("GET", parcelPath, site.operator)
        assertEquals("CollectedByCourier", transferred["status"].asText())
        assertTrue(transferred["pickedUpAt"].isNull)
        assertEquals(1, transferred["history"].count { it["type"].asText() == "RiderCollection" })
        assertEquals("AVAILABLE", relayLockers.findById(site.slotId).orElseThrow().status.name)
        assertNull(relayCredentials.findById(originalCredential.id).orElseThrow().usedAt)
        val inTransit = read("GET", riderPath, journey.rider)
        assertEquals("PICKED_UP_FROM_SELLER", inTransit["status"].asText())
        assertEquals(transferred["collectedAt"], inTransit["pickupAt"])
        assertEquals(storedSite.operatorUserId, inTransit["pickupProofActorId"].asText())
        assertEquals(proof, inTransit["pickupProofMetadata"].asText())
        assertTrue(journey.customer.addressId == inTransit["homeDestination"]["addressId"].asText())
        assertEquals("DEPOSITED_AT_RELAY", deliveryMissions.findById(journey.missionId).orElseThrow().status.name)
        val completionPin = (100_000 + java.security.SecureRandom().nextInt(900_000)).toString()
        assertEquals(200, call("POST", "/api/delivery/missions/$missionId/delivery-pin", journey.admin,
            """{"rawPin":"$completionPin","expiresAt":"${Instant.now().plusSeconds(3600)}"}""").statusCode())
        assertEquals(200, call("POST", "$riderPath/delivery/complete", journey.rider,
            """{"deliveryPin":"$completionPin","idempotencyKey":"final-$parcelId"}""").statusCode())
        val completedOrder = read("GET", "/api/orders/${journey.orderId}", journey.customer.token)["order"]
        assertEquals("DELIVERED", completedOrder["orderStatus"].asText())
        assertEquals(beforeOrder["totalCfa"], completedOrder["totalCfa"])
    }

    @Test
    fun cancellingUncollectedRelayReservationRestoresOriginalCustomerPickup() {
        val site = relayFixture()
        val journey = paidPickedUp(site.id)
        val parcelId = depositForRiderCollection(site, journey)
        val customerPath = "/api/orders/${journey.orderId}/relay-pickups"
        val parcelPath = "/api/relay/parcels/$parcelId"
        val original = read("GET", customerPath, journey.customer.token).single()
        val credential = requireNotNull(relayCredentials.findFirstByRelayParcelIdOrderByCreatedAtDesc(parcelId))
        val response = call("POST", "$parcelPath/rider-pickup-mission", journey.admin,
            """{"customerApproved":true,"reason":"Customer agreed to switch to rider delivery."}""")
        assertEquals(200, response.statusCode(), response.body())
        val outbound = json.readTree(response.body())["id"].asText()
        val release = """{"relayPointId":"${site.id}","rawNumericCode":"${original["numericCode"].asText()}","identityDocumentMatched":true,"eventId":"customer-$parcelId","idempotencyKey":"customer-$parcelId"}"""
        assertEquals(400, call("POST", "$parcelPath/release", site.operator, release).statusCode())
        assertNull(relayCredentials.findById(credential.id).orElseThrow().usedAt)
        assertEquals(200, call("POST", "/api/delivery/missions/$outbound/cancel", journey.admin,
            """{"reason":"Customer will collect in person, relay still holds parcel."}""").statusCode())
        val restored = read("GET", customerPath, journey.customer.token).single()
        assertEquals("READY", restored["credentialState"].asText())
        assertTrue(original["numericCode"] == restored["numericCode"])
        assertFalse(read("GET", parcelPath, site.operator)["riderPickup"]["customerReleaseBlocked"].asBoolean())
        assertEquals(200, call("POST", "$parcelPath/release", site.operator, release).statusCode())
        assertEquals("PickedUp", read("GET", parcelPath, site.operator)["status"].asText())
        assertEquals("RELEASED_BY_RELAY", deliveryMissions.findById(journey.missionId).orElseThrow().status.name)
        assertEquals("DELIVERED", read("GET", "/api/orders/${journey.orderId}", journey.customer.token)["order"]["orderStatus"].asText())
        assertNotNull(relayCredentials.findById(credential.id).orElseThrow().usedAt)
    }

    @Test
    fun relayCollectionRequiresVerifiedHomeDestinationFromPaidCheckout() {
        val site = relayFixture()
        val journey = paidPickedUp(site.id, useHomeDestination = false)
        val parcelId = depositForRiderCollection(site, journey)
        val parcelPath = "/api/relay/parcels/$parcelId"
        val response = call("POST", "$parcelPath/rider-pickup-mission", journey.admin,
            """{"customerApproved":true,"reason":"Customer approval cannot supply a missing destination."}""")
        assertEquals(409, response.statusCode())
        assertEquals("relay_pickup_home_destination_required", json.readTree(response.body())["code"].asText())
        val held = read("GET", parcelPath, site.operator)
        assertEquals("Deposited", held["status"].asText())
        assertTrue(held["riderPickup"].isNull)
    }

    private fun depositForRiderCollection(site: RelayFixture, journey: RelayJourney): String {
        val response = call("POST", "/api/rider/missions/${journey.missionId}/relay-deposit", journey.rider,
            """{"relayPointId":"${site.id}","lockerCode":"SLOT-1","proofMetadata":"Operator accepted parcel for storage.","idempotencyKey":"deposit-${journey.missionId}"}""")
        assertEquals(200, response.statusCode())
        return read("GET", "/api/relay/parcels?relayPointId=${site.id}", site.operator)
            .single { it["deliveryMissionId"].asText() == journey.missionId }["id"].asText()
    }

    @Test
    fun riderIssueSurvivesDroppedReplyAndUsesRecordedRecoveryBeforeAndAfterPickup() {
        val journey = paidPickedUp(autoPickup = false)
        val relay = relayFixture()
        val missionId = journey.missionId
        val riderPath = "/api/rider/missions/$missionId"
        val problemPath = "$riderPath/problem"
        val operationsPath = "/api/delivery/missions/$missionId"
        val another = users.save(User(
            email = "other-rider-${UUID.randomUUID()}@fixture.invalid", provider = AuthProvider.EMAIL,
            roles = mutableSetOf(RoleCode.COURIER),
        ))
        val otherRider = jwt.generateAccessToken(UserSession(
            requireNotNull(another.id), null, AuthProvider.EMAIL, setOf(RoleCode.COURIER),
        ))
        fun details() = read("GET", riderPath, journey.rider)
        fun report(key: String, snapshot: JsonNode, code: String, note: String = "") = json.createObjectNode()
            .put("reasonCode", code).put("note", note).put("idempotencyKey", key)
            .put("expectedUpdatedAt", snapshot["updatedAt"].asText()).toString()
        fun resolve(action: String) = call("POST", "$operationsPath/resolve-problem", journey.admin,
            """{"action":"$action","reason":"Fixture operations resolution"}""")
        fun issueCount() = jdbc.queryForObject(
            "select count(*) from delivery_mission_idempotency_keys where mission_id = ? and event_type = ?",
            Int::class.java, missionId, "ReportProblem",
        )

        assignAndOffer(missionId, journey.admin, journey.courierId, "before-incident-$missionId")
        assertPickupRejected("invalid_mission_transition",
            call("POST", problemPath, journey.rider, report("offer-$missionId", details(), "PACKAGE_MISSING")))
        assertEquals(200, call("POST", "$riderPath/accept", journey.rider).statusCode())
        val accepted = details()
        val firstKey = "before-pickup-$missionId"
        val firstBody = report(firstKey, accepted, "PACKAGE_MISSING", "One package still needs packing.")
        assertPickupRejected("invalid_problem_reason",
            call("POST", problemPath, journey.rider, report("no-note-$missionId", accepted, "OTHER")))
        assertPickupRejected("courier_scope_mismatch", call("POST", problemPath, otherRider, firstBody))

        val committed = CompletableFuture<Int>()
        val releaseResponse = CountDownLatch(1)
        val proxy = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        proxy.createContext("/problem") { exchange ->
            try {
                committed.complete(call("POST", problemPath, journey.rider, firstBody).statusCode())
                releaseResponse.await(20, TimeUnit.SECONDS)
            } catch (failure: Exception) {
                committed.completeExceptionally(failure)
            } finally {
                exchange.close()
            }
        }
        proxy.start()
        try {
            val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${proxy.address.port}/problem"))
                .POST(HttpRequest.BodyPublishers.noBody()).build()
            val response = client.sendAsync(request, HttpResponse.BodyHandlers.discarding())
            assertEquals(200, committed.get(20, TimeUnit.SECONDS))
            assertFailsWith<TimeoutException> { response.get(50, TimeUnit.MILLISECONDS) }
            response.cancel(true)
        } finally {
            releaseResponse.countDown()
            proxy.stop(0)
        }

        val firstReceipt = read("GET", "$problemPath?idempotencyKey=$firstKey", journey.rider)
        val beforePickup = firstReceipt["incident"]
        assertFalse(firstReceipt["assignmentReleased"].asBoolean())
        assertEquals("MERCHANT", beforePickup["holder"].asText())
        assertEquals("WAIT_FOR_OPERATIONS", beforePickup["nextAction"].asText())
        assertEquals("PACKAGE_MISSING", beforePickup["reasonCode"].asText())
        assertTrue(beforePickup["awaitingOperations"].asBoolean())
        assertTrue(beforePickup["canResolveBeforePickup"].asBoolean())
        assertEquals("One package still needs packing.", beforePickup["note"].asText())
        assertEquals(beforePickup, details()["incident"])
        assertEquals(beforePickup, read("GET", operationsPath, journey.admin)["incident"])
        assertEquals(beforePickup, read("GET", "/api/rider/missions?summary=true", journey.rider)
            .single { it["id"].asText() == missionId }["incident"])
        assertEquals(404, call("GET", "$problemPath?idempotencyKey=$firstKey", otherRider).statusCode())
        assertEquals(404, call("GET", problemPath, otherRider).statusCode())
        assertEquals(404, call("GET", "$problemPath?idempotencyKey=unknown", journey.rider).statusCode())
        assertPickupRejected("courier_scope_mismatch", call("POST", problemPath, otherRider, firstBody))

        repeat(2) {
            val replay = call("POST", problemPath, journey.rider, firstBody)
            assertEquals(200, replay.statusCode())
            assertEquals(beforePickup, json.readTree(replay.body())["incident"])
        }
        assertPickupRejected("idempotency_key_conflict",
            call("POST", problemPath, journey.rider, report(firstKey, accepted, "PACKAGE_DAMAGED")))
        assertEquals(1, issueCount())
        assertEquals(200, resolve("REQUEUE_FOR_DISPATCH").statusCode())
        assertEquals(403, call("GET", riderPath, journey.rider).statusCode())
        val released = read("GET", problemPath, journey.rider)
        assertTrue(released["assignmentReleased"].asBoolean())
        assertTrue(released["incident"].isNull)
        assertEquals(released, read("GET", "$problemPath?idempotencyKey=$firstKey", journey.rider))
        assertEquals(404, call("GET", problemPath, otherRider).statusCode())

        assignAndOffer(missionId, journey.admin, journey.courierId, "after-incident-$missionId")
        assertEquals(200, call("POST", "$riderPath/accept", journey.rider).statusCode())
        assertPickupRejected("incident_route_changed",
            call("POST", problemPath, journey.rider, report("stale-$missionId", accepted, "PACKAGE_MISSING")))
        assertEquals(200, call("POST", "$riderPath/pickup/complete", journey.rider,
            """{"proofMetadata":"Fixture merchant transferred the parcel","idempotencyKey":"pickup-$missionId"}""").statusCode())
        val picked = details()
        val secondKey = "after-pickup-$missionId"
        val afterPickupReport = call("POST", problemPath, journey.rider, report(secondKey, picked, "RECIPIENT_UNREACHABLE"))
        assertEquals(200, afterPickupReport.statusCode())
        val inCustody = details()
        assertEquals(picked["pickupAt"], inCustody["pickupAt"])
        assertEquals("RIDER", inCustody["incident"]["holder"].asText())
        assertFalse(inCustody["incident"]["canResolveBeforePickup"].asBoolean())
        assertEquals("KEEP_PARCEL_AND_CONTACT_OPERATIONS", inCustody["incident"]["nextAction"].asText())
        assertEquals("RECIPIENT_UNREACHABLE", read("GET", problemPath, journey.rider)["incident"]["reasonCode"].asText())
        assertTrue(inCustody["homeDestination"].isNull)
        assertPickupRejected("mission_already_in_custody", resolve("REQUEUE_FOR_DISPATCH"))
        assertPickupRejected("mission_already_in_custody", resolve("CANCEL_MISSION"))
        assertPickupRejected("mission_already_in_custody", call("POST", "$operationsPath/cancel", journey.admin,
            """{"reason":"Fixture cannot close with a held parcel"}"""))
        assertEquals(2, issueCount())
        val notifications = jdbc.queryForList(
            "select payload from notification_outbox where aggregate_id = ? and event_type = ?",
            String::class.java, missionId, "DELIVERY_PROBLEM_REPORTED",
        )
        assertEquals(2, notifications.size)
        assertTrue(notifications.none { it.orEmpty().contains("One package still needs packing.") })

        val approved = call("POST", "$operationsPath/relay-reroute", journey.admin,
            """{"relayPointId":"${relay.id}","customerApproved":true,"reason":"Customer approved fixture relay","idempotencyKey":"reroute-$missionId"}""")
        assertEquals(200, approved.statusCode())
        val newRoute = details()
        assertEquals("PICKED_UP_FROM_SELLER", newRoute["status"].asText())
        assertEquals(relay.id, newRoute["relayPointId"].asText())
        assertEquals(picked["pickupAt"], newRoute["pickupAt"])
        assertTrue(newRoute["incident"].isNull)
        val reroutedReceipt = read("GET", "$problemPath?idempotencyKey=$secondKey", journey.rider)
        assertFalse(reroutedReceipt["assignmentReleased"].asBoolean())
        assertTrue(reroutedReceipt["incident"].isNull)
        assertEquals("ACCEPTED_FOR_FULFILLMENT", read("GET", "/api/orders/${journey.orderId}", journey.customer.token)["order"]["orderStatus"].asText())
    }

    @Test
    fun targetedRiderAlertsUseTheLinkedAccountAndTheCommittedMission() {
        val journey = paidPickedUp(autoPickup = false)
        val relay = relayFixture()
        val missionId = journey.missionId
        val dispatchPath = "/api/delivery/missions/$missionId"
        val riderPath = "/api/rider/missions/$missionId"
        val inboxPath = "/api/notifications/inbox"
        val preferencePath = "/api/notifications/preferences/SEQUO_RIDER"
        val riderId = requireNotNull(couriers.findById(journey.courierId).orElseThrow().userId)
        val unrelated = users.save(User(email = "${UUID.randomUUID()}@fixture.invalid", provider = AuthProvider.EMAIL,
            roles = mutableSetOf(RoleCode.COURIER)))
        val unrelatedRider = jwt.generateAccessToken(UserSession(requireNotNull(unrelated.id), null, AuthProvider.EMAIL,
            setOf(RoleCode.COURIER)))

        fun inbox(token: String = journey.rider, archived: Boolean = false) =
            read("GET", "$inboxPath?includeArchived=$archived", token)
                .filter { it["actionUrl"].asText() == "sequo://rider/missions/$missionId" }
        fun readCurrentAlerts() {
            repeat(20) {
                val run = notificationWorker.dispatchReady("rider-alerts-fixture", 20)
                if (run.scannedEvents < 20) return
            }
        }
        fun offerCount() = jdbc.queryForObject(
            "select count(*) from notification_outbox where aggregate_id = ? and event_type = ?",
            Int::class.java, missionId, "RIDER_MISSION_OFFERED",
        )

        assertEquals(200, call("PUT", preferencePath, journey.rider,
            """{"eventType":"ALL","pushEnabled":false,"inAppEnabled":true,"smsEnabled":false}""").statusCode())
        val effective = "$preferencePath/effective?eventType=RIDER_MISSION_OFFERED"
        assertFalse(read("GET", effective, journey.rider)["pushEnabled"].asBoolean())
        assertTrue(read("GET", effective, unrelatedRider)["pushEnabled"].asBoolean())

        val firstAttempt = "rider-alert-first-$missionId"
        assignAndOffer(missionId, journey.admin, journey.courierId, firstAttempt)
        val offerReplay = """{"reason":"Offer the explicitly assigned paid HTTP fixture journey","idempotencyKey":"fixture-offer-$firstAttempt"}"""
        assertEquals(200, call("POST", "$dispatchPath/offer", journey.admin, offerReplay).statusCode())
        assertEquals(1, offerCount())
        val offer = read("GET", riderPath, journey.rider)
        assertEquals("OFFERED_TO_COURIER", offer["status"].asText())
        val version = offer["offerAttempt"].asLong()
        readCurrentAlerts()
        val first = inbox().single()
        assertEquals("SEQUO_RIDER", first["appFamily"].asText())
        assertEquals("RIDER_MISSION_OFFERED", first["eventType"].asText())
        assertEquals(riderId, first["recipientUserId"].asText())
        assertEquals(listOf("IN_APP"), first["deliveries"].map { it["channel"].asText() })
        val link = json.readTree(first["payload"].asText())
        assertEquals(missionId, link["missionId"].asText())
        assertEquals(version, link["offerAttempt"].asLong())
        assertTrue(link.fieldNames().asSequence().all { it in setOf("missionId", "missionReference", "offerAttempt") })
        assertTrue(inbox(unrelatedRider).isEmpty())
        val firstPath = "$inboxPath/${first["id"].asText()}"
        assertEquals(404, call("PATCH", "$firstPath/read", unrelatedRider).statusCode())
        assertEquals(200, call("PATCH", "$firstPath/read", journey.rider).statusCode())
        assertEquals(200, call("POST", "$firstPath/archive", journey.rider).statusCode())
        assertTrue(inbox().isEmpty())
        assertEquals(first["id"], inbox(archived = true).single()["id"])
        assertEquals(200, call("DELETE", "$firstPath/archive", journey.rider).statusCode())

        assertEquals(204, call("POST", "$riderPath/decline", journey.rider, """{"offerAttempt":$version}""").statusCode())
        assertEquals(403, call("GET", riderPath, journey.rider).statusCode())
        assignAndOffer(missionId, journey.admin, journey.courierId, "rider-alert-next-$missionId")
        assertEquals(2, offerCount())
        assertEquals(200, call("POST", "$riderPath/accept", journey.rider).statusCode())
        assertEquals(200, call("POST", "$riderPath/pickup/complete", journey.rider,
            """{"proofMetadata":"Fixture receipt","idempotencyKey":"pickup-$missionId"}""").statusCode())
        val problem = """{"reasonCode":"RECIPIENT_UNREACHABLE","note":"Fixture note stays on the incident","idempotencyKey":"problem-$missionId"}"""
        assertEquals(200, call("POST", "$riderPath/problem", journey.rider, problem).statusCode())
        val reroute = """{"relayPointId":"${relay.id}","customerApproved":true,"reason":"Fixture approval","idempotencyKey":"reroute-$missionId"}"""
        repeat(2) { assertEquals(200, call("POST", "$dispatchPath/relay-reroute", journey.admin, reroute).statusCode()) }
        readCurrentAlerts()
        val alerts = inbox().groupBy { it["eventType"].asText() }
        assertEquals(setOf(version, version + 1), alerts.getValue("RIDER_MISSION_OFFERED")
            .map { json.readTree(it["payload"].asText())["offerAttempt"].asLong() }.toSet())
        val problemAlert = alerts.getValue("DELIVERY_PROBLEM_REPORTED").single()
        val updateAlert = alerts.getValue("RIDER_MISSION_UPDATED").single()
        for (alert in listOf(problemAlert, updateAlert)) {
            assertEquals(riderId, alert["recipientUserId"].asText())
            assertTrue(json.readTree(alert["payload"].asText()).fieldNames().asSequence()
                .all { it in setOf("missionId", "missionReference") })
        }
        assertTrue(inbox(unrelatedRider).isEmpty())
        assertEquals(relay.id, read("GET", riderPath, journey.rider)["relayPointId"].asText())
    }

    @Test
    fun unansweredTargetedOfferReturnsToDispatchAndReachesOnlyTheReplacementRider() {
        val journey = paidPickedUp(autoPickup = false)
        val missionId = journey.missionId
        val dispatchPath = "/api/delivery/missions/$missionId"
        val riderPath = "/api/rider/missions/$missionId"
        val replacement = users.save(User(email = "${UUID.randomUUID()}@fixture.invalid", provider = AuthProvider.EMAIL,
            roles = mutableSetOf(RoleCode.COURIER)))
        val replacementId = requireNotNull(replacement.id)
        val replacementCourier = couriers.save(CourierRecord("courier-$replacementId", userId = replacementId,
            workforceType = "FREELANCER", vehicleType = "MOTO"))
        val replacementToken = jwt.generateAccessToken(UserSession(replacementId, null, AuthProvider.EMAIL, setOf(RoleCode.COURIER)))

        assignAndOffer(missionId, journey.admin, journey.courierId)
        val firstAttempt = read("GET", riderPath, journey.rider)["offerAttempt"].asLong()
        assertEquals(403, call("GET", riderPath, replacementToken).statusCode())
        deliveryMissions.findById(missionId).orElseThrow().also {
            it.updatedAt = Instant.now().minusSeconds(120)
            deliveryMissions.saveAndFlush(it)
        }
        val expired = call("POST", "/api/delivery/missions/expire-stale", journey.admin,
            """{"evaluatedAt":"${Instant.now()}","offerTimeoutMinutes":1,"pickupTimeoutMinutes":1440,"limit":200}""")
        assertEquals(200, expired.statusCode(), expired.body())
        assertEquals("PROBLEM_REPORTED", json.readTree(expired.body()).single { it["id"].asText() == missionId }["status"].asText())
        assertPickupRejected("invalid_mission_transition", call("POST", "$riderPath/accept", journey.rider))
        val recovery = call("POST", "$dispatchPath/resolve-problem", journey.admin,
            """{"action":"REQUEUE_FOR_DISPATCH","reason":"Fixture unanswered offer","replacementCourierId":"${replacementCourier.id}"}""")
        assertEquals(200, recovery.statusCode())
        assertEquals("CREATED", json.readTree(recovery.body())["status"].asText())
        assertEquals(200, call("POST", "$dispatchPath/offer", journey.admin,
            """{"reason":"Fixture fresh offer","idempotencyKey":"fallback-$missionId"}""").statusCode())
        val secondAttempt = read("GET", riderPath, replacementToken)["offerAttempt"].asLong()
        assertTrue(secondAttempt > firstAttempt)
        assertEquals(403, call("GET", riderPath, journey.rider).statusCode())
        assertEquals(200, call("POST", "$riderPath/accept", replacementToken).statusCode())

        for (page in 1..20) {
            if (notificationWorker.dispatchReady("rider-fallback-fixture", 20).scannedEvents < 20) break
        }
        fun offerAttempt(token: String): Long = read("GET", "/api/notifications/inbox?appFamily=SEQUO_RIDER", token)
            .single { it["eventType"].asText() == "RIDER_MISSION_OFFERED" && it["actionUrl"].asText() == "sequo://rider/missions/$missionId" }
            .let { json.readTree(it["payload"].asText())["offerAttempt"].asLong() }
        assertEquals(firstAttempt, offerAttempt(journey.rider))
        assertEquals(secondAttempt, offerAttempt(replacementToken))
    }

    @Test
    fun riderHistoryKeepsTheResolutionStateWithoutTheOperationsNote() {
        val journey = paidPickedUp(autoPickup = false)
        val missionId = journey.missionId
        val dispatchPath = "/api/delivery/missions/$missionId"
        val riderPath = "/api/rider/missions/$missionId"
        fun summary() = read("GET", "/api/rider/missions?summary=true", journey.rider)
            .single { it["id"].asText() == missionId }

        assignAndOffer(missionId, journey.admin, journey.courierId)
        assertEquals(200, call("POST", "$riderPath/accept", journey.rider).statusCode())
        val note = "Fixture internal operations review"
        assertEquals(200, call("POST", "$dispatchPath/force-problem", journey.admin, """{"reason":"$note"}""").statusCode())
        val problem = summary()
        assertEquals("PROBLEM_REPORTED", problem["status"].asText())
        assertTrue(problem["incident"]["awaitingOperations"].asBoolean())
        assertEquals("MERCHANT", problem["incident"]["holder"].asText())
        assertTrue(problem["incident"]["reportedAt"].isTextual)
        assertTrue(problem["incident"]["note"].isNull)
        assertPrivateRiderRead(problem)
        assertTrue(read("GET", dispatchPath, journey.admin)["problemMetadata"].asText().contains(note))

        val resolution = """{"action":"CANCEL_MISSION","reason":"Fixture assignment withdrawn before pickup"}"""
        assertEquals(200, call("POST", "$dispatchPath/resolve-problem", journey.admin, resolution).statusCode())
        val cancelled = summary()
        val closed = read("GET", riderPath, journey.rider)
        for (entry in listOf(cancelled, closed)) {
            assertEquals("CANCELLED", entry["status"].asText())
            assertEquals(problem["publicReference"], entry["publicReference"])
            assertEquals(deliveryMissions.findById(missionId).orElseThrow().updatedAt, Instant.parse(entry["updatedAt"].asText()))
            assertTrue(entry["pickupAt"].isNull)
            assertTrue(entry["deliveredAt"].isNull)
            assertTrue(entry["incident"].isNull)
            assertPrivateRiderRead(entry)
        }
        assertTrue(read("GET", dispatchPath, journey.admin)["problemMetadata"].asText().isNotBlank())
    }

    private fun assertPrivateRiderRead(snapshot: JsonNode) {
        for (field in listOf("pickupProofMetadata", "pickupProofActorId", "pickupProofActorReference",
            "dropoffProofMetadata", "dropoffProofActorId", "dropoffProofActorReference", "assignmentReason", "problemMetadata")) {
            assertFalse(snapshot.hasNonNull(field), field)
        }
    }

    @Test
    fun vendorHandoffAndHistoricalCancelledPickupRemainVisibleUntilCustodyIsResolved() {
        val journey = paidPickedUp(autoPickup = false)
        val missionId = journey.missionId
        val riderPath = "/api/rider/missions/$missionId"
        val vendorPath = "/api/merchant/sub-orders/${journey.subOrderId}"
        assignAndOffer(missionId, journey.admin, journey.courierId)
        assertEquals(200, call("POST", "$riderPath/accept", journey.rider).statusCode())
        assertEquals(409, call("POST", "$vendorPath/handoff", journey.vendor,
            """{"merchantId":"${journey.vendorId}"}""").statusCode())
        val legacyPart = merchantSubOrders.findById(journey.subOrderId).orElseThrow()
        legacyPart.status = MerchantSubOrderStatus.HANDED_TO_COURIER
        legacyPart.handedToCourierAt = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS)
        merchantSubOrders.saveAndFlush(legacyPart)
        val reported = call("POST", "$riderPath/problem", journey.rider,
            """{"reason":"Fixture damaged package already handed over"}""")
        assertEquals(200, reported.statusCode())
        val issue = json.readTree(reported.body())
        assertTrue(issue["pickupAt"].isNull)
        assertEquals("RIDER", issue["incident"]["holder"].asText())
        assertEquals("KEEP_PARCEL_AND_CONTACT_OPERATIONS", issue["incident"]["nextAction"].asText())
        assertEquals(400, call("POST", "/api/delivery/missions/$missionId/resolve-problem", journey.admin,
            """{"action":"CANCEL_MISSION","reason":"Fixture rejected because Vendor already handed over"}""").statusCode())

        jdbc.update("update delivery_missions set status='CANCELLED' where id=?", missionId)
        val cancelled = read("GET", "/api/rider/missions?summary=true", journey.rider)
            .single { it["id"].asText() == missionId }
        assertEquals("CANCELLED", cancelled["status"].asText())
        assertEquals("RIDER", cancelled["incident"]["holder"].asText())
        assertTrue(cancelled["incident"]["awaitingOperations"].asBoolean())
        assertTrue(read("GET", "/api/delivery/missions", journey.admin).any {
            it["id"].asText() == missionId && it["incident"]["holder"].asText() == "RIDER"
        })
        assertFalse(read("GET", "$riderPath/problem", journey.rider)["assignmentReleased"].asBoolean())
    }

    @Test
    fun incidentReceiptDoesNotClaimReleaseWhenOperationsExplicitlyReassignsTheSameRider() {
        val journey = paidPickedUp(autoPickup = false)
        val missionId = journey.missionId
        val riderPath = "/api/rider/missions/$missionId"
        assignAndOffer(missionId, journey.admin, journey.courierId)
        assertEquals(200, call("POST", "$riderPath/accept", journey.rider).statusCode())
        assertEquals(200, call("POST", "$riderPath/problem", journey.rider, """{"reasonCode":"PACKAGE_MISSING"}""").statusCode())
        val response = call("POST", "/api/delivery/missions/$missionId/resolve-problem", journey.admin,
            """{"action":"REQUEUE_FOR_DISPATCH","reason":"Fixture same rider retries prepared pickup","replacementCourierId":"${journey.courierId}"}""")
        assertEquals(200, response.statusCode())
        assertEquals(journey.courierId, json.readTree(response.body())["courierId"].asText())
        val receipt = read("GET", "$riderPath/problem", journey.rider)
        assertFalse(receipt["assignmentReleased"].asBoolean())
        assertTrue(receipt["incident"].isNull)
    }

    @Test
    fun unknownHeldParcelCannotBeResolvedByClosingAnAcceptedAssignment() {
        val journey = paidPickedUp(autoPickup = false)
        val missionId = journey.missionId
        val riderPath = "/api/rider/missions/$missionId"
        assignAndOffer(missionId, journey.admin, journey.courierId)
        assertEquals(200, call("POST", "$riderPath/accept", journey.rider).statusCode())
        jdbc.update("update delivery_missions set merchant_sub_order_id=null where id=?", missionId)
        try {
            val report = call("POST", "$riderPath/problem", journey.rider, """{"reasonCode":"PACKAGE_DAMAGED"}""")
            assertEquals(200, report.statusCode())
            val incident = json.readTree(report.body())["incident"]
            assertEquals("UNKNOWN", incident["holder"].asText())
            assertFalse(incident["canResolveBeforePickup"].asBoolean())
            val ops = "/api/delivery/missions/$missionId"
            for (action in listOf("REQUEUE_FOR_DISPATCH", "CANCEL_MISSION")) {
                assertPickupRejected("incident_holder_unknown", call("POST", "$ops/resolve-problem", journey.admin,
                    """{"action":"$action","reason":"Fixture holder is unresolved"}"""))
            }
            assertPickupRejected("incident_holder_unknown", call("POST", "$ops/cancel", journey.admin,
                """{"reason":"Fixture holder is unresolved"}"""))
            assertEquals("PROBLEM_REPORTED", read("GET", riderPath, journey.rider)["status"].asText())
        } finally {
            jdbc.update("update delivery_missions set merchant_sub_order_id=? where id=?", journey.subOrderId, missionId)
        }
    }

    @Test
    fun incidentRetainsEarlierRecordedRiderPickupWhenLegacyEvidenceFieldsAreAbsent() {
        val journey = paidPickedUp()
        val missionId = journey.missionId
        jdbc.update("""
            update delivery_missions
            set merchant_sub_order_id=null, pickup_at=null, pickup_proof_metadata=null, pickup_proof_actor_id=null
            where id=?
        """.trimIndent(), missionId)
        try {
            val riderPath = "/api/rider/missions/$missionId"
            assertEquals("PICKED_UP_FROM_SELLER", read("GET", riderPath, journey.rider)["status"].asText())
            val reported = call("POST", "$riderPath/problem", journey.rider, """{"reasonCode":"ADDRESS_UNCLEAR"}""")
            assertEquals(200, reported.statusCode())
            assertEquals("RIDER", json.readTree(reported.body())["incident"]["holder"].asText())
            assertEquals("RIDER", read("GET", "$riderPath/problem", journey.rider)["incident"]["holder"].asText())
            assertPickupRejected("mission_already_in_custody", call("POST",
                "/api/delivery/missions/$missionId/resolve-problem", journey.admin,
                """{"action":"REQUEUE_FOR_DISPATCH","reason":"Fixture cannot infer absent legacy proof means no pickup"}"""))
        } finally {
            jdbc.update("update delivery_missions set merchant_sub_order_id=? where id=?", journey.subOrderId, missionId)
        }
    }

    @Test
    fun failedHomeHandoffRequiresStaffCustomerApprovalAndSharedExclusionsForReroute() {
        val site = relayFixture()
        val home = paidPickedUp()
        val withNoLandmark = read("GET", "/api/rider/missions/${home.missionId}", home.rider)["homeDestination"]
        assertTrue(withNoLandmark["streetHint"].isNull)
        assertTrue(withNoLandmark["latitude"].isNumber && withNoLandmark["longitude"].isNumber)
        val path = "/api/delivery/missions/${home.missionId}/relay-reroute"
        val request = """{"relayPointId":"${site.id}","customerApproved":true,"reason":"Customer unavailable at home; agreed relay","idempotencyKey":"reroute-${home.missionId}"}"""
        assertEquals(400, call("POST", path, home.admin, request).statusCode())
        assertEquals(200, call("POST", "/api/rider/missions/${home.missionId}/problem", home.rider,
            """{"reason":"Customer unavailable at home","idempotencyKey":"problem-${home.missionId}"}""").statusCode())
        val holdingRoute = read("GET", "/api/rider/missions/${home.missionId}", home.rider)
        assertEquals("PROBLEM_REPORTED", holdingRoute["status"].asText())
        assertTrue(holdingRoute["homeDestination"].isNull)
        assertTrue(holdingRoute["pickupContactPhone"].isNull)
        assertEquals(403, call("POST", path, home.rider, request).statusCode())
        assertEquals(403, call("POST", path, home.customer.token, request).statusCode())
        assertEquals(400, call("POST", path, home.admin, request.replace("true", "false")).statusCode())
        relayPoints.findById(site.id).orElseThrow().also { it.status = "INACTIVE"; relayPoints.save(it) }
        assertEquals(400, call("POST", path, home.admin, request).statusCode())
        relayPoints.findById(site.id).orElseThrow().also { it.status = "ACTIVE"; relayPoints.save(it) }
        val approved = call("POST", path, home.admin, request)
        assertEquals(200, approved.statusCode(), approved.body())
        assertEquals(200, call("POST", path, home.admin, request).statusCode())
        val mission = read("GET", "/api/rider/missions/${home.missionId}", home.rider)
        assertEquals(site.id, mission["relayDestination"]["id"].asText())
        assertEquals("RELAY_POINT", mission["destinationType"].asText())
        assertTrue(mission["homeDestination"].isNull)
        assertEquals(200, call("POST", "/api/rider/missions/${home.missionId}/relay-deposit", home.rider,
            """{"relayPointId":"${site.id}","lockerCode":"SLOT-1","proofMetadata":"Relay operator accepted custody","idempotencyKey":"rerouted-deposit-${home.missionId}"}""").statusCode())
        val tracking = read("GET", "/api/orders/${home.orderId}", home.customer.token)["deliveries"].single()
        assertEquals("DEPOSITED_AT_RELAY", tracking["status"].asText())
        assertEquals(site.id, tracking["relayDestination"]["id"].asText())
        assertNotNull(deliveryMissions.findById(home.missionId).orElseThrow().relayReroutedAt)
        val rerouteDetail = read("GET", "/api/delivery/missions/${home.missionId}", home.admin)
        val events = rerouteDetail["journey"]["events"].toList()
        val problem = events.single { it["kind"].asText() == "PROBLEM_REPORTED" }
        val rerouted = events.single { it["kind"].asText() == "REROUTED_TO_RELAY" }
        val deposited = events.single { it["kind"].asText() == "RECEIVED_AT_RELAY" }
        assertTrue(Instant.parse(problem["at"].asText()) <= Instant.parse(rerouted["at"].asText()))
        assertTrue(Instant.parse(rerouted["at"].asText()) <= Instant.parse(deposited["at"].asText()))
        assertEquals(tracking["relayDestination"]["name"], rerouted["place"]["name"])
        val freeSite = relayFixture()
        for (category in listOf("food", "perishable", "sensitive", "grocery", "pharmacy")) {
            val excluded = paidPickedUp(category = category)
            assertEquals(200, call("POST", "/api/rider/missions/${excluded.missionId}/problem", excluded.rider,
                """{"reason":"Home handoff failed","idempotencyKey":"problem-${excluded.missionId}"}""").statusCode())
            assertEquals(400, call("POST", "/api/delivery/missions/${excluded.missionId}/relay-reroute", excluded.admin,
                """{"relayPointId":"${freeSite.id}","customerApproved":true,"reason":"Attempt excluded category","idempotencyKey":"reroute-${excluded.missionId}"}""").statusCode())
        }
    }

    @Test
    fun failedDeliveryRecoveryRequiresAnAuthorizedReceivingRelayOperator() {
        val site = relayFixture()
        val journey = paidPickedUp()
        val riderPath = "/api/rider/missions/${journey.missionId}"
        val operationsPath = "/api/delivery/missions/${journey.missionId}"
        val operatorId = requireNotNull(relayPoints.findById(site.id).orElseThrow().operatorUserId)
        val report = call("POST", "$riderPath/problem", journey.rider,
            """{"reasonCode":"RECIPIENT_UNREACHABLE","idempotencyKey":"recovery-problem-${journey.missionId}"}""")
        assertEquals(200, report.statusCode())
        val pendingRoute = read("GET", riderPath, journey.rider)
        val approval = """{"relayPointId":"${site.id}","customerApproved":true,"reason":"Fixture customer approved a relay handoff","idempotencyKey":"recovery-route-${journey.missionId}"}"""

        users.findById(operatorId).orElseThrow().also { it.roles.remove(RoleCode.RELAY_PARTNER); users.save(it) }
        assertEquals(400, call("POST", "$operationsPath/relay-reroute", journey.admin, approval).statusCode())
        val held = read("GET", riderPath, journey.rider)
        assertEquals("PROBLEM_REPORTED", held["status"].asText())
        assertEquals("RIDER", held["incident"]["holder"].asText())
        assertEquals(pendingRoute["updatedAt"], held["updatedAt"])
        assertTrue(held["relayPointId"].isNull)

        users.findById(operatorId).orElseThrow().also { it.roles.add(RoleCode.RELAY_PARTNER); users.save(it) }
        assertEquals(200, call("POST", "$operationsPath/relay-reroute", journey.admin, approval).statusCode())
        val approvedRoute = read("GET", riderPath, journey.rider)
        assertEquals(site.id, approvedRoute["relayPointId"].asText())
        assertEquals(held["pickupAt"], approvedRoute["pickupAt"])
        val deposit = """{"relayPointId":"${site.id}","lockerCode":"SLOT-1","proofMetadata":"Fixture operator confirmed physical receipt","idempotencyKey":"recovery-deposit-${journey.missionId}"}"""

        users.findById(operatorId).orElseThrow().also { it.status = UserStatus.SUSPENDED; users.save(it) }
        assertPickupRejected("relay_site_unavailable", call("POST", "$riderPath/relay-deposit", journey.rider, deposit))
        val untouched = read("GET", riderPath, journey.rider)
        assertEquals("PICKED_UP_FROM_SELLER", untouched["status"].asText())
        assertEquals(approvedRoute["courierId"], untouched["courierId"])
        assertEquals(approvedRoute["pickupAt"], untouched["pickupAt"])
        assertEquals(approvedRoute["updatedAt"], untouched["updatedAt"])
        assertNull(untouched["relayDepositedAt"].textValue())
        assertEquals(HubLockerStatus.AVAILABLE, relayLockers.findById(site.slotId).orElseThrow().status)
        assertEquals(0, jdbc.queryForObject("select count(*) from relay_parcels where delivery_mission_id=?",
            Int::class.java, journey.missionId))

        users.findById(operatorId).orElseThrow().also { it.status = UserStatus.ACTIVE; users.save(it) }
        assertEquals(200, call("POST", "$riderPath/relay-deposit", journey.rider, deposit).statusCode())
        val parcelId = requireNotNull(jdbc.queryForObject("select id from relay_parcels where delivery_mission_id=?",
            String::class.java, journey.missionId))
        assertEquals("Deposited", read("GET", "/api/relay/parcels/$parcelId", site.operator)["status"].asText())
    }

    @Test
    fun legacyRecordedRiderPickupCanDepositWithoutAPickupTimestamp() {
        val site = relayFixture()
        val journey = paidPickedUp(site.id)
        jdbc.update("update delivery_missions set pickup_at=null where id=?", journey.missionId)
        val rider = read("GET", "/api/rider/missions/${journey.missionId}", journey.rider)
        assertEquals("PICKED_UP_FROM_SELLER", rider["status"].asText())
        val reference = rider["relayParcelReference"].textValue()
        assertTrue(!reference.isNullOrBlank())
        val parcelId = depositForRiderCollection(site, journey)
        val deposited = read("GET", "/api/relay/parcels/$parcelId", site.operator)
        assertEquals(reference, deposited["publicReference"].asText())
        assertEquals("Deposited", deposited["status"].asText())
    }

    @Test
    fun reportedRelayCanMoveToAnotherApprovedSiteWithoutChangingRiderCustody() {
        val original = relayFixture()
        val replacement = relayFixture()
        val third = relayFixture()
        val journey = paidPickedUp(original.id)
        val riderPath = "/api/rider/missions/${journey.missionId}"
        val opsPath = "/api/delivery/missions/${journey.missionId}"
        val originalRoute = read("GET", riderPath, journey.rider)
        val reference = originalRoute["relayParcelReference"].asText()
        fun report(attempt: String): JsonNode {
            val response = call("POST", "$riderPath/problem", journey.rider,
                """{"reason":"Assigned relay could not receive the parcel","idempotencyKey":"$attempt-${journey.missionId}"}""")
            assertEquals(200, response.statusCode())
            return read("GET", opsPath, journey.admin)
        }
        val site = relayPoints.findById(original.id).orElseThrow()
        site.status = "INACTIVE"
        relayPoints.save(site)
        val firstProblem = report("problem-relay")
        fun rerouteBody(from: JsonNode, target: String, attempt: String, approved: Boolean = true): String =
            json.createObjectNode().put("relayPointId", target)
                .put("expectedRelayPointId", from["relayPointId"].asText())
                .put("expectedUpdatedAt", from["updatedAt"].asText())
                .put("customerApproved", approved).put("reason", "Customer agreed to the replacement relay")
                .put("idempotencyKey", "$attempt-${journey.missionId}").toString()
        val path = "$opsPath/relay-reroute"
        val firstApproval = rerouteBody(firstProblem, replacement.id, "first-reroute")
        assertEquals(403, call("POST", path, journey.rider, firstApproval).statusCode())
        assertEquals(400, call("POST", path, journey.admin, rerouteBody(firstProblem, replacement.id, "no-approval", false)).statusCode())
        assertEquals(400, call("POST", path, journey.admin, rerouteBody(firstProblem, original.id, "same-site")).statusCode())
        val withoutExpected = json.readTree(firstApproval) as com.fasterxml.jackson.databind.node.ObjectNode
        withoutExpected.remove(listOf("expectedRelayPointId", "expectedUpdatedAt"))
        assertEquals(400, call("POST", path, journey.admin, withoutExpected.toString()).statusCode())
        assertEquals(200, call("POST", path, journey.admin, firstApproval).statusCode())
        assertEquals(200, call("POST", path, journey.admin, firstApproval).statusCode())
        val secondProblem = report("replacement-relay-problem")
        assertEquals(400, call("POST", path, journey.admin, rerouteBody(firstProblem, third.id, "stale-approval")).statusCode())
        assertEquals(200, call("POST", path, journey.admin, rerouteBody(secondProblem, third.id, "second-reroute")).statusCode())
        assertEquals(400, call("POST", path, journey.admin, firstApproval).statusCode())

        val current = read("GET", riderPath, journey.rider)
        assertEquals("PICKED_UP_FROM_SELLER", current["status"].asText())
        assertEquals(journey.courierId, current["courierId"].asText())
        assertEquals(originalRoute["pickupAt"], current["pickupAt"])
        assertEquals(reference, current["relayParcelReference"].asText())
        assertEquals(third.id, current["relayPointId"].asText())
        assertTrue(current["relayDepositedAt"].isNull)
        assertEquals(0, jdbc.queryForObject("select count(*) from relay_parcels where delivery_mission_id=?",
            Int::class.java, journey.missionId))
        val wrongDeposit = call("POST", "$riderPath/relay-deposit", journey.rider,
            """{"relayPointId":"${replacement.id}","lockerCode":"SLOT-1","proofMetadata":"Fixture receipt","idempotencyKey":"wrong-site"}""")
        assertEquals(400, wrongDeposit.statusCode())
        assertEquals("relay_destination_mismatch", json.readTree(wrongDeposit.body())["code"].asText())
        val parcelId = depositForRiderCollection(third, journey)
        val deposited = read("GET", "/api/relay/parcels/$parcelId", third.operator)
        assertEquals("Deposited", deposited["status"].asText())
        assertEquals(reference, deposited["publicReference"].asText())
        val tracking = read("GET", "/api/orders/${journey.orderId}", journey.customer.token)
        assertEquals("ACCEPTED_FOR_FULFILLMENT", tracking["order"]["orderStatus"].asText())
        assertEquals("DEPOSITED_AT_RELAY", tracking["deliveries"].single()["status"].asText())
    }

    @Test
    fun managedRelayPickupIsOwnedReloadableExpiredAndReleasedAtomically() {
        val site = relayFixture(); val journey = paidPickedUp(site.id)
        val deposit = call("POST", "/api/rider/missions/${journey.missionId}/relay-deposit", journey.rider,
            """{"relayPointId":"${site.id}","lockerCode":"SLOT-1","proofMetadata":"Custody accepted","idempotencyKey":"deposit-${journey.missionId}"}""")
        assertEquals(200, deposit.statusCode(), deposit.body())
        val path = "/api/orders/${journey.orderId}/relay-pickups"
        val response = call("GET", path, journey.customer.token)
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElse(""))
        val original = json.readTree(response.body()).single()
        assertEquals("READY", original["credentialState"].asText())
        assertTrue(original["numericCode"].asText().matches(Regex("[0-9]{6}")))
        assertEquals(original, read("GET", path, journey.customer.token).single())
        assertEquals(404, call("GET", path, fixture().token).statusCode())
        for (token in listOf(journey.admin, site.operator)) assertEquals(403, call("GET", path, token).statusCode())
        val rows = original["qrModules"].map { it.asText() }; val size = rows.size
        val pixels = IntArray(size * size) { if (rows[it / size][it % size] == '1') 0xff000000.toInt() else 0xffffffff.toInt() }
        val bitmap = com.google.zxing.BinaryBitmap(com.google.zxing.common.HybridBinarizer(com.google.zxing.RGBLuminanceSource(size, size, pixels)))
        assertEquals(original["qrNonce"].asText(), com.google.zxing.qrcode.QRCodeReader().decode(bitmap, mapOf(com.google.zxing.DecodeHintType.PURE_BARCODE to true)).text)
        val parcelId = original["parcelId"].asText()
        val saved = relayCredentials.findFirstByRelayParcelIdOrderByCreatedAtDesc(parcelId)!!
        assertEquals(1, saved.customerDeliveryVersion)
        assertFalse(saved.codeHash.contains(original["numericCode"].asText()))
        jdbc.update("update relay_pickup_codes set expires_at=? where id=?", java.sql.Timestamp.from(Instant.now().minusSeconds(1)), saved.id)
        val expired = read("GET", path, journey.customer.token).single()
        assertEquals("EXPIRED", expired["credentialState"].asText()); assertTrue(expired["numericCode"].isNull)
        val releasePath = "/api/relay/parcels/$parcelId/release"
        val key = "pickup-$parcelId"
        fun body(qr: String, identity: Boolean = true, retryKey: String = key) = """{"relayPointId":"${site.id}","rawQrNonce":"$qr","identityDocumentMatched":$identity,"eventId":"release-$parcelId","idempotencyKey":"$retryKey"}"""
        assertEquals(400, call("POST", releasePath, site.operator, body(original["qrNonce"].asText())).statusCode())
        assertEquals(200, call("POST", "$path/$parcelId/credential", journey.customer.token).statusCode())
        val renewed = read("GET", path, journey.customer.token).single()
        assertEquals("READY", renewed["credentialState"].asText())
        assertFalse(original["qrNonce"] == renewed["qrNonce"])
        assertEquals(400, call("POST", releasePath, site.operator, body(original["qrNonce"].asText())).statusCode())
        assertEquals(400, call("POST", releasePath, site.operator, body(renewed["qrNonce"].asText(), false)).statusCode())
        val calls = (1..2).map { CompletableFuture.supplyAsync { call("POST", releasePath, site.operator, body(renewed["qrNonce"].asText())) } }.map { it.join() }
        calls.forEach { assertEquals(200, it.statusCode(), it.body()) }
        assertEquals(400, call("POST", releasePath, site.operator, body(renewed["qrNonce"].asText(), retryKey = "different-$key")).statusCode())
        val closed = read("GET", path, journey.customer.token).single()
        assertEquals("CLOSED", closed["credentialState"].asText()); assertTrue(closed["numericCode"].isNull)
        val order = read("GET", "/api/orders/${journey.orderId}", journey.customer.token)
        assertEquals("DELIVERED", order["order"]["orderStatus"].asText())
        assertEquals("RELEASED_BY_RELAY", order["deliveries"].single()["status"].asText())
        assertEquals(1, read("GET", "/api/relay/parcels/$parcelId", site.operator)["history"].count { it["type"].asText() == "RelayRelease" })
    }

    @Test
    fun overdueReviewAndSellerReturnAreExplicitScopedAndDoNotChargeAutomatically() {
        val site = relayFixture(); val journey = paidPickedUp(site.id)
        assertEquals(200, call("POST", "/api/rider/missions/${journey.missionId}/relay-deposit", journey.rider,
            """{"relayPointId":"${site.id}","lockerCode":"SLOT-1","proofMetadata":"Custody accepted","idempotencyKey":"deposit-${journey.missionId}"}""").statusCode())
        val parcelId = "mission-${journey.missionId}"
        val returnPath = "/api/relay/parcels/$parcelId/return-to-seller"
        val returned = """{"eventId":"return-$parcelId","idempotencyKey":"return-$parcelId","metadata":"Seller physically received staged parcel"}"""
        assertEquals(400, call("POST", returnPath, journey.admin, returned).statusCode())
        val old = Instant.now().minusSeconds(30L * 86400 + 1)
        jdbc.update("update relay_parcels set deposited_at=?,fee_starts_at=? where id=?", java.sql.Timestamp.from(old), java.sql.Timestamp.from(old.plusSeconds(8L * 86400)), parcelId)
        assertTrue(read("GET", "/api/relay/parcels/overdue?relayPointId=${site.id}", site.operator).any { it["id"].asText() == parcelId })
        assertEquals(200, call("POST", "/api/relay/parcels/deadlines/evaluate", site.operator, """{"relayPointId":"${site.id}"}""").statusCode())
        assertEquals(200, call("POST", "/api/relay/parcels/$parcelId/review", site.operator,
            """{"eventId":"review-$parcelId","idempotencyKey":"review-$parcelId","metadata":"Hold for SEQUO seller coordination"}""").statusCode())
        val parcel = read("GET", "/api/relay/parcels/$parcelId", site.operator)
        assertEquals("ReturnToSellerReview", parcel["status"].asText())
        assertTrue(parcel["history"].any { it["message"].asText().contains("seller coordination") })
        assertEquals(403, call("POST", returnPath, site.operator, returned).statusCode())
        repeat(2) { assertEquals(200, call("POST", returnPath, journey.admin, returned).statusCode()) }
        assertEquals("ReturnedToSeller", read("GET", "/api/relay/parcels/$parcelId", site.operator)["status"].asText())
        assertTrue(read("GET", "/api/relay/parcels/overdue?relayPointId=${site.id}", site.operator).none { it["id"].asText() == parcelId })
        val returnedMission = read("GET", "/api/rider/missions/${journey.missionId}", journey.rider)
        assertEquals("CANCELLED", returnedMission["status"].asText())
        assertTrue(returnedMission["incident"].isNull)
        assertTrue(read("GET", "/api/relay/parcels/storage-fees?relayPointId=${site.id}", journey.admin).isEmpty)
    }

    @Test
    fun configuredModesPersistThroughFulfillmentWithSubscriberPriorityAndIndependentFallback() {
        val settings = modeFixtureSettings()
        modeEnvironment.propertySources.addFirst(org.springframework.core.env.MapPropertySource("task16-fixture", settings))
        val originalStatuses = couriers.findAll().associate { it.id to it.status }
        try {
            for (choice in listOf("EXPRESS", "CLASSIC", "DEFERRED")) {
                couriers.findAll().forEach { it.status = "INACTIVE"; couriers.save(it) }
                val journey = paidPickedUp(deliveryMode = choice, subscriber = choice != "CLASSIC", autoPickup = false)
                val salaryUser = users.save(User(email = "salary-${UUID.randomUUID()}@fixture.invalid", provider = AuthProvider.EMAIL, roles = mutableSetOf(RoleCode.COURIER)))
                val salary = couriers.save(CourierRecord("salary-${UUID.randomUUID()}", userId = salaryUser.id, workforceType = "SEQUO_SALARIED", vehicleType = "MOTO"))
                if (choice == "DEFERRED") assertEquals(200, call("POST", "/api/delivery/missions/couriers/pause", journey.admin,
                    """{"courierId":"${salary.id}","reason":"Fixture unavailable"}""").statusCode())
                val path = "/api/delivery/missions/${journey.missionId}/assign-policy"
                assertEquals(403, call("POST", path, journey.customer.token).statusCode())
                assertEquals(403, call("POST", path, journey.rider).statusCode())
                val assignedResponse = call("POST", path, journey.admin)
                assertEquals(200, assignedResponse.statusCode(), assignedResponse.body())
                val assigned = json.readTree(assignedResponse.body())
                assertEquals(choice, assigned["deliveryOption"]["id"].asText())
                assertEquals("LOCAL_FIXTURE_ONLY", assigned["deliveryOption"]["zoneId"].asText())
                assertEquals(400, assigned["deliveryOption"]["deliveryFeeCfa"].asInt())
                assertEquals(choice != "CLASSIC", assigned["subscriberPriority"].asBoolean())
                assertEquals(if (choice == "EXPRESS") "SequoSalaried" else "Freelancer", assigned["assignmentWorkforceType"].asText())
                if (choice == "EXPRESS") assertEquals(salary.id, assigned["courierId"].asText())
                assertEquals(assigned["courierId"], readPost(path, journey.admin)["courierId"])
                val courier = couriers.findById(assigned["courierId"].asText()).orElseThrow()
                val rider = jwt.generateAccessToken(UserSession(requireNotNull(courier.userId), null, AuthProvider.EMAIL, setOf(RoleCode.COURIER)))
                assertEquals(200, call("POST", "/api/delivery/missions/${journey.missionId}/offer", journey.admin).statusCode())
                assertEquals(200, call("POST", "/api/rider/missions/${journey.missionId}/accept", rider).statusCode())
                val mission = read("GET", "/api/rider/missions/${journey.missionId}", rider)
                assertEquals(assigned["deliveryOption"], mission["deliveryOption"])
                val ops = read("GET", "/api/admin/web/deliveries", journey.admin)["missions"].single { it["id"].asText() == journey.missionId }
                assertEquals(assigned["deliveryOption"], ops["deliveryOption"])
                assertEquals(200, call("POST", "/api/rider/missions/${journey.missionId}/pickup/complete", rider,
                    """{"proofMetadata":"Mode fixture pickup","idempotencyKey":"pickup-${journey.missionId}"}""").statusCode())
                val deliveryCode = mission["deliveryCode"].asText()
                val credential = call("POST", "/api/orders/${journey.orderId}/deliveries/$deliveryCode/delivery-pin", journey.customer.token)
                assertEquals(200, credential.statusCode())
                val pin = json.readTree(credential.body())["pin"].asText()
                assertEquals(200, call("POST", "/api/rider/missions/${journey.missionId}/delivery/complete", rider,
                    """{"deliveryPin":"$pin","idempotencyKey":"delivered-${journey.missionId}"}""").statusCode())
                val order = read("GET", "/api/orders/${journey.orderId}", journey.customer.token)
                assertEquals("DELIVERED", order["order"]["orderStatus"].asText())
                assertEquals(assigned["deliveryOption"], order["deliveries"].single()["deliveryOption"])
            }
        } finally {
            modeEnvironment.propertySources.remove("task16-fixture")
            couriers.findAll().forEach { it.status = originalStatuses[it.id] ?: "INACTIVE"; couriers.save(it) }
        }
    }

    @Test
    fun tokoinExpressPilotOnlyAcceptsSeededMealsWithinCoverageWithoutPayment() {
        val settings = mapOf<String, Any>(
            "sequo.delivery.modes.express.enabled" to false,
            "sequo.testing.express-pilot.enabled" to true,
            "sequo.testing.express-pilot.zone-id" to "LOME_TOKOIN_TEST",
            "sequo.testing.express-pilot.max-distance-km" to 5,
            "sequo.testing.express-pilot.eta-min-minutes" to 30,
            "sequo.testing.express-pilot.eta-max-minutes" to 60,
        )
        val sourceName = "tokoin-express-pilot-fixture"
        modeEnvironment.propertySources.addFirst(org.springframework.core.env.MapPropertySource(sourceName, settings))
        val shopId = "demo-v1-shop-saveurs"
        try {
            val customer = fixture()
            val ordinary = products.findById(customer.productId).orElseThrow()
            ordinary.category = "food"
            products.saveAndFlush(ordinary)
            assertFalse(read("GET", "/api/catalog/products/${ordinary.id}", customer.token)["canAcceptOrders"].asBoolean())
            assertEquals(400, call("GET", "/api/cart/quote?addressId=${customer.addressId}", customer.token).statusCode())
            val existingLine = read("GET", "/api/cart", customer.token)["items"].single()["id"].asText()
            val removed = call("DELETE", "/api/cart/items/$existingLine", customer.token)
            assertTrue(removed.statusCode() in 200..299, removed.body())

            merchants.saveAndFlush(MerchantRecord(id = shopId, name = "[TEST] Saveurs"))
            val meal = products.saveAndFlush(ProductRecord(
                id = "demo-v1-saveurs-97", merchantId = shopId, name = "[TEST] Tokoin meal", category = "food",
                kind = CatalogProductKind.SellerSpecific, basePriceCfa = 1800,
            ))
            val mealPath = "/api/catalog/products/${meal.id}"
            val listed = read("GET", mealPath, customer.token)
            assertTrue(listed["canAcceptOrders"].asBoolean())
            assertEquals("EXPRESS_ONLY", listed["orderingMode"].asText())
            val added = call("PUT", "/api/cart/items", customer.token, """{"productId":"${meal.id}","quantity":1}""")
            assertEquals(200, added.statusCode(), added.body())

            val address = addresses.findById(customer.addressId).orElseThrow()
            address.latitude = 6.1725
            val outsideAddress = addresses.saveAndFlush(CustomerAddressRecord(
                "${customer.addressId}-outside", customer.userId, CustomerAddressKind.HOME, "Outside Tokoin",
                address.recipientName, address.phoneNumber, "Lomé", latitude = 6.1725, longitude = 1.2814,
            ))
            val outside = call("GET", "/api/cart/quote?addressId=${outsideAddress.id}", customer.token)
            assertEquals(400, outside.statusCode(), outside.body())
            val unavailable = json.readTree(outside.body())["details"]["unavailableDeliveryModes"]
                .single { it["id"].asText() == "EXPRESS" }
            assertEquals("UNAVAILABLE", unavailable["reason"].asText())
            address.longitude = 1.2514
            addresses.saveAndFlush(address)

            val admin = fixtureToken("tokoin-express-pilot-admin", RoleCode.ADMIN)
            val storePath = "/api/admin/web/merchants/$shopId/store"
            fun updateOpen(open: Boolean) {
                val revision = read("GET", storePath, admin)["updatedAt"].asText()
                val updated = call("PUT", storePath, admin, """{"open":$open,"acceptingOrders":$open,"timezone":"Africa/Lome",
                    "openingHours":[],"temporaryExceptions":[],"reason":"Fixture shop status",
                    "expectedUpdatedAt":"$revision","idempotencyKey":"${UUID.randomUUID()}"}""")
                assertEquals(200, updated.statusCode(), updated.body())
            }
            updateOpen(false)
            assertFalse(read("GET", mealPath, customer.token)["canAcceptOrders"].asBoolean())
            val closed = call("GET", "/api/cart/quote?addressId=${address.id}", customer.token)
            assertEquals(400, closed.statusCode(), closed.body())
            assertEquals("merchant_not_accepting_orders", json.readTree(closed.body())["code"].asText())
            updateOpen(true)

            val quote = quote(customer)
            assertTrue(quote["testOrderAvailable"].asBoolean())
            assertTrue(quote["distanceMeters"].asInt() in 2000..2500)
            val option = quote["availableDeliveryModes"].single()
            assertEquals("EXPRESS", option["id"].asText())
            assertEquals("LOME_TOKOIN_TEST", option["zoneId"].asText())
            assertEquals(30, option["etaMinMinutes"].asInt())
            assertEquals(60, option["etaMaxMinutes"].asInt())
            val payload = """{"addressId":"${address.id}","quoteRevision":"${quote["revision"].asText()}",
                "deliveryMode":"EXPRESS","paymentProvider":"yas_togo","testOrder":true}"""
            val paid = call("POST", "/api/orders/checkouts", customer.token, payload.replace("\"testOrder\":true", "\"testOrder\":false"))
            assertEquals(400, paid.statusCode(), paid.body())
            assertTrue(pending.findByCustomerIdOrderByCreatedAtDesc(customer.userId).isEmpty())
            val pendingTest = call("POST", "/api/orders/checkouts", customer.token, payload)
            assertEquals(202, pendingTest.statusCode(), pendingTest.body())
            val checkoutId = json.readTree(pendingTest.body())["checkoutId"].asText()
            read("POST", "/api/orders/checkouts/$checkoutId/test-payment", customer.token)
            val order = assertNotNull(orders.findByCheckoutId(checkoutId))
            assertTrue(order.paymentReference.startsWith("TEST_NO_FUNDS:"))
            assertEquals(0, jdbc.queryForObject("select count(*) from payment_webhook_events where checkout_id=?", Int::class.java, checkoutId))
        } finally {
            modeEnvironment.propertySources.remove(sourceName)
        }
    }

    @Test
    fun staleOrOutOfZoneDeliveryChoicesCannotBypassAuthoritativeQuote() {
        val settings = modeFixtureSettings()
        modeEnvironment.propertySources.addFirst(org.springframework.core.env.MapPropertySource("task16-fixture", settings))
        try {
            val fixture = fixture()
            fun reviewed() = read("GET", "/api/cart/quote?addressId=${fixture.addressId}&deliveryMode=CLASSIC", fixture.token)
            val quote = reviewed()
            assertEquals(3, quote["availableDeliveryModes"].size())
            val body = """{"addressId":"${fixture.addressId}","quoteRevision":"${quote["revision"].asText()}","deliveryMode":"CLASSIC","paymentProvider":"yas_togo","subscriberPriority":true,"distanceKm":0,"totalCfa":1}"""
            settings["sequo.delivery.modes.classic.enabled"] = false
            val unavailable = call("GET", "/api/cart/quote?addressId=${fixture.addressId}&deliveryMode=CLASSIC", fixture.token)
            assertEquals(400, unavailable.statusCode(), unavailable.body())
            assertEquals("delivery_option_unavailable", json.readTree(unavailable.body())["code"].asText())
            assertEquals(409, call("POST", "/api/orders/checkouts", fixture.token, body).statusCode())
            assertTrue(pending.findByCustomerIdOrderByCreatedAtDesc(fixture.userId).isEmpty())
            settings["sequo.delivery.modes.classic.enabled"] = true
            settings["sequo.delivery.modes.classic.eta-max-minutes"] = 300
            assertEquals(409, call("POST", "/api/orders/checkouts", fixture.token, body).statusCode())
            addresses.findById(fixture.addressId).orElseThrow().also { it.longitude = 0.2; addresses.save(it) }
            for (mode in listOf("", "&deliveryMode=CLASSIC")) {
                val outside = call("GET", "/api/cart/quote?addressId=${fixture.addressId}$mode", fixture.token)
                assertEquals(400, outside.statusCode())
                assertEquals("delivery_address_outside_zone", json.readTree(outside.body())["code"].asText())
            }
            for ((longitude, fee) in listOf(0.0449 to 400, 0.0451 to 500)) {
                addresses.findById(fixture.addressId).orElseThrow().also { it.longitude = longitude; addresses.save(it) }
                assertEquals(fee, reviewed()["deliveryFeeCfa"].asInt())
            }
            val fresh = reviewed()
            val accepted = call("POST", "/api/orders/checkouts", fixture.token, body.replace(quote["revision"].asText(), fresh["revision"].asText()))
            assertEquals(202, accepted.statusCode(), accepted.body())
            val stored = pending.findByCustomerIdOrderByCreatedAtDesc(fixture.userId).single()
            assertFalse(json.readPendingRequest(stored.requestPayload).subscriberPriority)
        } finally { modeEnvironment.propertySources.remove("task16-fixture") }
    }

    @Test
    fun implicitDeliveryChoiceUsesAvailableFallback() {
        val settings = modeFixtureSettings()
        modeEnvironment.propertySources.addFirst(org.springframework.core.env.MapPropertySource("delivery-offers-fixture", settings))
        try {
            val fixture = fixture()
            fun quote() = read("GET", "/api/cart/quote?addressId=${fixture.addressId}", fixture.token)

            assertEquals("EXPRESS", quote()["deliveryOption"]["id"].asText())
            settings["sequo.delivery.modes.express.enabled"] = false
            assertEquals("CLASSIC", quote()["deliveryOption"]["id"].asText())
            settings["sequo.delivery.modes.classic.enabled"] = false
            assertEquals("DEFERRED", quote()["deliveryOption"]["id"].asText())
            settings["sequo.delivery.modes.deferred.enabled"] = false

            val noOffers = quote()
            assertTrue(noOffers.path("deliveryOption").isNull)
            assertTrue(noOffers["availableDeliveryModes"].isEmpty)
            val unavailable = noOffers["unavailableDeliveryModes"].single()
            assertEquals("DEFERRED", unavailable["id"].asText())
            assertEquals("UNAVAILABLE", unavailable["reason"].asText())
            assertTrue(unavailable["cartItemIds"].isEmpty)
        } finally {
            modeEnvironment.propertySources.remove("delivery-offers-fixture")
        }
    }

    @Test
    fun policyAssignmentCannotReserveOneCourierForTwoConcurrentMissions() {
        modeEnvironment.propertySources.addFirst(org.springframework.core.env.MapPropertySource("task16-fixture", modeFixtureSettings()))
        val statuses = couriers.findAll().associate { it.id to it.status }
        try {
            val first = paidPickedUp(deliveryMode = "CLASSIC", autoPickup = false)
            val second = paidPickedUp(deliveryMode = "CLASSIC", autoPickup = false)
            val eligibleId = couriers.findByUserId(requireNotNull(jwt.parseAccessToken(first.rider)).userId)!!.id
            couriers.findAll().forEach { it.status = if (it.id == eligibleId) "ACTIVE" else "INACTIVE"; couriers.save(it) }
            val calls = listOf(first, second).map { journey -> CompletableFuture.supplyAsync {
                call("POST", "/api/delivery/missions/${journey.missionId}/assign-policy", journey.admin)
            } }.map { it.join() }
            assertEquals(1, calls.count { it.statusCode() == 200 })
            assertEquals(1, calls.count { it.statusCode() == 409 })
            assertEquals(1, listOf(first, second).count { deliveryMissions.findById(it.missionId).orElseThrow().courierId == eligibleId })
        } finally {
            modeEnvironment.propertySources.remove("task16-fixture")
            couriers.findAll().forEach { it.status = statuses[it.id] ?: "INACTIVE"; couriers.save(it) }
        }
    }

    @Test
    fun manualReassignmentRefreshesWorkforceAndPreservesIndependentFeeEstimate() {
        val journey = paidPickedUp(autoPickup = false)
        val salaryUser = users.save(User(email = "salary-${UUID.randomUUID()}@fixture.invalid", provider = AuthProvider.EMAIL, roles = mutableSetOf(RoleCode.COURIER)))
        val salary = couriers.save(CourierRecord("salary-${UUID.randomUUID()}", userId = salaryUser.id, workforceType = "SEQUO_SALARIED", vehicleType = "MOTO"))
        val path = "/api/delivery/missions/${journey.missionId}"
        val salaried = call("POST", "$path/assign", journey.admin, """{"courierId":"${salary.id}"}""")
        assertEquals(200, salaried.statusCode(), salaried.body())
        assertEquals(0, json.readTree(salaried.body())["courierFeeCfa"].asInt())
        val independent = couriers.findByUserId(requireNotNull(jwt.parseAccessToken(journey.rider)).userId)!!
        val changed = call("POST", "$path/reassign", journey.admin, """{"courierId":"${independent.id}"}""")
        assertEquals(200, changed.statusCode(), changed.body())
        val snapshot = json.readTree(changed.body())
        assertEquals("Freelancer", snapshot["assignmentWorkforceType"].asText())
        assertEquals(400, snapshot["courierFeeCfa"].asInt())
        assertEquals(400, deliveryMissions.findById(journey.missionId).orElseThrow().freelancerFeeEstimateCfa)
    }

    private fun modeFixtureSettings(): MutableMap<String, Any> = mutableMapOf<String, Any>(
        "sequo.delivery.zone-id" to "LOCAL_FIXTURE_ONLY", "sequo.delivery.max-distance-km" to 10.0,
    ).also { settings ->
        for ((mode, times) in mapOf("express" to (30 to 60), "classic" to (120 to 240), "deferred" to (1440 to 2880))) {
            settings["sequo.delivery.modes.$mode.enabled"] = true
            settings["sequo.delivery.modes.$mode.eta-min-minutes"] = times.first
            settings["sequo.delivery.modes.$mode.eta-max-minutes"] = times.second
        }
    }

    private data class RelayFixture(val id: String, val slotId: String, val operator: String)
    private fun relayFixture(): RelayFixture {
        val user = users.save(User(email = "operator-${UUID.randomUUID()}@fixture.invalid", provider = AuthProvider.EMAIL, roles = mutableSetOf(RoleCode.RELAY_PARTNER)))
        val id = "relay-${UUID.randomUUID()}"
        relayPoints.save(dev.orestegabo.sequo_api.domain.party.RelayPointRecord(
            id = id, operatorUserId = user.id, name = "Fixture relay", city = "Lomé",
            neighborhood = "Fixture area", landmark = "Public fixture landmark", latitude = 0.0, longitude = 0.02,
        ))
        val time = java.sql.Timestamp.from(Instant.now())
        jdbc.update("insert into relay_locker_grids (id,relay_point_id,grid_code,label,created_at,updated_at,version) values (?,?,?,?,?,?,0)", id, id, id, "Staging logical grid", time, time)
        val slotId = "slot-$id"
        relayLockers.save(dev.orestegabo.sequo_api.domain.hub.RelayLockerRecord(id = slotId, relayPointId = id, relayLockerGridId = id, lockerCode = "SLOT-1"))
        return RelayFixture(id, slotId, jwt.generateAccessToken(UserSession(requireNotNull(user.id), user.email, AuthProvider.EMAIL, setOf(RoleCode.RELAY_PARTNER))))
    }

    private data class RelayJourney(
        val customer: Fixture,
        val orderId: String,
        val missionId: String,
        val rider: String,
        val admin: String,
        val courierId: String,
        val vendorId: String,
        val vendor: String,
        val subOrderId: String,
    )
    private fun paidPickedUp(
        relayId: String? = null,
        category: String? = null,
        deliveryMode: String? = null,
        subscriber: Boolean = false,
        autoPickup: Boolean = true,
        useHomeDestination: Boolean = true,
    ): RelayJourney {
        val fixture = fixture()
        if (subscriber) {
            val plan = subscriptionPlans.save(dev.orestegabo.sequo_api.domain.platform.SubscriptionPlanRecord("fixture-plan-${fixture.userId}", "Fixture paid plan", 1000, 0, approvalReference = "LOCAL_FIXTURE_ONLY"))
            subscriptions.save(dev.orestegabo.sequo_api.domain.platform.CustomerSubscriptionRecord("fixture-sub-${fixture.userId}", fixture.userId, plan.id,
                status = dev.orestegabo.sequo_api.domain.platform.CustomerSubscriptionStatus.ACTIVE, startedAt = Instant.now().minusSeconds(86400), currentPeriodEndsAt = Instant.now().plusSeconds(30L * 86400),
                currentPeriodStartsAt = Instant.now().minusSeconds(86400), activationReference = "LOCAL_FIXTURE_ONLY"))
        }
        if (category != null) products.findById(fixture.productId).orElseThrow().also {
            it.category = category
            if (category in listOf("food", "perishable")) saveFixtureCameraPhoto(it) else products.save(it)
        }
        fun account(role: RoleCode): Pair<String, String> {
            val user = users.save(User(email = "${UUID.randomUUID()}@fixture.invalid", provider = AuthProvider.EMAIL, roles = mutableSetOf(role)))
            return requireNotNull(user.id) to jwt.generateAccessToken(UserSession(requireNotNull(user.id), user.email, AuthProvider.EMAIL, setOf(role)))
        }
        val merchantId = requireNotNull(products.findById(fixture.productId).orElseThrow().merchantId)
        val owner = account(RoleCode.MERCHANT_OWNER)
        memberships.save(MerchantMembership(userId = owner.first, merchantId = merchantId, role = RoleCode.MERCHANT_OWNER))
        val merchant = jwt.generateAccessToken(UserSession(owner.first, null, AuthProvider.EMAIL, setOf(RoleCode.MERCHANT_OWNER), setOf(merchantId)))
        val admin = account(RoleCode.ADMIN).second
        val rider = account(RoleCode.COURIER)
        val courier = couriers.save(CourierRecord(id = "courier-${rider.first}", userId = rider.first, workforceType = "FREELANCER", vehicleType = "MOTO"))
        val addressId = fixture.addressId.takeIf { useHomeDestination }
        val quoteQuery = listOfNotNull(
            addressId?.let { "addressId=$it" },
            relayId?.let { "relayPointId=$it" },
            deliveryMode?.let { "deliveryMode=$it" },
        ).joinToString("&")
        val quote = read("GET", "/api/cart/quote?$quoteQuery", fixture.token)
        val checkoutBody = json.createObjectNode()
            .put("quoteRevision", quote["revision"].asText())
            .put("paymentProvider", "yas_togo")
        addressId?.let { checkoutBody.put("addressId", it) }
        relayId?.let { checkoutBody.put("relayPointId", it) }
        deliveryMode?.let { checkoutBody.put("deliveryMode", it) }
        val submit = call("POST", "/api/orders/checkouts", fixture.token, checkoutBody.toString())
        assertEquals(202, submit.statusCode(), submit.body())
        val checkout = json.readTree(submit.body()); val id = checkout["checkoutId"].asText()
        assertEquals(202, webhook("""{"eventId":"relay-journey-$id","checkoutId":"$id","paymentReference":"$id","amountCfa":${checkout["totalCfa"].asInt()},"currency":"XOF","status":"VALIDATED","occurredAt":"${Instant.now()}"}""").statusCode())
        val sub = read("GET", "/api/merchant/sub-orders?merchantId=$merchantId", merchant).single()
        val subId = sub["id"].asText(); val orderId = sub["orderId"].asText()
        for (action in listOf("accept", "start-preparation", "mark-packed")) {
            val packed = if (action == "mark-packed") ",\"packageCount\":2" else ""
            val result = call("POST", "/api/merchant/sub-orders/$subId/$action", merchant, """{"merchantId":"$merchantId"$packed}""")
            assertEquals(200, result.statusCode(), result.body())
        }
        val dispatched = readPost("/api/delivery/missions/dispatch-ready", admin)
        val missionId = dispatched["createdMissions"].single { it["orderId"].asText() == orderId }["id"].asText()
        val journey = RelayJourney(fixture, orderId, missionId, rider.second, admin, courier.id, merchantId, merchant, subId)
        if (!autoPickup) return journey
        assignAndOffer(missionId, admin, courier.id)
        assertEquals(200, call("POST", "/api/rider/missions/$missionId/accept", rider.second).statusCode())
        assertEquals(200, call("POST", "/api/rider/missions/$missionId/pickup/complete", rider.second,
            """{"proofMetadata":"Merchant custody proof","idempotencyKey":"pickup-$missionId"}""").statusCode())
        return journey
    }

    private fun pickupReceiptCount(missionId: String): Int? = jdbc.queryForObject(
        "select count(*) from delivery_mission_idempotency_keys where mission_id = ? and event_type = ?",
        Int::class.java, missionId, "CourierPicksUpFromSeller",
    )

    private fun assertPickupRejected(code: String, response: HttpResponse<String>) {
        assertEquals(400, response.statusCode())
        assertEquals(code, json.readTree(response.body())["code"].asText())
    }

    private fun assignAndOffer(missionId: String, admin: String, courierId: String, attemptKey: String = missionId) {
        val assigned = call("POST", "/api/delivery/missions/$missionId/assign", admin,
            """{"courierId":"$courierId","reason":"Assign the linked active rider for this paid HTTP fixture journey","idempotencyKey":"fixture-assign-$attemptKey"}""")
        assertEquals(200, assigned.statusCode(), assigned.body())
        val offered = call("POST", "/api/delivery/missions/$missionId/offer", admin,
            """{"reason":"Offer the explicitly assigned paid HTTP fixture journey","idempotencyKey":"fixture-offer-$attemptKey"}""")
        assertEquals(200, offered.statusCode(), offered.body())
    }

    private fun readPost(path: String, token: String): JsonNode {
        val result = call("POST", path, token); assertEquals(200, result.statusCode(), result.body()); return json.readTree(result.body())
    }

    private fun webhook(payload: String, signatureOverride: String? = null): HttpResponse<String> {
        val timestamp = Instant.now().epochSecond
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec("isolated-fixture-webhook-secret".toByteArray(), "HmacSHA256"))
        val signature = signatureOverride ?: mac.doFinal("$timestamp.$payload".toByteArray()).toHexString()
        val request = HttpRequest.newBuilder(URI.create("http://localhost:$port/api/payments/webhooks/yas_togo"))
            .header("Content-Type", "application/json")
            .header("X-Sequo-Webhook-Timestamp", timestamp.toString())
            .header("X-Sequo-Webhook-Signature", signature)
            .POST(HttpRequest.BodyPublishers.ofString(payload)).build()
        return client.send(request, HttpResponse.BodyHandlers.ofString())
    }

    @Test
    fun approvedTestCheckoutRunsVendorRiderRelayPickupWithoutFinancialAccrual() {
        val f=fixture()
        val quoteOrdinary=quote(f)
        assertFalse(quoteOrdinary["testOrderAvailable"].asBoolean())
        val badTest=submitBody(f,quoteOrdinary).dropLast(1)+",\"testOrder\":true}"
        assertEquals(400,call("POST","/api/orders/checkouts",f.token,badTest).statusCode())
        val homeWithoutAddress = """{"quoteRevision":"${quoteOrdinary["revision"].asText()}","paymentProvider":"yas_togo"}"""
        assertEquals(400, call("POST", "/api/orders/checkouts", f.token, homeWithoutAddress).statusCode())
        val ordinary=call("POST","/api/orders/checkouts",f.token,submitBody(f,quoteOrdinary))
        val ordinaryId=json.readTree(ordinary.body())["checkoutId"].asText()
        assertEquals(404,call("POST","/api/orders/checkouts/$ordinaryId/test-payment",f.token).statusCode())
        val owner=users.save(User(email="test-owner-${UUID.randomUUID()}@fixture.invalid",name="[TEST] Shop owner",roles=mutableSetOf(RoleCode.MERCHANT_OWNER)))
        val merchantId="demo-v1-shop-mode"
        merchants.saveAndFlush(MerchantRecord(merchantId,ownerUserId=owner.id,name="[TEST] Shop"))
        jdbc.update("insert into merchant_memberships(id,user_id,merchant_id,role_code,active,created_at,updated_at) values (?,?,?,'MERCHANT_OWNER',true,current_timestamp,current_timestamp)","test-flow-membership",owner.id,merchantId)
        val vendor=jwt.generateAccessToken(UserSession(requireNotNull(owner.id),owner.email,AuthProvider.EMAIL,setOf(RoleCode.MERCHANT_OWNER),setOf(merchantId)))
        val product=products.saveAndFlush(ProductRecord("demo-v1-mode-99",merchantId,name="[TEST] Item",kind=CatalogProductKind.GenericSealedItem,category="fashion",basePriceCfa=1000,imageUrl="https://fixture.invalid/test.jpg"))
        assertEquals("[TEST] Shop owner", read("GET", "/api/auth/me", vendor)["displayName"].asText())
        assertEquals("[TEST] Item", read("GET", "/api/catalog/products?merchantId=$merchantId", f.token).single()["name"].asText())
        assertEquals(200,call("PUT","/api/cart/items",f.token,"""{"productId":"${product.id}","quantity":1}""").statusCode())
        assertEquals("[TEST] Item", read("GET", "/api/cart", f.token)["items"].single()["product"]["name"].asText())
        val operator=users.save(User(email="test-operator-${UUID.randomUUID()}@fixture.invalid",roles=mutableSetOf(RoleCode.RELAY_PARTNER)))
        val site="live-test-v1-hub-unit"
        relayPoints.saveAndFlush(dev.orestegabo.sequo_api.domain.party.RelayPointRecord(site,operatorUserId=operator.id,name="[TEST] Hub",latitude=0.0,longitude=0.02))
        jdbc.update("insert into relay_locker_grids(id,relay_point_id,grid_code,label,created_at,updated_at,version) values (?,?,'TEST-A','[TEST]',current_timestamp,current_timestamp,0)",site,site)
        relayLockers.saveAndFlush(dev.orestegabo.sequo_api.domain.hub.RelayLockerRecord("$site-slot",site,relayLockerGridId=site,lockerCode="TEST-A1"))
        val hub=jwt.generateAccessToken(UserSession(requireNotNull(operator.id),operator.email,AuthProvider.EMAIL,setOf(RoleCode.RELAY_PARTNER)))
        val visibleRelay = read("GET", "/api/cart/relay-points", f.token).single { it["id"].asText() == site }
        assertEquals("[TEST] Hub", visibleRelay["name"].asText())
        addresses.deleteById(f.addressId)
        assertTrue(read("GET", "/api/customer/addresses", f.token).isEmpty)
        assertEquals(400, call("GET", "/api/cart/quote", f.token).statusCode())

        val q = read("GET", "/api/cart/quote?relayPointId=$site", f.token)
        assertTrue(q.path("addressId").isNull || q.path("addressId").isMissingNode)
        assertEquals("RELAY", q["fulfillmentMode"].asText())
        assertEquals(site, q["relayPointId"].asText())
        assertTrue(q["testOrderAvailable"].asBoolean())
        assertEquals(0, q["referralCreditAppliedCfa"].asInt())
        val body = """{"quoteRevision":"${q["revision"].asText()}","paymentProvider":"yas_togo","relayPointId":"$site","testOrder":true}"""
        val withoutDestination = """{"quoteRevision":"${q["revision"].asText()}","paymentProvider":"yas_togo"}"""
        assertEquals(400, call("POST", "/api/orders/checkouts", f.token, withoutDestination).statusCode())

        val submitted = call("POST", "/api/orders/checkouts", f.token, body)
        assertEquals(202, submitted.statusCode(), submitted.body())
        val checkout = json.readTree(submitted.body())
        val cid = checkout["checkoutId"].asText()
        assertTrue(checkout["testOrder"].asBoolean())
        assertEquals("[TEST] Hub", checkout["destinationLabel"].asText())
        val destination = json.readPendingRequest(pending.findById(cid).orElseThrow().requestPayload)
        assertNull(destination.homeDestination)
        assertEquals(site, destination.relayDestination?.id)

        val retry = call("POST", "/api/orders/checkouts", f.token, body.dropLast(1) + ",\"addressId\":null}")
        assertEquals(202, retry.statusCode(), retry.body())
        assertEquals(cid, json.readTree(retry.body())["checkoutId"].asText())
        val other=fixture()
        assertEquals(404,call("POST","/api/orders/checkouts/$cid/test-payment",other.token).statusCode())
        repeat(2){assertEquals(200,call("POST","/api/orders/checkouts/$cid/test-payment",f.token).statusCode())}
        val order=orders.findByCheckoutId(cid)!!
        assertTrue(order.paymentReference.startsWith("TEST_NO_FUNDS:"))
        assertEquals(0,jdbc.queryForObject("select count(*) from payment_webhook_events where checkout_id=?",Int::class.java,cid))
        assertEquals(0,jdbc.queryForObject("select count(*) from delivery_benefit_applications where checkout_id=?",Int::class.java,cid))
        val dispatch = read("GET", "/api/orders/checkouts/$cid/test-dispatch", f.token)
        assertFalse(dispatch["ready"].asBoolean())
        assertEquals("[TEST] Ami", dispatch["riders"].first()["name"].asText())
        val details=read("GET","/api/orders/${order.id}",f.token);assertTrue(details["order"]["testOrder"].asBoolean())
        assertEquals("[TEST] Item", details["lines"].single()["productName"].asText())
        assertEquals("[TEST] Shop", details["lines"].single()["sellerName"].asText())
        assertEquals("[TEST] Item", products.findById(product.id).orElseThrow().name)
        val part=details["merchantSubOrders"].single()["id"].asText()
        val merchantPacking = read("GET", "/api/merchant/sub-orders/$part?merchantId=$merchantId", vendor)
        assertEquals("RELAY_PICKUP", merchantPacking.path("fulfillmentMode").asText())
        assertFalse(merchantPacking.toString().contains("rawNumericCode"))
        for(action in listOf("accept","start-preparation","mark-packed")) {
            val response=call("POST","/api/merchant/sub-orders/$part/$action",vendor,"""{"merchantId":"$merchantId","packageCount":1}""")
            assertEquals(200,response.statusCode(),response.body())
        }
        val riderUser=users.save(User(email="test-rider-${UUID.randomUUID()}@fixture.invalid",roles=mutableSetOf(RoleCode.COURIER)))
        val riderId="demo-v1-rider-1"
        couriers.saveAndFlush(CourierRecord(riderId,userId=riderUser.id,workforceType="Freelancer",vehicleType="Moto"))
        val rider=jwt.generateAccessToken(UserSession(requireNotNull(riderUser.id),riderUser.email,AuthProvider.EMAIL,setOf(RoleCode.COURIER)))
        assertEquals(400,call("POST","/api/orders/checkouts/$cid/test-dispatch",f.token,"""{"riderId":"ordinary-rider"}""").statusCode())
        repeat(2){val assigned=call("POST","/api/orders/checkouts/$cid/test-dispatch",f.token,"""{"riderId":"$riderId"}""");assertEquals(200,assigned.statusCode(),assigned.body())}
        val mid=deliveryMissions.findByOrderIdOrderByCreatedAtAsc(order.id).single().id!!
        assertEquals(200,call("POST","/api/rider/missions/$mid/accept",rider).statusCode())
        assertEquals(200,call("POST","/api/rider/missions/$mid/pickup/complete",rider,"""{"proofMetadata":"TEST scripted handoff, no physical delivery","idempotencyKey":"test-pickup-$mid"}""").statusCode())
        val deposited=call("POST","/api/rider/missions/$mid/relay-deposit",rider,"""{"relayPointId":"$site","lockerCode":"TEST-A1","proofMetadata":"TEST scripted relay handoff","idempotencyKey":"test-deposit-$mid"}""")
        assertEquals(200,deposited.statusCode(),deposited.body())
        val pickup=read("GET","/api/orders/${order.id}/relay-pickups",f.token).single()
        val parcel=pickup["parcelId"].asText();val code=pickup["numericCode"].asText();assertTrue(code.length>=4)
        val released=call("POST","/api/relay/parcels/$parcel/release",hub,"""{"relayPointId":"$site","rawNumericCode":"$code","identityDocumentMatched":true,"eventId":"test-release-$parcel","idempotencyKey":"test-release-$parcel"}""")
        assertEquals(200,released.statusCode(),released.body())
        assertEquals("DELIVERED",read("GET","/api/orders/${order.id}",f.token)["order"]["orderStatus"].asText())
        assertEquals(0,jdbc.queryForObject("select count(*) from merchant_payout_accruals where order_id=?",Int::class.java,order.id))
        assertEquals(0,jdbc.queryForObject("select count(*) from delivery_settlements where mission_id=?",Int::class.java,mid))
        assertEquals(0,jdbc.queryForObject("select count(*) from settlement_ledger_entries where source_id in (?,?)",Int::class.java,mid,part))
        assertFalse(read("GET","/api/returns/orders/${order.id}/eligibility",f.token)["eligible"].asBoolean())

        val exportResponse = client.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/account/data-export"))
            .header("Authorization", "Bearer ${f.token}").header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString("{\"devicePreferences\":{}}")).build(), HttpResponse.BodyHandlers.ofByteArray())
        assertEquals(200, exportResponse.statusCode())
        val exportedData = java.util.zip.ZipInputStream(java.io.ByteArrayInputStream(exportResponse.body())).use { zip ->
            var data: ByteArray? = null
            while (true) { val entry = zip.nextEntry ?: break; if (entry.name == "data.json") data = zip.readBytes() }
            json.readTree(requireNotNull(data))
        }
        assertEquals(order.id, exportedData["sections"]["Orders"].single()["id"].asText())
        assertEquals("DELIVERED", exportedData["sections"]["Orders"].single()["order_status"].asText())
        assertEquals(1, exportedData["sections"]["Order items"].size())
        assertEquals(1, exportedData["sections"]["Delivery history"].size())
    }

    @Test
    fun quantityEndpointOnlyChangesOwnedLineAndKeepsStableOrder() {
        val f = fixture()
        val other = fixture()
        assertEquals(200, call("PUT", "/api/cart/items", f.token,
            """{"productId":"${other.productId}","quantity":1}""").statusCode())
        val original = read("GET", "/api/cart", f.token)["items"]
        val ids = original.map { it["id"].asText() }
        val id = original.single { it["product"]["id"].asText() == f.productId }["id"].asText()
        for (quantity in listOf(3, 2, 1)) {
            val result = call("PUT", "/api/cart/items/$id/quantity", f.token, """{"quantity":$quantity}""")
            assertEquals(200, result.statusCode(), result.body())
            val items = json.readTree(result.body())["items"]
            assertEquals(ids, items.map { it["id"].asText() })
            assertEquals(quantity, items.single { it["id"].asText() == id }["quantity"].asInt())
            assertEquals(1, items.single { it["id"].asText() != id }["quantity"].asInt())
        }
        assertEquals(400, call("PUT", "/api/cart/items/$id/quantity", other.token, """{"quantity":5}""").statusCode())
        assertEquals(400, call("PUT", "/api/cart/items/$id/quantity", f.token, """{"quantity":100}""").statusCode())
        assertEquals(200, call("DELETE", "/api/cart/items/$id", f.token).statusCode())
        assertEquals(400, call("PUT", "/api/cart/items/$id/quantity", f.token, """{"quantity":2}""").statusCode())
        assertEquals(1, read("GET", "/api/cart", f.token)["items"].size())
    }

    @Test
    fun boundsNewCartLinesAndBatchSelectionsWhileExistingItemsRemainEditable() {
        val customer = fixture()
        val other = fixture()
        val cart = read("GET", "/api/cart", customer.token)
        val existingId = cart["items"].single()["id"].asText()
        val excessiveGroups = json.writeValueAsString(mapOf("selections" to List(21) { index ->
            mapOf("groupId" to "group-$index", "optionIds" to emptyList<String>())
        }))
        val invalidQuote = call("POST", "/api/catalog/products/${customer.productId}/customizations/quote", body = excessiveGroups)
        assertEquals(400, invalidQuote.statusCode(), invalidQuote.body())
        assertTrue(invalidQuote.body().contains("Too many option groups."))

        cartItems.saveAllAndFlush(List(99) { index ->
            CustomerCartItemRecord(UUID.randomUUID().toString(), customer.userId, customer.productId,
                quantity = 1, configurationKey = "fixture-$index", savedForLater = true)
        })
        val excessiveBatch = json.writeValueAsString(mapOf("itemIds" to List(101) { existingId }, "savedForLater" to true))
        val batch = call("PUT", "/api/cart/items/saved-for-later", customer.token, excessiveBatch)
        assertEquals(400, batch.statusCode(), batch.body())
        assertFalse(cartItems.findById(existingId).orElseThrow().savedForLater)

        val denied = call("PUT", "/api/cart/items", customer.token, """{"productId":"${other.productId}","quantity":1}""")
        assertEquals(400, denied.statusCode(), denied.body())
        assertTrue(denied.body().contains("Your basket and saved items are full."))
        val edited = call("PUT", "/api/cart/items", customer.token, """{"productId":"${customer.productId}","quantity":3}""")
        assertEquals(200, edited.statusCode(), edited.body())
        assertEquals(100L, cartItems.countByUserId(customer.userId))
        assertEquals(3, cartItems.findById(existingId).orElseThrow().quantity)
    }

    @Test
    fun mixedCartExplainsRestrictionsAndCanStageEitherDeliveryAtomically() {
        val customer = fixture()
        val site = relayFixture()
        val restrictions = mapOf(
            "grocery" to "FOOD_OR_GROCERY",
            "perishable" to "PERISHABLE",
            "pharmacy" to "SENSITIVE",
        )
        val homeProducts = restrictions.map { (category, reason) ->
            val owner = fixture()
            val product = products.findById(owner.productId).orElseThrow().also { it.category = category }
            products.saveAndFlush(product)
            val added = call(
                "PUT", "/api/cart/items", customer.token,
                """{"productId":"${product.id}","quantity":1}""",
            )
            assertEquals(200, added.statusCode(), added.body())
            val line = json.readTree(added.body())["items"].single { it["product"]["id"].asText() == product.id }
            assertTrue(line["available"].asBoolean())
            assertEquals(reason, line["relayRestriction"].asText())
            owner to line["id"].asText()
        }
        val homeLineIds = homeProducts.map { it.second }
        val cartPath = "/api/cart"
        val batchPath = "$cartPath/items/saved-for-later"
        val relayQuotePath = "$cartPath/quote?relayPointId=${site.id}"
        val mixed = read("GET", cartPath, customer.token)
        val eligible = mixed["items"].single { it["product"]["id"].asText() == customer.productId }
        val eligibleId = eligible["id"].asText()
        assertNull(eligible.get("relayRestriction")?.takeUnless { it.isNull })
        assertEquals(10000, quote(customer)["productTotalCfa"].asInt())
        val rejectedRelayQuote = call("GET", relayQuotePath, customer.token)
        assertEquals(400, rejectedRelayQuote.statusCode(), rejectedRelayQuote.body())
        val error = json.readTree(rejectedRelayQuote.body())
        assertEquals("relay_items_not_supported", error["code"].asText())
        val blocked = error["details"]["items"].associateBy { it["cartItemId"].asText() }
        assertEquals(homeLineIds.toSet(), blocked.keys)
        for (line in mixed["items"].filter { it["id"].asText() in homeLineIds }) {
            val item = blocked.getValue(line["id"].asText())
            assertEquals(line["product"]["name"].asText(), item["productName"].asText())
            assertEquals(line["relayRestriction"].asText(), item["reason"].asText())
        }

        fun batch(ids: List<String>, saved: Boolean) = call(
            "PUT", batchPath, customer.token,
            json.writeValueAsString(mapOf("itemIds" to ids, "savedForLater" to saved)),
        )

        val otherCustomer = homeProducts.first().first
        val foreignId = read("GET", cartPath, otherCustomer.token)["items"].single()["id"].asText()
        assertEquals(400, batch(listOf(homeLineIds.first(), foreignId), true).statusCode())
        assertEquals(mixed, read("GET", cartPath, customer.token))

        val relayFirst = batch(homeLineIds, true)
        assertEquals(200, relayFirst.statusCode(), relayFirst.body())
        val split = json.readTree(relayFirst.body())
        assertEquals(eligibleId, split["items"].single()["id"].asText())
        assertEquals(homeLineIds.toSet(), split["savedItems"].map { it["id"].asText() }.toSet())
        assertEquals(split, json.readTree(batch(homeLineIds, true).body()))
        assertEquals(site.id, read("GET", relayQuotePath, customer.token)["relayPointId"].asText())
        assertEquals(4000, read("GET", relayQuotePath, customer.token)["productTotalCfa"].asInt())

        val undone = batch(homeLineIds, false)
        assertEquals(200, undone.statusCode(), undone.body())
        assertEquals(mixed, json.readTree(undone.body()))

        val homeFirst = batch(listOf(eligibleId), true)
        assertEquals(200, homeFirst.statusCode(), homeFirst.body())
        assertEquals(eligibleId, json.readTree(homeFirst.body())["savedItems"].single()["id"].asText())
        assertEquals(6000, quote(customer)["productTotalCfa"].asInt())
        assertTrue(read("GET", "$cartPath/relay-points", customer.token).isEmpty)
    }

    @Test
    fun savedConfiguredLineStaysOutOfCheckoutAndCanBeRestored() {
        val customer = fixture()
        val secondProductOwner = fixture()
        val secondProduct = products.findById(secondProductOwner.productId).orElseThrow()
        val secondMerchantId = requireNotNull(secondProduct.merchantId)
        val seller = fixtureToken("saved-cart-seller-${customer.userId}", RoleCode.MERCHANT_OWNER, secondMerchantId)
        val customizations = call(
            "PUT", "/api/merchant/catalog/products/${secondProduct.id}/customizations?merchantId=$secondMerchantId", seller,
            """{"groups":[{"name":"Size","type":"SIZE","minChoices":1,"maxChoices":1,"options":[{"name":"M","priceDeltaCfa":500}]}]}""",
        )
        assertEquals(200, customizations.statusCode(), customizations.body())
        val group = json.readTree(customizations.body()).single()
        val selections = """[{"groupId":"${group["id"].asText()}","optionIds":["${group["options"].single()["id"].asText()}"]}]"""
        val added = call(
            "PUT", "/api/cart/items", customer.token,
            """{"productId":"${secondProduct.id}","quantity":3,"selections":$selections}""",
        )
        assertEquals(200, added.statusCode(), added.body())
        val addedCart = json.readTree(added.body())
        assertEquals(5, addedCart["totalItems"].asInt())
        assertEquals(11500, addedCart["subtotalCfa"].asInt())
        val savedLineId = addedCart["items"].single { it["product"]["id"].asText() == secondProduct.id }["id"].asText()
        val bothLinesQuote = quote(customer)
        val savePath = "/api/cart/items/$savedLineId/saved-for-later"

        val foreignSave = call("PUT", savePath, secondProductOwner.token, """{"savedForLater":true}""")
        assertEquals(400, foreignSave.statusCode(), foreignSave.body())
        val saved = call("PUT", savePath, customer.token, """{"savedForLater":true}""")
        assertEquals(200, saved.statusCode(), saved.body())
        val activeCart = json.readTree(saved.body())
        assertEquals(customer.productId, activeCart["items"].single()["product"]["id"].asText())
        assertEquals(2, activeCart["totalItems"].asInt())
        assertEquals(4000, activeCart["subtotalCfa"].asInt())
        val savedLine = activeCart["savedItems"].single()
        assertEquals(savedLineId, savedLine["id"].asText())
        assertEquals(3, savedLine["quantity"].asInt())
        assertEquals(7500, savedLine["lineTotalCfa"].asInt())
        assertEquals(json.readTree(selections), savedLine["selections"])

        val stale = call("POST", "/api/orders/checkouts", customer.token, submitBody(customer, bothLinesQuote))
        assertEquals(409, stale.statusCode(), stale.body())
        assertEquals("quote_changed", json.readTree(stale.body())["code"].asText())
        assertTrue(pending.findByCustomerIdOrderByCreatedAtDesc(customer.userId).isEmpty())

        val activeQuote = quote(customer)
        assertEquals(4000, activeQuote["productTotalCfa"].asInt())
        assertEquals(0, activeQuote["optionTotalCfa"].asInt())
        val checkoutBody = submitBody(customer, activeQuote)
        val submitted = call("POST", "/api/orders/checkouts", customer.token, checkoutBody)
        assertEquals(202, submitted.statusCode(), submitted.body())
        val checkoutId = json.readTree(submitted.body())["checkoutId"].asText()
        val request = json.readPendingRequest(pending.findById(checkoutId).orElseThrow().requestPayload)
        assertEquals(customer.productId, request.lines.single().productId)
        assertEquals(2, request.lines.single().quantity)
        val afterCheckout = read("GET", "/api/cart", customer.token)
        assertEquals(0, afterCheckout["items"].size())
        assertEquals(0, afterCheckout["totalItems"].asInt())
        assertEquals(0, afterCheckout["subtotalCfa"].asInt())
        assertEquals(savedLine, afterCheckout["savedItems"].single())

        val restored = call("PUT", savePath, customer.token, """{"savedForLater":false}""")
        assertEquals(200, restored.statusCode(), restored.body())
        val restoredCart = json.readTree(restored.body())
        val restoredLine = restoredCart["items"].single()
        assertEquals(savedLineId, restoredLine["id"].asText())
        assertEquals(3, restoredCart["totalItems"].asInt())
        assertEquals(7500, restoredCart["subtotalCfa"].asInt())
        assertEquals(json.readTree(selections), restoredLine["selections"])
        assertEquals(0, restoredCart.path("savedItems").size())

        val replay = call("POST", "/api/orders/checkouts", customer.token, checkoutBody)
        assertEquals(202, replay.statusCode(), replay.body())
        assertEquals(checkoutId, json.readTree(replay.body())["checkoutId"].asText())
        assertEquals(savedLineId, read("GET", "/api/cart", customer.token)["items"].single()["id"].asText())
    }

    private data class Fixture(val userId: String, val token: String, val productId: String, val addressId: String)

    private fun fixtureToken(id: String, role: RoleCode, merchantId: String? = null): String {
        jdbc.ensureActiveFixtureActor(id, role)
        return jwt.generateAccessToken(UserSession(id, null, AuthProvider.EMAIL, setOf(role), setOfNotNull(merchantId)))
    }

    private fun saveFixtureCameraPhoto(product: ProductRecord) {
        val jpeg = ByteArrayOutputStream().use { buffer ->
            check(ImageIO.write(BufferedImage(36, 24, BufferedImage.TYPE_INT_RGB), "jpeg", buffer))
            buffer.toByteArray()
        }
        product.cameraVerified = true
        product.capturedAtLabel = Instant.now().toString()
        product.imageUrl = catalogProductImagePath(product.id)
        products.saveAndFlush(product)
        jdbc.update("insert into catalog_camera_payloads (product_id, jpeg) values (?, ?)", product.id, jpeg)
    }

    private fun fixture(): Fixture {
        val suffix = UUID.randomUUID().toString()
        val user = users.save(User(email = "$suffix@sequo.test", provider = AuthProvider.EMAIL, status = UserStatus.ACTIVE))
        val userId = requireNotNull(user.id)
        val merchantId = "merchant-$suffix"
        merchants.save(MerchantRecord(id = merchantId, name = "Fixture shop"))
        val product = products.save(ProductRecord(
            id = "product-$suffix", merchantId = merchantId, name = "Sealed item",
            kind = CatalogProductKind.GenericSealedItem, basePriceCfa = 2000,
            imageUrl = "https://fixture.invalid/approved.jpg",
        ))
        val address = addresses.save(CustomerAddressRecord(
            "address-$suffix", userId, CustomerAddressKind.HOME, "Home", "Original recipient",
            "+22890000000", "Lomé", latitude = 0.0, longitude = 0.01,
        ))
        val token = jwt.generateAccessToken(UserSession(userId, user.email, AuthProvider.EMAIL))
        val put = call("PUT", "/api/cart/items", token, """{"productId":"${product.id}","quantity":2}""")
        assertEquals(200, put.statusCode(), put.body())
        return Fixture(userId, token, product.id, address.id)
    }

    private fun quote(fixture: Fixture) = read("GET", "/api/cart/quote?addressId=${fixture.addressId}", fixture.token)
    private fun submitBody(fixture: Fixture, quote: JsonNode) =
        """{"addressId":"${fixture.addressId}","quoteRevision":"${quote["revision"].asText()}","paymentProvider":"yas_togo","totalCfa":1,"paymentStatus":"VALIDATED"}"""

    private fun read(method: String, path: String, token: String): JsonNode {
        val response = call(method, path, token)
        assertEquals(200, response.statusCode(), response.body())
        return json.readTree(response.body())
    }

    private fun call(method: String, path: String, token: String? = null, body: String? = null): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create("http://localhost:$port$path"))
        token?.let { request.header("Authorization", "Bearer $it") }
        body?.let { request.header("Content-Type", "application/json") }
        request.method(method, body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody())
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }
}
