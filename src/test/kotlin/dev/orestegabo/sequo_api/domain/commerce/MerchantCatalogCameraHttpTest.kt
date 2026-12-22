package dev.orestegabo.sequo_api.domain.commerce

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.auth.AuthProvider
import dev.orestegabo.sequo_api.domain.auth.JwtService
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.UserSession
import dev.orestegabo.sequo_api.domain.catalog.ProductReferenceRecord
import dev.orestegabo.sequo_api.domain.catalog.ProductReferenceRepository
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import dev.orestegabo.sequo_api.support.ensureActiveFixtureActor
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.JdbcTemplate

private const val approvedStandardImage = "https://cdn.sequo.example/catalog/standard.jpg"

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.datasource.url=jdbc:h2:mem:merchant_catalog_camera_http;DB_CLOSE_DELAY=-1",
        "sequo.catalog.approved-generic-image-url=$approvedStandardImage",
    ],
)
class MerchantCatalogCameraHttpTest @Autowired constructor(
    private val merchants: CommerceMerchantRepository,
    private val jwt: JwtService,
    private val jdbc: JdbcTemplate,
    private val categories: CatalogCategoryRepository,
    private val productReferences: ProductReferenceRepository,
) {
    @LocalServerPort private var port = 0
    private val endpoint = "/api/merchant/catalog/products"
    private val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
    private val json = ObjectMapper()

    @Test
    fun merchantCanUseAnOptionalVerifiedCameraPhotoForAnActiveStandardProduct() {
        val shop = shop("merchant-camera-standard")
        val owner = token(shop)
        val product = request("POST", endpoint, owner, """{
            "merchantId":"$shop","name":"Sealed fixture","kind":"GenericSealedItem",
            "status":"ACTIVE","category":"grocery","basePriceCfa":500,"cameraVerified":true
        }""").okJson()
        val id = product["id"].asText()
        val revision = product["revision"].asLong()
        val photos = "$endpoint/$id/photos"
        val gallery = "$endpoint/$id/gallery?merchantId=$shop"
        val imagePath = "/api/catalog/products/$id/image"
        val storefront = "/api/catalog/merchants/$shop"
        val capturedAt = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(10)
        val bytes = jpeg(28, Color.GREEN)
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        assertEquals("ACTIVE", product["status"].asText())
        assertFalse(product["photoRequired"].asBoolean())
        assertFalse(product["cameraVerified"].asBoolean())
        val prepared = request("POST", photos, owner, """{
            "merchantId":"$shop","source":"LiveCamera","capturedAt":"$capturedAt",
            "deviceId":"fixture-camera","contentHash":"sha256:$hash"
        }""").okJson()
        assertEquals("GenericSealedItem", prepared["productKind"].asText())
        assertFalse(prepared["cameraVerified"].asBoolean())
        assertTrue(prepared["uploadRequired"].asBoolean())
        assertFalse(ownProduct(shop, id)["cameraVerified"].asBoolean())

        upload(id, shop, token(shop, RoleCode.CUSTOMER), capturedAt, bytes, revision).assertError(403)
        upload(id, shop, owner, capturedAt, bytes, revision + 1).assertError(409, "camera_photo_conflict")
        val uploaded = upload(id, shop, owner, capturedAt, bytes, revision).okJson()
        assertTrue(uploaded["cameraVerified"].asBoolean())
        assertFalse(uploaded["photoRequired"].asBoolean())
        assertEquals("ACTIVE", uploaded["status"].asText())
        assertEquals(uploaded, ownProduct(shop, id))
        val cameraCover = request("GET", gallery, owner).okJson()["images"].single()
        assertEquals("LiveCamera", cameraCover["source"].asText())
        assertEquals("Approved", cameraCover["moderationStatus"].asText())
        assertTrue(cameraCover["coverEligible"].asBoolean())
        assertTrue(cameraCover["cameraVerified"].asBoolean())
        assertTrue(cameraCover["cover"].asBoolean())
        assertEquals(capturedAt.toString(), cameraCover["capturedAt"].asText())
        assertPublicPhoto(shop, id, capturedAt, imagePath)
        val public = request("GET", storefront).okJson()["products"].single()
        assertEquals(imagePath, public["imageUrl"].asText())
        assertTrue(public["cameraVerified"].asBoolean())
        assertEquals(28, ImageIO.read(image(imagePath).confirmedJpeg().inputStream()).width)

        for (source in listOf("GalleryUpload", "WebImage")) {
            request("POST", photos, owner, """{"source":"$source","cameraVerified":true}""").assertError(400)
        }
        val selected = request("POST", photos, owner, """{
            "source":"GenericCatalogReference","catalogImageId":"standard","expectedRevision":${uploaded["revision"].asLong()},
            "cameraVerified":true
        }""").okJson()
        assertFalse(selected["cameraVerified"].asBoolean())
        val genericCover = request("GET", gallery, owner).okJson()["images"].single()
        assertEquals("GenericCatalogReference", genericCover["source"].asText())
        assertFalse(genericCover["cameraVerified"].asBoolean())
        val publicGeneric = request("GET", storefront).okJson()["products"].single()
        assertEquals(approvedStandardImage, publicGeneric["imageUrl"].asText())
        assertFalse(publicGeneric["cameraVerified"].asBoolean())
        assertEquals(404, image(imagePath).statusCode())
    }

    @Test
    fun adminCanCreateAMissingFamilyInTheExistingTaxonomy() {
        seedLibraryTaxonomy()
        val shop = shop("packaged-family-seller")
        val seller = token(shop)
        val admin = token(shop, RoleCode.ADMIN)
        val families = "/api/admin/web/catalog/packaged-families"
        val body = """{
            "name":"Fixture still drink family","category":"grocery","aliases":["FixtureCollaPack"],
            "idempotencyKey":"fixture-family-key","reason":"Prepare a verified packaged product"
        }"""
        request("POST", families, seller, body).assertError(403)
        val created = request("POST", families, admin, body).okJson()
        assertEquals("grocery", created["category"].asText())
        assertFalse(created["essential"].asBoolean())
        assertEquals(created, request("POST", families, admin, body).okJson())
        request("POST", families, admin, body.replace("fixture-family-key", "second-fixture-family-key"))
            .assertError(409, "product_library_family_exists")
        val found = request("GET", "/api/catalog/product-references?q=FixtureCollaPack").okJson().single()
        assertEquals(created["id"], found["id"])
    }

    @Test
    fun twoShopsUseOneApprovedPackAndKeepTheirOffersIndependent() {
        seedLibraryTaxonomy()
        val shopA = shop("packaged-offer-shop-a")
        val shopB = shop("packaged-offer-shop-b")
        val ownerA = token(shopA)
        val ownerB = token(shopB)
        val libraryId = UUID.randomUUID().toString()
        val mediaId = UUID.randomUUID().toString()
        val cover = jpeg(28, Color.GREEN)
        jdbc.update(
            """
            insert into product_library_items
            (id, family_id, category, subcategory, name, unbranded, pack_type, net_quantity, net_unit,
             pack_count, description, aliases, search_text, cover_image_id, status, revision)
            values (?, 'ref-water', 'grocery', 'beverages', 'Fixture still water', true, 'BOTTLE', 500, 'ML',
                    1, 'Sealed bottle', '', 'fixture still water', ?, 'PUBLISHED', 0)
            """.trimIndent(),
            libraryId, mediaId,
        )
        jdbc.update(
            """
            insert into product_library_images (id, item_id, status, position, source, created_at, jpeg)
            values (?, ?, 'APPROVED', 0, 'Fixture cover', current_timestamp, ?)
            """.trimIndent(), mediaId, libraryId, cover,
        )

        val offerARequest = """{
            "merchantId":"$shopA","name":"Draft title","status":"ACTIVE","basePriceCfa":300,
            "productLibraryItemId":"$libraryId","cameraVerified":true,"idempotencyKey":"pack-offer-shop-a"
        }"""
        val offerA = request("POST", endpoint, ownerA, offerARequest).okJson()
        val offerB = request("POST", endpoint, ownerB, """{
            "merchantId":"$shopB","name":"Fixture still water","status":"ACTIVE","basePriceCfa":350,
            "outOfStock":true,"productLibraryItemId":"$libraryId"
        }""").okJson()
        val offerAId = offerA["id"].asText()
        val offerBId = offerB["id"].asText()
        val imageA = "/api/catalog/products/$offerAId/gallery/$mediaId/image"

        assertTrue(offerAId != offerBId)
        assertTrue(offerA["name"].asText().contains("500"))
        assertEquals("ACTIVE", offerA["status"].asText())
        assertEquals("GenericSealedItem", offerA["kind"].asText())
        assertEquals("grocery", offerA["category"].asText())
        assertEquals("Sealed bottle", offerA["detail"].asText())
        assertEquals("ref-water", offerA["productReference"]["id"].asText())
        assertEquals(libraryId, offerA["productLibraryItemId"].asText())
        assertFalse(offerA["photoRequired"].asBoolean())
        assertFalse(offerA["cameraVerified"].asBoolean())
        assertEquals(imageA, offerA["imageUrl"].asText())
        assertContentEquals(cover, image(imageA).confirmedJpeg())
        assertContentEquals(cover, image(offerB["imageUrl"].asText()).confirmedJpeg())
        assertTrue(offerB["outOfStock"].asBoolean())
        assertEquals(offerAId, request("POST", endpoint, ownerA, offerARequest).okJson()["id"].asText())
        request("POST", endpoint, ownerA, offerARequest.replace("pack-offer-shop-a", "another-offer-key"))
            .assertError(409, "catalog_library_offer_already_linked")
        request("POST", endpoint, ownerB, offerARequest).assertError(403)

        val offerPath = "$endpoint/$offerAId?merchantId=$shopA"
        val revision = offerA["revision"].asLong()
        request("PATCH", offerPath, ownerA, """{"name":"Changed package","expectedRevision":$revision}""").assertError(400)
        val changed = request("PATCH", offerPath, ownerA, """{"basePriceCfa":325,"expectedRevision":$revision}""").okJson()
        assertEquals(325, changed["priceCfa"].asInt())
        assertEquals(350, ownProduct(shopB, offerBId)["priceCfa"].asInt())
        val galleryPath = "$endpoint/$offerAId/gallery?merchantId=$shopA"
        val gallery = request("GET", galleryPath, ownerA).okJson()
        assertEquals("SequoProductLibrary", gallery["images"].single()["source"].asText())
        val changedRevision = changed["revision"].asLong()
        request("PUT", galleryPath, ownerA, """{"imageIds":[],"expectedRevision":$changedRevision}""")
            .assertError(409, "catalog_gallery_library_managed")

        jdbc.update("update product_library_items set status = 'RETIRED' where id = ?", libraryId)
        assertContentEquals(cover, image(imageA).confirmedJpeg())
        assertEquals(offerAId, request("POST", endpoint, ownerA, offerARequest).okJson()["id"].asText())
        val newShop = shop("packaged-offer-shop-c")
        val retired = request("POST", endpoint, token(newShop), offerARequest.replace(shopA, newShop))
        assertTrue(retired.statusCode() in setOf(400, 404, 409), retired.body())
    }

    @Test
    fun merchantAppendsVerifiedGalleryPhotosWithoutReplacingTheCover() {
        val shop = shop("merchant-append-gallery")
        val other = shop("merchant-append-gallery-other")
        val owner = token(shop)
        val foreign = token(other)
        val product = sellerProduct(shop)
        val id = product["id"].asText()
        val capturedAt = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(10)
        val coverPath = "/api/catalog/products/$id/image"
        val galleryPath = "$endpoint/$id/gallery?merchantId=$shop"
        val first = upload(id, shop, owner, capturedAt, jpeg(28, Color.GREEN), product["revision"].asLong()).okJson()
        val reviewedRevision = first["revision"].asLong()
        val nextAt = capturedAt.plusNanos(1_123_456_789)
        val nextBytes = jpeg(46, Color.BLUE)

        upload(id, shop, foreign, nextAt, nextBytes, reviewedRevision, gallery = true).assertError(403)
        upload(id, other, foreign, nextAt, nextBytes, reviewedRevision, gallery = true).assertError(400)
        upload(id, shop, owner, nextAt, nextBytes, reviewedRevision + 1, gallery = true).assertError(409, "camera_photo_conflict")
        val appended = upload(id, shop, owner, nextAt, nextBytes, reviewedRevision, gallery = true).okJson()
        assertEquals(coverPath, appended["imageUrl"].asText())
        assertEquals(reviewedRevision + 1, appended["revision"].asLong())
        val gallery = request("GET", galleryPath, owner).okJson()
        assertEquals("primary", gallery["coverId"].asText())
        val second = gallery["images"].last()
        val imageId = second["id"].asText().removePrefix("catalog:")
        val public = second["publicUrl"].asText()
        val preview = "$endpoint/$id/gallery/$imageId/image?merchantId=$shop"
        assertEquals("/api/catalog/products/$id/gallery/$imageId/image", public)
        assertEquals(listOf(coverPath, public), appended["imageUrls"].map(JsonNode::asText))
        assertEquals("LiveCamera", second["source"].asText())
        assertEquals(nextAt.toString(), second["capturedAt"].asText())
        assertTrue(second["cameraVerified"].asBoolean())
        assertTrue(second["coverEligible"].asBoolean())
        assertFalse(second["cover"].asBoolean())
        assertEquals(401, image(preview).statusCode())
        assertEquals(403, image(preview, foreign).statusCode())
        assertEquals(404, image(preview.replace("merchantId=$shop", "merchantId=$other"), foreign).statusCode())
        assertEquals(404, image(public).statusCode())
        val savedJpeg = image(preview, token(shop, RoleCode.MERCHANT_STAFF)).confirmedJpeg()
        assertEquals(46, ImageIO.read(savedJpeg.inputStream()).width)
        val replay = upload(id, shop, owner, nextAt, nextBytes, reviewedRevision, gallery = true).okJson()
        assertEquals(appended["revision"], replay["revision"])
        upload(id, shop, owner, nextAt, jpeg(64, Color.RED), reviewedRevision, gallery = true)
            .assertError(409, "camera_photo_conflict")

        val active = request("POST", "$endpoint/$id/activate?merchantId=$shop", owner).okJson()
        assertContentEquals(savedJpeg, image(public).confirmedJpeg())
        val entry = second["id"].asText()
        val chosen = request("PUT", galleryPath, owner, """{
            "expectedRevision":${active["revision"].asLong()},"imageIds":["$entry","primary"],"coverId":"$entry"
        }""").okJson()
        assertPublicPhoto(shop, id, nextAt, public)
        assertEquals(28, ImageIO.read(image(coverPath).confirmedJpeg().inputStream()).width)
        request("PUT", galleryPath, owner, """{
            "expectedRevision":${chosen["revision"].asLong()},"imageIds":["primary"],"coverId":"primary"
        }""").okJson()
        assertEquals(404, image(public).statusCode())
        assertEquals(404, image(preview, owner).statusCode())
        assertPublicPhoto(shop, id, capturedAt, coverPath)
    }

    @Test
    fun merchantPreviewPublicReadbackAndRetryKeepTheLatestConfirmedCameraPhoto() {
        val shop = shop("merchant-camera-shop")
        val other = shop("merchant-camera-other")
        val original = sellerProduct(shop)
        val id = original["id"].asText()
        val firstAt = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(10)
        val firstJpeg = jpeg(28, Color.GREEN)
        val nextAt = firstAt.plusSeconds(5)
        val nextJpeg = jpeg(46, Color.BLUE)
        val public = "/api/catalog/products/$id/image"
        val preview = "$endpoint/$id/image?merchantId=$shop"
        val previewFromOtherShop = "$endpoint/$id/image?merchantId=$other"

        assertEquals(401, image(preview).statusCode())
        assertEquals(403, image(preview, token(shop, RoleCode.CUSTOMER)).statusCode())
        assertEquals(403, image(preview, token(other)).statusCode())
        assertEquals(404, image(previewFromOtherShop, token(other)).statusCode())
        assertEquals(404, image(preview, token(shop)).statusCode())

        val first = upload(id, shop, token(shop), firstAt, firstJpeg, original["revision"].asLong()).okJson()
        assertEquals("INACTIVE", first["status"].asText())
        assertTrue(first["cameraVerified"].asBoolean())
        assertEquals(firstAt.toString(), first["capturedAtLabel"].asText())
        assertEquals(public, first["imageUrl"].asText())
        assertEquals(404, image(public).statusCode())
        val savedFirstJpeg = image(preview, token(shop, RoleCode.MERCHANT_STAFF)).confirmedJpeg()
        assertEquals(28, ImageIO.read(savedFirstJpeg.inputStream()).width)

        val active = request("POST", "$endpoint/$id/activate?merchantId=$shop", token(shop)).okJson()
        assertContentEquals(savedFirstJpeg, image(public).confirmedJpeg())
        assertPublicPhoto(shop, id, firstAt, public)

        val replay = upload(id, shop, token(shop), firstAt, firstJpeg, original["revision"].asLong()).okJson()
        assertEquals(active["revision"], replay["revision"])
        assertEquals("ACTIVE", replay["status"].asText())
        upload(id, shop, token(shop), nextAt, nextJpeg, original["revision"].asLong()).assertError(409, "camera_photo_conflict")
        assertContentEquals(savedFirstJpeg, image(public).confirmedJpeg())

        val replaced = upload(id, shop, token(shop), nextAt, nextJpeg, active["revision"].asLong()).okJson()
        assertEquals(active["revision"].asLong() + 1, replaced["revision"].asLong())
        assertEquals(nextAt.toString(), replaced["capturedAtLabel"].asText())
        val savedNextJpeg = image(public).confirmedJpeg()
        assertEquals(46, ImageIO.read(savedNextJpeg.inputStream()).width)
        assertFalse(savedFirstJpeg.contentEquals(savedNextJpeg))
        assertContentEquals(savedNextJpeg, image(preview, token(shop)).confirmedJpeg())
        assertPublicPhoto(shop, id, nextAt, public)

        upload(id, shop, token(shop), firstAt, firstJpeg).assertError(409, "camera_photo_conflict")
        upload(id, shop, token(shop), nextAt, firstJpeg).assertError(409, "camera_photo_conflict")
        upload(id, shop, token(shop), firstAt.minusSeconds(901), firstJpeg).assertError(400, "camera_capture_stale")
        upload(id, shop, token(shop), Instant.now().plusSeconds(120), firstJpeg).assertError(400, "capture_time_in_future")
        upload(id, shop, token(other), nextAt, firstJpeg).assertError(403)
        upload(id, other, token(other), nextAt, firstJpeg).assertError(400)
        upload(id, shop, null, nextAt, firstJpeg).assertError(401)
        assertEquals(replaced, ownProduct(shop, id))
        assertContentEquals(savedNextJpeg, image(public).confirmedJpeg())
    }

    @Test
    fun storageFailureAndTruncatedReplacementLeavePreviousPublicJpegAvailable() {
        val shop = shop("merchant-camera-storage")
        val original = sellerProduct(shop)
        val id = original["id"].asText()
        val at = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(10)
        val firstJpeg = jpeg(32, Color.ORANGE)
        val replacement = jpeg(96, Color.MAGENTA)
        val public = "/api/catalog/products/$id/image"

        upload(id, shop, token(shop), at, firstJpeg).okJson()
        val active = request("POST", "$endpoint/$id/activate?merchantId=$shop", token(shop)).okJson()
        val originalPublicJpeg = image(public).confirmedJpeg()
        val activeRevision = active["revision"].asLong()

        upload(id, shop, token(shop), at.plusSeconds(1), replacement.copyOf(replacement.size / 2), activeRevision)
            .assertError(400)
        assertEquals(active, ownProduct(shop, id))
        assertContentEquals(originalPublicJpeg, image(public).confirmedJpeg())

        // Force a real transaction failure only for this fixture's replacement, after the JPEG is decoded.
        val constraint = "test_camera_payload_replace"
        jdbc.execute("alter table catalog_camera_payloads add constraint $constraint " +
            "check (product_id <> '$id' or octet_length(jpeg) = ${originalPublicJpeg.size})")
        try {
            upload(id, shop, token(shop), at.plusSeconds(2), replacement, activeRevision)
                .assertError(503, "camera_storage_unavailable")
            assertEquals(active, ownProduct(shop, id))
            assertContentEquals(originalPublicJpeg, image(public).confirmedJpeg())
            assertPublicPhoto(shop, id, at, public)
        } finally {
            jdbc.execute("alter table catalog_camera_payloads drop constraint $constraint")
        }

        val recovered = upload(id, shop, token(shop), at.plusSeconds(2), replacement, activeRevision).okJson()
        assertEquals("ACTIVE", recovered["status"].asText())
        assertEquals(96, ImageIO.read(image(public).confirmedJpeg().inputStream()).width)
    }

    private fun seedLibraryTaxonomy() {
        if (!categories.existsById("grocery")) {
            categories.saveAndFlush(CatalogCategoryRecord("grocery", "Groceries", "Groceries", "#446655", 0))
        }
        if (!productReferences.existsById("ref-water")) {
            productReferences.saveAndFlush(ProductReferenceRecord("ref-water", "Eau", "grocery", "water"))
        }
    }

    private fun shop(id: String): String = merchants.save(MerchantRecord(id = id, name = "Fixture shop")).id

    private fun sellerProduct(shop: String): JsonNode =
        request("POST", endpoint, token(shop),
            """{"merchantId":"$shop","name":"Café fixture","status":"ACTIVE","category":"food","basePriceCfa":1500}""").okJson()

    private fun ownProduct(shop: String, id: String): JsonNode =
        request("GET", "$endpoint?merchantId=$shop", token(shop)).okJson().single { it["id"].asText() == id }

    private fun assertPublicPhoto(shop: String, id: String, at: Instant, imagePath: String) {
        val storefront = request("GET", "/api/catalog/home").okJson()
        val fromHome = storefront["products"].single { it["id"].asText() == id }
        val fromProducts = request("GET", "/api/catalog/products?merchantId=$shop").okJson()
            .single { it["id"].asText() == id }
        for (dto in listOf(fromHome, fromProducts)) {
            assertEquals(imagePath, dto["imageUrl"].asText())
            assertEquals(at.toString(), dto["capturedAtLabel"].asText())
            assertTrue(dto["cameraVerified"].asBoolean())
        }
    }

    private fun request(method: String, path: String, token: String? = null, body: String? = null): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(URI.create("http://localhost:$port$path"))
        token?.let { builder.header("Authorization", "Bearer $it") }
        body?.let { builder.header("Content-Type", "application/json") }
        builder.method(method, body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody())
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun upload(
        id: String, shop: String, token: String?, at: Instant, jpeg: ByteArray, revision: Long? = null, gallery: Boolean = false,
    ): HttpResponse<String> {
        val revisionQuery = revision?.let { "&expectedRevision=$it" }.orEmpty()
        val photoPath = if (gallery) "gallery/photos/camera" else "photos/camera"
        val path = "$endpoint/$id/$photoPath?merchantId=$shop&deviceId=fixture-camera&capturedAt=$at$revisionQuery"
        val boundary = "sequo-camera-fixture-boundary"
        val data = "--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"fixture.jpg\"\r\nContent-Type: image/jpeg\r\n\r\n".toByteArray() +
            jpeg + "\r\n--$boundary--\r\n".toByteArray()
        val builder = HttpRequest.newBuilder(URI.create("http://localhost:$port$path"))
            .header("Content-Type", "multipart/form-data; boundary=$boundary")
        token?.let { builder.header("Authorization", "Bearer $it") }
        return client.send(builder.POST(HttpRequest.BodyPublishers.ofByteArray(data)).build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun image(path: String, token: String? = null): HttpResponse<ByteArray> {
        val builder = HttpRequest.newBuilder(URI.create("http://localhost:$port$path"))
        token?.let { builder.header("Authorization", "Bearer $it").header("Accept", "application/json") }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray())
    }

    private fun token(shop: String, role: RoleCode = RoleCode.MERCHANT_OWNER): String {
        val id = "actor-$shop-${role.name}"
        jdbc.ensureActiveFixtureActor(id, role)
        return jwt.generateAccessToken(UserSession(id, null, AuthProvider.EMAIL, setOf(role), setOf(shop)))
    }

    private fun HttpResponse<String>.okJson(): JsonNode {
        assertEquals(200, statusCode(), body())
        return json.readTree(body())
    }

    private fun HttpResponse<String>.assertError(status: Int, code: String? = null) {
        assertEquals(status, statusCode(), body())
        code?.let { assertEquals(it, json.readTree(body())["code"].asText()) }
    }

    private fun HttpResponse<ByteArray>.confirmedJpeg(): ByteArray {
        assertEquals(200, statusCode(), body().decodeToString())
        assertEquals("no-store", headers().firstValue("Cache-Control").orElseThrow())
        assertEquals("image/jpeg", headers().firstValue("Content-Type").orElseThrow())
        return body()
    }

    private fun jpeg(width: Int, color: Color): ByteArray {
        val image = BufferedImage(width, 24, BufferedImage.TYPE_INT_RGB)
        val graphics = image.createGraphics()
        try {
            graphics.color = color
            graphics.fillRect(0, 0, image.width, image.height)
        } finally {
            graphics.dispose()
        }
        return ByteArrayOutputStream().also { ImageIO.write(image, "jpeg", it) }.toByteArray()
    }
}
