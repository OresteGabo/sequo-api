package dev.orestegabo.sequo_api.domain.catalog

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.auth.AuthProvider
import dev.orestegabo.sequo_api.domain.auth.JwtService
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.UserSession
import dev.orestegabo.sequo_api.domain.commerce.CatalogCategoryRecord
import dev.orestegabo.sequo_api.domain.commerce.CatalogCategoryRepository
import dev.orestegabo.sequo_api.domain.commerce.CommerceMerchantRepository
import dev.orestegabo.sequo_api.domain.commerce.MerchantStorefrontRecord
import dev.orestegabo.sequo_api.domain.commerce.MerchantStorefrontRepository
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import dev.orestegabo.sequo_api.domain.store.MerchantStoreRecord
import dev.orestegabo.sequo_api.domain.store.MerchantStoreRepository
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
import java.util.UUID
import javax.imageio.ImageIO
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "spring.datasource.url=jdbc:h2:mem:packaged_item_offers_http;DB_CLOSE_DELAY=-1",
])
class PackagedItemOffersHttpTest @Autowired constructor(
    private val jdbc: JdbcTemplate,
    private val jwt: JwtService,
    private val merchants: CommerceMerchantRepository,
    private val storefronts: MerchantStorefrontRepository,
    private val stores: MerchantStoreRepository,
    private val categories: CatalogCategoryRepository,
    private val families: ProductReferenceRepository,
    private val brands: ProductLibraryBrandRepository,
) {
    @LocalServerPort private var port = 0
    private val client = HttpClient.newHttpClient()
    private val json = ObjectMapper()
    private val merchantProducts = "/api/merchant/catalog/products"
    private val publicProducts = "/api/catalog/products"
    private val library = "/api/catalog/packaged-items"

    @BeforeTest
    fun seedTaxonomy() {
        categories.saveAndFlush(CatalogCategoryRecord("grocery", "Grocery", "Pantry", "#1B8A5A", 20))
        families.saveAndFlush(ProductReferenceRecord("ref-water", "Eau", "grocery", "water"))
    }

    @Test
    fun visibleExactOffersArePagedBeforeReadAndSelectedShopKeepsItsOwnCartPrice() {
        val originalBrand = brand("Source A")
        val item = pack(brandId = originalBrand)
        val mixedShop = shop("shop-exact-a", "Boutique A")
        storefronts.saveAndFlush(MerchantStorefrontRecord(mixedShop.id, area = "Tokoin"))
        val shopB = shop("shop-exact-b", "Boutique B")
        val offerA = offer(mixedShop, item, 350)
        val offerB = offer(shopB, item, 350)
        val offerAId = offerA["id"].asText()
        val offerBId = offerB["id"].asText()
        val pausedShop = shop("shop-paused", "Paused shop")
        val pausedOffer = offer(pausedShop, item, 500)["id"].asText()
        stores.saveAndFlush(MerchantStoreRecord(pausedShop.id, """{
            "open":true,"acceptingOrders":false,"timezone":"Africa/Lome","openingHours":[],"temporaryExceptions":[]
        }""", Instant.now(), Instant.now()))
        val soldOut = offer(shop("shop-sold-out", "Sold out shop"), item, 50, outOfStock = true)["id"].asText()

        val differentPacks = listOf(
            pack(brandId = brand("Another brand")),
            pack(brandId = originalBrand, quantity = 500),
            pack(brandId = originalBrand, count = 12),
            pack(brandId = originalBrand, type = "CAN"),
        )
        for (different in differentPacks) {
            val nearOffer = offer(mixedShop, different, 100)["id"].asText()
            assertEquals(200, get("$publicProducts/$nearOffer").statusCode())
            assertEquals(nearOffer, comparison(different)["offers"].single()["productId"].asText())
        }
        val unlinked = request("POST", merchantProducts, mixedShop.token, """{
            "merchantId":"${mixedShop.id}","name":"Eau de source","status":"ACTIVE","kind":"GenericSealedItem",
            "category":"grocery","productReferenceId":"ref-water","basePriceCfa":120
        }""").confirmedJson()["id"].asText()
        assertEquals(200, get("$publicProducts/$unlinked").statusCode())

        val hiddenShop = shop("shop-hidden", "Hidden shop")
        val hidden = offer(hiddenShop, item, 70)["id"].asText()
        storefronts.saveAndFlush(MerchantStorefrontRecord(hiddenShop.id, active = false))
        val suspendedShop = shop("shop-suspended", "Suspended shop")
        val suspended = offer(suspendedShop, item, 75)["id"].asText()
        jdbc.update("update merchants set moderation_suspended_until = ? where id = ?", Instant.now().plusSeconds(3_600), suspendedShop.id)
        val inactiveShop = shop("shop-inactive", "Inactive shop")
        val inactive = offer(inactiveShop, item, 80)["id"].asText()
        jdbc.update("update merchants set status = 'INACTIVE' where id = ?", inactiveShop.id)
        val draft = offer(shop("shop-unpublished", "Unpublished shop"), item, 85, status = "INACTIVE")["id"].asText()
        val archivedShop = shop("shop-archived", "Archived offer shop")
        val toArchive = offer(archivedShop, item, 90)
        val archived = toArchive["id"].asText()
        request("PATCH", "$merchantProducts/$archived?merchantId=${archivedShop.id}", archivedShop.token,
            """{"status":"ARCHIVED","expectedRevision":${toArchive["revision"].asLong()}}""").confirmedJson()
        for (excluded in listOf(hidden, suspended, inactive, draft, archived)) {
            assertEquals(404, get("$publicProducts/$excluded").statusCode())
        }

        val firstPageResponse = get("$library/$item/offers?page=0&limit=2")
        assertEquals("no-store", firstPageResponse.headers().firstValue("cache-control").orElseThrow())
        val first = firstPageResponse.confirmedJson()
        val second = comparison(item, page = 1, limit = 2)
        assertEquals(item, first["item"]["id"].asText())
        assertEquals("Eau de source", first["item"]["nameFr"].asText())
        assertEquals("Source A", first["item"]["brand"].asText())
        assertEquals("1500 mL", first["item"]["packSummary"].asText())
        assertTrue(first["item"]["imageUrl"].asText().startsWith("$library/$item/images/"))
        assertEquals(0, first["page"].asInt())
        assertEquals(2, first["limit"].asInt())
        assertTrue(first["hasMore"].asBoolean())
        assertFalse(second["hasMore"].asBoolean())
        assertEquals(listOf(offerAId, offerBId), first.offerIds())
        assertEquals(listOf(pausedOffer, soldOut), second.offerIds())
        assertTrue(comparison(item, page = 2, limit = 2)["offers"].isEmpty)
        assertEquals(first, comparison(item, page = 0, limit = 2))

        val rowA = first["offers"].first()
        val rowB = first["offers"].last()
        assertEquals("Boutique A", rowA["merchantName"].asText())
        assertEquals("Tokoin", rowA["area"].asText())
        assertTrue(rowA["canAcceptOrders"].asBoolean())
        assertFalse(second["offers"].first()["canAcceptOrders"].asBoolean())
        assertFalse(second["offers"].first()["outOfStock"].asBoolean())
        assertFalse(second["offers"].last()["canAcceptOrders"].asBoolean())
        assertTrue(second["offers"].last()["outOfStock"].asBoolean())
        val oldDetail = get("$publicProducts/$offerBId").confirmedJson()
        assertEquals(oldDetail["publicReference"], rowB["productPublicReference"])
        assertEquals(oldDetail["merchantReference"], rowB["merchantPublicReference"])
        rowB["productPublicReference"].asText().takeIf(String::isNotBlank)?.let { reference ->
            assertEquals(offerBId, get("$publicProducts/$reference").confirmedJson()["id"].asText())
        }

        val path = "$merchantProducts/$offerBId?merchantId=${shopB.id}"
        val patch = """{"basePriceCfa":325,"expectedRevision":${offerB["revision"].asLong()}}"""
        assertEquals(403, request("PATCH", path, mixedShop.token, patch).statusCode())
        request("PATCH", path, shopB.token, patch).confirmedJson()
        val updated = comparison(item)
        assertEquals(listOf(offerBId, offerAId, pausedOffer, soldOut), updated.offerIds())
        val chosen = updated["offers"].first()
        assertEquals(325, chosen["priceCfa"].asInt())
        assertEquals(350, updated["offers"][1]["priceCfa"].asInt())
        assertEquals(shopB.id, chosen["merchantId"].asText())

        val customer = token("compare-customer", RoleCode.CUSTOMER)
        val basket = request("PUT", "/api/cart/items", customer,
            """{"productId":"${chosen["productId"].asText()}","quantity":2}""").confirmedJson()
        assertEquals(650, basket["subtotalCfa"].asInt())
        val line = basket["items"].single()
        assertEquals(offerBId, line["product"]["id"].asText())
        assertEquals(shopB.id, line["product"]["merchantId"].asText())
        assertEquals(325, line["product"]["priceCfa"].asInt())
        assertEquals(2, line["quantity"].asInt())
    }

    @Test
    fun publishedPackCanHaveNoOffersAndNonpublicPacksDoNotResolve() {
        val empty = pack()
        val result = comparison(empty)
        assertEquals(empty, result["item"]["id"].asText())
        assertTrue(result["offers"].isEmpty)
        assertEquals(20, result["limit"].asInt())
        assertFalse(result["hasMore"].asBoolean())
        assertEquals(400, get("$library/$empty/offers?page=-1").statusCode())
        assertEquals(400, get("$library/$empty/offers?limit=101").statusCode())
        val retired = pack(status = "RETIRED")
        val draft = pack(status = "DRAFT")
        for (id in listOf(retired, draft, UUID.randomUUID().toString())) {
            assertEquals(404, get("$library/$id/offers").statusCode())
        }
    }

    private fun brand(name: String): String = brands.saveAndFlush(ProductLibraryBrand(UUID.randomUUID().toString(), name)).id

    private fun pack(
        brandId: String? = null,
        quantity: Int = 1500,
        count: Int = 1,
        type: String = "BOTTLE",
        status: String = "PUBLISHED",
    ): String {
        val id = UUID.randomUUID().toString()
        val mediaId = UUID.randomUUID().toString()
        val cover = ByteArrayOutputStream().also {
            ImageIO.write(BufferedImage(36, 20, BufferedImage.TYPE_INT_RGB), "jpeg", it)
        }.toByteArray()
        jdbc.update(
            """
            insert into product_library_items
            (id, family_id, category, subcategory, name, name_fr, brand_id, unbranded, pack_type, net_quantity, net_unit,
             pack_count, aliases, search_text, cover_image_id, status, revision)
            values (?, 'ref-water', 'grocery', 'beverages', 'Spring water', 'Eau de source', ?, ?, ?, ?, 'ML',
                    ?, '', 'spring water eau de source', ?, ?, 1)
            """.trimIndent(),
            id, brandId, brandId == null, type, quantity, count, mediaId, status,
        )
        jdbc.update(
            """
            insert into product_library_images (id, item_id, status, position, source, created_at, jpeg)
            values (?, ?, 'APPROVED', 0, 'Fixture cover', current_timestamp, ?)
            """.trimIndent(), mediaId, id, cover,
        )
        return id
    }

    private data class Shop(val id: String, val token: String)

    private fun shop(id: String, name: String): Shop {
        merchants.saveAndFlush(MerchantRecord(id, name = name))
        return Shop(id, token("$id-owner", RoleCode.MERCHANT_OWNER, id))
    }

    private fun offer(shop: Shop, item: String, price: Int, status: String = "ACTIVE", outOfStock: Boolean = false): JsonNode =
        request("POST", merchantProducts, shop.token, """{
            "merchantId":"${shop.id}","name":"Spring water","status":"$status","basePriceCfa":$price,
            "productLibraryItemId":"$item","outOfStock":$outOfStock
        }""").confirmedJson()

    private fun comparison(id: String, page: Int = 0, limit: Int = 20): JsonNode =
        get("$library/$id/offers?page=$page&limit=$limit").confirmedJson()

    private fun JsonNode.offerIds(): List<String> = get("offers").map { it["productId"].asText() }

    private fun token(id: String, role: RoleCode, merchant: String? = null): String {
        jdbc.ensureActiveFixtureActor(id, role)
        return jwt.generateAccessToken(UserSession(id, null, AuthProvider.EMAIL, setOf(role), setOfNotNull(merchant)))
    }

    private fun get(path: String): HttpResponse<String> = request("GET", path)

    private fun request(method: String, path: String, actor: String? = null, body: String? = null): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(URI("http://localhost:$port$path"))
        actor?.let { builder.header("Authorization", "Bearer $it") }
        body?.let { builder.header("Content-Type", "application/json") }
        builder.method(method, body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody())
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun HttpResponse<String>.confirmedJson(): JsonNode {
        assertEquals(200, statusCode(), body())
        return json.readTree(body())
    }
}
