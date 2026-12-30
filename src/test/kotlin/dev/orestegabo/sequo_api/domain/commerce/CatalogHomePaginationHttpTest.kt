package dev.orestegabo.sequo_api.domain.commerce

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.catalog.CatalogProductStatus
import dev.orestegabo.sequo_api.domain.catalog.ProductRecord
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import dev.orestegabo.sequo_api.domain.testaccess.TestOrderPolicy
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.mock.env.MockEnvironment

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CatalogHomePaginationHttpTest @Autowired constructor(
    private val categories: CatalogCategoryRepository,
    private val merchants: CommerceMerchantRepository,
    private val storefronts: MerchantStorefrontRepository,
    private val products: CommerceProductRepository,
    private val promotions: CatalogPromotionRepository,
) {
    @LocalServerPort private var port = 0
    private val client = HttpClient.newHttpClient()
    private val json = ObjectMapper()

    @Test
    fun pagesPublishedOffersWithStableOrderingAndKeepsTheLegacyHomeResponse() {
        val category = "page-fixture"
        val shopId = "page-fixture-shop"
        val hiddenShopId = "page-fixture-hidden-shop"
        val otherShopId = "page-fixture-other-shop"
        categories.saveAndFlush(CatalogCategoryRecord(category, "Example Category", "Fixtures", "#000000", 900))
        merchants.saveAllAndFlush(listOf(
            MerchantRecord(id = shopId, name = "Fixture shop"),
            MerchantRecord(id = hiddenShopId, name = "Hidden fixture shop"),
            MerchantRecord(id = otherShopId, name = "Other fixture shop"),
        ))
        storefronts.saveAndFlush(MerchantStorefrontRecord(merchantId = hiddenShopId, active = false))
        products.saveAllAndFlush(listOf(
            offer("plain-1", category, shopId),
            offer("plain-2", category, shopId),
            offer("plain-3", category, shopId),
            offer("sale", category, shopId, discount = true),
            offer("last", category, shopId, order = 1),
            offer("other-shop", category, otherShopId, order = 2),
            offer("other-type", category, shopId, subcategory = "Another type", order = 3),
            offer("hidden", category, hiddenShopId),
            offer("merchantless", category, null),
            offer("archived", category, shopId, status = CatalogProductStatus.ARCHIVED),
        ))
        promotions.saveAndFlush(CatalogPromotionRecord("page-fixture-promo", "Offer", "Last product", "Today", "last", sortOrder = 0))

        val legacy = get("?category=$category")
        val legacyShop = legacy["merchants"].single { it["id"].asText() == shopId }
        assertTrue(legacyShop["products"].size() > 2)
        assertFalse(legacy.has("productPage"))
        assertFalse(legacy.has("preview"))
        assertTrue(legacy.productIds().contains("merchantless"))

        val first = get("?category=$category&subcategory=Type&limit=2")
        assertEquals(listOf("sale", "plain-1"), first.productIds())
        assertEquals(6, first["productPage"]["total"].asInt())
        assertEquals(2, first["productPage"]["nextOffset"].asInt())
        assertEquals(shopId, first["merchants"].single()["id"].asText())
        assertTrue(first["merchants"].single()["products"].isEmpty)
        assertTrue(first["categories"].any { it["key"].asText() == category })

        val second = get("?category=$category&subcategory=Type&limit=2&offset=2")
        assertEquals(listOf("plain-2", "plain-3"), second.productIds())
        val last = get("?category=$category&subcategory=Type&limit=2&offset=4")
        assertEquals(listOf("last", "other-shop"), last.productIds())
        assertTrue(last["productPage"]["nextOffset"].isNull)
        assertTrue(get("?category=$category&limit=2&offset=2147483647").productIds().isEmpty())

        val merchantReference = legacyShop["publicReference"].asText()
        val shopPage = get("?merchantId=$merchantReference&limit=2")
        assertEquals(listOf("plain-1", "plain-2"), shopPage.productIds())
        assertEquals(6, shopPage["productPage"]["total"].asInt())

        val preview = get("?category=$category&preview=true")
        assertTrue(preview["preview"].asBoolean())
        assertFalse(preview.has("productPage"))
        assertEquals(listOf("sale", "plain-1", "plain-2", "plain-3", "last"), preview.productIds())
        assertEquals("last", preview["promotions"].single()["productId"].asText())
    }

    @Test
    fun validatesPageParameters() {
        for (parameters in listOf("?limit=0", "?limit=101", "?limit=2&offset=-1", "?offset=1", "?limit=2&preview=true", "?merchantId=example")) {
            assertEquals(400, request(parameters).statusCode(), parameters)
        }
    }

    @Test
    fun keepsTestOffersOutsidePublicCatalogAndCounts() {
        val category = "public-test-separation"
        val shopId = "public-test-separation-shop"
        val seedShopId = "demo-v1-shop-mode"
        val namedTestShopId = "public-test-separation-named-shop"
        val real = offer("real-public-offer", category, shopId)
        val sample = offer("demo-v1-mode-01", category, seedShopId)
        val labelled = offer("marked-test-offer", category, shopId).apply { name = "[TEST] Offer" }
        val namedShopOffer = offer("named-test-shop-offer", category, namedTestShopId)
        merchants.saveAllAndFlush(listOf(
            MerchantRecord(id = shopId, name = "Seller"),
            MerchantRecord(id = seedShopId, name = "Imported sample shop"),
            MerchantRecord(id = namedTestShopId, name = "[test] Shop"),
        ))
        products.saveAllAndFlush(listOf(real, sample, labelled, namedShopOffer))
        promotions.saveAndFlush(CatalogPromotionRecord("hidden-sample-promo", "Offer", "Sample", "Today", sample.id, sortOrder = 0))

        assertEquals(listOf(real.id), get("?category=$category").productIds())
        val preview = get("?category=$category&preview=true")
        assertEquals(listOf(real.id), preview.productIds())
        assertTrue(preview["promotions"].isEmpty)
        val page = get("?category=$category&limit=1")
        assertEquals(listOf(real.id), page.productIds())
        assertEquals(1, page["productPage"]["total"].asInt())
        assertTrue(page["productPage"]["nextOffset"].isNull)
        assertEquals(listOf(real.id), json.readTree(catalogRequest("/products?category=$category").body()).map { it["id"].asText() })
        assertTrue(json.readTree(catalogRequest("/products/${real.id}/related").body()).isEmpty)
        for (excluded in listOf(sample, labelled, namedShopOffer)) {
            assertEquals(404, catalogRequest("/products/${excluded.id}").statusCode())
        }
        assertEquals(404, catalogRequest("/merchants/$seedShopId").statusCode())
        val storefront = json.readTree(catalogRequest("/merchants/$shopId").body())
        assertEquals(listOf(real.id), storefront.productIds())

        val prod = MockEnvironment().apply { setActiveProfiles("prod") }
        val sandbox = MockEnvironment().apply { setActiveProfiles("test") }
        assertFalse(CatalogPublication(merchants, storefronts, prod, TestOrderPolicy(true)).visible(sample))
        assertTrue(CatalogPublication(merchants, storefronts, sandbox, TestOrderPolicy(true)).visible(sample))
    }

    @Test
    fun doesNotClaimCameraVerificationForUnbackedSeedMetadata() {
        val category = "sample-media"
        val shopId = "sample-media-shop"
        val item = offer("unbacked-camera-offer", category, shopId).apply {
            imageUrl = "/api/catalog/products/$id/image"
            cameraVerified = true
            capturedAtLabel = "Taken today"
        }
        merchants.saveAndFlush(MerchantRecord(id = shopId, name = "Seller"))
        products.saveAndFlush(item)

        val displayed = json.readTree(catalogRequest("/products/${item.id}").body())
        assertFalse(displayed["cameraVerified"].asBoolean())
        assertTrue(displayed.path("capturedAtLabel").isMissingNode || displayed.path("capturedAtLabel").isNull)
    }

    private fun offer(
        id: String,
        category: String,
        merchantId: String?,
        discount: Boolean = false,
        order: Int = 0,
        subcategory: String = "Type",
        status: CatalogProductStatus = CatalogProductStatus.ACTIVE,
    ) = ProductRecord(
        id = id,
        name = id,
        merchantId = merchantId,
        category = category,
        subcategory = subcategory,
        status = status,
        basePriceCfa = 1000,
        originalPriceCfa = if (discount) 2000 else null,
        sortOrder = order,
        createdAt = Instant.parse("2026-01-01T00:00:00Z"),
    )

    private fun request(parameters: String): HttpResponse<String> = catalogRequest("/home$parameters")

    private fun catalogRequest(path: String): HttpResponse<String> = client.send(
        HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/catalog$path")).build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    private fun get(parameters: String): JsonNode = request(parameters).let { response ->
        assertEquals(200, response.statusCode(), response.body())
        json.readTree(response.body())
    }

    private fun JsonNode.productIds(): List<String> = this["products"].map { it["id"].asText() }
}
