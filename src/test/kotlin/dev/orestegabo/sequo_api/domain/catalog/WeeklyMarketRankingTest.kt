package dev.orestegabo.sequo_api.domain.catalog

import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.payment.KKIAPAY_SANDBOX_REFERENCE
import dev.orestegabo.sequo_api.domain.testaccess.TEST_ORDER_REFERENCE
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.annotation.Transactional

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Transactional
class WeeklyMarketRankingTest @Autowired constructor(
    private val ranking: WeeklyMarketRankingService,
    private val jdbc: JdbcTemplate,
) {
    @LocalServerPort
    private var port = 0
    private val now = Instant.parse("2026-10-25T13:00:00Z")
    private val windowStart = now.minus(Duration.ofDays(7))

    @Test
    fun ranksVisibleOffersByUnitsAndShopsByDistinctOrders() {
        merchant("ranking-a")
        val popular = product("ranking-a", "popular")
        val retired = product("ranking-a", "retired", "ARCHIVED")
        merchant("ranking-b")
        val large = product("ranking-b", "large")
        val tiedA = product("ranking-b", "tie-a")
        val tiedB = product("ranking-b", "tie-b")
        merchant("ranking-hidden", storefrontActive = false)
        val hidden = product("ranking-hidden", "hidden")
        merchant("ranking-inactive", status = "INACTIVE")
        val inactive = product("ranking-inactive", "inactive")
        merchant("ranking-sold-out")
        val soldOut = product("ranking-sold-out", "old", "INACTIVE")

        order("a", popular to 2, popular to 1, large to 6, deliveredAt = windowStart)
        order("b", popular to 1, retired to 7)
        order("c", tiedA to 4, tiedB to 4)
        order("d", retired to 1)
        order("hidden", hidden to 99, inactive to 99, soldOut to 99)

        val result = ranking.weeklyRanking(now)
        assertEquals(windowStart, result.windowStart)
        assertEquals(now, result.windowEndExclusive)
        assertEquals(
            listOf(WeeklyRankedMerchant("ranking-a", 12, 3), WeeklyRankedMerchant("ranking-b", 14, 2)),
            result.merchants,
        )
        assertEquals(
            listOf(
                WeeklyRankedProduct(large, 6, 1),
                WeeklyRankedProduct(popular, 4, 2),
                WeeklyRankedProduct(tiedA, 4, 1),
                WeeklyRankedProduct(tiedB, 4, 1),
            ),
            result.products,
        )
    }

    @Test
    fun excludesUnsettledUndeliveredAndSyntheticSalesOutsideOrInsideTheWindow() {
        merchant("ranking-c")
        val item = product("ranking-c", "offer")
        order("before", item to 50, deliveredAt = windowStart.minusSeconds(1))
        order("at-end", item to 50, deliveredAt = now)
        order("future", item to 50, deliveredAt = now.plusSeconds(1))
        order("pending", item to 50, paymentStatus = "Pending")
        order("undelivered", item to 50, status = "ACCEPTED_FOR_FULFILLMENT", deliveredAt = null)
        order("cancelled", item to 50, status = "CANCELLED")
        order("return", item to 50, status = "RETURN_REQUESTED")
        order("refunded", item to 50, status = "REFUNDED")
        order("unpaid", item to 50, total = 0)
        order("manual-test", item to 50, paymentReference = TEST_ORDER_REFERENCE + "example")
        order("sandbox", item to 50, paymentReference = KKIAPAY_SANDBOX_REFERENCE + "example")
        order("online-demo", item to 50, providerReference = "DEMO:example")
        order("local-fixture", item to 50, providerReference = "LOCAL_FIXTURE:example")

        assertTrue(ranking.weeklyRanking(now).merchants.isEmpty())
        assertTrue(ranking.weeklyRanking(now).products.isEmpty())
        order("real", item to 2, providerReference = null)
        val rankingWithSale = ranking.weeklyRanking(now)
        assertEquals(listOf(WeeklyRankedMerchant("ranking-c", 2, 1)), rankingWithSale.merchants)
        assertEquals(listOf(WeeklyRankedProduct(item, 2, 1)), rankingWithSale.products)
    }

    @Test
    fun limitsBothListsAndUsesIdsToBreakTies() {
        for (index in 21 downTo 1) {
            val id = "ranking-limit-" + index.toString().padStart(2, '0')
            merchant(id)
            order(id, product(id, "offer") to 1)
        }

        val result = ranking.weeklyRanking(now)
        assertEquals(20, result.merchants.size)
        assertEquals(20, result.products.size)
        assertEquals("ranking-limit-01", result.merchants.first().merchantId)
        assertEquals("ranking-limit-20", result.merchants.last().merchantId)
        assertEquals("ranking-limit-20:offer", result.products.last().productId)
    }

    @Test
    fun endpointIsAnonymousAndReturnsOnlyAggregateListsAndWindow() {
        val response = HttpClient.newHttpClient().send(
            HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/catalog/weekly-ranking")).build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        assertEquals(200, response.statusCode(), response.body())
        val body = ObjectMapper().readTree(response.body())
        assertEquals(setOf("merchants", "products", "windowStart", "windowEndExclusive"), body.fieldNames().asSequence().toSet())
        assertTrue(body["merchants"].isArray)
        assertTrue(body["products"].isArray)
    }

    private fun merchant(id: String, status: String = "ACTIVE", storefrontActive: Boolean? = null) {
        jdbc.update(
            """insert into merchants (id, name, status, commission_rate_bps, created_at, updated_at, version)
                values (?, ?, ?, 1500, current_timestamp, current_timestamp, 0)""",
            id, id, status,
        )
        if (storefrontActive != null) {
            jdbc.update(
                """insert into merchant_storefronts (merchant_id, active, sort_order, created_at, updated_at, version)
                    values (?, ?, 0, current_timestamp, current_timestamp, 0)""",
                id, storefrontActive,
            )
        }
    }

    private fun product(merchant: String, name: String, status: String = "ACTIVE"): String {
        val id = "$merchant:$name"
        jdbc.update(
            """insert into products
                (id, merchant_id, name, status, kind, base_price_cfa, bargaining_enabled, camera_verified,
                 photo_required, bulky, out_of_stock, sort_order, created_at, updated_at, version)
                values (?, ?, ?, ?, 'GenericSealedItem', 100, false, false, false, false,
                        false, 0, current_timestamp, current_timestamp, 0)""",
            id, merchant, name, status,
        )
        return id
    }

    private fun order(
        name: String,
        vararg lines: Pair<String, Int>,
        deliveredAt: Instant? = now.minusSeconds(1),
        status: String = "DELIVERED",
        paymentStatus: String = "Validated",
        paymentReference: String = "checkout:$name",
        providerReference: String? = "wallet:$name",
        total: Int = lines.sumOf { it.second } * 100,
    ) {
        val id = "weekly-ranking-order-$name"
        jdbc.update(
            """insert into customer_orders
                (id, checkout_id, customer_id, service_level, route, fulfillment_priority, requires_consolidation,
                 customer_facing_status, item_subtotal_cfa, delivery_fee_cfa, total_cfa, payment_provider,
                 payment_reference, provider_reference, payment_status, order_status, delivered_at,
                 created_at, updated_at, version)
                values (?, ?, 'ranking-customer', 'Regular', 'FastDelivery', 'Standard', false,
                        'Fixture', ?, 0, ?, 'wallet', ?, ?, ?, ?, ?, current_timestamp, current_timestamp, 0)""",
            id, "checkout-$id", lines.sumOf { it.second } * 100, total, paymentReference, providerReference,
            paymentStatus, status, deliveredAt?.atOffset(ZoneOffset.UTC),
        )
        lines.forEachIndexed { index, (product, quantity) ->
            val seller = product.substringBefore(':')
            jdbc.update(
                """insert into customer_order_lines
                    (id, order_id, product_id, seller_id, seller_name, product_name, category, quantity,
                     unit_price_cfa, effective_unit_price_cfa, line_total_cfa, photo_evidence_type, line_index, created_at)
                    values (?, ?, ?, ?, ?, ?, 'GenericSealedItem', ?, 100, 100, ?,
                            'GENERIC_CATALOG_IMAGE', ?, current_timestamp)""",
                "$id:$index", id, product, seller, seller, product, quantity, quantity * 100, index,
            )
        }
    }
}
