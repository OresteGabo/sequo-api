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
import dev.orestegabo.sequo_api.domain.catalog.ProductReferenceRecord
import dev.orestegabo.sequo_api.domain.catalog.ProductReferenceRepository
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
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URLEncoder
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "server.address=127.0.0.1",
    "spring.datasource.url=jdbc:h2:mem:admin_catalog_overview_http;DB_CLOSE_DELAY=-1",
])
class AdminCatalogOverviewHttpTest @Autowired constructor(
    private val merchants: CommerceMerchantRepository,
    private val products: CommerceProductRepository,
    private val categories: CatalogCategoryRepository,
    private val families: ProductReferenceRepository,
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
    fun exportsAllListingStatesWithOnlyClassificationFields() {
        val shop = merchants.saveAndFlush(MerchantRecord("catalog-export-shop", name = "Fixture Shop"))
        val active = products.saveAndFlush(ProductRecord(
            id = "catalog-export-active",
            name = "Café & thé",
            merchantId = shop.id,
            category = "grocery",
            subcategory = "Drinks",
            detail = "Synthetic product description",
            basePriceCfa = 1500,
        ))
        val inactive = products.saveAndFlush(ProductRecord(
            id = "catalog-export-inactive",
            name = "Unassigned blanket",
            status = CatalogProductStatus.INACTIVE,
        ))
        val archived = products.saveAndFlush(ProductRecord(
            id = "catalog-export-archived",
            name = "Archived cloth",
            merchantId = shop.id,
            category = "fashion",
            status = CatalogProductStatus.ARCHIVED,
        ))
        val activeReference = references.reference(PublicReferenceKind.PRODUCT, active.id)
        assertNull(references.findReference(PublicReferenceKind.PRODUCT, inactive.id))
        assertEquals(403, get("/export", token(RoleCode.MERCHANT_OWNER)).statusCode())
        val rows = get("/export?q=no-match&merchantId=missing", token(RoleCode.ADMIN)).ok()
        val exported = rows.associateBy { it.path("reference").asText() }
        val listing = exported.getValue(activeReference)
        assertEquals(setOf("reference", "name", "category", "subcategory", "status", "shopName"), listing.fieldNames().asSequence().toSet())
        assertEquals("Café & thé", listing.path("name").asText())
        assertEquals("Fixture Shop", listing.path("shopName").asText())
        assertEquals("grocery", listing.path("category").asText())
        assertEquals("Drinks", listing.path("subcategory").asText())
        assertEquals("INACTIVE", exported.getValue(inactive.id).path("status").asText())
        assertTrue(exported.getValue(inactive.id).path("shopName").isNull)
        assertEquals("ARCHIVED", exported.getValue(archived.id).path("status").asText())
        assertNull(references.findReference(PublicReferenceKind.PRODUCT, inactive.id))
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

    @Test
    fun listingSearchKeepsVerifiedPackCodesAndDescriptionMatchesInScope() {
        val admin = token(RoleCode.ADMIN)
        if (!categories.existsById("grocery")) categories.saveAndFlush(CatalogCategoryRecord("grocery", "Grocery", "Groceries", "#28493C", 0))
        if (!families.existsById("ref-water")) families.saveAndFlush(ProductReferenceRecord("ref-water", "Eau", "grocery", "water"))
        val shop = merchants.saveAndFlush(MerchantRecord("catalog-search-pack", name = "Catalog fixture exact"))
        val other = merchants.saveAndFlush(MerchantRecord("catalog-search-outside", name = "Catalog fixture outside"))
        val barcode = "012345678905"
        val single = seedPack(barcode, "00012345678905", 1, "Mineral from Example Valley", "Eau du Val Exemple")
        val case = seedPack("10012345678902", "10012345678902", 12, "Case of twelve", "Caisse de douze")
        val active = CatalogProductStatus.ACTIVE
        val inactive = CatalogProductStatus.INACTIVE
        val archived = CatalogProductStatus.ARCHIVED
        products.saveAllAndFlush(listOf(
            ProductRecord("find-single-active", shop.id, name = "Single", detail = "Former package description",
                status = active, category = "grocery", productReferenceId = "ref-water", productLibraryItemId = single),
            ProductRecord("find-single-inactive", other.id, name = "Single elsewhere", status = inactive,
                category = "grocery", productReferenceId = "ref-water", productLibraryItemId = single),
            ProductRecord("find-single-archived", shop.id, name = "Archived single", status = archived,
                category = "grocery", productReferenceId = "ref-water", productLibraryItemId = single),
            ProductRecord("find-case", shop.id, name = "Case ($barcode)", status = active,
                category = "grocery", productReferenceId = "ref-water", productLibraryItemId = case),
            ProductRecord("find-unassigned-legacy", name = "Legacy unassigned", status = active,
                detail = "Older listing note %_ alpha. Printed text: $barcode and 036000291452.",
                category = "grocery", productReferenceId = "ref-water"),
            ProductRecord("find-name-decoy", shop.id, name = "Legacy decoy", status = active,
                detail = "Older listing note AB alpha.", category = "grocery", productReferenceId = "ref-water"),
        ))

        fun ids(query: String, filters: String = ""): List<String> =
            get("/listings?q=${encode(query)}$filters", admin).ok().path("items").map { it.path("id").asText() }

        assertEquals(listOf("find-single-active"), ids(barcode))
        assertEquals(listOf("find-single-active"), ids("00012345678905", "&merchantId=${shop.id}"))
        assertEquals(listOf("find-single-inactive"), ids(barcode, "&merchantId=${other.id}&includeInactive=true"))
        assertTrue(ids(barcode, "&merchantId=${other.id}").isEmpty())
        assertTrue(ids(barcode, "&unassigned=true").isEmpty())
        assertEquals(listOf("find-single-archived", "find-single-active"),
            ids(barcode, "&merchantId=${shop.id}&includeArchived=true"))
        assertEquals(listOf("find-case"), ids("10012345678902"))
        assertTrue(ids("036000291452").isEmpty())

        assertEquals(listOf("find-single-active"), ids("mineral from example valley"))
        assertEquals(listOf("find-single-active"), ids("eau du val exemple", "&merchantId=${shop.id}"))
        assertTrue(ids("former package description").isEmpty())
        assertEquals(listOf("find-unassigned-legacy"), ids("older listing note %_ alpha", "&unassigned=true"))
        assertTrue(ids("older listing note %_ alpha", "&merchantId=${shop.id}").isEmpty())
    }

    private fun seedPack(barcode: String, barcodeKey: String, packCount: Int, description: String, descriptionFr: String): String {
        val id = UUID.randomUUID().toString()
        val photoId = UUID.randomUUID().toString()
        jdbc.update("""
            insert into product_library_items
            (id, family_id, category, subcategory, name, unbranded, pack_type, net_quantity, net_unit, pack_count,
             barcode, barcode_key, description, description_fr, aliases, search_text, cover_image_id, status, revision)
            values (?, 'ref-water', 'grocery', 'beverages', 'Catalogue fixture water', true, 'BOTTLE', 500, 'ML', ?,
                    ?, ?, ?, ?, '', 'catalogue fixture water', ?, 'PUBLISHED', 1)
        """.trimIndent(), id, packCount, barcode, barcodeKey, description, descriptionFr, photoId)
        val jpeg = ByteArrayOutputStream().also {
            ImageIO.write(BufferedImage(6, 6, BufferedImage.TYPE_INT_RGB), "jpeg", it)
        }.toByteArray()
        jdbc.update("""
            insert into product_library_images (id, item_id, status, position, source, created_at, jpeg)
            values (?, ?, 'APPROVED', 0, 'Fixture cover', current_timestamp, ?)
        """.trimIndent(), photoId, id, jpeg)
        return id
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
