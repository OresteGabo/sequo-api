package dev.orestegabo.sequo_api.domain.catalog

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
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
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "spring.datasource.url=jdbc:h2:mem:product_library_http;DB_CLOSE_DELAY=-1",
])
class ProductLibraryHttpTest @Autowired constructor(
    private val jdbc: JdbcTemplate,
    private val jwt: JwtService,
    private val merchants: CommerceMerchantRepository,
) {
    @LocalServerPort private var port = 0
    private val client = HttpClient.newHttpClient()
    private val json = ObjectMapper()
    private val adminItems = "/api/admin/web/catalog/packaged-items"
    private val publicItems = "/api/catalog/packaged-items"
    private val merchantRequests = "/api/merchant/catalog/packaged-item-requests"
    private val adminRequests = "/api/admin/web/catalog/packaged-item-requests"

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
    fun retiredCsvImportRoutesCannotWriteEvenForASuperAdmin() {
        val owner = token("library-manual-entry-owner", RoleCode.SUPER_ADMIN)
        val imports = "/api/admin/web/catalog/packaged-item-imports"
        val tables = listOf("product_library_items", "product_library_brands", "product_library_changes")
        val countsBefore = tables.map { table -> jdbc.queryForObject("select count(*) from $table", Long::class.java) }

        assertEquals(200, call("GET", adminItems, owner).statusCode())
        val template = call("GET", "$imports/template", owner)
        assertEquals(404, template.statusCode(), template.body())

        val boundary = "sequo-library-removed-import"
        val multipart = "--$boundary\r\n" +
            "Content-Disposition: form-data; name=\"file\"; filename=\"packs.csv\"\r\n" +
            "Content-Type: text/csv\r\n\r\nname\r\nSynthetic water\r\n--$boundary--\r\n"
        val upload = request("$imports/preview", owner)
            .header("Content-Type", "multipart/form-data; boundary=$boundary")
            .POST(HttpRequest.BodyPublishers.ofString(multipart)).build()
        val preview = client.send(upload, HttpResponse.BodyHandlers.ofString())
        assertEquals(415, preview.statusCode(), preview.body())
        val previewJson = call("POST", "$imports/preview", owner, "{}")
        assertEquals(404, previewJson.statusCode(), previewJson.body())

        val apply = call(
            "POST", "$imports/retired-preview-fixture/apply", owner,
            """{"reason":"Manual entry fixture","selections":[{"line":2,"action":"CREATE_DRAFT"}]}""",
        )
        assertEquals(404, apply.statusCode(), apply.body())
        assertEquals(countsBefore, tables.map { table -> jdbc.queryForObject("select count(*) from $table", Long::class.java) })
    }

    @Test
    fun brandCreationUsesAutomaticAuditReasonWithoutRelaxingEditAudit() {
        val actorId = "library-brand-manual-entry-admin"
        val admin = token(actorId, RoleCode.ADMIN)
        val brands = "/api/admin/web/catalog/packaged-brands"
        val create = """{"name":"Manual Source","idempotencyKey":"manual-brand-create"}"""
        val brand = call("POST", brands, admin, create).confirmedJson()
        val brandId = brand["id"].asText()
        val brandPath = "$brands/$brandId"

        assertEquals(brand, call("POST", brands, admin, create).confirmedJson())
        val blankReason = create.dropLast(1) + ",\"reason\":\"   \"}"
        assertEquals(brand, call("POST", brands, admin, blankReason).confirmedJson())
        call("POST", brands, admin, create.replace("Manual Source", "Another Source"))
            .assertError(409, "product_library_idempotency_conflict")

        val created = jdbc.queryForMap(
            "select actor_id, reason, created_at from product_library_changes where target_id = ? and action = ?",
            brandId, "CREATE_BRAND",
        )
        assertEquals(actorId, created["actor_id"])
        assertEquals("Created a Product Library brand.", created["reason"])
        assertNotNull(created["created_at"])

        val edit = """{"name":"Manual Source Corrected","expectedRevision":${brand["revision"].asLong()},"idempotencyKey":"manual-brand-edit"}"""
        call("PATCH", brandPath, admin, edit).assertError(400, "invalid_request")
        val edited = call("PATCH", brandPath, admin, edit.dropLast(1) + ",\"reason\":\"Corrected the printed name\"}")
            .confirmedJson()
        assertEquals("Manual Source Corrected", edited["name"].asText())
        assertEquals("Corrected the printed name", jdbc.queryForObject(
            "select reason from product_library_changes where target_id = ? and action = ?",
            String::class.java, brandId, "EDIT_BRAND",
        ))

        val legacyCreate = """{"name":"Legacy Manual Source","idempotencyKey":"legacy-brand-create","reason":"Checked the label"}"""
        val legacyBrand = call("POST", brands, admin, legacyCreate).confirmedJson()
        assertEquals(legacyBrand, call("POST", brands, admin, legacyCreate).confirmedJson())
        assertEquals("Checked the label", jdbc.queryForObject(
            "select reason from product_library_changes where target_id = ? and action = ?",
            String::class.java, legacyBrand["id"].asText(), "CREATE_BRAND",
        ))
    }

    @Test
    fun brandMatchingFindsAccentedCanonicalNamesObservedAliasesAndSimilarBrands() {
        val admin = token("library-brand-matches-admin", RoleCode.ADMIN)
        val customer = token("library-brand-matches-customer", RoleCode.CUSTOMER)
        val brands = "/api/admin/web/catalog/packaged-brands"
        val canonical = call("POST", brands, admin,
            """{"name":"Zéphyr d’Ô","aliases":["Grande Source"],"idempotencyKey":"matching-brand-canonical"}""").confirmedJson()
        val alias = call("POST", brands, admin,
            """{"name":"Aube Boréale","aliases":["Nord & Co","Édition, Standard"],"idempotencyKey":"matching-brand-alias"}""").confirmedJson()
        val similar = call("POST", brands, admin,
            """{"name":"Zéphyr d’Ô Réserve","idempotencyKey":"matching-brand-similar"}""").confirmedJson()
        assertTrue(call("GET", "$brands?limit=1", admin).confirmedJson()["items"].none { it["id"] == canonical["id"] })

        val before = jdbc.queryForObject("select count(*) from product_library_changes", Long::class.java)
        val lookup = "$brands/matches?q=${encode("Zephyr d-O")}&alias1=${encode("Aube Boreale")}&alias2=${encode("Nord-Co")}"
        val response = call("GET", lookup, admin)
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElse(null))
        val result = response.confirmedJson()
        assertEquals(listOf(canonical, alias, similar).map { it["id"].asText() }, result["items"].map { it["id"].asText() })
        assertEquals(listOf("CANONICAL", "ALIAS", "SIMILAR"), result["items"].map { it["reason"].asText() })
        assertEquals("Zéphyr d’Ô", result["items"].first()["name"].asText())
        assertFalse(result["hasMore"].asBoolean())
        val limited = call("GET", "$lookup&limit=1", admin).confirmedJson()
        assertEquals(1, limited["items"].size())
        assertTrue(limited["hasMore"].asBoolean())

        val withComma = call("GET", "$brands/matches?q=Unknown&alias1=${encode("Edition, Standard")}", admin).confirmedJson()
        assertEquals(alias["id"], withComma["items"].single()["id"])
        val typedAlias = call("GET", "$brands/matches?q=${encode("Grande Source")}", admin).confirmedJson()
        assertEquals(canonical["id"], typedAlias["items"].single()["id"])
        assertEquals("ALIAS", typedAlias["items"].single()["reason"].asText())
        val omittedPunctuation = call("GET", "$brands/matches?q=Zephyrdo", admin).confirmedJson()
        assertEquals(canonical["id"], omittedPunctuation["items"].single()["id"])
        assertEquals("SIMILAR", omittedPunctuation["items"].single()["reason"].asText())

        assertTrue(call("GET", lookup).statusCode() in setOf(401, 403))
        assertEquals(403, call("GET", lookup, customer).statusCode())
        call("GET", "$lookup&limit=26", admin).assertError(400, "invalid_request")
        val tooManyAliases = (1..16).joinToString("") { "&alias$it=Fixture$it" }
        call("GET", "$brands/matches?q=Zephyr$tooManyAliases", admin).assertError(400, "invalid_request")
        call("GET", "$lookup&alias1=Duplicate", admin).assertError(400, "invalid_request")
        assertEquals(before, jdbc.queryForObject("select count(*) from product_library_changes", Long::class.java))
    }

    @Test
    fun afterTwoStaffRaceToCreateAnAliasTheLiveDirectoryFindsTheWinner() {
        val firstActor = token("library-brand-race-first", RoleCode.ADMIN)
        val secondActor = token("library-brand-race-second", RoleCode.ADMIN)
        val brands = "/api/admin/web/catalog/packaged-brands"
        val lookup = "$brands/matches?q=Unmatched&alias1=${encode("Concurrent d'eau")}"
        assertTrue(call("GET", lookup, firstActor).confirmedJson()["items"].isEmpty)

        val first = """{"name":"Concurrent Source A","aliases":["Concurrent d’Eau"],"idempotencyKey":"concurrent-brand-first"}"""
        val second = """{"name":"Concurrent Source B","aliases":["Concurrent d-Eau"],"idempotencyKey":"concurrent-brand-second"}"""
        val responses = listOf(firstActor to first, secondActor to second).map { (actor, body) ->
            val write = request(brands, actor).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build()
            client.sendAsync(write, HttpResponse.BodyHandlers.ofString())
        }.map { it.get(20, TimeUnit.SECONDS) }
        val winner = responses.single { it.statusCode() == 200 }.confirmedJson()
        val conflict = responses.single { it.statusCode() == 409 }
        assertTrue(json.readTree(conflict.body())["code"].asText() in
            setOf("product_library_brand_duplicate", "product_library_write_conflict"))
        val found = call("GET", lookup, secondActor).confirmedJson()["items"].single()
        assertEquals(winner["id"], found["id"])
        assertEquals("ALIAS", found["reason"].asText())
    }

    @Test
    fun firstDraftUsesAutomaticAuditReasonWithoutRelaxingCorrectionAndLifecycleAudit() {
        val actorId = "library-draft-audit-admin"
        val admin = token(actorId, RoleCode.ADMIN)
        val reviewer = token("library-draft-audit-reviewer", RoleCode.STAFF_MANAGER)
        val brand = call("POST", "/api/admin/web/catalog/packaged-brands", admin,
            """{"name":"Draft Audit Water","idempotencyKey":"draft-audit-brand"}""").confirmedJson()
        val create = json.readValue(pack(brand["id"].asText(), key = "draft-audit-create", barcode = null), ObjectNode::class.java)
        create.remove("reason")
        val item = call("POST", adminItems, admin, create.toString()).confirmedJson()
        val id = item["id"].asText()
        val path = "$adminItems/$id"
        assertEquals("DRAFT", item["status"].asText())

        assertEquals(item, call("POST", adminItems, admin, create.toString()).confirmedJson())
        assertEquals(item, call("POST", adminItems, admin, create.deepCopy().putNull("reason").toString()).confirmedJson())
        assertEquals(item, call("POST", adminItems, admin, create.deepCopy().put("reason", "  ").toString()).confirmedJson())
        call("POST", adminItems, admin, create.deepCopy().put("netQuantity", 750).toString())
            .assertError(409, "product_library_idempotency_conflict")

        // queryForMap expects exactly one record, including after all retries.
        val auditEntry = jdbc.queryForMap(
            "select actor_id, reason, created_at from product_library_changes where target_id = ? and action = ?",
            id, "CREATE_ITEM",
        )
        assertEquals(actorId, auditEntry["actor_id"])
        assertEquals("Created a Product Library draft.", auditEntry["reason"])
        assertNotNull(auditEntry["created_at"])

        val revision = item["revision"].asLong()
        val correction = create.deepCopy().put("netQuantity", 1).put("netUnit", "L")
            .put("expectedRevision", revision).put("idempotencyKey", "draft-audit-correct")
        call("PATCH", path, admin, correction.toString()).assertError(400, "invalid_request")
        for (action in listOf("publish", "retire")) {
            call("POST", "$path/$action", reviewer,
                """{"expectedRevision":$revision,"idempotencyKey":"draft-audit-$action","reason":""}""")
                .assertError(400, "invalid_request")
        }
        assertEquals(item, call("GET", path, admin).confirmedJson())

        val correctionReason = "Corrected the bottle volume from 500 mL to 1 L after checking the label."
        val corrected = call("PATCH", path, admin, correction.put("reason", correctionReason).toString()).confirmedJson()
        assertEquals("L", corrected["netUnit"].asText())
        assertEquals(revision + 1, corrected["revision"].asLong())
        assertEquals(correctionReason, jdbc.queryForObject(
            "select reason from product_library_changes where target_id = ? and action = ?",
            String::class.java, id, "EDIT_ITEM",
        ))

        val explicit = create.deepCopy().put("netQuantity", 250).put("idempotencyKey", "draft-audit-explicit")
            .put("reason", "Verified the smaller pack label").toString()
        val explicitDraft = call("POST", adminItems, admin, explicit).confirmedJson()
        assertEquals(explicitDraft, call("POST", adminItems, admin, explicit).confirmedJson())
        assertEquals("Verified the smaller pack label", jdbc.queryForObject(
            "select reason from product_library_changes where target_id = ? and action = ?",
            String::class.java, explicitDraft["id"].asText(), "CREATE_ITEM",
        ))
    }

    @Test
    fun exactIdentityPublishedSearchAndApprovedMediaStaySeparateFromDrafts() {
        val admin = token("library-admin", RoleCode.ADMIN)
        val reviewer = token("library-reviewer", RoleCode.STAFF_MANAGER)
        val customer = token("library-customer", RoleCode.CUSTOMER)
        val brands = "/api/admin/web/catalog/packaged-brands"
        val brand = call("POST", brands, admin, """{
            "name":"Source Émeraude","aliases":["Verte des collines"],
            "idempotencyKey":"brand-creation-key","reason":"Checked the label"
        }""").confirmedJson()
        val brandId = brand["id"].asText()
        assertTrue(call("GET", "$brands?q=eMeRaUdE", admin).confirmedJson()["items"].any { it["id"].asText() == brandId })
        assertEquals(403, call("GET", brands, customer).statusCode())
        call("POST", brands, admin, """{"name":"Verte des collines","idempotencyKey":"brand-duplicate-key","reason":"Fixture"}""")
            .assertError(409, "product_library_brand_duplicate")

        val packBody = pack(brandId, key = "water-creation")
        val item = call("POST", adminItems, admin, packBody).confirmedJson()
        val id = item["id"].asText()
        val path = "$adminItems/$id"
        assertEquals("grocery", item["category"].asText())
        assertEquals("DRAFT", item["status"].asText())
        assertEquals(listOf("APPROVED_COVER"), item["requirements"].map { it.asText() })
        assertEquals(item, call("POST", adminItems, admin, packBody).confirmedJson())
        assertEquals(404, call("GET", "$publicItems/$id").statusCode())
        assertEquals(0, call("GET", "$publicItems?q=Emeraude").confirmedJson()["items"].size())
        call("POST", "$path/publish", admin, change(item, "forbidden-publish")).assertError(403, "product_library_forbidden")
        call("POST", "$path/publish", reviewer, change(item, "unready-publish")).assertError(409, "product_library_incomplete")

        call("POST", adminItems, admin, pack(brandId, "0.5", "L", key = "water-unit-conflict", barcode = null))
            .assertError(409, "product_library_identity_duplicate")
        val case = call("POST", adminItems, admin, pack(brandId, count = 12, key = "water-case-created", barcode = null))
            .confirmedJson()
        assertEquals("12 × 500 mL", case["packSummary"].asText())
        assertEquals(400, call("POST", adminItems, admin, pack(brandId, count = 2, key = "bad-gtin", barcode = "036000291453")).statusCode())
        call("POST", adminItems, admin, pack(brandId, count = 2, key = "water-barcode-conflict"))
            .assertError(409, "product_library_barcode_duplicate")

        assertEquals(400, upload(path, admin, item, "bad-library-upload", "bad".toByteArray()).statusCode())
        val jpeg = ByteArrayOutputStream().also {
            ImageIO.write(BufferedImage(36, 20, BufferedImage.TYPE_INT_RGB), "jpeg", it)
        }.toByteArray()
        val pending = upload(path, admin, item, "water-cover-upload", jpeg).confirmedJson()
        val image = pending["images"].single()
        val mediaId = image["id"].asText()
        val privateImage = image["imageUrl"].asText()
        val publicImage = "$publicItems/$id/images/$mediaId"
        assertEquals("PENDING", image["status"].asText())
        assertEquals(36, ImageIO.read(bytes(privateImage, admin).body().inputStream()).width)
        assertEquals(403, bytes(privateImage, customer).statusCode())
        assertEquals(404, bytes(publicImage).statusCode())
        val secondPending = upload(path, admin, pending, "water-alt-upload", jpeg).confirmedJson()
        val secondId = secondPending["images"].last()["id"].asText()
        val firstApproved = call("POST", "$path/images/$mediaId/approve", reviewer, change(secondPending, "cover-approved")).confirmedJson()
        val alternateApproval = change(firstApproved, "alt-approved").dropLast(1) + ",\"makeCover\":false}"
        val bothApproved = call("POST", "$path/images/$secondId/approve", reviewer, alternateApproval).confirmedJson()
        val changedDraftFields = pack(brandId, quantity = "600", key = "correct-draft-amount").dropLast(1) +
            ",\"expectedRevision\":${bothApproved["revision"].asLong()}}"
        val changedDraft = call("PATCH", path, admin, changedDraftFields).confirmedJson()
        assertEquals(listOf("PENDING", "PENDING"), changedDraft["images"].map { it["status"].asText() })
        assertTrue(changedDraft["requirements"].any { it.asText() == "APPROVED_COVER" })
        val restoredIdentity = pack(brandId, key = "restore-draft-amount").dropLast(1) +
            ",\"expectedRevision\":${changedDraft["revision"].asLong()}}"
        val restoredDraft = call("PATCH", path, admin, restoredIdentity).confirmedJson()
        val approved = call("POST", "$path/images/$mediaId/approve", reviewer, change(restoredDraft, "cover-reviewed-again")).confirmedJson()
        assertEquals(404, bytes(publicImage).statusCode())
        val publishBody = change(approved, "water-published")
        val published = call("POST", "$path/publish", reviewer, publishBody).confirmedJson()
        assertEquals(published, call("POST", "$path/publish", reviewer, publishBody).confirmedJson())
        assertEquals(36, ImageIO.read(bytes(publicImage).body().inputStream()).width)
        val public = call("GET", "$publicItems/$id").confirmedJson()
        assertEquals(publicImage, public["imageUrl"].asText())
        assertEquals(listOf(publicImage), public["imageUrls"].map { it.asText() })
        assertEquals("036000291452", public["barcode"].asText())
        assertFalse(public.has("images"))
        assertFalse(public.has("linkedOfferCount"))
        assertFalse(public.has("cameraVerified"))
        for (query in listOf("Verte des collines 0,5 L", "EAU émeraude 500 mL", "036000291452")) {
            val result = call("GET", "$publicItems?q=${encode(query)}&page=0&limit=1").confirmedJson()
            assertEquals(id, result["items"].single()["id"].asText())
            assertFalse(result["hasMore"].asBoolean())
        }
        assertEquals(0, call("GET", "$publicItems?q=${encode("eau 1.5 L")}").confirmedJson()["items"].size())
        assertEquals(0, call("GET", "$publicItems?q=eau&page=1&limit=1").confirmedJson()["items"].size())
        assertEquals(400, call("GET", "$publicItems?limit=101").statusCode())

        val caseId = case["id"].asText()
        val casePath = "$adminItems/$caseId"
        val casePending = upload(casePath, admin, case, "water-case-upload", jpeg).confirmedJson()
        val caseImageId = casePending["images"].single()["id"].asText()
        val caseApproved = call("POST", "$casePath/images/$caseImageId/approve", reviewer, change(casePending, "case-approved")).confirmedJson()
        call("POST", "$casePath/publish", reviewer, change(caseApproved, "case-published")).confirmedJson()
        val caseLookup = call("GET", "$publicItems?q=${encode("eau bouteilles lot de 12 500mL")}").confirmedJson()
        assertEquals(caseId, caseLookup["items"].single()["id"].asText())
        val bottleLookup = call("GET", "$publicItems?q=${encode("eau x1 500mL")}").confirmedJson()
        assertEquals(id, bottleLookup["items"].single()["id"].asText())
        val firstPage = call("GET", "$publicItems?q=eau&page=0&limit=1").confirmedJson()
        val secondPage = call("GET", "$publicItems?q=eau&page=1&limit=1").confirmedJson()
        assertTrue(firstPage["hasMore"].asBoolean())
        assertFalse(secondPage["hasMore"].asBoolean())
        assertEquals(setOf(id, caseId), listOf(firstPage, secondPage).map { it["items"].single()["id"].asText() }.toSet())

        val addedFields = change(published, "approve-live-alternate").dropLast(1) + ",\"makeCover\":false}"
        val withAlternate = call("POST", "$path/images/$secondId/approve", reviewer, addedFields).confirmedJson()
        val alternateImage = "$publicItems/$id/images/$secondId"
        assertEquals(listOf(publicImage, alternateImage), withAlternate["imageUrls"].map { it.asText() })
        val orderFields = change(withAlternate, "change-gallery-order").dropLast(1) +
            ",\"imageIds\":[\"$secondId\",\"$mediaId\"]}"
        val reordered = call("POST", "$path/images/reorder", reviewer, orderFields).confirmedJson()
        assertEquals(listOf(secondId, mediaId), reordered["images"].map { it["id"].asText() })
        assertEquals(publicImage, reordered["imageUrl"].asText())
        val removed = call("POST", "$path/images/$secondId/remove", reviewer, change(reordered, "remove-alternate")).confirmedJson()
        assertEquals(404, bytes(alternateImage).statusCode())

        val editBody = pack(brandId, quantity = "1500", key = "try-changing-identity")
            .dropLast(1) + ",\"expectedRevision\":${removed["revision"].asLong()}}"
        call("PATCH", path, admin, editBody).assertError(409, "product_library_identity_locked")
        val retired = call("POST", "$path/retire", reviewer, change(removed, "water-retired")).confirmedJson()
        assertEquals("RETIRED", retired["status"].asText())
        assertEquals(404, call("GET", "$publicItems/$id").statusCode())
        assertEquals(404, bytes(publicImage).statusCode())
        assertEquals(200, bytes(privateImage, admin).statusCode())
    }

    @Test
    fun packRequestsArePrivateScopedAndRetrySafeThroughOperatorReview() {
        val merchant = merchants.saveAndFlush(MerchantRecord("library-request-shop-a", name = "Fixture shop A")).id
        val other = merchants.saveAndFlush(MerchantRecord("library-request-shop-b", name = "Fixture shop B")).id
        val owner = token("library-request-owner-a", RoleCode.MERCHANT_OWNER, merchant)
        val otherOwner = token("library-request-owner-b", RoleCode.MERCHANT_OWNER, other)
        val admin = token("library-requests-admin", RoleCode.ADMIN)
        val path = "$merchantRequests?merchantId=$merchant"
        val payload = """{
            "name":"Sealed water", "category":"grocery", "brand":"Fixture brand", "packType":"BOTTLE",
            "netQuantity":1.5, "netUnit":"L", "packCount":6, "idempotencyKey":"requested-a-pack"
        }"""
        assertEquals(401, call("GET", path).statusCode())
        assertEquals(403, call("POST", path, otherOwner, payload).statusCode())
        assertEquals(403, call("GET", path, otherOwner).statusCode())
        val pending = call("POST", path, owner, payload).confirmedJson()
        assertEquals(pending, call("POST", path, owner, payload).confirmedJson())
        call("POST", path, owner, payload.replace("Fixture brand", "Different brand"))
            .assertError(409, "product_library_idempotency_conflict")
        val id = pending["id"].asText()
        assertEquals("PENDING", pending["status"].asText())
        assertEquals(id, call("GET", path, owner).confirmedJson().single()["id"].asText())
        assertEquals(0, call("GET", merchantRequests, otherOwner).confirmedJson().size())
        assertEquals(403, call("GET", adminRequests, owner).statusCode())
        assertEquals(id, call("GET", "$adminRequests?status=PENDING", admin).confirmedJson()["items"].single()["id"].asText())
        val reviewBody = """{"status":"NEEDS_DETAILS","message":"Please confirm the bottle size.",
            "expectedRevision":1,"idempotencyKey":"missing-bottle-size"}"""
        val reviewed = call("POST", "$adminRequests/$id/review", admin, reviewBody).confirmedJson()
        assertEquals(reviewed, call("POST", "$adminRequests/$id/review", admin, reviewBody).confirmedJson())
        assertEquals(reviewed, call("GET", merchantRequests, owner).confirmedJson().single())
        assertEquals("NEEDS_DETAILS", reviewed["status"].asText())
        assertEquals("Please confirm the bottle size.", reviewed["message"].asText())
    }

    @Test
    fun exactBarcodeLookupsKeepSellingUnitsAndPublicationStatesSeparate() {
        val single = seedBarcodeItem("012345678905")
        val outer = seedBarcodeItem("10012345678902", packCount = 12)
        val short = seedBarcodeItem("96385074")
        seedBarcodeItem("20012345678909", lifecycle = "RETIRED")
        seedBarcodeItem("20011122233348", lifecycle = "DRAFT")
        seedBarcodeItem("30012345678906", coverStatus = null)
        seedBarcodeItem("40012345678903", coverStatus = "PENDING")

        for (code in listOf("012345678905", "0012345678905", "00012345678905")) {
            val response = call("GET", "$publicItems/barcode?code=$code")
            assertEquals("no-store", response.headers().firstValue("cache-control").orElseThrow())
            val result = response.confirmedJson()
            assertEquals("MATCHED", result["status"].asText())
            val item = result["item"]
            assertEquals(single, item["id"].asText())
            assertTrue(item["barcode"].isTextual)
            assertEquals("012345678905", item["barcode"].asText())
            assertEquals(1, item["packCount"].asInt())
            assertFalse(item.has("images"))
            assertFalse(item.has("linkedOfferCount"))
        }

        val caseLookup = call("GET", "$publicItems/barcode?code=10012345678902").confirmedJson()
        assertEquals("MATCHED", caseLookup["status"].asText())
        assertEquals(outer, caseLookup["item"]["id"].asText())
        assertEquals(12, caseLookup["item"]["packCount"].asInt())
        assertEquals("12 × 500 mL", caseLookup["item"]["packSummary"].asText())
        val gtin8 = call("GET", "$publicItems/barcode?code=96385074").confirmedJson()
        assertEquals("MATCHED", gtin8["status"].asText())
        assertEquals(short, gtin8["item"]["id"].asText())

        for (code in listOf("20012345678909", "20011122233348", "30012345678906", "40012345678903", "99999999999997")) {
            val result = call("GET", "$publicItems/barcode?code=$code").confirmedJson()
            assertEquals("NOT_FOUND", result["status"].asText())
            assertFalse(result.has("item"))
        }

        call("GET", "$publicItems/barcode").assertError(400, "catalog_library_barcode_unsupported")
        for (code in listOf("", "01234567890", "012345678904", "00000000", "012-345678905", "１２３４５６７０", " 012345678905")) {
            call("GET", "$publicItems/barcode?code=${encode(code)}").assertError(400, "catalog_library_barcode_unsupported")
        }
    }

    @Test
    fun inconsistentBarcodeIdentityNeverSelectsABarcodeResult() {
        val scanned = "60012345678907"
        seedBarcodeItem("70012345678904", barcodeKey = scanned)
        val inconsistent = call("GET", "$publicItems/barcode?code=$scanned").confirmedJson()
        assertEquals("CONFLICT", inconsistent["status"].asText())
        assertFalse(inconsistent.has("item"))
    }

    private fun seedBarcodeItem(
        code: String, packCount: Int = 1, lifecycle: String = "PUBLISHED", coverStatus: String? = "APPROVED",
        barcodeKey: String = code.gtin14Key(),
    ): String {
        val id = UUID.randomUUID().toString()
        val coverId = coverStatus?.let { UUID.randomUUID().toString() }
        jdbc.update(
            """
            insert into product_library_items
            (id, name, category, family_id, subcategory, unbranded, pack_type, net_quantity, net_unit,
             pack_count, barcode, barcode_key, aliases, search_text, cover_image_id, status, revision)
            values (?, 'Fixture water', 'grocery', 'ref-water', 'beverages', true, 'BOTTLE', 500, 'ML',
                    ?, ?, ?, '', 'fixture water', ?, ?, 1)
            """.trimIndent(),
            id, packCount, code, barcodeKey, coverId, lifecycle,
        )
        if (coverId != null) {
            val jpeg = ByteArrayOutputStream().also {
                ImageIO.write(BufferedImage(36, 20, BufferedImage.TYPE_INT_RGB), "jpeg", it)
            }.toByteArray()
            jdbc.update(
                """
                insert into product_library_images (id, item_id, status, position, source, created_at, jpeg)
                values (?, ?, ?, 0, 'Fixture cover', current_timestamp, ?)
                """.trimIndent(),
                coverId, id, coverStatus, jpeg,
            )
        }
        return id
    }

    private fun pack(
        brand: String, quantity: String = "500", unit: String = "ML", count: Int = 1,
        key: String, barcode: String? = "036000291452",
    ): String = """{"familyId":"ref-water","name":"Eau Émeraude","nameFr":"Eau Émeraude",
        "subcategory":"beverages","brandId":"$brand","packType":"BOTTLE","netQuantity":$quantity,
        "netUnit":"$unit","packCount":$count,"barcode":${json.writeValueAsString(barcode)},
        "idempotencyKey":"$key","reason":"Read exact packaged identity from the label"}""".trim()

    private fun change(item: JsonNode, key: String): String =
        """{"expectedRevision":${item["revision"].asLong()},"idempotencyKey":"$key","reason":"Checked pack against product label"}"""

    private fun token(id: String, role: RoleCode, merchant: String? = null): String {
        jdbc.ensureActiveFixtureActor(id, role)
        return jwt.generateAccessToken(UserSession(id, null, AuthProvider.EMAIL, setOf(role), setOfNotNull(merchant)))
    }

    private fun upload(path: String, actor: String, item: JsonNode, key: String, jpeg: ByteArray): HttpResponse<String> {
        val boundary = "sequo-library-test-multipart"
        val data = "--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"pack.jpg\"\r\n" +
            "Content-Type: image/jpeg\r\n\r\n"
        val bytes = data.toByteArray() + jpeg + "\r\n--$boundary--\r\n".toByteArray()
        val query = "expectedRevision=${item["revision"].asLong()}&idempotencyKey=$key&reason=${encode("Source provided by brand")}"
        val request = request("$path/images?$query", actor).header("Content-Type", "multipart/form-data; boundary=$boundary")
            .POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build()
        return client.send(request, HttpResponse.BodyHandlers.ofString())
    }

    private fun call(method: String, path: String, actor: String? = null, body: String? = null): HttpResponse<String> {
        val request = request(path, actor)
        if (body != null) request.header("Content-Type", "application/json")
        request.method(method, body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody())
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun bytes(path: String, actor: String? = null): HttpResponse<ByteArray> =
        client.send(request(path, actor).build(), HttpResponse.BodyHandlers.ofByteArray())

    private fun request(path: String, actor: String?): HttpRequest.Builder =
        HttpRequest.newBuilder(URI("http://localhost:$port$path")).apply {
            actor?.let { header("Authorization", "Bearer $it") }
        }

    private fun HttpResponse<String>.confirmedJson(): JsonNode {
        assertEquals(200, statusCode(), body())
        return json.readTree(body())
    }

    private fun HttpResponse<String>.assertError(status: Int, code: String) {
        assertEquals(status, statusCode(), body())
        assertEquals(code, json.readTree(body())["code"].asText())
    }

    private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8)
}
