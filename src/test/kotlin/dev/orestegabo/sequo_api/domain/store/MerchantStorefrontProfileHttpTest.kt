package dev.orestegabo.sequo_api.domain.store

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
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
import dev.orestegabo.sequo_api.domain.commerce.MerchantStorefrontRecord
import dev.orestegabo.sequo_api.domain.commerce.MerchantStorefrontRepository
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID
import java.util.concurrent.CompletableFuture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class MerchantStorefrontProfileHttpTest {
    @LocalServerPort private var port = 0
    @Autowired private lateinit var users: UserRepository
    @Autowired private lateinit var merchants: CommerceMerchantRepository
    @Autowired private lateinit var memberships: MerchantMembershipRepository
    @Autowired private lateinit var storefronts: MerchantStorefrontRepository
    @Autowired private lateinit var products: CommerceProductRepository
    @Autowired private lateinit var jwt: JwtService
    private val http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
    private val json = ObjectMapper()

    private lateinit var shopId: String
    private lateinit var otherShopId: String
    private lateinit var productId: String
    private lateinit var owner: User
    private lateinit var staff: User
    private lateinit var otherOwner: User
    private lateinit var administrator: User
    private val profilePath get() = "/api/merchant/storefront/profile?merchantId=$shopId"

    @BeforeEach fun setup() {
        val suffix = UUID.randomUUID().toString()
        shopId = "profile-cedar-$suffix"
        otherShopId = "profile-indigo-$suffix"
        productId = "profile-product-$suffix"
        owner = fixtureUser("owner-$suffix", RoleCode.MERCHANT_OWNER)
        staff = fixtureUser("staff-$suffix", RoleCode.MERCHANT_STAFF, RoleCode.MERCHANT_OWNER)
        otherOwner = fixtureUser("other-$suffix", RoleCode.MERCHANT_OWNER)
        administrator = fixtureUser("admin-$suffix", RoleCode.SUPER_ADMIN)
        merchants.save(MerchantRecord(shopId, ownerUserId = owner.id, name = "Cedar", commissionRateBps = 1700,
            walletProvider = "fixture-provider", walletAccountRef = "fixture-private-wallet"))
        merchants.save(MerchantRecord(otherShopId, ownerUserId = otherOwner.id, name = "Indigo"))
        memberships.save(MerchantMembership(userId = requireNotNull(owner.id), merchantId = shopId, role = RoleCode.MERCHANT_OWNER))
        memberships.save(MerchantMembership(userId = requireNotNull(staff.id), merchantId = shopId, role = RoleCode.MERCHANT_STAFF))
        memberships.save(MerchantMembership(userId = requireNotNull(staff.id), merchantId = otherShopId, role = RoleCode.MERCHANT_OWNER))
        memberships.save(MerchantMembership(userId = requireNotNull(otherOwner.id), merchantId = otherShopId, role = RoleCode.MERCHANT_OWNER))
        products.save(ProductRecord(id = productId, merchantId = shopId, name = "Fixture product", basePriceCfa = 1500,
            kind = CatalogProductKind.GenericSealedItem, imageUrl = "https://fixture.invalid/product.jpg"))
    }

    @AfterEach fun cleanup() {
        products.deleteById(productId)
        storefronts.deleteAllById(listOf(shopId, otherShopId))
        memberships.deleteAll(listOf(owner, staff, otherOwner).flatMap { memberships.findAllByUserIdAndActiveTrue(requireNotNull(it.id)) })
        merchants.deleteAllById(listOf(shopId, otherShopId))
        users.deleteAll(listOf(owner, staff, otherOwner, administrator))
    }

    @Test fun legacyOwnerSaveIsPersistedAndProjectedIntoTheCorrectCustomerStorefront() {
        assertFalse(storefronts.existsById(shopId))
        val before = readProfile(owner)
        assertEquals("Cedar", before["name"].asText())
        assertTrue(before["canEdit"].asBoolean())
        assertTrue(before["description"].isNull)
        val payload = update(before["revision"].asText(), "Nouveau Cèdre") + mapOf(
            "area" to " Bè ",
            "description" to " Produits locaux.\nPrès du marché. ",
            "contactEmail" to " Boutique+Public@Example.com ",
            "contactPhone" to "+228 (90) 12-34-56",
            "walletAccountRef" to "foreign-wallet",
            "commissionRateBps" to 9999,
            "status" to "INACTIVE",
            "distanceKm" to 8.0,
        )
        val saved = successful(call("PUT", profilePath, owner, payload))
        assertNotEquals(before["revision"], saved["revision"])
        assertEquals("Boutique+Public@Example.com".lowercase(), saved["contactEmail"].asText())
        assertEquals("+22890123456", saved["contactPhone"].asText())
        assertEquals(saved, readProfile(owner))
        assertEquals(saved, successful(call("PUT", profilePath, owner, payload)))
        val home = successful(call("GET", "/api/catalog/home"))["merchants"].single { it["id"].asText() == shopId }
        val directory = successful(call("GET", "/api/catalog/merchants" )).single { it["id"].asText() == shopId }
        for (shop in listOf(home, directory)) {
            listOf("name", "area", "description", "contactEmail", "contactPhone").forEach { assertEquals(saved[it], shop[it]) }
            listOf("ownerUserId", "walletAccountRef", "walletProvider", "commissionRateBps", "canEdit", "revision").forEach { assertFalse(shop.has(it)) }
            assertTrue(shop["distanceKm"].isNull)
            assertEquals("ACTIVE", shop["status"].asText())
        }
        assertEquals("Indigo", merchants.findById(otherShopId).orElseThrow().name)
        val stored = merchants.findById(shopId).orElseThrow()
        assertEquals(1700, stored.commissionRateBps)
        assertEquals("fixture-private-wallet", stored.walletAccountRef)
        val cleared = successful(call("PUT", profilePath, owner, update(saved["revision"].asText(), "Nouveau Cèdre")))
        listOf("area", "description", "contactEmail", "contactPhone").forEach { assertTrue(cleared[it].isNull) }
    }

    @Test fun ownerAuthorityBelongsToTheSelectedShopAndValidationDoesNotWrite() {
        val current = readProfile(owner)
        val edit = update(current["revision"].asText(), "Edited")
        assertFalse(readProfile(staff)["canEdit"].asBoolean())
        assertEquals(403, call("PUT", profilePath, staff, edit).statusCode())
        assertEquals(403, call("GET", profilePath, otherOwner).statusCode())
        assertEquals(403, call("PUT", profilePath, otherOwner, edit).statusCode())
        assertEquals(403, call("PUT", profilePath, administrator, edit).statusCode())
        assertEquals(401, call("GET", profilePath).statusCode())
        listOf(
            edit + ("name" to " "),
            edit + ("name" to "A".repeat(161)),
            edit + ("area" to "B".repeat(161)),
            edit + ("description" to "C".repeat(1001)),
            edit + ("description" to "invalid\u0000text"),
            edit + ("contactEmail" to "invalid@email"),
            edit + ("contactPhone" to "+228 wrong"),
        ).forEach { assertEquals(400, call("PUT", profilePath, owner, it).statusCode()) }
        assertEquals(current, readProfile(owner))
        assertFalse(storefronts.existsById(shopId))
    }

    @Test fun adminRenameAndConcurrentEditsAdvanceTheSameRevision() {
        storefronts.save(MerchantStorefrontRecord(merchantId = shopId, area = "Original area", active = false))
        val before = readProfile(owner)
        val merchant = merchants.findById(shopId).orElseThrow()
        successful(call("PATCH", "/api/admin/web/directory/merchants/$shopId", administrator, mapOf(
            "name" to "Directory name", "expectedUpdatedAt" to merchant.updatedAt.toString(),
            "reason" to "Fixture directory audit", "idempotencyKey" to "directory-$shopId",
        )))
        val stale = call("PUT", profilePath, owner, update(before["revision"].asText(), "Stale name"))
        assertEquals(409, stale.statusCode())
        assertEquals("storefront_profile_conflict", json.readTree(stale.body())["code"].asText())
        val fresh = readProfile(owner)
        assertEquals("Directory name", fresh["name"].asText())
        val concurrent = listOf("Concurrent east", "Concurrent west").map { area ->
            CompletableFuture.supplyAsync {
                call("PUT", profilePath, owner, update(fresh["revision"].asText(), "Directory name") + ("area" to area)).statusCode()
            }
        }.map { it.join() }.sorted()
        assertEquals(listOf(200, 409), concurrent)
        assertFalse(storefronts.findById(shopId).orElseThrow().active)
        assertFalse(successful(call("GET", "/api/catalog/merchants")).any { it["id"].asText() == shopId })
    }

    private fun fixtureUser(name: String, vararg roles: RoleCode): User = users.save(User(name = name, email = "$name@fixture.invalid", roles = roles.toMutableSet()))

    private fun update(revision: String, name: String): Map<String, String> = mapOf("name" to name, "expectedRevision" to revision)

    private fun readProfile(user: User): JsonNode = successful(call("GET", profilePath, user)).also {
        assertEquals(shopId, it["merchantId"].asText())
    }

    private fun successful(response: HttpResponse<String>): JsonNode {
        assertEquals(200, response.statusCode(), response.body())
        return json.readTree(response.body())
    }

    private fun call(method: String, path: String, user: User? = null, body: Map<String, Any>? = null): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
        if (user != null) {
            val id = requireNotNull(user.id)
            val scope = memberships.findAllByUserIdAndActiveTrue(id).map { it.merchantId }.toSet()
            val session = UserSession(id, user.email, user.provider, user.roles, merchantScopeIds = scope)
            request.header("Authorization", "Bearer ${jwt.generateAccessToken(session)}")
        }
        if (body != null) request.header("Content-Type", "application/json")
        request.method(method, body?.let { HttpRequest.BodyPublishers.ofString(json.writeValueAsString(it)) } ?: HttpRequest.BodyPublishers.noBody())
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }
}
