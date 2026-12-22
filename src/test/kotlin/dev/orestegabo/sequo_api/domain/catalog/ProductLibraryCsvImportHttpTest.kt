package dev.orestegabo.sequo_api.domain.catalog

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.auth.AuthProvider
import dev.orestegabo.sequo_api.domain.auth.JwtService
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.UserSession
import dev.orestegabo.sequo_api.domain.commerce.CommerceMerchantRepository
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import dev.orestegabo.sequo_api.support.ensureActiveFixtureActor
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.JdbcTemplate
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "spring.datasource.url=jdbc:h2:mem:product_library_csv_import_http;DB_CLOSE_DELAY=-1",
])
class ProductLibraryCsvImportHttpTest @Autowired constructor(
    private val jdbc: JdbcTemplate,
    private val jwt: JwtService,
    private val merchants: CommerceMerchantRepository,
) {
    @LocalServerPort private var port = 0
    private val http = HttpClient.newHttpClient()
    private val json = ObjectMapper()
    private val imports = "/api/admin/web/catalog/packaged-item-imports"
    private val adminItems = "/api/admin/web/catalog/packaged-items"
    private val publicItems = "/api/catalog/packaged-items"
    private val catalogOffers = "/api/merchant/catalog/products"

    @Test
    fun spreadsheetPreviewExplainsIssuesAndImportsOnlySelectedDrafts() {
        val fixture = fixture("csv-spreadsheet")
        val existing = createPack(fixture, "single", 500, "012345678905")
        createPack(fixture, "barcode-owner", 750, "036000291452")
        val published = publishPack(fixture, createPack(fixture, "published", 330))
        val publishedBefore = get("$publicItems/${published.id}").okJson()
        val merchantId = merchants.saveAndFlush(MerchantRecord("csv-fixture-shop", name = "CSV fixture shop")).id
        val seller = token("csv-fixture-owner", RoleCode.MERCHANT_OWNER, merchantId)
        val savedOffer = post(catalogOffers, seller, mapOf("merchantId" to merchantId, "name" to "Offer on a published pack",
            "productLibraryItemId" to published.id, "status" to "ACTIVE", "basePriceCfa" to 910)).okJson()
        val offerBefore = get("$catalogOffers?merchantId=$merchantId", seller).okJson().single { it.id == savedOffer.id }
        val before = libraryCounts()
        val description = "Eau, plate; lot « Démo » et mention \"emballage\"."
        val csv = spreadsheet(listOf(
            fixture.row("Eau Émeraude, format individuel", "0,5", "L", barcode = "012345678905", description = description),
            fixture.row("Eau Émeraude, caisse", "500", count = 12),
            fixture.row("Eau Émeraude, non sélectionnée", "1500"),
            fixture.row("Mauvaise catégorie", "1000") + ("category" to "unknown-category"),
            fixture.row("Marque inconnue", "2000") + ("brand" to "Marque sans fiche"),
            fixture.row("Code lu sur un autre emballage", "700", barcode = "036000291452"),
            fixture.row("Remplacer la fiche publiée", "330"),
        ), separator = ';', includeBom = true)

        assertEquals(403, get("$imports/template", fixture.customer).statusCode())
        assertEquals(403, preview(csv, fixture.customer).statusCode())
        val template = get("$imports/template", fixture.admin)
        assertEquals(200, template.statusCode(), template.body())
        assertTrue(template.headers().firstValue("Content-Type").orElse("").contains("text/csv"))
        val templateHeader = template.body().removePrefix("\uFEFF").lineSequence().first().lowercase()
        assertTrue("barcode" in templateHeader)
        assertFalse(listOf("status", "price", "photo", "image").any { it in templateHeader })
        val unexpectedPriceColumn = csv.toString(Charsets.UTF_8).replaceFirst("barcode;", "barcode;price_cfa;")
        preview(unexpectedPriceColumn.toByteArray(Charsets.UTF_8), fixture.reviewer)
            .assertError(400, "product_library_csv_header")

        val readOnlyPreview = preview(csv, fixture.admin).okJson()
        post("$imports/${readOnlyPreview.path("importId").asText()}/apply", fixture.admin,
            applyBody(2 to "UPDATE_DRAFT")).assertStatus(403)
        val staged = preview(csv, fixture.reviewer).okJson()
        val importId = staged.path("importId").asText()
        assertTrue(importId.isNotBlank())
        assertTrue(Instant.parse(staged.path("expiresAt").asText()).isAfter(Instant.now()))
        assertEquals(3, staged.path("acceptedCount").asInt())
        assertEquals(4, staged.path("skippedCount").asInt())
        val single = staged.row(2, "UPDATE_DRAFT")
        assertEquals(existing.id, single.path("existing").id)
        assertEquals("012345678905", single.path("pack").path("barcode").asText())
        assertEquals(description, single.path("pack").path("description").asText())
        val case = staged.row(3, "CREATE_DRAFT")
        assertEquals(12, case.path("pack").path("packCount").asInt())
        staged.row(4, "CREATE_DRAFT")
        assertIssue(staged.row(5, "REVIEW"), "UNKNOWN_CATEGORY", "category")
        assertIssue(staged.row(6, "REVIEW"), "UNKNOWN_BRAND", "brand")
        assertIssue(staged.row(7, "REVIEW"), "BARCODE_IDENTITY_CONFLICT", "barcode")
        val protected = staged.row(8, "SKIP")
        assertIssue(protected, "PUBLISHED_IMMUTABLE")
        assertEquals(published.id, protected.path("existing").id)

        val selections = applyBody(2 to "UPDATE_DRAFT", 3 to "CREATE_DRAFT")
        val applyPath = "$imports/$importId/apply"
        assertEquals(403, post(applyPath, fixture.customer, selections).statusCode())
        post(applyPath, fixture.otherReviewer, selections).assertError(404, "product_library_not_found")
        post(applyPath, fixture.reviewer, applyBody(8 to "UPDATE_DRAFT")).assertStatus(400)
        assertEquals(before, libraryCounts())
        assertEquals(existing, get("$adminItems/${existing.id}", fixture.admin).okJson())
        assertEquals(publishedBefore, get("$publicItems/${published.id}").okJson())

        val applied = post(applyPath, fixture.reviewer, selections).okJson()
        assertEquals(2, applied.path("acceptedCount").asInt())
        assertEquals(5, applied.path("skippedCount").asInt())
        assertEquals(0, applied.path("failedCount").asInt())
        assertEquals(existing.id, applied.row(2, "UPDATED").path("itemId").asText())
        val caseId = applied.row(3, "CREATED").path("itemId").asText()
        val singleAfter = assertDraft(fixture, existing.id)
        assertEquals("012345678905", singleAfter.path("barcode").asText())
        assertEquals("Eau Émeraude, format individuel", singleAfter.path("name").asText())
        assertEquals(description, singleAfter.path("description").asText())
        assertEquals("12 × 500 mL", assertDraft(fixture, caseId).path("packSummary").asText())
        (4..8).forEach { applied.row(it, "SKIPPED") }
        assertEquals(before + LibraryCounts(items = 1, audits = 2), libraryCounts())
        assertEquals(publishedBefore, get("$publicItems/${published.id}").okJson())
        assertEquals(offerBefore, get("$catalogOffers?merchantId=$merchantId", seller).okJson().single { it.id == savedOffer.id })
        post(applyPath, fixture.reviewer, applyBody(4 to "CREATE_DRAFT")).assertError(409, "product_library_csv_selection_locked")
    }

    @Test
    fun staleDraftFailsLocallyWhileOtherRowsApplyAndReplayWithoutDuplicates() {
        val fixture = fixture("csv-stale")
        val transitioning = createPack(fixture, "soon-published", 600)
        val existing = createPack(fixture, "draft", 800)
        val newTitle = "Nouvelle bouteille de 1,5 L"
        val publishedRow = fixture.row("Changement qui ne doit pas atteindre la fiche publiée", "600")
        val original = fixture.row("Nouveau texte de la fiche existante", "800") + ("description" to "Texte importé.")
        val csv = spreadsheet(listOf(publishedRow, original, fixture.row(newTitle, "1.5", "L")))
        val staged = preview(csv, fixture.reviewer).okJson()
        staged.row(2, "UPDATE_DRAFT")
        staged.row(3, "UPDATE_DRAFT")
        staged.row(4, "CREATE_DRAFT")
        val newlyPublished = publishPack(fixture, transitioning)
        val protectedPublic = get("$publicItems/${newlyPublished.id}").okJson()
        val changed = call("PATCH", "$adminItems/${existing.id}", fixture.admin,
            packWrite(fixture, "manual-change", 800) + mapOf(
                "expectedRevision" to existing.revision, "description" to "Edited after preview",
            )).okJson()
        assertTrue(changed.revision > existing.revision)
        val before = libraryCounts()
        val path = "$imports/${staged.path("importId").asText()}/apply"
        val selection = applyBody(2 to "UPDATE_DRAFT", 3 to "UPDATE_DRAFT", 4 to "CREATE_DRAFT")

        val result = post(path, fixture.reviewer, selection).okJson()
        assertEquals(1, result.path("acceptedCount").asInt())
        assertEquals(2, result.path("failedCount").asInt())
        assertEquals(0, result.path("skippedCount").asInt())
        assertIssue(result.row(2, "FAILED"), "product_library_csv_draft_only")
        assertIssue(result.row(3, "FAILED"), "product_library_stale")
        val created = result.row(4, "CREATED")
        val createdId = created.path("itemId").asText()
        assertEquals(newTitle, assertDraft(fixture, createdId).path("name").asText())
        assertEquals(changed, get("$adminItems/${existing.id}", fixture.admin).okJson())
        assertEquals(protectedPublic, get("$publicItems/${newlyPublished.id}").okJson())
        assertEquals(before + LibraryCounts(items = 1, audits = 1), libraryCounts())
        val replay = post(path, fixture.reviewer, selection).okJson()
        replay.row(2, "FAILED")
        replay.row(3, "FAILED")
        assertEquals(created, replay.row(4, "CREATED"))
        assertEquals(before + LibraryCounts(items = 1, audits = 1), libraryCounts())

        val corrected = preview(spreadsheet(listOf(publishedRow, original)), fixture.reviewer).okJson()
        assertIssue(corrected.row(2, "SKIP"), "PUBLISHED_IMMUTABLE")
        corrected.row(3, "UPDATE_DRAFT")
        val recovered = post("$imports/${corrected.path("importId").asText()}/apply", fixture.reviewer,
            applyBody(3 to "UPDATE_DRAFT")).okJson()
        assertEquals(existing.id, recovered.row(3, "UPDATED").path("itemId").asText())
        assertEquals("Texte importé.", assertDraft(fixture, existing.id).path("description").asText())
        assertEquals(protectedPublic, get("$publicItems/${newlyPublished.id}").okJson())
        assertEquals(before + LibraryCounts(items = 1, audits = 2), libraryCounts())
    }

    @Test
    fun equivalentFileRowsAndBarcodesRequireReviewWhileADistinctMultipackCanBeDrafted() {
        val fixture = fixture("csv-duplicate-file")
        val before = libraryCounts()
        val csv = spreadsheet(listOf(
            fixture.row("Single 500 mL", "500", barcode = "012345678905"),
            fixture.row("Equivalent single 0.5 L", "0.5", "L", barcode = "00012345678905"),
            fixture.row("Case with the single code", "500", count = 12, barcode = "012345678905"),
            fixture.row("Distinct case without a barcode", "500", count = 24),
        ))
        val staged = preview(csv, fixture.reviewer).okJson()
        assertEquals(1, staged.path("acceptedCount").asInt())
        assertEquals(3, staged.path("skippedCount").asInt())
        for (line in 2..3) {
            val duplicate = staged.row(line, "REVIEW")
            assertIssue(duplicate, "DUPLICATE_IDENTITY")
            assertIssue(duplicate, "DUPLICATE_BARCODE", "barcode")
            assertIssue(duplicate, "BARCODE_IDENTITY_CONFLICT", "barcode")
        }
        val mislabelledCase = staged.row(4, "REVIEW")
        assertIssue(mislabelledCase, "DUPLICATE_BARCODE", "barcode")
        assertIssue(mislabelledCase, "BARCODE_IDENTITY_CONFLICT", "barcode")
        assertFalse(mislabelledCase.path("issues").any { it.path("code").asText() == "DUPLICATE_IDENTITY" })
        assertEquals("012345678905", staged.row(2, "REVIEW").path("pack").path("barcode").asText())
        assertEquals("00012345678905", staged.row(3, "REVIEW").path("pack").path("barcode").asText())
        assertEquals("24 × 500 mL", staged.row(5, "CREATE_DRAFT").path("pack").path("packSummary").asText())
        assertEquals(before, libraryCounts())

        val path = "$imports/${staged.path("importId").asText()}/apply"
        post(path, fixture.reviewer, applyBody(2 to "CREATE_DRAFT")).assertStatus(400)
        val applied = post(path, fixture.reviewer, applyBody(5 to "CREATE_DRAFT")).okJson()
        val draft = assertDraft(fixture, applied.row(5, "CREATED").path("itemId").asText())
        assertEquals(24, draft.path("packCount").asInt())
        assertEquals(before + LibraryCounts(items = 1, audits = 1), libraryCounts())
    }

    private fun assertIssue(row: JsonNode, code: String, column: String? = null) {
        assertTrue(row.path("issues").any { issue ->
            (column == null || issue.path("column").asText() == column) &&
                issue.path("code").asText() == code && issue.path("message").asText().isNotBlank() &&
                issue.path("fix").asText().isNotBlank()
        }, row.toString())
    }

    private fun assertDraft(fixture: Fixture, id: String): JsonNode {
        assertTrue(id.isNotBlank())
        val pack = get("$adminItems/$id", fixture.admin).okJson()
        assertEquals("DRAFT", pack.path("status").asText())
        assertTrue(pack.path("images").isArray && pack.path("images").isEmpty)
        assertTrue(pack.path("requirements").any { it.asText() == "APPROVED_COVER" })
        assertEquals(404, get("$publicItems/$id").statusCode())
        return pack
    }

    private data class Fixture(
        val key: String, val familyId: String, val brandName: String, val brandId: String,
        val admin: String, val otherReviewer: String, val reviewer: String, val customer: String,
    ) {
        fun row(name: String, quantity: String, unit: String = "ML", count: Int = 1, barcode: String = "",
            description: String = "",
        ): Map<String, String> = mapOf(
            "name" to name, "name_fr" to name, "family_id" to familyId, "category" to "grocery",
            "subcategory" to "beverages", "brand" to brandName, "pack_type" to "BOTTLE",
            "net_quantity" to quantity, "net_unit" to unit, "pack_count" to count.toString(),
            "barcode" to barcode, "description" to description,
        )
    }

    private fun fixture(key: String): Fixture {
        jdbc.update("""
            merge into catalog_categories (category_key, title, support_label, accent_hex, sort_order, active, created_at)
            key (category_key) values ('grocery', 'Grocery', 'Pantry', '#1B8A5A', 20, true, current_timestamp)
        """.trimIndent())
        val familyId = "$key-water"
        jdbc.update("insert into catalog_product_references (id, name, category, aliases, essential) values (?, ?, 'grocery', 'water|eau', true)",
            familyId, "Eau de source $key")
        val admin = token("$key-admin", RoleCode.ADMIN)
        val brand = "Source Émeraude $key"
        val brandId = post("/api/admin/web/catalog/packaged-brands", admin, mapOf(
            "name" to brand, "idempotencyKey" to "$key-brand", "reason" to "Synthetic packaged water CSV fixture",
        )).okJson().id
        return Fixture(key, familyId, brand, brandId, admin, token("$key-other-reviewer", RoleCode.STAFF_MANAGER),
            token("$key-reviewer", RoleCode.STAFF_MANAGER), token("$key-customer", RoleCode.CUSTOMER))
    }

    private fun packWrite(fixture: Fixture, key: String, quantity: Int, barcode: String? = null) = mapOf(
        "familyId" to fixture.familyId, "category" to "grocery", "subcategory" to "beverages",
        "name" to "Fixture $key $quantity mL", "brandId" to fixture.brandId, "packType" to "BOTTLE",
        "netQuantity" to quantity, "netUnit" to "ML", "packCount" to 1, "barcode" to barcode,
        "description" to "Existing description", "idempotencyKey" to "${fixture.key}-$key",
        "reason" to "Synthetic CSV source verified against the package",
    )

    private fun createPack(fixture: Fixture, key: String, quantity: Int, barcode: String? = null): JsonNode =
        post(adminItems, fixture.admin, packWrite(fixture, key, quantity, barcode)).okJson()

    private fun publishPack(fixture: Fixture, item: JsonNode): JsonNode {
        val path = "$adminItems/${item.id}"
        val jpeg = ByteArrayOutputStream().also {
            ImageIO.write(BufferedImage(36, 24, BufferedImage.TYPE_INT_RGB), "jpeg", it)
        }.toByteArray()
        val uploaded = multipart("$path/images?expectedRevision=${item.revision}&idempotencyKey=csv-fixture-image&reason=Verified",
            fixture.admin, "pack.jpg", "image/jpeg", jpeg).okJson()
        val imageId = uploaded.path("images").single().id
        val approved = post("$path/images/$imageId/approve", fixture.reviewer, mapOf("expectedRevision" to uploaded.revision,
            "idempotencyKey" to "csv-fixture-approve", "reason" to "Verified fixture cover")).okJson()
        return post("$path/publish", fixture.reviewer, mapOf("expectedRevision" to approved.revision,
            "idempotencyKey" to "csv-fixture-publish", "reason" to "Approved comparison fixture")).okJson()
    }

    private fun spreadsheet(rows: List<Map<String, String>>, separator: Char = ',', includeBom: Boolean = false): ByteArray {
        val columns = listOf("name", "name_fr", "category", "subcategory", "family_id", "brand", "unbranded", "variant",
            "pack_type", "net_quantity", "net_unit", "pack_count", "barcode", "description", "description_fr", "gross_weight_grams")
        fun escape(text: String): String =
            if (separator in text || '"' in text || '\n' in text) "\"${text.replace("\"", "\"\"")}\"" else text
        return buildString {
            if (includeBom) append('\uFEFF')
            append(columns.joinToString(separator.toString()))
            rows.forEach { row ->
                append("\r\n")
                append(columns.joinToString(separator.toString()) { escape(row[it].orEmpty()) })
            }
        }.toByteArray(Charsets.UTF_8)
    }

    private fun applyBody(vararg choices: Pair<Int, String>) = mapOf(
        "reason" to "Reviewed the exact packaged products in the fixture",
        "selections" to choices.map { (line, action) -> mapOf("line" to line, "action" to action) },
    )

    private data class LibraryCounts(val items: Int, val audits: Int, val brands: Int = 0, val images: Int = 0, val offers: Int = 0) {
        operator fun plus(delta: LibraryCounts) =
            LibraryCounts(items + delta.items, audits + delta.audits, brands + delta.brands, images + delta.images, offers + delta.offers)
    }

    private fun libraryCounts(): LibraryCounts {
        fun count(table: String): Int = requireNotNull(jdbc.queryForObject("select count(*) from $table", Int::class.java))
        return LibraryCounts(count("product_library_items"), count("product_library_changes"), count("product_library_brands"),
            count("product_library_images"), count("products"))
    }

    private fun token(id: String, role: RoleCode, merchantId: String? = null): String {
        jdbc.ensureActiveFixtureActor(id, role)
        return jwt.generateAccessToken(UserSession(id, null, AuthProvider.EMAIL, setOf(role), setOfNotNull(merchantId)))
    }

    private fun preview(csv: ByteArray, actor: String) =
        multipart("$imports/preview", actor, "library-fixture.csv", "text/csv", csv)

    private fun multipart(path: String, actor: String, filename: String, type: String, contents: ByteArray): HttpResponse<String> {
        val boundary = "sequo-library-csv-import-fixture"
        val start = "--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$filename\"\r\nContent-Type: $type\r\n\r\n"
        val body = start.toByteArray() + contents + "\r\n--$boundary--\r\n".toByteArray()
        return send(request(path, actor).header("Content-Type", "multipart/form-data; boundary=$boundary")
            .POST(HttpRequest.BodyPublishers.ofByteArray(body)))
    }

    private fun get(path: String, actor: String? = null) = call("GET", path, actor)
    private fun post(path: String, actor: String, data: Map<String, Any?>) = call("POST", path, actor, data)
    private fun call(method: String, path: String, actor: String?, data: Map<String, Any?>? = null): HttpResponse<String> {
        val req = request(path, actor)
        if (data != null) req.header("Content-Type", "application/json")
        return send(req.method(method, data?.let { HttpRequest.BodyPublishers.ofString(json.writeValueAsString(it)) }
            ?: HttpRequest.BodyPublishers.noBody()))
    }

    private fun request(path: String, actor: String?): HttpRequest.Builder =
        HttpRequest.newBuilder(URI.create("http://localhost:$port$path")).apply {
            actor?.let { header("Authorization", "Bearer $it") }
        }

    private fun send(request: HttpRequest.Builder): HttpResponse<String> =
        http.send(request.build(), HttpResponse.BodyHandlers.ofString())

    private fun JsonNode.row(line: Int, status: String): JsonNode {
        val result = assertNotNull(path("rows").singleOrNull { it.path("line").asInt() == line }, toString())
        assertEquals(status, result.path("status").asText(), result.toString())
        return result
    }

    private val JsonNode.id get() = path("id").asText()
    private val JsonNode.revision get() = path("revision").asLong()

    private fun HttpResponse<String>.okJson(): JsonNode {
        assertEquals(200, statusCode(), body())
        return json.readTree(body())
    }

    private fun HttpResponse<String>.assertError(status: Int, code: String) {
        assertStatus(status)
        assertEquals(code, json.readTree(body()).path("code").asText(), body())
    }

    private fun HttpResponse<String>.assertStatus(status: Int) = assertEquals(status, statusCode(), body())
}
