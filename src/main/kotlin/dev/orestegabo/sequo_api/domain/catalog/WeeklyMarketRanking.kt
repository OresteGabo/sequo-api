package dev.orestegabo.sequo_api.domain.catalog

import dev.orestegabo.sequo_api.domain.order.CustomerOrderStatus
import dev.orestegabo.sequo_api.domain.payment.KKIAPAY_SANDBOX_REFERENCE
import dev.orestegabo.sequo_api.domain.payment.PaymentValidationStatus
import dev.orestegabo.sequo_api.domain.testaccess.TEST_ORDER_REFERENCE
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

data class WeeklyRankedMerchant(val merchantId: String, val unitsSold: Long, val completedOrders: Long)

data class WeeklyRankedProduct(val productId: String, val unitsSold: Long, val completedOrders: Long)

data class WeeklyMarketRanking(
    val windowStart: Instant,
    val windowEndExclusive: Instant,
    val merchants: List<WeeklyRankedMerchant>,
    val products: List<WeeklyRankedProduct>,
)

@RestController
class WeeklyMarketRankingController(private val ranking: WeeklyMarketRankingService) {
    @GetMapping("/api/catalog/weekly-ranking")
    fun weeklyRanking(): WeeklyMarketRanking = ranking.weeklyRanking(Instant.now())
}

@Service
class WeeklyMarketRankingService(private val jdbc: NamedParameterJdbcTemplate) {
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun weeklyRanking(windowEndExclusive: Instant): WeeklyMarketRanking {
        val windowStart = windowEndExclusive.minus(Duration.ofDays(7))
        val parameters = MapSqlParameterSource()
            .addValue("windowStart", windowStart.atOffset(ZoneOffset.UTC))
            .addValue("windowEnd", windowEndExclusive.atOffset(ZoneOffset.UTC))
            .addValue("delivered", CustomerOrderStatus.DELIVERED.name)
            .addValue("validated", PaymentValidationStatus.Validated.name)
            .addValue("activeProduct", CatalogProductStatus.ACTIVE.name)
            .addValue("testPrefix", TEST_ORDER_REFERENCE)
            .addValue("sandboxPrefix", KKIAPAY_SANDBOX_REFERENCE)
            .addValue("maxResults", 20)
        val merchants = jdbc.query(merchantRanking, parameters) { row, _ ->
            WeeklyRankedMerchant(
                row.getString("seller_id"),
                row.getLong("units_sold"),
                row.getLong("completed_orders"),
            )
        }
        val products = jdbc.query(productRanking, parameters) { row, _ ->
            WeeklyRankedProduct(
                row.getString("product_id"),
                row.getLong("units_sold"),
                row.getLong("completed_orders"),
            )
        }
        return WeeklyMarketRanking(windowStart, windowEndExclusive, merchants, products)
    }

    private companion object {
        val paidOrderLines = """
            with paid_order_lines as (
                select l.order_id, l.seller_id, l.product_id, l.quantity
                from customer_orders o
                join customer_order_lines l on l.order_id = o.id
                join merchants m on m.id = l.seller_id and m.status = 'ACTIVE'
                left join merchant_storefronts s on s.merchant_id = m.id
                where o.order_status = :delivered and o.payment_status = :validated and o.total_cfa > 0
                  and o.delivered_at >= :windowStart and o.delivered_at < :windowEnd
                  and (s.merchant_id is null or s.active)
                  and not exists (
                      select 1
                      from (values (cast(:testPrefix as varchar)), (cast(:sandboxPrefix as varchar)),
                                   ('DEMO:'), ('LOCAL_FIXTURE:')) as excluded(prefix)
                      where left(o.payment_reference, length(excluded.prefix)) = excluded.prefix
                         or left(o.provider_reference, length(excluded.prefix)) = excluded.prefix
                  )
            )
        """.trimIndent()

        // A shop retains its completed sales even if a sold item has since gone off sale.
        val merchantRanking = paidOrderLines + "\n" + """
            select l.seller_id, sum(l.quantity) as units_sold, count(distinct l.order_id) as completed_orders
            from paid_order_lines l
            where exists (
                select 1 from products p where p.merchant_id = l.seller_id and p.status = :activeProduct
            )
            group by l.seller_id
            order by completed_orders desc, units_sold desc, l.seller_id
            limit :maxResults
        """.trimIndent()

        val productRanking = paidOrderLines + "\n" + """
            select l.product_id, sum(l.quantity) as units_sold, count(distinct l.order_id) as completed_orders
            from paid_order_lines l
            join products p on p.id = l.product_id and p.merchant_id = l.seller_id and p.status = :activeProduct
            group by l.product_id
            order by units_sold desc, completed_orders desc, l.product_id
            limit :maxResults
        """.trimIndent()
    }
}
