package dev.orestegabo.sequo_api.domain.notification

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.auth.AuthService
import dev.orestegabo.sequo_api.domain.auth.JwtService
import dev.orestegabo.sequo_api.domain.auth.MerchantMembership
import dev.orestegabo.sequo_api.domain.auth.MerchantMembershipRepository
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.User
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import dev.orestegabo.sequo_api.domain.catalog.ProductRecord
import dev.orestegabo.sequo_api.domain.commerce.CommerceMerchantRepository
import dev.orestegabo.sequo_api.domain.commerce.CommerceProductRepository
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "server.address=127.0.0.1",
    "spring.datasource.url=jdbc:h2:mem:merchant_catalog_notification;DB_CLOSE_DELAY=-1",
    "sequo.notifications.outbox-worker.enabled=false",
    "sequo.notifications.provider-delivery-worker.enabled=false",
])
class MerchantCatalogNotificationHttpTest @Autowired constructor(
    private val users: UserRepository,
    private val memberships: MerchantMembershipRepository,
    private val merchants: CommerceMerchantRepository,
    private val products: CommerceProductRepository,
    private val outbox: NotificationOutboxRepository,
    private val worker: NotificationOutboxWorker,
    private val auth: AuthService,
    private val jwt: JwtService,
) {
    @LocalServerPort private var port = 0
    private val client = HttpClient.newHttpClient()
    private val json = ObjectMapper()

    @Test
    fun adminReclassificationNotifiesOnlyTheCurrentShopTeamOnce() {
        val shop = shop()
        val otherShop = shop()
        val owner = account(RoleCode.MERCHANT_OWNER)
        val staff = account(RoleCode.MERCHANT_STAFF)
        val removedStaff = account(RoleCode.MERCHANT_STAFF)
        val outsider = account(RoleCode.MERCHANT_OWNER)
        enroll(owner, shop, RoleCode.MERCHANT_OWNER)
        enroll(owner, otherShop, RoleCode.MERCHANT_OWNER)
        enroll(staff, shop, RoleCode.MERCHANT_STAFF)
        val revoked = enroll(removedStaff, shop, RoleCode.MERCHANT_STAFF)
        enroll(outsider, otherShop, RoleCode.MERCHANT_OWNER)
        val admin = token(account(RoleCode.ADMIN))
        val ownerToken = token(owner)
        val removedToken = token(removedStaff)
        val otherToken = token(outsider)
        val product = products.saveAndFlush(ProductRecord(
            id = "fixture-fabric", merchantId = shop.id, name = "Fixture fabric",
            category = "grocery", subcategory = "Pantry", basePriceCfa = 1500,
        ))
        val adminPath = "/api/catalog/products/${product.id}"
        val merchantPath = "/api/merchant/catalog/products/${product.id}?merchantId=${shop.id}"
        val reclassification = mapOf("category" to "fashion", "subcategory" to "Tissus")

        assertEquals(403, request("PATCH", adminPath, otherToken, reclassification).statusCode())
        read(request("PATCH", adminPath, admin, mapOf("basePriceCfa" to 1600)))
        read(request("PATCH", merchantPath, ownerToken, mapOf("subcategory" to "Baskets")))
        assertEquals(0, outbox.count())

        val updated = read(request("PATCH", adminPath, admin, reclassification))
        assertEquals("fashion", updated.path("category").asText())
        assertEquals("Tissus", updated.path("subcategory").asText())
        read(request("PATCH", adminPath, admin, reclassification))
        assertEquals(1, outbox.count())
        assertTrue(inbox(shop, ownerToken).isEmpty)

        revoked.active = false
        memberships.saveAndFlush(revoked)
        assertEquals(2, worker.dispatchReady("catalog-reclassification-fixture").dispatchedMessages)
        val notice = inbox(shop, ownerToken).single()
        assertEquals("MERCHANT_PRODUCT_RECLASSIFIED", notice.path("eventType").asText())
        assertEquals("INFO", notice.path("severity").asText())
        assertTrue(notice.path("body").asText().contains("grocery / Baskets"))
        assertTrue(notice.path("body").asText().contains("fashion / Tissus"))
        assertTrue(notice.path("body").asText().contains("Fixture fabric"))
        assertTrue(notice.path("body").asText().contains("vos ventes"))
        assertEquals(json.valueToTree<JsonNode>(mapOf("merchantId" to shop.id, "productId" to product.id)),
            json.readTree(notice.path("payload").asText()))
        assertEquals(1, inbox(shop, token(staff)).size())
        assertEquals(403, request("GET", "/api/notifications/inbox?merchantId=${shop.id}", removedToken).statusCode())
        assertTrue(inbox(otherShop, ownerToken).isEmpty)
        assertTrue(inbox(otherShop, otherToken).isEmpty)
        assertEquals(0, worker.dispatchReady("catalog-reclassification-fixture").dispatchedMessages)
    }

    private fun inbox(shop: MerchantRecord, token: String) =
        read(request("GET", "/api/notifications/inbox?merchantId=${shop.id}", token))

    private fun account(role: RoleCode): User =
        users.saveAndFlush(User(email = "fixture-${UUID.randomUUID()}@fixture.invalid", roles = mutableSetOf(role)))

    private fun shop(): MerchantRecord = merchants.saveAndFlush(MerchantRecord(UUID.randomUUID().toString(), name = "Fixture shop"))

    private fun enroll(user: User, shop: MerchantRecord, role: RoleCode) =
        memberships.saveAndFlush(MerchantMembership(userId = requireNotNull(user.id), merchantId = shop.id, role = role))

    private fun token(user: User): String = jwt.generateAccessToken(auth.accountSession(users.findById(requireNotNull(user.id)).orElseThrow()))

    private fun read(response: HttpResponse<String>): JsonNode {
        assertEquals(200, response.statusCode(), response.body())
        return json.readTree(response.body())
    }

    private fun request(method: String, path: String, token: String, body: Map<String, Any>? = null): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
            .header("Authorization", "Bearer $token")
        val content = body?.let {
            request.header("Content-Type", "application/json")
            HttpRequest.BodyPublishers.ofString(json.writeValueAsString(it))
        } ?: HttpRequest.BodyPublishers.noBody()
        return client.send(request.method(method, content).build(), HttpResponse.BodyHandlers.ofString())
    }
}
