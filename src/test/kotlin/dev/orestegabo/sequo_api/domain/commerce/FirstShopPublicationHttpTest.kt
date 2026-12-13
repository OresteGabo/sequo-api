package dev.orestegabo.sequo_api.domain.commerce

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.admin.PartnerApplicationRepository
import dev.orestegabo.sequo_api.domain.auth.AppSource
import dev.orestegabo.sequo_api.domain.auth.AuthService
import dev.orestegabo.sequo_api.domain.auth.DeviceBinding
import dev.orestegabo.sequo_api.domain.auth.JwtService
import dev.orestegabo.sequo_api.domain.auth.MerchantMembership
import dev.orestegabo.sequo_api.domain.auth.MerchantMembershipRepository
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.User
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import dev.orestegabo.sequo_api.domain.catalog.CatalogProductKind
import dev.orestegabo.sequo_api.domain.catalog.ProductRecord
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import dev.orestegabo.sequo_api.domain.platform.CustomerAddressKind
import dev.orestegabo.sequo_api.domain.platform.CustomerAddressRecord
import dev.orestegabo.sequo_api.domain.platform.CustomerAddressRepository
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import java.util.UUID
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.JdbcTemplate

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "spring.datasource.url=jdbc:h2:mem:first_shop_publication;DB_CLOSE_DELAY=-1",
    "sequo.cart.straight-line-dispatch-origin=0,0",
])
class FirstShopPublicationHttpTest @Autowired constructor(
    private val users: UserRepository,
    private val jwt: JwtService,
    private val auth: AuthService,
    private val applications: PartnerApplicationRepository,
    private val merchants: CommerceMerchantRepository,
    private val products: CommerceProductRepository,
    private val memberships: MerchantMembershipRepository,
    private val addresses: CustomerAddressRepository,
    private val jdbc: JdbcTemplate,
) {
    @LocalServerPort private var port = 0
    private val client = HttpClient.newHttpClient()
    private val json = ObjectMapper()

    @Test
    fun approvedOwnerPublishesCameraListingWithCanonicalPreviewAndReopensOrdering() {
        val applicant = account(RoleCode.CUSTOMER)
        val reviewer = account(RoleCode.STAFF_MANAGER)
        val buyer = account(RoleCode.CUSTOMER)
        val outsider = account(RoleCode.MERCHANT_OWNER)
        val device = DeviceBinding("first-shop-fixture-device", AppSource.SEQUO_HUB, fcmToken = null)
        val applicantId = requireNotNull(applicant.id)
        val initial = assertNotNull(auth.issueTokensForExistingUser(applicantId, applicant.provider, device)).accessToken
        val submitted = ok(call("POST", "/api/partner-applications/vendor/me", initial, mapOf(
            "displayName" to "Fixture applicant", "businessName" to "Atelier de quartier", "city" to "Lomé",
            "neighborhood" to "Tokoin", "landmark" to "Fixture landmark", "acknowledged" to true,
        )))
        val applicationId = submitted.path("applicationId").asText()
        assertEquals("PENDING", submitted.path("state").asText())
        assertEquals(403, call("GET", "/api/merchant/catalog/readiness?merchantId=not-approved", initial).statusCode())
        assertTrue(ok(call("GET", "/api/catalog/merchants")).none { it.path("name").asText() == "Atelier de quartier" })
        val pending = applications.findById(applicationId).orElseThrow()
        val approved = ok(call("POST", "/api/admin/web/partner-applications/$applicationId/approve", token(reviewer), mapOf(
            "details" to json.readTree(pending.submittedJson), "reason" to "Audit confirmed synthetic shop application",
            "idempotencyKey" to "first-shop-approval", "expectedApplicationUpdatedAt" to pending.updatedAt.toString(),
            "expectedUserUpdatedAt" to users.findById(applicantId).orElseThrow().updatedAt.toString(),
        )))
        val shopId = approved.path("entityId").asText()
        assertTrue(shopId.isNotBlank())
        val next = assertNotNull(auth.issueTokensForExistingUser(applicantId, applicant.provider, device)).accessToken
        val readiness = "/api/merchant/catalog/readiness?merchantId=$shopId"
        assertEquals(401, call("GET", readiness).statusCode())
        assertTrue(call("GET", readiness, initial).statusCode() in setOf(401, 403))
        assertEquals(403, call("GET", readiness, token(outsider)).statusCode())
        val emptyResponse = call("GET", readiness, next)
        val empty = ok(emptyResponse)
        assertEquals("no-store", emptyResponse.headers().firstValue("Cache-Control").orElseThrow())
        assertEquals("APPROVED", empty.path("approvalStatus").asText())
        assertTrue(empty.path("canEditStorefrontProfile").asBoolean())
        assertTrue(empty.path("storefrontProfileConfigured").asBoolean())
        assertFalse(empty.path("storeConfigured").asBoolean())
        assertEquals("NOT_CONFIGURED", empty.path("storeStatus").asText())
        assertTrue(empty.path("canAcceptOrders").asBoolean())
        assertFalse(empty.path("storefrontVisible").asBoolean())
        assertTrue(empty.path("storefront").isNull)
        assertTrue(empty.path("products").isEmpty)
        assertEquals(setOf("STORE_SETTINGS_REVIEW", "FIRST_PRODUCT_REQUIRED"), reasons(empty))
        val shopRef = empty.path("publicReference").asText()
        assertTrue(shopRef.isNotBlank())
        assertEquals(404, call("GET", "/api/catalog/merchants/$shopRef").statusCode())
        val staff = account(RoleCode.MERCHANT_STAFF)
        memberships.saveAndFlush(MerchantMembership(userId = requireNotNull(staff.id), merchantId = shopId, role = RoleCode.MERCHANT_STAFF))
        assertFalse(ok(call("GET", readiness, token(staff))).path("canEditStorefrontProfile").asBoolean())

        val profile = "/api/merchant/storefront/profile?merchantId=$shopId"
        val originalProfile = ok(call("GET", profile, next))
        val updated = ok(call("PUT", profile, next, mapOf(
            "name" to "Atelier du marché", "expectedRevision" to originalProfile.path("revision").asText(),
            "area" to "Lomé · Tokoin", "description" to "Produits fabriqués dans le quartier.",
        )))
        assertEquals("Atelier du marché", updated.path("name").asText())
        val title = "Sac tissé à la main"
        val draft = ok(call("POST", "/api/merchant/catalog/products", next, mapOf(
            "merchantId" to shopId, "name" to title, "kind" to "SellerSpecific", "category" to "fashion",
            "basePriceCfa" to 3200, "status" to "ACTIVE", "cameraVerified" to true,
        )))
        val productId = draft.path("id").asText()
        val productRef = draft.path("publicReference").asText()
        assertTrue(productRef.isNotBlank())
        val product = "/api/catalog/products/$productRef"
        val merchantProduct = "/api/merchant/catalog/products/$productId"
        val activate = "$merchantProduct/activate?merchantId=$shopId"
        val draftState = ok(call("GET", readiness, next)).path("products").single()
        assertEquals("INACTIVE", draftState.path("status").asText())
        assertTrue(draftState.path("photoRequired").asBoolean())
        assertFalse(draftState.path("photoReady").asBoolean())
        assertFalse(draftState.path("canActivate").asBoolean())
        assertFalse(draftState.path("published").asBoolean())
        assertEquals(setOf("CAMERA_PHOTO_REQUIRED", "NOT_PUBLISHED"), reasons(draftState))
        assertEquals(400, call("POST", activate, next).statusCode())
        assertEquals(403, call("POST", activate, token(outsider)).statusCode())
        assertEquals(404, call("GET", product).statusCode())
        assertEquals(404, call("GET", "/api/catalog/merchants/$shopRef").statusCode())
        val cameraResponse = uploadCamera(shopId, productId, next)
        val savedPhoto = ok(cameraResponse)
        assertTrue(savedPhoto.path("cameraVerified").asBoolean())
        val staged = ok(call("GET", readiness, next)).path("products").single()
        assertTrue(staged.path("photoReady").asBoolean())
        assertTrue(staged.path("canActivate").asBoolean())
        assertFalse(staged.path("published").asBoolean())
        assertEquals(setOf("NOT_PUBLISHED"), reasons(staged))
        val cameraPath = savedPhoto.path("imageUrl").asText()
        assertEquals(404, call("GET", cameraPath).statusCode())
        assertEquals(404, call("GET", product).statusCode())
        val galleryPhoto = "https://api.sequoservice.com/test-catalog/p16-approved.jpg"
        for ((key, url, status) in listOf(Triple("kept", galleryPhoto, "Approved"),
            Triple("rejected", "https://api.sequoservice.com/test-catalog/p16-rejected.jpg", "Rejected"))) {
            jdbc.update("insert into catalog_images (id,product_id,storage_key,public_url,source,moderation_status,created_at,updated_at,version) values (?,?,?,?,'SequoManaged',?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0)",
                "$productId-$key", productId, key, url, status)
        }
        val published = ok(call("POST", "$activate&expectedRevision=${staged.path("revision").asLong()}", next))
        assertEquals("ACTIVE", published.path("status").asText())
        val canonical = ok(call("GET", "/api/catalog/merchants/$shopRef"))
        val publicProduct = ok(call("GET", product, language = "fr"))
        assertEquals(publicProduct, ok(call("GET", product, language = "en")))
        assertEquals(publicProduct, canonical.path("products").single())
        val home = ok(call("GET", "/api/catalog/home?category=fashion"))
        assertEquals(canonical, home.path("merchants").single { it.path("id").asText() == shopId })
        assertEquals(publicProduct, home.path("products").single { it.path("id").asText() == productId })
        assertEquals(canonical, ok(call("GET", "/api/catalog/merchants?category=fashion&area=Tokoin")).single())
        assertEquals(canonical, ok(call("GET", "/api/catalog/merchants?category=fashion&area=Tokoin&sort=RATING")).single())
        assertEquals(400, call("GET", "/api/catalog/merchants?sort=unknown").statusCode())
        val firstPublished = ok(call("GET", readiness, next))
        assertEquals(canonical, firstPublished.path("storefront"))
        assertTrue(firstPublished.path("storefrontVisible").asBoolean())
        assertTrue(firstPublished.path("products").single().path("orderable").asBoolean())
        assertEquals(shopRef, canonical.path("publicReference").asText())
        assertEquals("Atelier du marché", canonical.path("name").asText())
        assertEquals("Lomé · Tokoin", canonical.path("area").asText())
        assertEquals(title, publicProduct.path("name").asText())
        assertEquals("fashion", publicProduct.path("category").asText())
        assertEquals(3200, publicProduct.path("priceCfa").asInt())
        assertTrue(publicProduct.path("cameraVerified").asBoolean())
        assertEquals(listOf(cameraPath, galleryPhoto), publicProduct.path("imageUrls").map(JsonNode::asText))
        assertEquals(200, call("GET", cameraPath).statusCode())

        val buyerToken = token(buyer)
        val buyerAddress = addresses.saveAndFlush(CustomerAddressRecord("first-shop-address", requireNotNull(buyer.id),
            CustomerAddressKind.HOME, "Fixture home", "Fixture recipient", "+22890000000", "Lome", latitude = 0.0, longitude = 0.02))
        val basket = mapOf("productId" to productId, "quantity" to 1)
        val reviewRoute = "/api/cart/quote?addressId=${buyerAddress.id}"
        assertEquals(3200, ok(call("PUT", "/api/cart/items", buyerToken, basket)).path("subtotalCfa").asInt())
        assertEquals(3200, ok(call("GET", reviewRoute, buyerToken)).path("productTotalCfa").asInt())
        val store = "/api/merchant/store?merchantId=$shopId"
        fun setOpen(open: Boolean): JsonNode {
            val revision = ok(call("GET", store, next)).path("updatedAt").asText()
            return ok(call("PUT", store, next, mapOf("open" to open, "acceptingOrders" to open,
                "timezone" to "Africa/Lome", "openingHours" to emptyList<Any>(), "temporaryExceptions" to emptyList<Any>(),
                "reason" to "Fixture store hours", "expectedUpdatedAt" to revision, "idempotencyKey" to "first-shop-$open")))
        }
        setOpen(false)
        val paused = ok(call("GET", readiness, next))
        assertEquals("PAUSED", paused.path("storeStatus").asText())
        assertTrue(paused.path("storeConfigured").asBoolean())
        assertTrue(paused.path("storefrontVisible").asBoolean())
        assertFalse(paused.path("canAcceptOrders").asBoolean())
        assertFalse(paused.path("products").single().path("orderable").asBoolean())
        val pausedProduct = ok(call("GET", product))
        assertFalse(pausedProduct.path("canAcceptOrders").asBoolean())
        assertEquals("Closed", ok(call("GET", "/api/catalog/merchants/$shopRef")).path("openStatus").asText())
        for (blocked in listOf(call("PUT", "/api/cart/items", buyerToken, basket), call("GET", reviewRoute, buyerToken),
            call("POST", "/api/catalog/products/$productId/customizations/quote", body = mapOf("selections" to emptyList<Any>())))) {
            assertEquals(400, blocked.statusCode(), blocked.body())
            assertEquals("merchant_not_accepting_orders", json.readTree(blocked.body()).path("code").asText())
        }
        setOpen(true)
        assertTrue(ok(call("GET", product)).path("canAcceptOrders").asBoolean())
        assertEquals(3200, ok(call("GET", reviewRoute, buyerToken)).path("productTotalCfa").asInt())

        jdbc.update("update merchant_storefronts set active=? where merchant_id=?", false, shopId)
        assertEquals(404, call("GET", product).statusCode())
        assertEquals(404, call("GET", cameraPath).statusCode())
        assertEquals(404, call("GET", "/api/catalog/merchants/$shopRef").statusCode())
        assertTrue(ok(call("GET", "/api/catalog/products?merchantId=$shopId")).isEmpty)
        assertTrue(ok(call("GET", "/api/catalog/home")).path("products").none { it.path("id").asText() == productId })
        val held = ok(call("GET", readiness, next))
        assertEquals("APPROVED", held.path("approvalStatus").asText())
        assertTrue("STOREFRONT_HIDDEN" in reasons(held))
        assertFalse(held.path("products").single().path("published").asBoolean())
        jdbc.update("update merchant_storefronts set active=? where merchant_id=?", true, shopId)
        merchants.findById(shopId).orElseThrow().let { merchantRow -> merchants.saveAndFlush(merchantRow.apply { status = "INACTIVE" }) }
        assertEquals(404, call("GET", product).statusCode())
        assertEquals(404, call("GET", cameraPath).statusCode())
        assertEquals(404, call("GET", "/api/catalog/merchants/$shopRef").statusCode())
        assertTrue(ok(call("GET", "/api/catalog/home")).path("products").none { it.path("id").asText() == productId })
        assertEquals(400, call("PUT", "/api/cart/items", buyerToken, basket).statusCode())
    }

    @Test
    fun olderApprovedShopCanSellASealedItemAndReadinessDoesNotMintMissingReferences() {
        val owner = account(RoleCode.MERCHANT_OWNER)
        val ownerId = requireNotNull(owner.id)
        val shopId = "legacy-first-shop-fixture"
        val productId = "legacy-first-shop-item"
        merchants.saveAndFlush(MerchantRecord(shopId, ownerUserId = ownerId, name = "Legacy sealed shop"))
        memberships.saveAndFlush(MerchantMembership(userId = ownerId, merchantId = shopId, role = RoleCode.MERCHANT_OWNER))
        products.saveAndFlush(ProductRecord(productId, shopId, name = "Sealed product", category = "general",
            kind = CatalogProductKind.GenericSealedItem, basePriceCfa = 1500))
        fun existingReferences(): Int? = jdbc.queryForObject("select count(*) from public_entity_references where internal_id in (?,?)", Int::class.java, shopId, productId)
        assertEquals(0, existingReferences())
        val readiness = ok(call("GET", "/api/merchant/catalog/readiness?merchantId=$shopId", token(owner)))
        assertEquals(0, existingReferences())
        assertTrue(readiness.path("publicReference").isNull)
        assertTrue(readiness.path("storefrontVisible").asBoolean())
        assertTrue(readiness.path("canAcceptOrders").asBoolean())
        val sealed = readiness.path("products").single()
        assertFalse(sealed.path("photoRequired").asBoolean())
        assertFalse(sealed.path("photoReady").asBoolean())
        assertTrue(sealed.path("orderable").asBoolean())
        assertTrue(sealed.path("requirements").isEmpty)
        val public = ok(call("GET", "/api/catalog/merchants/$shopId"))
        assertTrue(public.path("publicReference").asText().isNotBlank())
        assertEquals(2, existingReferences())
        assertEquals(public, ok(call("GET", "/api/merchant/catalog/readiness?merchantId=$shopId", token(owner))).path("storefront"))
    }

    private fun account(role: RoleCode): User = users.saveAndFlush(User(email = "shop-${UUID.randomUUID()}@fixture.invalid",
        name = "Fixture account", roles = mutableSetOf(role)))

    private fun token(actor: User) = jwt.generateAccessToken(auth.accountSession(actor))

    private fun reasons(dto: JsonNode): Set<String> = dto.path("requirements").map(JsonNode::asText).toSet()

    private fun ok(response: HttpResponse<String>): JsonNode {
        assertEquals(200, response.statusCode(), response.body())
        return json.readTree(response.body())
    }

    private fun uploadCamera(shop: String, product: String, token: String): HttpResponse<String> {
        val jpeg = ByteArrayOutputStream().also {
            ImageIO.write(BufferedImage(36, 24, BufferedImage.TYPE_INT_RGB), "jpeg", it)
        }.toByteArray()
        val boundary = "first-shop-fixture-camera"
        val body = "--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"fixture.jpg\"\r\nContent-Type: image/jpeg\r\n\r\n".toByteArray() +
            jpeg + "\r\n--$boundary--\r\n".toByteArray()
        val path = "/api/merchant/catalog/products/$product/photos/camera?merchantId=$shop&deviceId=launch-fixture-camera&capturedAt=${Instant.now()}"
        return client.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
            .header("Authorization", "Bearer $token").header("Content-Type", "multipart/form-data; boundary=$boundary")
            .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun call(method: String, path: String, token: String? = null, body: Any? = null, language: String = "fr"): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).header("Accept-Language", language)
        token?.let { request.header("Authorization", "Bearer $it") }
        body?.let { request.header("Content-Type", "application/json") }
        val payload = body?.let { HttpRequest.BodyPublishers.ofString(json.writeValueAsString(it)) } ?: HttpRequest.BodyPublishers.noBody()
        return client.send(request.method(method, payload).build(), HttpResponse.BodyHandlers.ofString())
    }
}
