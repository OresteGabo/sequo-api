package dev.orestegabo.sequo_api.domain.payment

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo.reference.HumanReference
import dev.orestegabo.sequo.reference.PublicReferenceKind
import dev.orestegabo.sequo_api.domain.auth.*
import dev.orestegabo.sequo_api.domain.catalog.*
import dev.orestegabo.sequo_api.domain.commerce.*
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import dev.orestegabo.sequo_api.domain.platform.*
import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecordRepository
import dev.orestegabo.sequo_api.support.ensureActiveFixtureActor
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.jdbc.core.JdbcTemplate
import org.mockito.Mockito
import java.net.URI
import java.net.http.*
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.UUID
import kotlin.test.*

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "spring.datasource.url=jdbc:h2:mem:kkiapay_checkout;DB_CLOSE_DELAY=-1",
    "sequo.testing.orders.enabled=true", "sequo.cart.straight-line-dispatch-origin=0,0",
    "sequo.kkiapay.enabled=true", "sequo.kkiapay.sandbox=true",
    "sequo.kkiapay.public-key=synthetic-public-key-123456",
    "sequo.kkiapay.private-key=synthetic-private-key-123456",
    "sequo.kkiapay.secret-key=synthetic-secret-key-123456",
    "sequo.kkiapay.webhook-secret=synthetic-webhook-secret-12345678901234567890"
])
class KkiapayIntegrationTest @Autowired constructor(
    private val users: UserRepository, private val jwt: JwtService,
    private val merchants: CommerceMerchantRepository, private val products: CommerceProductRepository,
    private val addresses: CustomerAddressRepository, private val orders: CustomerOrderRecordRepository,
    private val jdbc: JdbcTemplate, private val sessions: KkiapayCheckoutSessionRepository,
    private val providers: PaymentProviderConfigurationRepository,
    private val memberships: MerchantMembershipRepository,
    private val accountAuth: AuthService,
    private val kkiapay: KkiapayConfiguration,
) {
    companion object {
        @JvmStatic @org.springframework.test.context.DynamicPropertySource
        fun postgresFixture(registry: org.springframework.test.context.DynamicPropertyRegistry) {
            val url = System.getenv("SEQUO_KKIAPAY_TEST_URL") ?: return
            require(url.matches(Regex("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/sequo_kkiapay_fixture")))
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
    @MockitoBean private lateinit var gateway: KkiapayGateway
    private val mapper = ObjectMapper()
    private val http = HttpClient.newHttpClient()
    private val secret = "synthetic-webhook-secret-12345678901234567890"

    @Test fun sandboxPaymentsRequireOwnershipExactProviderEvidenceAndNeverAccrueRealFunds() {
        prepareSandboxProvider()
        val user = users.save(User(email = "${UUID.randomUUID()}@fixture.invalid", provider = AuthProvider.EMAIL, status = UserStatus.ACTIVE))
        val userId = requireNotNull(user.id)
        val token = jwt.generateAccessToken(UserSession(userId, user.email, AuthProvider.EMAIL))
        merchants.save(MerchantRecord(id = "demo-v1-shop-mode", name = "[TEST] shop"))
        products.saveAndFlush(ProductRecord("demo-v1-mode-98", "demo-v1-shop-mode", name = "[TEST] item", kind = CatalogProductKind.GenericSealedItem,
            category = "fashion", basePriceCfa = 1000, imageUrl = "https://fixture.invalid/test.jpg"))
        val address = addresses.save(CustomerAddressRecord("address-${UUID.randomUUID()}", userId, CustomerAddressKind.HOME,
            "Home", "Test recipient", "+22890000000", "Lomé", latitude = 0.0, longitude = 0.01))
        assertEquals(200, call("PUT", "/api/cart/items", token, """{"productId":"demo-v1-mode-98","quantity":2}""").statusCode())
        val quote = mapper.readTree(call("GET", "/api/cart/quote?addressId=${address.id}", token).body())
        assertTrue(quote["testOrderAvailable"].asBoolean())
        val body = """{"addressId":"${address.id}","quoteRevision":"${quote["revision"].asText()}","paymentProvider":"kkiapay","testOrder":true}"""
        val checkoutResponse = call("POST", "/api/orders/checkouts", token, body)
        assertEquals(202, checkoutResponse.statusCode(), checkoutResponse.body())
        val checkout = mapper.readTree(checkoutResponse.body()); val id = checkout["checkoutId"].asText()
        val amount = checkout["totalCfa"].asInt()
        assertTrue(checkout["paymentSandbox"].asBoolean())
        assertNull(orders.findByCheckoutId(id))
        assertEquals(202, call("POST", "/api/orders/checkouts", token, body).statusCode())
        assertEquals(403, call("POST", "/api/orders/checkouts/$id/kkiapay-session").statusCode())
        val other = users.save(User(email = "${UUID.randomUUID()}@fixture.invalid", provider = AuthProvider.EMAIL, status = UserStatus.ACTIVE))
        val otherToken = jwt.generateAccessToken(UserSession(requireNotNull(other.id), other.email, AuthProvider.EMAIL))
        assertTrue(call("POST", "/api/orders/checkouts/$id/kkiapay-session", otherToken).statusCode() in listOf(400,404))
        assertEquals(400, call("POST", "/api/orders/checkouts/$id/test-payment", token).statusCode())
        val linkResponse = call("POST", "/api/orders/checkouts/$id/kkiapay-session", token)
        assertEquals(200, linkResponse.statusCode(), linkResponse.body())
        val url = mapper.readTree(linkResponse.body())["url"].asText()
        val launchToken = URI(url).rawQuery.removePrefix("token=")
        val session = assertNotNull(sessions.findByCheckoutId(id))
        val page = call("GET", "/payments/kkiapay?token=$launchToken")
        assertEquals(200, page.statusCode())
        assertTrue(page.body().contains("\"countries\":[\"TG\"]"))
        assertTrue(page.body().contains("\"accept\":[\"mixx-tg\",\"moov-tg\"]"))
        assertTrue(page.body().contains("\"paymentmethod\":[\"momo\"]"))
        assertFalse(page.body().contains("synthetic-secret"))
        assertFalse(page.body().contains("synthetic-private"))
        assertEquals("no-store", page.headers().firstValue("Cache-Control").orElse(""))
        assertEquals("no-referrer", page.headers().firstValue("Referrer-Policy").orElse(""))
        val policy = page.headers().allValues("Content-Security-Policy").single()
        val nonce = assertNotNull(Regex("'nonce-([A-Za-z0-9+/=]+)'").find(policy)).groupValues[1]
        assertTrue(page.body().contains("<script nonce=\"$nonce\">"))
        val scripts = policy.split(";").single { it.trim().startsWith("script-src ") }
        assertFalse(scripts.contains("unsafe-inline"))
        assertTrue(scripts.contains("https://cdn.kkiapay.me"))
        assertTrue(policy.contains("frame-src https://*.kkiapay.me"))
        val secondPolicy = call("GET", "/payments/kkiapay?token=$launchToken").headers().firstValue("Content-Security-Policy").orElseThrow()
        assertFalse(secondPolicy.contains("'nonce-$nonce'"))
        assertEquals(401, call("GET", "/payments/kkiapay?token=" + launchToken.dropLast(1) + if (launchToken.last() == 'a') "b" else "a").statusCode())
        assertEquals(401, call("POST", "/api/payments/kkiapay/webhook", body = """{"transactionId":"paid"}""").statusCode())
        for (invalid in listOf("null", "[]", "{invalid", """{"transactionId":123}""",
            """{"transactionId":"first","transactionId":"second"}""", """{"transactionId":"paid"}{}""")) {
            assertEquals(400, call("POST", "/api/payments/kkiapay/webhook", body = invalid, webhookSecret = secret).statusCode())
        }
        assertEquals(400, call("POST", "/api/payments/kkiapay/complete",
            body = """{"token":"$launchToken","transactionId":"two words"}""").statusCode())
        Mockito.verifyNoInteractions(gateway)
        fun proof(tx: String = "paid", total: Int = amount, correlation: String = session.id, status: String = "SUCCESS") =
            KkiapayTransaction(tx, status, total, correlation, Instant.parse("2026-11-10T00:00:00Z"), "mixx-tg")
        fun complete(tx: String) = call("POST", "/api/payments/kkiapay/complete", body = """{"token":"$launchToken","transactionId":"$tx"}""")
        Mockito.`when`(gateway.verify("wrong-amount")).thenReturn(proof("wrong-amount", amount + 1))
        assertEquals(400, complete("wrong-amount").statusCode())
        Mockito.`when`(gateway.verify("wrong-owner")).thenReturn(proof("wrong-owner", correlation = UUID.randomUUID().toString()))
        assertEquals(400, complete("wrong-owner").statusCode())
        Mockito.`when`(gateway.verify("waiting")).thenReturn(proof("waiting", status = "PENDING"))
        assertEquals("PENDING", mapper.readTree(complete("waiting").body())["status"].asText())
        assertNull(orders.findByCheckoutId(id))
        val merchantUserId = "stock-checkout-fixture-vendor"
        jdbc.ensureActiveFixtureActor(merchantUserId, RoleCode.MERCHANT_OWNER)
        val merchantToken = jwt.generateAccessToken(UserSession(merchantUserId, null, AuthProvider.EMAIL,
            setOf(RoleCode.MERCHANT_OWNER), setOf("demo-v1-shop-mode")))
        val retired = call("PATCH", "/api/merchant/catalog/products/demo-v1-mode-98?merchantId=demo-v1-shop-mode", merchantToken,
            """{"expectedRevision":0,"status":"INACTIVE","outOfStock":true}""")
        assertEquals(200, retired.statusCode(), retired.body())
        assertTrue(mapper.readTree(retired.body()).path("outOfStock").asBoolean())
        assertEquals(404, call("GET", "/api/catalog/products/demo-v1-mode-98").statusCode())
        Mockito.`when`(gateway.verify("paid")).thenReturn(proof())
        // Webhook payload flags and amounts are ignored: only upstream evidence can settle the checkout.
        val webhook = call("POST", "/api/payments/kkiapay/webhook", body = """{"transactionId":"paid","amount":1,"isPaymentSucces":false,"partnerId":"forged"}""", webhookSecret = secret)
        assertEquals(200, webhook.statusCode(), webhook.body())
        val order = assertNotNull(orders.findByCheckoutId(id))
        val orderResponse = call("GET", "/api/orders/${order.id}", token)
        assertEquals(200, orderResponse.statusCode(), orderResponse.body())
        val paidLine = mapper.readTree(orderResponse.body()).path("lines").single()
        assertEquals(2, paidLine.path("quantity").asInt())
        assertEquals(1000, paidLine.path("unitPriceCfa").asInt())
        assertTrue(paidLine.path("outOfStock").isMissingNode)
        assertEquals(200, complete("paid").statusCode())
        assertEquals(1, orders.findByCustomerIdOrderByCreatedAtDesc(userId).size)
        assertEquals("sandbox:paid", sessions.findByCheckoutId(id)?.transactionId)
        assertEquals(0, jdbc.queryForObject("select count(*) from merchant_payout_accruals where order_id=?", Int::class.java, order.id))
        assertEquals(1, jdbc.queryForObject("select count(*) from payment_transaction_claims where provider='kkiapay' and checkout_id=?", Int::class.java, id))
        Mockito.`when`(gateway.verify("paid-twice")).thenReturn(proof("paid-twice"))
        assertEquals(409, complete("paid-twice").statusCode())
        assertTrue(call("GET", "/payments/kkiapay?token=$launchToken").body().contains("id=\"pay\" disabled"))
        assertEquals(200, call("POST", "/api/orders/checkouts/$id/kkiapay-refresh", token).statusCode())
        assertEquals(404, call("POST", "/api/orders/checkouts/$id/kkiapay-refresh", otherToken).statusCode())
        providers.findById("kkiapay").orElseThrow().also { it.readiness = PaymentProviderReadiness.DISABLED; providers.saveAndFlush(it) }
        val disabled = mapper.readTree(call("GET", "/api/payments/providers").body()).first { it["providerId"].asText() == "kkiapay" }
        assertFalse(disabled["checkoutConnected"].asBoolean())
        assertEquals(400, call("POST", "/api/orders/checkouts/$id/kkiapay-session", token).statusCode())
        // Disabling new collection must not lose a payment already made.
        assertEquals(200, call("POST", "/api/payments/kkiapay/webhook", body = """{"transactionId":"paid"}""", webhookSecret = secret).statusCode())
        Mockito.verify(gateway, Mockito.times(1)).verify("paid")
        providers.findById("kkiapay").orElseThrow().also { it.readiness = PaymentProviderReadiness.PLANNED; providers.saveAndFlush(it) }
        products.saveAndFlush(ProductRecord("ordinary-item", "demo-v1-shop-mode", name = "Ordinary item", kind = CatalogProductKind.GenericSealedItem,
            basePriceCfa = 2000, imageUrl = "https://fixture.invalid/ordinary.jpg"))
        assertEquals(200, call("PUT", "/api/cart/items", token, """{"productId":"ordinary-item","quantity":1}""").statusCode())
        val ordinary = mapper.readTree(call("GET", "/api/cart/quote?addressId=${address.id}", token).body())
        assertFalse(ordinary["testOrderAvailable"].asBoolean())
        for (test in listOf(true, false)) {
            val denied = call("POST", "/api/orders/checkouts", token,
                """{"addressId":"${address.id}","quoteRevision":"${ordinary["revision"].asText()}","paymentProvider":"kkiapay","testOrder":$test}""")
            assertEquals(400, denied.statusCode(), denied.body())
        }
        assertEquals(1, mapper.readTree(call("GET", "/api/cart", token).body())["totalItems"].asInt())
    }
    @Test
    fun verifiedSandboxCallbackGivesEachShopExactlyItsPaidPart() {
        prepareSandboxProvider()
        val first = merchantBasketLine("tissus", "Synthetic fabric", 1200, 2, RoleCode.MERCHANT_OWNER)
        val second = merchantBasketLine("tech", "Synthetic accessory", 1700, 3, RoleCode.MERCHANT_STAFF)
        val lines = listOf(first, second)
        val buyer = users.saveAndFlush(User(email = "mixed-${UUID.randomUUID()}@fixture.invalid"))
        val buyerId = requireNotNull(buyer.id)
        val buyerToken = jwt.generateAccessToken(accountAuth.accountSession(buyer))
        val address = addresses.saveAndFlush(CustomerAddressRecord(
            "address-${UUID.randomUUID()}", buyerId, CustomerAddressKind.HOME, "Fixture home", "Fixture recipient",
            "+22890000000", "Lomé", latitude = 0.0, longitude = 0.01,
        ))
        lines.forEach { line ->
            val result = call("PUT", "/api/cart/items", buyerToken,
                """{"productId":"${line.productId}","quantity":${line.quantity}}""")
            assertEquals(200, result.statusCode())
        }
        val quote = read("/api/cart/quote?addressId=${address.id}", buyerToken)
        assertTrue(quote.path("testOrderAvailable").asBoolean())
        assertEquals(7500, quote.path("productTotalCfa").asInt())
        val checkedOut = call("POST", "/api/orders/checkouts", buyerToken,
            """{"addressId":"${address.id}","quoteRevision":"${quote.path("revision").asText()}","paymentProvider":"kkiapay","testOrder":true}""")
        assertEquals(202, checkedOut.statusCode())
        val checkout = mapper.readTree(checkedOut.body())
        val checkoutId = checkout.path("checkoutId").asText()
        val amount = quote.path("totalCfa").asInt()
        assertEquals(amount, checkout.path("totalCfa").asInt())
        assertTrue(checkout.path("paymentSandbox").asBoolean())
        val checkoutPath = "/api/orders/checkouts/$checkoutId"
        assertEquals(200, call("POST", "$checkoutPath/kkiapay-session", buyerToken).statusCode())
        val session = assertNotNull(sessions.findByCheckoutId(checkoutId))

        fun queue(line: MerchantBasketLine) = read("/api/merchant/sub-orders?merchantId=${line.merchantId}", line.token)
        fun noPaidOrder() {
            assertNull(orders.findByCheckoutId(checkoutId))
            assertEquals("AWAITING_WEBHOOK", read(checkoutPath, buyerToken).path("status").asText())
            lines.forEach { assertTrue(queue(it).isEmpty) }
        }
        fun providerCallback(id: String) = call("POST", "/api/payments/kkiapay/webhook",
            body = """{"transactionId":"$id","amount":1,"isPaymentSucces":false}""", webhookSecret = secret)
        val observed = Instant.now()
        fun stub(id: String, status: String, verifiedAmount: Int = amount) {
            Mockito.`when`(gateway.verify(id)).thenReturn(KkiapayTransaction(id, status, verifiedAmount, session.id, observed, "mixx-tg"))
        }
        noPaidOrder()
        for (status in listOf("PENDING", "FAILED", "EXPIRED")) {
            val transactionId = "mixed-${status.lowercase()}"
            stub(transactionId, status)
            val callback = providerCallback(transactionId)
            assertEquals(200, callback.statusCode())
            assertEquals("PENDING", mapper.readTree(callback.body()).path("status").asText())
            noPaidOrder()
        }
        stub("mixed-wrong-amount", "SUCCESS", amount + 1)
        assertEquals(400, providerCallback("mixed-wrong-amount").statusCode())
        noPaidOrder()

        // The signed session is genuinely expired even though its signature is still valid.
        session.expiresAt = observed.minusSeconds(1)
        sessions.saveAndFlush(session)
        val expiredToken = "${session.id}.${kkiapay.sign("kkiapay-launch:v1:${session.id}:${session.expiresAt.epochSecond}")}"
        assertEquals(401, call("POST", "/api/payments/kkiapay/complete",
            body = """{"token":"$expiredToken","transactionId":"mixed-expired-link"}""").statusCode())
        Mockito.verify(gateway, Mockito.never()).verify("mixed-expired-link")
        noPaidOrder()
        val renewed = call("POST", "$checkoutPath/kkiapay-session", buyerToken)
        assertEquals(200, renewed.statusCode())
        val renewedToken = URI(mapper.readTree(renewed.body()).path("url").asText()).rawQuery.removePrefix("token=")

        val firstVerificationStarted = CountDownLatch(1)
        val releaseFirstVerification = CountDownLatch(1)
        val verificationCalls = AtomicInteger()
        Mockito.`when`(gateway.verify("mixed-paid")).thenAnswer {
            if (verificationCalls.incrementAndGet() == 1) {
                firstVerificationStarted.countDown()
                check(releaseFirstVerification.await(10, TimeUnit.SECONDS))
                KkiapayTransaction("mixed-paid", "SUCCESS", amount, session.id, observed.plusSeconds(5), "moov-tg")
            } else KkiapayTransaction("mixed-paid", "SUCCESS", amount, session.id, observed, "mixx-tg")
        }
        val browserConfirmation = CompletableFuture.supplyAsync {
            call("POST", "/api/payments/kkiapay/complete", body = """{"token":"$renewedToken","transactionId":"mixed-paid"}""")
        }
        try {
            assertTrue(firstVerificationStarted.await(5, TimeUnit.SECONDS))
            val callback = CompletableFuture.supplyAsync { providerCallback("mixed-paid") }
            assertEquals(200, callback.get(5, TimeUnit.SECONDS).statusCode())
        } finally {
            releaseFirstVerification.countDown()
        }
        assertEquals(200, browserConfirmation.get(5, TimeUnit.SECONDS).statusCode())
        assertEquals(200, providerCallback("mixed-paid").statusCode())
        assertEquals(2, verificationCalls.get())
        assertEquals("COMPLETED", read(checkoutPath, buyerToken).path("status").asText())
        val paid = assertNotNull(orders.findByCheckoutId(checkoutId))
        assertEquals(1, orders.findByCustomerIdOrderByCreatedAtDesc(buyerId).size)
        val customerOrder = read("/api/orders/${paid.id}", buyerToken)
        val order = customerOrder.path("order")
        assertEquals(amount, order.path("totalCfa").asInt())
        assertEquals(7500, order.path("itemSubtotalCfa").asInt())
        assertEquals("Validated", order.path("paymentStatus").asText())
        assertTrue(order.path("requiresConsolidation").asBoolean())
        val parentReference = order.path("publicReference").asText()
        assertTrue(HumanReference.isValid(parentReference, PublicReferenceKind.ORDER))
        assertEquals(2, customerOrder.path("merchantSubOrders").size())
        val paidParts = lines.associateWith { queue(it).single() }
        assertEquals(2, paidParts.values.map { it.path("publicReference").asText() }.distinct().size)
        for ((line, part) in paidParts) {
            val partId = part.path("id").asText()
            val paidLine = part.path("lines").single()
            val subtotal = line.quantity * line.unitPriceCfa
            assertEquals(paid.id, part.path("orderId").asText())
            assertEquals(line.merchantId, part.path("merchantId").asText())
            assertEquals(line.productId, paidLine.path("productId").asText())
            assertEquals(line.name, paidLine.path("productName").asText())
            assertEquals(line.quantity, paidLine.path("quantity").asInt())
            assertEquals(line.unitPriceCfa, paidLine.path("unitPriceCfa").asInt())
            assertEquals(subtotal, paidLine.path("lineTotalCfa").asInt())
            assertEquals(subtotal, part.path("itemSubtotalCfa").asInt())
            assertEquals(subtotal, part.path("commissionCfa").asInt() + part.path("merchantNetCfa").asInt())
            assertEquals("Validated", part.path("orderPaymentStatus").asText())
            assertEquals("MERCHANT_PENDING", part.path("status").asText())
            assertTrue(HumanReference.isValid(part.path("publicReference").asText(), PublicReferenceKind.MERCHANT_ORDER))
            assertEquals(parentReference, part.path("orderReference").asText())
            assertTrue(HumanReference.isValid(part.path("merchantReference").asText(), PublicReferenceKind.MERCHANT))
            val created = Instant.parse(part.path("createdAt").asText())
            val alertUntil = Instant.parse(part.path("alertUntilAt").asText())
            val deadline = Instant.parse(part.path("responseDeadlineAt").asText())
            assertEquals(Duration.ofSeconds(60), Duration.between(created, alertUntil))
            assertEquals(Duration.ofMinutes(15), Duration.between(created, deadline))
            assertTrue(Instant.parse(part.path("serverNow").asText()) >= created)
            val path = "/api/merchant/sub-orders/$partId"
            assertEquals(part.path("publicReference"), read(path, line.token).path("publicReference"))
            assertEquals(part.path("responseDeadlineAt"), read("$path/sla", line.token).path("sellerResponseDueAt"))
            val other = lines.single { it != line }
            assertEquals(403, call("GET", path, other.token).statusCode())
            assertEquals(403, call("GET", "$path/sla", other.token).statusCode())
            assertEquals(403, call("GET", "/api/merchant/sub-orders?merchantId=${line.merchantId}", other.token).statusCode())
            assertEquals(part.path("id"), queue(line).single().path("id"))
        }
        assertEquals(2, jdbc.queryForObject("select count(*) from merchant_sub_orders where order_id=?", Int::class.java, paid.id))
        assertEquals(1, jdbc.queryForObject("select count(*) from payment_transaction_claims where provider='kkiapay' and checkout_id=?", Int::class.java, checkoutId))
        assertEquals(0, jdbc.queryForObject("select count(*) from merchant_payout_accruals where order_id=?", Int::class.java, paid.id))
    }

    private data class MerchantBasketLine(
        val merchantId: String, val productId: String, val name: String,
        val unitPriceCfa: Int, val quantity: Int, val token: String,
    )

    private fun merchantBasketLine(shop: String, title: String, priceCfa: Int, quantity: Int, role: RoleCode): MerchantBasketLine {
        val merchantId = "demo-v1-shop-$shop"
        val productId = "demo-v1-$shop-95"
        merchants.saveAndFlush(MerchantRecord(merchantId, name = "Fixture $shop shop"))
        products.saveAndFlush(ProductRecord(productId, merchantId, name = title, kind = CatalogProductKind.GenericSealedItem,
            category = "fashion", basePriceCfa = priceCfa, imageUrl = "https://fixture.invalid/mixed.jpg"))
        val merchant = users.saveAndFlush(User(email = "mixed-${UUID.randomUUID()}@fixture.invalid", roles = mutableSetOf(role)))
        memberships.saveAndFlush(MerchantMembership(userId = requireNotNull(merchant.id), merchantId = merchantId, role = role))
        return MerchantBasketLine(merchantId, productId, title, priceCfa, quantity,
            jwt.generateAccessToken(accountAuth.accountSession(merchant)))
    }

    private fun prepareSandboxProvider() {
        val provider = providers.findById("kkiapay").orElseGet {
            PaymentProviderConfigurationRecord("kkiapay", "KKiaPay", "TG", PaymentProviderReadiness.PLANNED)
        }
        provider.readiness = PaymentProviderReadiness.PLANNED
        providers.saveAndFlush(provider)
    }

    private fun read(path: String, token: String): JsonNode {
        val response = call("GET", path, token)
        assertEquals(200, response.statusCode())
        return mapper.readTree(response.body())
    }

    private fun call(method: String, path: String, token: String? = null, body: String? = null, webhookSecret: String? = null): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
            .timeout(Duration.ofSeconds(15))
        token?.let { request.header("Authorization", "Bearer $it") }
        webhookSecret?.let { request.header("x-kkiapay-secret", it) }
        body?.let { request.header("Content-Type", "application/json") }
        return http.send(request.method(method, body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString())
    }
}
