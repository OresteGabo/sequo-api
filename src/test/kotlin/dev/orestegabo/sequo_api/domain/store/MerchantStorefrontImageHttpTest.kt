package dev.orestegabo.sequo_api.domain.store

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.auth.AuthService
import dev.orestegabo.sequo_api.domain.auth.JwtService
import dev.orestegabo.sequo_api.domain.auth.MerchantMembership
import dev.orestegabo.sequo_api.domain.auth.MerchantMembershipRepository
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.User
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import dev.orestegabo.sequo_api.domain.catalog.CatalogProductStatus
import dev.orestegabo.sequo_api.domain.catalog.ProductRecord
import dev.orestegabo.sequo_api.domain.commerce.CommerceMerchantRepository
import dev.orestegabo.sequo_api.domain.commerce.CommerceProductRepository
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["spring.datasource.url=jdbc:h2:mem:merchant_storefront_images;DB_CLOSE_DELAY=-1"],
)
class MerchantStorefrontImageHttpTest @Autowired constructor(
    private val auth: AuthService,
    private val jwt: JwtService,
    private val users: UserRepository,
    private val merchants: CommerceMerchantRepository,
    private val memberships: MerchantMembershipRepository,
    private val products: CommerceProductRepository,
) {
    @LocalServerPort private var port = 0
    private val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
    private val json = ObjectMapper()

    @Test
    fun interruptedOrStaleReplacementKeepsThePublishedImageAndSuccessfulRetryReadsBack() {
        val owner = user()
        val shop = shop(owner)
        val access = token(owner)
        val initial = profile(shop, access)
        val oldImage = jpeg(Color.RED)
        val newImage = jpeg(Color.BLUE)
        val originalRevision = initial.path("revision").asText()
        val logo = read(upload(shop, "logo", access, originalRevision, "first-logo", oldImage))
        val originalUrl = logo.path("logoUrl").asText()
        val logoRevision = logo.path("revision").asText()
        assertNotEquals(originalRevision, logoRevision)
        assertEquals(originalUrl, publicShop(shop).path("logoUrl").asText())
        val savedBytes = publicImage(originalUrl)
        assertEquals(32, ImageIO.read(savedBytes.inputStream()).width)

        assertEquals(400, upload(shop, "logo", access, logoRevision, "interrupted-jpeg", newImage.copyOf(newImage.size - 2)).statusCode())
        // A body that terminates before the multipart delimiter cannot change the image either.
        val interrupted = upload(shop, "logo", access, logoRevision, "interrupted-multipart", newImage, closeMultipart = false)
        assertTrue(interrupted.statusCode() >= 400)
        assertEquals(400, upload(shop, "logo", access, logoRevision, "wrong-media-type", newImage, "image/png").statusCode())
        assertEquals(409, upload(shop, "logo", access, originalRevision, "stale-attempt", newImage).statusCode())
        assertEquals(originalUrl, profile(shop, access).path("logoUrl").asText())
        assertEquals(logoRevision, profile(shop, access).path("revision").asText())
        assertContentEquals(savedBytes, publicImage(originalUrl))

        val replacement = read(upload(shop, "logo", access, logoRevision, "replace-logo", newImage))
        val replacementUrl = replacement.path("logoUrl").asText()
        assertNotEquals(originalUrl, replacementUrl)
        assertEquals(404, request("GET", originalUrl).statusCode())
        assertNotEquals(savedBytes.toList(), publicImage(replacementUrl).toList())
        val retry = read(upload(shop, "logo", access, logoRevision, "replace-logo", newImage))
        assertEquals(replacement, retry)
        assertEquals(409, upload(shop, "logo", access, logoRevision, "replace-logo", oldImage).statusCode())
        assertEquals(replacementUrl, publicShop(shop).path("logoUrl").asText())
        assertEquals(replacement, profile(shop, token(owner)))
    }

    @Test
    fun mediaRequiresOwnerOfThisShopCoverIsIndependentAndRemovalWithdrawsPublicImage() {
        val owner = user()
        val shop = shop(owner)
        val staffWhoOwnsAnotherShop = user()
        val otherShop = shop(staffWhoOwnsAnotherShop)
        memberships.saveAndFlush(MerchantMembership(userId = requireNotNull(staffWhoOwnsAnotherShop.id), merchantId = shop, role = RoleCode.MERCHANT_STAFF))
        val other = user()
        shop(other)
        val access = token(owner)
        val staffAccess = token(staffWhoOwnsAnotherShop)
        val otherAccess = token(other)
        val firstRevision = profile(shop, access).path("revision").asText()
        val bytes = jpeg(Color.GREEN)
        assertEquals(401, upload(shop, "logo", null, firstRevision, "anonymous-upload", bytes).statusCode())
        assertEquals(403, upload(shop, "logo", staffAccess, firstRevision, "staff-upload", bytes).statusCode())
        assertEquals(403, upload(shop, "logo", otherAccess, firstRevision, "other-upload", bytes).statusCode())

        val logo = read(upload(shop, "logo", access, firstRevision, "owner-add-logo", bytes))
        val logoUrl = logo.path("logoUrl").asText()
        val cover = read(upload(shop, "cover", access, logo.path("revision").asText(), "owner-add-cover", jpeg(Color.BLACK)))
        val coverUrl = cover.path("coverUrl").asText()
        val revision = cover.path("revision").asText()
        assertEquals(logoUrl, cover.path("logoUrl").asText())
        assertEquals(coverUrl, publicShop(shop).path("coverUrl").asText())
        assertEquals(404, request("GET", coverUrl.replace("/$shop/", "/$otherShop/")).statusCode())
        assertEquals(404, request("GET", coverUrl.replace("/cover/", "/logo/")).statusCode())
        assertEquals(403, remove(shop, "cover", staffAccess, revision, "staff-removal").statusCode())
        assertEquals(409, remove(shop, "cover", access, firstRevision, "owner-stale-remove").statusCode())

        val cleared = read(remove(shop, "cover", access, revision, "owner-remove-cover"))
        assertEquals(cleared, read(remove(shop, "cover", access, revision, "owner-remove-cover")))
        assertEquals(404, request("GET", coverUrl).statusCode())
        assertEquals(logoUrl, cleared.path("logoUrl").asText())
        assertTrue(cleared.path("coverUrl").isNull || cleared.path("coverUrl").isMissingNode)
        assertEquals(logoUrl, publicShop(shop).path("logoUrl").asText())
        publicImage(logoUrl)
    }

    private fun user(): User = users.saveAndFlush(User(email = "shop-image-${UUID.randomUUID()}@fixture.invalid", name = "Fixture user"))

    private fun shop(owner: User): String {
        val id = "media-${UUID.randomUUID()}"
        merchants.saveAndFlush(MerchantRecord(id = id, ownerUserId = owner.id, name = "Fixture storefront"))
        memberships.saveAndFlush(MerchantMembership(userId = requireNotNull(owner.id), merchantId = id, role = RoleCode.MERCHANT_OWNER))
        products.saveAndFlush(ProductRecord(id = "product-$id", merchantId = id, name = "Fixture product", basePriceCfa = 1500, status = CatalogProductStatus.ACTIVE))
        return id
    }

    private fun token(user: User) = jwt.generateAccessToken(auth.accountSession(user))

    private fun profile(shop: String, token: String): JsonNode = read(request("GET", "$ProfilePath?merchantId=$shop", token))

    private fun publicShop(shop: String): JsonNode = read(request("GET", "/api/catalog/merchants")).single { it.path("id").asText() == shop }

    private fun publicImage(url: String): ByteArray = request("GET", url).let {
        assertEquals(200, it.statusCode())
        assertEquals("image/jpeg", it.headers().firstValue("Content-Type").orElse(null))
        it.body()
    }

    private fun upload(
        shop: String,
        kind: String,
        token: String?,
        revision: String,
        key: String,
        bytes: ByteArray,
        type: String = "image/jpeg",
        closeMultipart: Boolean = true,
    ): HttpResponse<ByteArray> {
        val boundary = "shop-image-fixture-${UUID.randomUUID()}"
        val body = ByteArrayOutputStream().apply {
            for ((name, value) in listOf("expectedRevision" to revision, "idempotencyKey" to key)) {
                write("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray())
            }
            write("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"fixture.jpg\"\r\nContent-Type: $type\r\n\r\n".toByteArray())
            write(bytes)
            if (closeMultipart) write("\r\n--$boundary--\r\n".toByteArray())
        }.toByteArray()
        return request("POST", "$ProfilePath/images/$kind?merchantId=$shop", token, body, "multipart/form-data; boundary=$boundary")
    }

    private fun remove(shop: String, kind: String, token: String, revision: String, key: String): HttpResponse<ByteArray> =
        request("DELETE", "$ProfilePath/images/$kind?merchantId=$shop&expectedRevision=${URLEncoder.encode(revision, Charsets.UTF_8)}&idempotencyKey=$key", token)

    private fun request(
        method: String,
        path: String,
        token: String? = null,
        body: ByteArray? = null,
        contentType: String? = null,
    ): HttpResponse<ByteArray> {
        val builder = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
        token?.let { builder.header("Authorization", "Bearer $it") }
        contentType?.let { builder.header("Content-Type", it) }
        return client.send(builder.method(method, body?.let(HttpRequest.BodyPublishers::ofByteArray) ?: HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofByteArray())
    }

    private fun read(response: HttpResponse<ByteArray>): JsonNode {
        assertEquals(200, response.statusCode(), response.body().decodeToString())
        return json.readTree(response.body())
    }

    private fun jpeg(color: Color): ByteArray {
        val image = BufferedImage(32, 24, BufferedImage.TYPE_INT_RGB)
        image.createGraphics().let { graphics ->
            try {
                graphics.color = color
                graphics.fillRect(0, 0, image.width, image.height)
            } finally {
                graphics.dispose()
            }
        }
        return ByteArrayOutputStream().also { assertTrue(ImageIO.write(image, "jpeg", it)) }.toByteArray()
    }

    private companion object {
        const val ProfilePath = "/api/merchant/storefront/profile"
    }
}
