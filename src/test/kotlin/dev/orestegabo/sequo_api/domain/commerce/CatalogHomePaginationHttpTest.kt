package dev.orestegabo.sequo_api.domain.commerce

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.catalog.CatalogProductStatus
import dev.orestegabo.sequo_api.domain.catalog.ProductRecord
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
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

    private fun request(parameters: String): HttpResponse<String> = client.send(
        HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/catalog/home$parameters")).build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    private fun get(parameters: String): JsonNode = request(parameters).let { response ->
        assertEquals(200, response.statusCode(), response.body())
        json.readTree(response.body())
    }

    private fun JsonNode.productIds(): List<String> = this["products"].map { it["id"].asText() }
}
