package dev.orestegabo.sequo_api.domain.moderation

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.auth.AppSource
import dev.orestegabo.sequo_api.domain.auth.AuthProvider
import dev.orestegabo.sequo_api.domain.auth.GoogleTokenVerifier
import dev.orestegabo.sequo_api.domain.auth.JwtService
import dev.orestegabo.sequo_api.domain.auth.MerchantMembership
import dev.orestegabo.sequo_api.domain.auth.MerchantMembershipRepository
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.SocialUser
import dev.orestegabo.sequo_api.domain.auth.User
import dev.orestegabo.sequo_api.domain.auth.UserIdentity
import dev.orestegabo.sequo_api.domain.auth.UserIdentityRepository
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import dev.orestegabo.sequo_api.domain.auth.UserSession
import dev.orestegabo.sequo_api.domain.auth.UserStatus
import dev.orestegabo.sequo_api.domain.catalog.CatalogProductKind
import dev.orestegabo.sequo_api.domain.catalog.CatalogProductStatus
import dev.orestegabo.sequo_api.domain.catalog.ProductRecord
import dev.orestegabo.sequo_api.domain.catalog.ProductReferenceRecord
import dev.orestegabo.sequo_api.domain.catalog.ProductReferenceRepository
import dev.orestegabo.sequo_api.domain.commerce.CommerceMerchantRepository
import dev.orestegabo.sequo_api.domain.commerce.CommerceProductRepository
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import dev.orestegabo.sequo_api.domain.platform.CustomerAddressKind
import dev.orestegabo.sequo_api.domain.platform.CustomerAddressRecord
import dev.orestegabo.sequo_api.domain.platform.CustomerAddressRepository
import dev.orestegabo.sequo_api.domain.store.MerchantStoreService
import dev.orestegabo.sequo_api.domain.store.StoreOrderingAvailability
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoBean
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.datasource.url=jdbc:h2:mem:shop_moderation;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=15000",
        "sequo.cart.straight-line-dispatch-origin=6.1525,1.2141",
    ],
)
class ShopModerationHttpTest @Autowired constructor(
    private val users: UserRepository,
    private val memberships: MerchantMembershipRepository,
    private val merchants: CommerceMerchantRepository,
    private val products: CommerceProductRepository,
    private val references: ProductReferenceRepository,
    private val stores: MerchantStoreService,
    private val addresses: CustomerAddressRepository,
    private val identities: UserIdentityRepository,
    private val jwt: JwtService,
) {
    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun disposablePostgres(registry: DynamicPropertyRegistry) {
            val url = System.getenv("SEQUO_MODERATION_TEST_URL") ?: return
            require(url.matches(Regex("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/sequo_moderation_fixture")))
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
    @MockitoBean private lateinit var googleVerifier: GoogleTokenVerifier
    private val json = ObjectMapper()
    private val http = HttpClient.newHttpClient()
    private val reports = "/api/admin/web/shop-reports"

    @Test
    fun customerReportIsPrivateAndAnAuthorizedVendorCanReplyOnce() {
        val reporter = user(RoleCode.CUSTOMER)
        val owner = user(RoleCode.MERCHANT_OWNER)
        val staff = user(RoleCode.MERCHANT_STAFF)
        val reviewer = user(RoleCode.ADMIN)
        val shop = shop(owner)
        membership(staff, shop, RoleCode.MERCHANT_STAFF)
        val ownerToken = token(owner, shop.id)
        val staffToken = token(staff, shop.id)
        val path = "/api/merchant/moderation?merchantId=${shop.id}"
        val intent = report(shop.id, "OTHER", "Private customer account of the issue.")
        val customerToken = token(reporter)

        checked(401, call("POST", "/api/shop-reports", body = intent))
        checked(400, call("POST", "/api/shop-reports", customerToken, intent + ("details" to "  ")))
        val first = checked(201, call("POST", "/api/shop-reports", customerToken, intent))
        val id = first["id"].asText()
        assertEquals(first, checked(201, call("POST", "/api/shop-reports", customerToken, intent)))
        checked(409, call("POST", "/api/shop-reports", customerToken, intent + ("details" to "Different content")))
        checked(403, call("GET", reports, staffToken))
        checked(403, call("GET", reports, token(user(RoleCode.SUPPORT_AGENT))))
        val queued = checked(200, call("GET", reports, token(reviewer))).single { it["id"].asText() == id }
        assertEquals("OTHER", queued["reason"].asText())
        assertEquals(intent["details"], queued["details"].asText())
        assertFalse(queued.has("reporterUserId"))
        assertTrue(checked(200, call("GET", path, ownerToken))["cases"].isEmpty)

        val request = decision("REQUEST_EXPLANATION", 0, "Please explain how this order was handled.")
        checked(400, call("POST", "$reports/$id/actions", token(reviewer), request - "expectedVersion"))
        val asked = checked(200, call("POST", "$reports/$id/actions", token(reviewer), request))
        assertEquals("AWAITING_VENDOR", asked["status"].asText())
        assertEquals(asked, checked(200, call("POST", "$reports/$id/actions", token(reviewer), request)))
        val inbox = checked(200, call("GET", path, ownerToken))["cases"].single()
        assertFalse(inbox.has("reason"))
        assertFalse(inbox.has("details"))
        assertFalse(inbox.toString().contains(requireNotNull(reporter.id)))
        assertTrue(inbox["canReply"].asBoolean())
        assertFalse(checked(200, call("GET", path, staffToken))["cases"].single()["canReply"].asBoolean())
        val outsider = user(RoleCode.MERCHANT_OWNER)
        checked(403, call("GET", path, token(outsider, shop.id)))
        val otherShop = shop(outsider)
        val reply = mapOf("message" to "Our team reviewed the packing notes.\nWe can update the listing.", "expectedVersion" to 1, "requestId" to key())
        checked(404, call("POST", "/api/merchant/moderation/$id/reply?merchantId=${otherShop.id}", token(outsider, otherShop.id), reply))
        val replyPath = "/api/merchant/moderation/$id/reply?merchantId=${shop.id}"
        checked(403, call("POST", replyPath, staffToken, reply))
        val response = checked(200, call("POST", replyPath, ownerToken, reply))
        assertEquals("OPEN", response["status"].asText())
        assertEquals("VENDOR_REPLY", response["entries"].last()["kind"].asText())
        assertEquals(response, checked(200, call("POST", replyPath, ownerToken, reply)))
        checked(409, call("POST", replyPath, ownerToken, reply + ("requestId" to key())))
    }

    @Test
    fun temporarySuspensionStopsTradingAndCanExpireOrBeLiftedWithoutRewritingListings() {
        val customer = user(RoleCode.CUSTOMER)
        val reporter = token(customer)
        val reviewer = token(user(RoleCode.ADMIN))
        val manager = token(user(RoleCode.STAFF_MANAGER))
        val owner = user(RoleCode.MERCHANT_OWNER)
        val shop = shop(owner)
        val unrelated = shop(owner)
        val draft = product(shop, CatalogProductStatus.INACTIVE)
        val public = product(shop)
        val unrelatedPublic = product(unrelated)
        val vendorToken = token(owner, shop.id, unrelated.id)
        val publicPath = "/api/catalog/products/${public.id}"
        val scope = "/api/merchant/moderation?merchantId=${shop.id}"
        val reportId = checked(201, call("POST", "/api/shop-reports", reporter, report(shop.id)))["id"].asText()
        val actions = "$reports/$reportId/actions"
        val suspend = decision("SUSPEND", 0, "Check the origin of the affected items.", 24)
        checked(200, call("GET", publicPath))
        checked(200, call("PUT", "/api/cart/items", reporter, mapOf("productId" to public.id, "quantity" to 1)))
        val address = addresses.saveAndFlush(CustomerAddressRecord(
            id = key(), userId = requireNotNull(customer.id), kind = CustomerAddressKind.HOME, label = "Fixture address",
            recipientName = "Fictional customer", phoneNumber = "+22800000000", city = "Lomé", area = "Tokoin",
            latitude = 6.1525, longitude = 1.2141,
        ))
        val quotePath = "/api/cart/quote?addressId=${address.id}"
        val revision = checked(200, call("GET", quotePath, reporter))["revision"].asText()
        assertTrue(revision.matches(Regex("[a-f0-9]{64}")))
        checked(403, call("POST", actions, reviewer, suspend))
        checked(400, call("POST", actions, manager, suspend + ("durationHours" to 721)))
        val paused = checked(200, call("POST", actions, manager, suspend))
        assertEquals(paused, checked(200, call("POST", actions, manager, suspend)))
        assertEquals(reportId, paused["suspension"]["caseId"].asText())
        assertEquals(24, Duration.between(Instant.parse(paused["entries"].single()["createdAt"].asText()), Instant.parse(paused["suspension"]["endsAt"].asText())).toHours())
        checked(404, call("GET", "/api/catalog/merchants/${shop.id}"))
        checked(404, call("GET", publicPath))
        checked(200, call("GET", "/api/catalog/products/${unrelatedPublic.id}"))
        checked(400, call("PUT", "/api/cart/items", reporter, mapOf("productId" to public.id, "quantity" to 1)))
        assertEquals(StoreOrderingAvailability.CLOSED, stores.checkoutStates(listOf(shop.id)).single().availability)
        val checkout = checked(409, call("POST", "/api/orders/checkouts", reporter, mapOf(
            "addressId" to address.id, "quoteRevision" to revision, "paymentProvider" to "yas_togo", "testOrder" to true,
        )))
        assertEquals("quote_changed", checkout["code"].asText())
        assertTrue(checked(200, call("GET", "/api/orders/checkouts", reporter)).isEmpty)
        checked(400, call("POST", "/api/merchant/catalog/products/${draft.id}/activate?merchantId=${shop.id}", vendorToken))
        assertEquals(CatalogProductStatus.ACTIVE, products.findById(public.id).orElseThrow().status)
        assertEquals(CatalogProductStatus.INACTIVE, products.findById(draft.id).orElseThrow().status)
        val notice = checked(200, call("GET", scope, vendorToken))["suspension"]
        assertEquals(suspend["message"], notice["reason"].asText())
        assertTrue(checked(200, call("GET", "/api/merchant/moderation?merchantId=${unrelated.id}", vendorToken))["suspension"].isNull)

        val secondId = checked(201, call("POST", "/api/shop-reports", reporter, report(shop.id)))["id"].asText()
        checked(409, call("POST", "$reports/$secondId/actions", manager, decision("LIFT_SUSPENSION", 0, "Close the pause.")))
        checked(409, call("POST", "$reports/$secondId/actions", manager, decision("SUSPEND", 0, "A different case.", 1)))
        checked(200, call("POST", actions, reviewer, decision("RESOLVE", 1, "Review complete.")))
        checked(200, call("POST", actions, manager, decision("LIFT_SUSPENSION", 2, "Selling may resume.")))
        assertTrue(checked(200, call("GET", scope, vendorToken))["suspension"].isNull)
        checked(200, call("GET", publicPath))
        checked(200, call("GET", quotePath, reporter))

        checked(200, call("POST", "$reports/$secondId/actions", manager, decision("SUSPEND", 0, "Second suspension.", 1)))
        merchants.saveAndFlush(merchants.findById(shop.id).orElseThrow().apply { moderationSuspendedUntil = Instant.now().minusSeconds(1) })
        assertTrue(checked(200, call("GET", scope, vendorToken))["suspension"].isNull)
        assertEquals(StoreOrderingAvailability.OPEN, stores.checkoutStates(listOf(shop.id)).single().availability)
        checked(200, call("GET", publicPath))
        assertTrue(checked(200, call("GET", "/api/cart", reporter))["items"].any { it["product"]["id"].asText() == public.id })
    }

    @Test
    fun suspendedShopCanSaveAClassifiedDraftAndPublishItOnceReinstated() {
        val customer = token(user(RoleCode.CUSTOMER))
        val manager = token(user(RoleCode.STAFF_MANAGER))
        val owner = user(RoleCode.MERCHANT_OWNER)
        val shop = shop(owner)
        val seller = token(owner, shop.id)
        val reportId = checked(201, call("POST", "/api/shop-reports", customer, report(shop.id)))["id"].asText()
        val actions = "$reports/$reportId/actions"
        checked(200, call("POST", actions, manager, decision("SUSPEND", 0, "Review stock records.", 24)))

        val referenceId = key()
        references.saveAndFlush(ProductReferenceRecord(referenceId, "Bottled water", "grocery", "water", essential = true))
        val catalog = "/api/merchant/catalog/products"
        val scope = "?merchantId=${shop.id}"
        val offer = mapOf(
            "merchantId" to shop.id, "name" to "Spring water", "kind" to "GenericSealedItem",
            "status" to "ACTIVE", "basePriceCfa" to 350, "productReferenceId" to referenceId, "subcategory" to "water",
            "packageVolumeMl" to 1500, "unitDeliveryWeightGrams" to 1640,
        )
        val invalid = checked(400, call("POST", "$catalog$scope", seller, offer + ("category" to "fashion")))
        assertTrue("grocery" in invalid["message"].asText())
        val draft = checked(200, call("POST", "$catalog$scope", seller, offer))
        assertEquals("INACTIVE", draft["status"].asText())
        assertEquals("grocery", draft["category"].asText())
        val productId = draft["id"].asText()
        val activate = "$catalog/$productId/activate$scope"
        val public = "/api/catalog/products/$productId"
        checked(404, call("GET", public))
        checked(400, call("POST", activate, seller))

        checked(200, call("POST", actions, manager, decision("LIFT_SUSPENSION", 1, "Selling may resume.")))
        checked(200, call("POST", activate, seller))
        val listing = checked(200, call("GET", public))
        assertEquals("grocery", listing["category"].asText())
        assertEquals(1500, listing["packageVolumeMl"].asInt())
        assertEquals(1640, listing["unitDeliveryWeightGrams"].asInt())
    }

    @Test
    fun competingDecisionsAndDuplicateReportsSerializeAndPrivateResolutionStaysPrivate() {
        val customer = token(user(RoleCode.CUSTOMER))
        val owner = user(RoleCode.MERCHANT_OWNER)
        val shop = shop(owner)
        val intent = report(shop.id)
        val reportCalls = List(2) { http.sendAsync(request("POST", "/api/shop-reports", customer, intent), HttpResponse.BodyHandlers.ofString()) }
        val ids = reportCalls.map { checked(201, it.get(10, TimeUnit.SECONDS))["id"].asText() }.toSet()
        val id = ids.single()
        val reviewers = List(2) { token(user(RoleCode.ADMIN)) }
        val secondId = checked(201, call("POST", "/api/shop-reports", customer, report(shop.id)))["id"].asText()
        assertEquals(secondId, checked(200, call("GET", "$reports?status=OPEN&limit=1&page=0", reviewers.first())).single()["id"].asText())
        assertEquals(id, checked(200, call("GET", "$reports?status=OPEN&limit=1&page=1", reviewers.first())).single()["id"].asText())
        val decisions = reviewers.map {
            http.sendAsync(request("POST", "$reports/$id/actions", it, decision("RESOLVE", 0, "Closed by reviewer.")), HttpResponse.BodyHandlers.ofString())
        }.map { it.get(10, TimeUnit.SECONDS) }
        assertEquals(listOf(200, 409), decisions.map { it.statusCode() }.sorted())
        assertEquals(1, checked(200, decisions.single { it.statusCode() == 200 })["entries"].size())
        assertTrue(checked(200, call("GET", "/api/merchant/moderation?merchantId=${shop.id}", token(owner, shop.id)))["cases"].isEmpty)
    }

    @Test
    fun suspensionSignInMessageRequiresAVerifiedLinkedProviderIdentity() {
        val suspended = users.saveAndFlush(User(
            email = "fixture-${key()}@example.test", provider = AuthProvider.GOOGLE, active = false, status = UserStatus.SUSPENDED,
            roles = mutableSetOf(RoleCode.MERCHANT_OWNER),
        ))
        val linkedSubject = key()
        identities.saveAndFlush(UserIdentity(userId = requireNotNull(suspended.id), provider = AuthProvider.GOOGLE, providerUserId = linkedSubject))
        val denied = checked(403, socialLogin(linkedSubject, requireNotNull(suspended.email)))
        assertEquals("account_suspended", denied["code"].asText())
        assertFalse(denied.has("accessToken"))
        val generic = checked(401, socialLogin(key(), requireNotNull(suspended.email)))
        assertEquals("invalid_social_token", generic["code"].asText())
    }

    private fun user(role: RoleCode): User = users.saveAndFlush(User(
        email = "fixture-${key()}@example.test", name = "Synthetic account", roles = mutableSetOf(role),
    ))

    private fun shop(owner: User): MerchantRecord {
        val shop = merchants.saveAndFlush(MerchantRecord(key(), ownerUserId = owner.id, name = "Synthetic shop"))
        membership(owner, shop, RoleCode.MERCHANT_OWNER)
        return shop
    }

    private fun membership(user: User, shop: MerchantRecord, role: RoleCode) {
        memberships.saveAndFlush(MerchantMembership(userId = requireNotNull(user.id), merchantId = shop.id, role = role))
    }

    private fun product(shop: MerchantRecord, status: CatalogProductStatus = CatalogProductStatus.ACTIVE) =
        products.saveAndFlush(ProductRecord(
            id = key(), merchantId = shop.id, name = "Synthetic soap", kind = CatalogProductKind.GenericSealedItem,
            status = status, category = "grocery", basePriceCfa = 500,
        ))

    private fun token(user: User, vararg scope: String) = jwt.generateAccessToken(UserSession(
        requireNotNull(user.id), user.email, user.provider, user.roles, scope.toSet(), authorizationVersion = user.authorizationVersion,
    ))

    private fun report(merchantId: String, reason: String = "ORDER_ISSUE", details: String? = null) =
        mapOf("merchantId" to merchantId, "reason" to reason, "details" to details, "requestId" to key())

    private fun decision(action: String, version: Long, message: String, hours: Int? = null) =
        mapOf("action" to action, "expectedVersion" to version, "message" to message, "requestId" to key(), "durationHours" to hours)

    private fun socialLogin(subject: String, email: String): HttpResponse<String> {
        val rawToken = key()
        Mockito.`when`(googleVerifier.verify(rawToken)).thenReturn(SocialUser(subject, AuthProvider.GOOGLE, email, "Fixture", null, true))
        return call("POST", "/api/auth/social/GOOGLE", body = mapOf(
            "token" to rawToken, "device" to mapOf("deviceId" to key(), "appSource" to AppSource.SEQUO_HUB.name),
        ))
    }

    private fun key() = UUID.randomUUID().toString()

    private fun call(method: String, path: String, token: String? = null, body: Any? = null): HttpResponse<String> =
        http.send(request(method, path, token, body), HttpResponse.BodyHandlers.ofString())

    private fun request(method: String, path: String, token: String?, body: Any?): HttpRequest {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).timeout(Duration.ofSeconds(10))
        token?.let { request.header("Authorization", "Bearer $it") }
        if (body != null) request.header("Content-Type", "application/json")
        return request.method(method, if (body == null) HttpRequest.BodyPublishers.noBody()
            else HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build()
    }

    private fun checked(status: Int, response: HttpResponse<String>): JsonNode {
        assertEquals(status, response.statusCode(), response.body())
        return assertNotNull(json.readTree(response.body().ifBlank { "null" }))
    }
}
