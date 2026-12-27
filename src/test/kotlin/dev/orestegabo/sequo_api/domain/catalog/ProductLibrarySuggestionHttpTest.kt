package dev.orestegabo.sequo_api.domain.catalog

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import dev.orestegabo.sequo_api.domain.auth.AuthProvider
import dev.orestegabo.sequo_api.domain.auth.JwtService
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.UserSession
import dev.orestegabo.sequo_api.support.ensureActiveFixtureActor
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.JdbcTemplate
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val ADMIN_ITEMS = "/api/admin/web/catalog/packaged-items"
private const val SUGGESTIONS = "$ADMIN_ITEMS/suggestions"
private const val BRANDS = "/api/admin/web/catalog/packaged-brands"
private const val SNAPSHOT = "v1-0123456789abcdef"
private const val OLD_SNAPSHOT = "v1-aaaaaaaaaaaaaaaa"
private const val BOTTLE = "tgo-pack-fixture-epure-verre-500"
private const val CARTON = "tgo-pack-fixture-epure-carton-12"
private const val SOAP = "tgo-pack-fixture-savon-piste"
private const val CONFLICT = "tgo-pack-fixture-epure-revue"
private const val WITHDRAWN = "tgo-pack-fixture-withdrawn"
private const val SINGLE_CODE = "012345678905"
private const val CASE_CODE = "10012345678902"
private val http = HttpClient.newHttpClient()
private val json = ObjectMapper()

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "sequo.product-library.suggestions.enabled=true",
])
class ProductLibrarySuggestionHttpTest @Autowired constructor(
    private val jdbc: JdbcTemplate,
    private val jwt: JwtService,
) {
    @LocalServerPort private var port = 0

    @BeforeTest
    fun seedCatalogTaxonomy() {
        jdbc.update("""
            merge into catalog_categories (category_key, title, support_label, accent_hex, sort_order, active, created_at)
            key (category_key) values ('grocery', 'Grocery', 'Pantry', '#1B8A5A', 20, true, current_timestamp)
        """.trimIndent())
        jdbc.update("""
            merge into catalog_product_references (id, name, category, aliases, essential)
            key (id) values ('ref-water', 'Eau', 'grocery', 'water|mineral water', true)
        """.trimIndent())
    }

    @Test
    fun readsRequireAnActiveAdministratorAndWriteNothing() {
        val admin = token("suggestion-read-admin", RoleCode.ADMIN)
        val customer = token("suggestion-read-customer", RoleCode.CUSTOMER)
        val merchant = token("suggestion-read-merchant", RoleCode.MERCHANT_OWNER)
        val inactive = token("suggestion-read-inactive", RoleCode.ADMIN)
        jdbc.update("update users set is_active = false where id = ?", "suggestion-read-inactive")
        val detailPath = "$SUGGESTIONS/$BOTTLE?datasetRevision=$SNAPSHOT"
        val before = libraryCounts()

        for (path in listOf(SUGGESTIONS, detailPath)) {
            for (actor in listOf(null, customer, merchant, inactive)) {
                val denied = call(port, "GET", path, actor)
                assertTrue(denied.statusCode() in setOf(401, 403), denied.body())
                assertFalse(BOTTLE in denied.body())
            }
            val response = call(port, "GET", path, admin)
            assertEquals(SNAPSHOT, response.success()["datasetRevision"].asText())
            assertTrue(response.headers().firstValue("Cache-Control").orElse("").contains("no-store"))
            assertTrue(response.headers().firstValue("Content-Type").orElse("").startsWith("application/json"))
        }
        val publicResponse = call(port, "GET", "/api/catalog/packaged-items/suggestions", customer)
        assertTrue(publicResponse.statusCode() in 400..499, publicResponse.body())
        val forbiddenDraft = call(port, "POST", ADMIN_ITEMS, customer, reviewedDraft("not-staff", BOTTLE, SNAPSHOT).toString())
        assertEquals(403, forbiddenDraft.statusCode(), forbiddenDraft.body())
        val forbiddenPatch = call(port, "PATCH", "$ADMIN_ITEMS/00000000-0000-0000-0000-000000000001", merchant, "{}")
        assertEquals(403, forbiddenPatch.statusCode(), forbiddenPatch.body())
        val post = call(port, "POST", SUGGESTIONS, admin, "{}")
        assertTrue(post.statusCode() in setOf(404, 405), post.body())
        assertEquals(before, libraryCounts())
    }

    @Test
    fun normalizedSearchFiltersAndVerifiedCodesRespectPackBoundaries() {
        val admin = token("suggestion-filter-admin", RoleCode.ADMIN)
        val page = list(admin)
        assertEquals(24, page["limit"].asInt())
        assertEquals(setOf(BOTTLE, CARTON, SOAP, CONFLICT), page.suggestionIds().toSet())
        val first = list(admin, "?category=grocery&completeness=COMPLETE&limit=1&page=0")
        val second = list(admin, "?category=grocery&completeness=COMPLETE&limit=1&page=1")
        assertEquals(setOf(BOTTLE, CARTON), (first.suggestionIds() + second.suggestionIds()).toSet())
        assertTrue(first["hasMore"].asBoolean())
        assertFalse(second["hasMore"].asBoolean())
        assertEquals(first, list(admin, "?category=grocery&completeness=COMPLETE&limit=1&page=0"))
        assertTrue(list(admin, "?page=10000&limit=50").suggestionIds().isEmpty())
        assertEquals(listOf(SOAP), list(admin, "?category=home&completeness=INCOMPLETE").suggestionIds())
        val disputed = list(admin, "?completeness=NEEDS_REVIEW")["items"].single()["suggestion"]
        assertEquals(CONFLICT, disputed["id"].asText())
        assertTrue(disputed.path("netQuantity").isMissingNode || disputed.path("netQuantity").isNull)
        assertTrue(disputed["missingFields"].any { it.asText() == "netQuantity" })
        assertEquals(listOf("barcode"), disputed["conflictingFields"].map { it.asText() })
        assertTrue(disputed.path("barcode").isMissingNode || disputed.path("barcode").isNull)

        assertEquals(listOf(BOTTLE), list(admin, "?q=fontaine+caline").suggestionIds())
        assertEquals(listOf(BOTTLE), list(admin, "?q=still+spring").suggestionIds())
        assertEquals(setOf(BOTTLE, CARTON), list(admin, "?q=epure+demo").suggestionIds().toSet())
        val single = list(admin, "?barcode=$SINGLE_CODE")["items"].single()["suggestion"]
        assertEquals(BOTTLE, single["id"].asText())
        assertTrue(single["barcode"]["value"].isTextual)
        assertEquals(SINGLE_CODE, single["barcode"]["value"].asText())
        assertEquals("SINGLE_ITEM", single["barcode"]["level"].asText())
        assertTrue(single["evidence"]["confirmedFields"].any { it.asText() == "barcode" })
        val carton = list(admin, "?barcode=$CASE_CODE")["items"].single()["suggestion"]
        assertEquals(CARTON, carton["id"].asText())
        assertEquals(12, carton["packCount"].asInt())
        assertEquals("OUTER_PACK", carton["barcode"]["level"].asText())
        assertTrue(list(admin, "?barcode=036000291452").suggestionIds().isEmpty())
        assertTrue(list(admin, "?q=45678905").suggestionIds().isEmpty())
        for (query in listOf("page=-1", "page=10001", "limit=0", "limit=51", "barcode=5678905", "barcode=012345678904")) {
            call(port, "GET", "$SUGGESTIONS?$query", admin).expectError(400, "invalid_request")
        }
    }

    @Test
    fun liveLibraryHintsSeparateVerifiedMatchesFromNearPacksAndBarcodeConflicts() {
        val admin = token("suggestion-match-admin", RoleCode.ADMIN)
        val brand = call(port, "POST", BRANDS, admin, """{
            "name":"Synthetic Library Source","aliases":["Epure Test"],"idempotencyKey":"matching-brand"
        }""").success()
        val brandId = brand["id"].asText()
        val glass = draft(admin, brandedPack(brandId, "matching-half-litre", "0.5", "L").put("barcode", "0$SINGLE_CODE"))
        val bigger = draft(admin, brandedPack(brandId, "matching-one-litre", "1", "L"))
        val wrongCarton = draft(admin, brandedPack(brandId, "matching-carton-conflict", "500", "ML")
            .put("packType", "CARTON").put("packCount", 6).put("barcode", CASE_CODE))
        val before = libraryCounts()

        val hints = detail(admin, BOTTLE)["matches"]
        assertEquals(brandId, hints["brand"]["id"].asText())
        assertEquals(glass["id"].asText(), hints["exact"]["id"].asText())
        assertEquals(glass["revision"].asLong(), hints["exact"]["revision"].asLong())
        assertEquals("DRAFT", hints["exact"]["status"].asText())
        assertEquals("VERIFIED_BARCODE", hints["exact"]["reason"].asText())
        assertTrue(hints["near"].any { it["id"].asText() == bigger["id"].asText() && it["reason"].asText() == "SIMILAR_PACK" })

        val carton = detail(admin, CARTON)["matches"]
        assertTrue(carton.path("exact").isNull || carton.path("exact").isMissingNode)
        assertTrue(carton["near"].any { it["id"].asText() == wrongCarton["id"].asText() && it["reason"].asText() == "BARCODE_CONFLICT" })
        assertEquals(before, libraryCounts())
    }

    @Test
    fun individualDraftKeepsStaffValuesAndExistingWriteRules() {
        val actorId = "suggestion-write-admin"
        val admin = token(actorId, RoleCode.ADMIN)
        call(port, "GET", "$SUGGESTIONS/$BOTTLE?datasetRevision=$OLD_SNAPSHOT", admin)
            .expectError(409, "product_library_suggestion_stale")
        call(port, "GET", "$SUGGESTIONS/$WITHDRAWN?datasetRevision=$SNAPSHOT", admin)
            .expectError(404, "product_library_suggestion_not_found")
        val before = libraryCounts()
        call(port, "POST", ADMIN_ITEMS, admin, reviewedDraft("stale-selected-draft", BOTTLE, OLD_SNAPSHOT).toString())
            .expectError(409, "product_library_suggestion_stale")
        call(port, "POST", ADMIN_ITEMS, admin, reviewedDraft("missing-selected-draft", WITHDRAWN, SNAPSHOT).toString())
            .expectError(409, "product_library_suggestion_withdrawn")
        assertEquals(before, libraryCounts())
        val selected = reviewedDraft("reviewed-single-draft", BOTTLE, SNAPSHOT)
        val saved = draft(admin, selected)
        val id = saved["id"].asText()
        assertEquals("Staff-reviewed draft title", saved["name"].asText())
        assertEquals("DRAFT", saved["status"].asText())
        for (field in listOf("brandId", "barcode", "netQuantity", "grossWeightGrams", "familyId", "imageUrl")) {
            assertTrue(saved.path(field).isNull || saved.path(field).isMissingNode, "$field was populated from the suggestion")
        }
        assertFalse(saved.has("suggestion"))
        assertEquals(saved, draft(admin, selected))
        call(port, "POST", ADMIN_ITEMS, admin, reviewedDraft("reviewed-single-draft", CARTON, SNAPSHOT).toString())
            .expectError(409, "product_library_idempotency_conflict")
        val audit = jdbc.queryForMap(
            "select actor_id, reason, created_at from product_library_changes where target_id = ? and action = ?",
            id, "CREATE_ITEM",
        )
        assertEquals(actorId, audit["actor_id"])
        assertEquals("Created a Product Library draft.", audit["reason"])
        assertNotNull(audit["created_at"])
        assertEquals(saved, call(port, "GET", "$ADMIN_ITEMS/$id", admin).success())
        val revision = saved["revision"].asLong()
        val correction = json.createObjectNode().put("name", "Corrected draft name").put("expectedRevision", revision + 1)
            .put("idempotencyKey", "suggestion-legacy-correction").put("reason", "Compared with the label")
        call(port, "PATCH", "$ADMIN_ITEMS/$id", admin, correction.toString())
            .expectError(409, "product_library_stale")
        val brandId = call(port, "POST", BRANDS, admin, """{
            "name":"Synthetic Draft Maker","idempotencyKey":"suggestion-duplicate-brand"
        }""").success()["id"].asText()
        val legacy = brandedPack(brandId, "suggestion-legacy-create", "500", "ML")
        assertEquals(draft(admin, legacy), draft(admin, legacy.deepCopy().putNull("suggestion")))
        val duplicate = brandedPack(brandId, "duplicate-reviewed-selection", "0.5", "L").apply {
            putObject("suggestion").put("id", BOTTLE).put("datasetRevision", SNAPSHOT)
        }
        call(port, "POST", ADMIN_ITEMS, admin, duplicate.toString())
            .expectError(409, "product_library_identity_duplicate")
    }

    private fun token(id: String, role: RoleCode): String = fixtureToken(jdbc, jwt, id, role)

    private fun list(actor: String, query: String = "") = call(port, "GET", "$SUGGESTIONS$query", actor).success()

    private fun detail(actor: String, id: String) = call(port, "GET", "$SUGGESTIONS/$id?datasetRevision=$SNAPSHOT", actor).success()["item"]

    private fun draft(actor: String, body: ObjectNode) = call(port, "POST", ADMIN_ITEMS, actor, body.toString()).success()

    private fun libraryCounts(): List<Long?> = listOf("product_library_items", "product_library_brands", "product_library_changes")
        .map { table -> jdbc.queryForObject("select count(*) from $table", Long::class.java) }

    private fun brandedPack(brandId: String, key: String, amount: String, unit: String): ObjectNode =
        json.createObjectNode().put("name", "Épure Test Still Spring Water").put("familyId", "ref-water")
            .put("category", "grocery").put("subcategory", "Boissons").put("brandId", brandId)
            .put("variant", "Plate verre").put("packType", "BOTTLE").put("netQuantity", amount.toBigDecimal())
            .put("netUnit", unit).put("packCount", 1).put("idempotencyKey", key)
}

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "sequo.product-library.suggestions.enabled=false",
])
class DisabledProductLibrarySuggestionHttpTest @Autowired constructor(
    private val jdbc: JdbcTemplate,
    private val jwt: JwtService,
) {
    @LocalServerPort private var port = 0

    @Test
    fun disabledPickerIsEmptyWhileManualDraftsRemainAvailable() {
        val admin = fixtureToken(jdbc, jwt, "suggestion-disabled-admin", RoleCode.ADMIN)
        val page = call(port, "GET", SUGGESTIONS, admin).success()
        assertTrue(page.suggestionIds().isEmpty())
        assertTrue(page.path("datasetRevision").isNull || page.path("datasetRevision").isMissingNode)
        assertFalse(page["hasMore"].asBoolean())
        call(port, "POST", ADMIN_ITEMS, admin, reviewedDraft("while-disabled-selected", BOTTLE, SNAPSHOT).toString())
            .expectError(409, "product_library_suggestion_stale")
        val manual = call(port, "POST", ADMIN_ITEMS, admin, """
            {"name":"Fixture manual draft","idempotencyKey":"while-disabled-manual"}
        """.trimIndent()).success()
        assertEquals("Fixture manual draft", manual["name"].asText())
        assertEquals("DRAFT", manual["status"].asText())
    }
}

private fun reviewedDraft(key: String, id: String, revision: String): ObjectNode =
    json.createObjectNode().put("name", "Staff-reviewed draft title").put("idempotencyKey", key).apply {
        putObject("suggestion").put("id", id).put("datasetRevision", revision)
    }

private fun fixtureToken(jdbc: JdbcTemplate, jwt: JwtService, id: String, role: RoleCode): String {
    jdbc.ensureActiveFixtureActor(id, role)
    return jwt.generateAccessToken(UserSession(id, null, AuthProvider.EMAIL, setOf(role), emptySet()))
}

private fun call(port: Int, method: String, path: String, token: String? = null, body: String? = null): HttpResponse<String> {
    val request = HttpRequest.newBuilder(URI("http://localhost:$port$path"))
    token?.let { request.header("Authorization", "Bearer $it") }
    if (body != null) request.header("Content-Type", "application/json")
    request.method(method, body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody())
    return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
}

private fun HttpResponse<String>.success(): JsonNode {
    assertEquals(200, statusCode(), body())
    return json.readTree(body())
}

private fun HttpResponse<String>.expectError(status: Int, code: String) {
    assertEquals(status, statusCode(), body())
    assertEquals(code, json.readTree(body())["code"].asText())
}

private fun JsonNode.suggestionIds() = get("items").map { it["suggestion"]["id"].asText() }
