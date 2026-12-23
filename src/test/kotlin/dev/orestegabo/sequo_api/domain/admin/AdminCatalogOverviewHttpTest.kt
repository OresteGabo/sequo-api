package dev.orestegabo.sequo_api.domain.admin

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo.reference.PublicReferenceKind
import dev.orestegabo.sequo_api.domain.auth.AuthProvider
import dev.orestegabo.sequo_api.domain.auth.JwtService
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.UserSession
import dev.orestegabo.sequo_api.domain.catalog.CatalogProductStatus
import dev.orestegabo.sequo_api.domain.catalog.ProductRecord
import dev.orestegabo.sequo_api.domain.catalog.configureProductLibraryAcceptancePostgres
import dev.orestegabo.sequo_api.domain.commerce.CatalogCategoryRecord
import dev.orestegabo.sequo_api.domain.commerce.CatalogCategoryRepository
import dev.orestegabo.sequo_api.domain.commerce.CommerceMerchantRepository
import dev.orestegabo.sequo_api.domain.commerce.CommerceProductRepository
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import dev.orestegabo.sequo_api.domain.reference.MerchantSupportReferences
import dev.orestegabo.sequo_api.domain.reference.PublicReferenceRegistry
import dev.orestegabo.sequo_api.support.ensureActiveFixtureActor
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "server.address=127.0.0.1",
    "spring.datasource.url=jdbc:h2:mem:admin_catalog_overview_http;DB_CLOSE_DELAY=-1",
])
class AdminCatalogOverviewHttpTest @Autowired constructor(
    private val merchants: CommerceMerchantRepository,
    private val products: CommerceProductRepository,
    private val categories: CatalogCategoryRepository,
    private val jwt: JwtService,
    private val jdbc: JdbcTemplate,
    private val references: PublicReferenceRegistry,
    private val supportReferences: MerchantSupportReferences,
) {
    @LocalServerPort private var port = 0
    private val client = HttpClient.newHttpClient()
    private val json = ObjectMapper()
    private val catalog = "/api/admin/web/catalog"

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun postgres(registry: DynamicPropertyRegistry) = configureProductLibraryAcceptancePostgres(registry)
    }

    @Test
    fun aggregatesUseAllMatchingRecordsAndCategoryFiltersRunBeforePaging() {
        for (category in listOf("food", "grocery", "electronics")) {
            if (!categories.existsById(category)) {
                categories.saveAndFlush(CatalogCategoryRecord(category, category, category, "#28493C", 0))
            }
        }
        val admin = token(RoleCode.ADMIN)
        val baseline = get("/overview", admin).ok()
        val now = Instant.parse("2026-12-01T10:00:00Z")
        val alpha = MerchantRecord("catalog-overview-alpha", name = "Catalogue fixture alpha", createdAt = now)
        val beta = MerchantRecord("catalog-overview-beta", name = "Catalogue fixture beta", status = "INACTIVE", createdAt = now)
        val archived = MerchantRecord("catalog-overview-archive", name = "Catalogue fixture archive", status = "INACTIVE", createdAt = now)
        val empty = MerchantRecord("catalog-overview-empty", name = "Catalogue fixture empty", createdAt = now)
        merchants.saveAllAndFlush(listOf(alpha, beta, archived, empty))
        val published = CatalogProductStatus.ACTIVE
        val draft = CatalogProductStatus.INACTIVE
        val removed = CatalogProductStatus.ARCHIVED
        products.saveAllAndFlush(listOf(
            offer("alpha-grocery", alpha.id, published, "grocery"),
            offer("alpha-grocery-unavailable", alpha.id, published, " Grocery ", true),
            offer("alpha-food", alpha.id, draft, " Food "),
            offer("alpha-legacy-kind", alpha.id, published, "GenericSealedItem"),
            offer("alpha-archives", alpha.id, removed, "electronics"),
            offer("beta-grocery", beta.id, draft, "grocery"),
            offer("archive-grocery", archived.id, removed, "grocery"),
            offer("unassigned-pending", null, draft, null),
            offer("unassigned-unavailable", null, published, "grocery", true),
            offer("unassigned-archived", null, removed, "grocery"),
        ))

        val totals = get("/overview", admin).ok()
        val expected = mapOf("shopCount" to 4, "activeShopCount" to 2, "listingCount" to 7,
            "unassignedListingCount" to 2, "activeListingCount" to 4, "availableListingCount" to 2)
        for ((key, count) in expected) {
            assertNotNull(totals[key], key)
            assertEquals(count, totals.path(key).asInt() - baseline.path(key).asInt(), key)
        }

        val query = "/shops?q=" + encode("Catalogue fixture")
        val grocery = "$query&category=grocery&limit=1"
        val first = get(grocery, admin).ok()
        assertEquals(2, first.path("total").asInt())
        assertTrue(first.path("hasNext").asBoolean())
        val firstRow = first.path("items").single()
        assertEquals(alpha.id, firstRow.path("id").asText())
        assertEquals(4, firstRow.path("listingCount").asInt())
        assertEquals(listOf("food", "grocery"), firstRow.path("categories").map(JsonNode::asText))
        assertTrue(firstRow.path("supportReference").isNull)
        assertTrue(firstRow.path("publicReference").isNull)
        val second = get("$grocery&page=1", admin).ok()
        assertEquals(2, second.path("total").asInt())
        assertFalse(second.path("hasNext").asBoolean())
        assertEquals(beta.id, second.path("items").single().path("id").asText())
        assertEquals(1, second.path("items").single().path("listingCount").asInt())
        val pastLast = get("$grocery&page=3", admin).ok()
        assertEquals(2, pastLast.path("total").asInt())
        assertTrue(pastLast.path("items").isEmpty)

        val inactiveGrocery = get("$grocery&status=NOT_ACTIVE", admin).ok()
        assertEquals(1, inactiveGrocery.path("total").asInt())
        assertEquals(beta.id, inactiveGrocery.path("items").single().path("id").asText())
        val active = get("$query&status=ACTIVE", admin).ok()
        assertEquals(2, active.path("total").asInt())
        val emptyShop = active.path("items").single { it.path("id").asText() == empty.id }
        assertEquals(0, emptyShop.path("listingCount").asInt())
        assertTrue(emptyShop.path("categories").isEmpty)
        assertEquals(0, get("$query&category=electronics", admin).ok().path("total").asInt())
        assertEquals(0, get("$query&category=GenericSealedItem", admin).ok().path("total").asInt())
        for (food in listOf("food", " FOOD ")) {
            val foodPage = get("$query&category=${encode(food)}", admin).ok()
            assertEquals(1, foodPage.path("total").asInt())
            assertEquals(alpha.id, foodPage.path("items").single().path("id").asText())
        }
        assertEquals(" Food ", products.findById("overview-alpha-food").orElseThrow().category)
        assertEquals("GenericSealedItem", products.findById("overview-alpha-legacy-kind").orElseThrow().category)
        assertEquals(0, jdbc.queryForObject(
            "select count(*) from merchant_support_references where merchant_id = ?", Int::class.java, alpha.id,
        ))
        assertEquals(null, references.findReference(PublicReferenceKind.MERCHANT, alpha.id))

        val unassignedQuery = "/listings?unassigned=true&q=" + encode("Overview fixture unassigned")
        fun matching(suffix: String) = get(unassignedQuery + suffix, admin).ok().path("items").map { it.path("id").asText() }.toSet()
        assertEquals(setOf("overview-unassigned-unavailable"), matching(""))
        assertEquals(setOf("overview-unassigned-pending", "overview-unassigned-unavailable"), matching("&includeInactive=true"))
        assertEquals(setOf("overview-unassigned-pending", "overview-unassigned-unavailable", "overview-unassigned-archived"),
            matching("&includeInactive=true&includeArchived=true"))
    }

    @Test
    fun existingShopReferencesRemainSearchableAndReadsStayAdminOnly() {
        val admin = token(RoleCode.STAFF_MANAGER)
        val shop = merchants.saveAndFlush(MerchantRecord("catalog-reference-shop", name = "Catalogue reference fixture"))
        val public = references.reference(PublicReferenceKind.MERCHANT, shop.id)
        val support = supportReferences.reference(shop)
        merchants.saveAndFlush(MerchantRecord("catalog-reference-decoy", name = support))
        for (reference in listOf(public.lowercase(), support.replace("-", " ").lowercase())) {
            val page = get("/shops?q=" + encode(reference), admin).ok()
            assertEquals(1, page.path("total").asInt())
            val row = page.path("items").single()
            assertEquals(shop.id, row.path("id").asText())
            assertEquals(public, row.path("publicReference").asText())
            assertEquals(support, row.path("supportReference").asText())
        }
        for (path in listOf("/overview", "/shops")) {
            assertEquals(403, get(path).statusCode())
            assertEquals(403, get(path, token(RoleCode.MERCHANT_OWNER)).statusCode())
            assertEquals(403, get(path, token(RoleCode.SUPPORT_AGENT)).statusCode())
        }
        for (badQuery in listOf("?status=UNKNOWN", "?limit=101", "?page=-1")) {
            assertEquals(400, get("/shops$badQuery", admin).statusCode())
        }
    }

    private fun offer(id: String, merchant: String?, status: CatalogProductStatus, category: String?, outOfStock: Boolean = false) =
        ProductRecord("overview-$id", merchantId = merchant, name = "Overview fixture $id", status = status,
            category = category, outOfStock = outOfStock)

    private fun token(role: RoleCode): String {
        val id = "catalog-overview-actor-${role.name}"
        jdbc.ensureActiveFixtureActor(id, role)
        return jwt.generateAccessToken(UserSession(id, null, AuthProvider.EMAIL, setOf(role)))
    }

    private fun get(path: String, token: String? = null): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$catalog$path"))
        token?.let { request.header("Authorization", "Bearer $it") }
        return client.send(request.GET().build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun HttpResponse<String>.ok(): JsonNode {
        assertEquals(200, statusCode(), body())
        assertEquals("no-store", headers().firstValue("Cache-Control").orElse(null))
        return json.readTree(body())
    }

    private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8)
}
