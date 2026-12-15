package dev.orestegabo.sequo_api.domain.admin

import com.fasterxml.jackson.annotation.JsonUnwrapped
import dev.orestegabo.sequo.reference.HumanReference
import dev.orestegabo.sequo.reference.PublicReferenceKind
import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.api.requireApiInput
import dev.orestegabo.sequo_api.domain.delivery.MerchantResponseDeadlineService
import dev.orestegabo.sequo_api.domain.delivery.MerchantSubOrder
import dev.orestegabo.sequo_api.domain.delivery.MerchantSubOrderStatus
import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecord
import dev.orestegabo.sequo_api.domain.order.CustomerOrderStatus
import dev.orestegabo.sequo_api.domain.reference.PublicReferenceRecord
import dev.orestegabo.sequo_api.domain.reference.PublicReferenceRegistry
import jakarta.persistence.EntityManager
import java.time.Instant
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

enum class AdminOrderQueueView { ALL, PENDING, ATTENTION }

enum class AdminOrderQueueReason { MERCHANT_RESPONSE, PREPARATION, MERCHANT_REVIEW, DELIVERY_PROBLEM, RELAY_PROBLEM }

data class AdminOrderQueueSignal(val reason: AdminOrderQueueReason, val since: Instant, val dueAt: Instant? = null)

data class AdminOrderQueueRow(
    @get:JsonUnwrapped val order: AdminOrderDto,
    val publicReference: String?,
    val customerReference: String?,
    val queueSignals: List<AdminOrderQueueSignal>,
)

data class AdminOrderQueuePage(
    val rows: List<AdminOrderQueueRow>,
    val page: Int,
    val pageSize: Int,
    val total: Long,
    val pendingCount: Long,
    val attentionCount: Long,
    val evaluatedAt: Instant,
    val nextDeadlineAt: Instant?,
)

data class AdminOrderQueueIncident(val orderId: String, val since: Instant)

private const val PAGE_SIZE = 50
private const val MAX_PAGE = (Int.MAX_VALUE / PAGE_SIZE) - 1
private const val OPEN_ORDER = "o.orderStatus = ACCEPTED_FOR_FULFILLMENT"
private const val RESPONSE_DUE = "coalesce(part.responseDeadlineAt, part.sellerResponseDueAt)"
private const val RESPONSE_PENDING = "part.status = MERCHANT_PENDING"
private const val PACKING_PENDING = "part.status in (ACCEPTED, PREPARING)"
private const val RESPONSE_REVIEW = "part.responseDisposition = '" + MerchantResponseDeadlineService.OPERATIONS_REVIEW_REQUIRED + "'"
private const val CANCELLATION_REVIEW = """
    cancellation.outcome = REVIEW_REQUESTED and not exists (
        select 1 from MerchantCancellationReviewRecord resolution where resolution.operationId = cancellation.id
    )
"""
private const val DELIVERY_PROBLEM = "mission.status = PROBLEM_REPORTED"
private const val RELAY_PROBLEM = "parcel.returnId is null and parcel.status in (Delayed, ReturnToSellerReview, Problem)"
private const val NEEDS_ATTENTION = """
    exists (
        select 1 from MerchantSubOrder part where part.orderId = o.id and (
            ($RESPONSE_PENDING and $RESPONSE_DUE <= :evaluatedAt) or
            ($PACKING_PENDING and part.packingDueAt <= :evaluatedAt) or $RESPONSE_REVIEW
        )
    ) or exists (
        select 1 from MerchantCancellationRecord cancellation where cancellation.orderId = o.id and $CANCELLATION_REVIEW
    ) or exists (
        select 1 from DeliveryMission mission where mission.orderId = o.id and $DELIVERY_PROBLEM
    ) or exists (
        select 1 from RelayParcelRecord parcel where parcel.orderId = o.id and $RELAY_PROBLEM
    )
"""
private const val SEARCH_ORDERS = "lower(o.id) = :term or lower(o.customerId) = :term or o.id = :orderId or o.customerId = :customerId"
private const val SEARCH_PUBLIC_REFERENCES = """
    exists (
        select 1 from PublicReferenceRecord ref where (
            (ref.kind = 'ORDER' and ref.internalId = o.id) or (ref.kind = 'USER' and ref.internalId = o.customerId)
        ) and replace(lower(ref.publicReference), '-', '') like :referencePart escape '!'
    )
"""

@Service
class AdminOrderQueueService(
    private val entities: EntityManager,
    private val references: PublicReferenceRegistry,
) {
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun page(view: AdminOrderQueueView, page: Int, search: String?, evaluatedAt: Instant = Instant.now()): AdminOrderQueuePage {
        requireApiInput(page in 0..MAX_PAGE) { "page is outside the supported range." }
        val term = ApiInputPolicy.optionalShortText(search, "q", 160)
        val filters = when (view) {
            AdminOrderQueueView.ALL -> "1 = 1"
            AdminOrderQueueView.PENDING -> "$OPEN_ORDER and not ($NEEDS_ATTENTION)"
            AdminOrderQueueView.ATTENTION -> "$OPEN_ORDER and ($NEEDS_ATTENTION)"
        }
        val partial = term?.takeIf { HumanReference.kind(it) == null }
            ?.filterNot { it == ' ' || it == '-' }?.takeIf { it.length in 1..HumanReference.SYMBOL_COUNT }
        val where = when {
            term == null -> filters
            partial == null -> "$filters and ($SEARCH_ORDERS)"
            else -> "$filters and ($SEARCH_ORDERS or $SEARCH_PUBLIC_REFERENCES)"
        }
        val sort = if (view == AdminOrderQueueView.ALL) "o.createdAt desc, o.id" else "o.createdAt asc, o.id"
        val parameters = buildMap {
            if (view != AdminOrderQueueView.ALL) put("evaluatedAt", evaluatedAt)
            if (term != null) {
                put("term", term.lowercase())
                put("orderId", references.resolve(PublicReferenceKind.ORDER, term))
                put("customerId", references.resolve(PublicReferenceKind.USER, term))
            }
            if (partial != null) {
                val escaped = partial.lowercase().replace("!", "!!").replace("%", "!%").replace("_", "!_")
                put("referencePart", "%$escaped%")
            }
        }
        val rows = query("select o from CustomerOrderRecord o where $where order by $sort", CustomerOrderRecord::class.java, parameters)
            .setFirstResult(page * PAGE_SIZE).setMaxResults(PAGE_SIZE).resultList
        val openCount = count(OPEN_ORDER)
        val attentionCount = count("$OPEN_ORDER and ($NEEDS_ATTENTION)", mapOf("evaluatedAt" to evaluatedAt))
        val pendingCount = openCount - attentionCount
        val total = if (term != null) count(where, parameters) else when (view) {
            AdminOrderQueueView.ALL -> count(where)
            AdminOrderQueueView.PENDING -> pendingCount
            AdminOrderQueueView.ATTENTION -> attentionCount
        }

        val signals = signals(rows.filter { it.orderStatus == CustomerOrderStatus.ACCEPTED_FOR_FULFILLMENT }.map { it.id })
        val orderReferences = referencesFor(PublicReferenceKind.ORDER, rows.map { it.id })
        val customerReferences = referencesFor(PublicReferenceKind.USER, rows.map { it.customerId })
        return AdminOrderQueuePage(rows.map { row ->
            AdminOrderQueueRow(row.toAdminDto(), orderReferences[row.id], customerReferences[row.customerId], signals[row.id].orEmpty())
        }, page, PAGE_SIZE, total, pendingCount, attentionCount, evaluatedAt, nextDeadline(evaluatedAt))
    }

    private fun count(where: String, parameters: Map<String, Any?> = emptyMap()): Long =
        query("select count(o) from CustomerOrderRecord o where $where", Long::class.javaObjectType, parameters).singleResult

    private fun nextDeadline(at: Instant): Instant? = listOfNotNull(
        nextDeadlineFor(RESPONSE_DUE, RESPONSE_PENDING, at),
        nextDeadlineFor("part.packingDueAt", PACKING_PENDING, at),
    ).minOrNull()

    private fun nextDeadlineFor(field: String, pending: String, at: Instant): Instant? =
        query("""
            select min($field) from MerchantSubOrder part join part.order o
            where $OPEN_ORDER and $pending and $field > :at
        """.trimIndent(), Instant::class.java, mapOf("at" to at)).singleResult

    private fun signals(orderIds: List<String>): Map<String, List<AdminOrderQueueSignal>> {
        if (orderIds.isEmpty()) return emptyMap()
        val byOrder = mutableMapOf<String, MutableList<AdminOrderQueueSignal>>()
        val parameters = mapOf("orderIds" to orderIds)
        val merchantParts = query("""
            select part from MerchantSubOrder part where part.orderId in :orderIds
            and ($RESPONSE_PENDING or $PACKING_PENDING or $RESPONSE_REVIEW)
        """.trimIndent(), MerchantSubOrder::class.java, parameters).resultList
        merchantParts.forEach { part ->
            val signals = byOrder.getOrPut(part.orderId, ::mutableListOf)
            when (part.status) {
                MerchantSubOrderStatus.MERCHANT_PENDING -> signals.add(
                    AdminOrderQueueSignal(AdminOrderQueueReason.MERCHANT_RESPONSE, part.createdAt, part.responseDeadlineAt ?: part.sellerResponseDueAt),
                )
                MerchantSubOrderStatus.ACCEPTED, MerchantSubOrderStatus.PREPARING -> signals.add(
                    AdminOrderQueueSignal(AdminOrderQueueReason.PREPARATION, part.preparingAt ?: part.acceptedAt ?: part.createdAt, part.packingDueAt),
                )
                else -> Unit
            }
            if (part.responseDisposition == MerchantResponseDeadlineService.OPERATIONS_REVIEW_REQUIRED) {
                signals.add(AdminOrderQueueSignal(AdminOrderQueueReason.MERCHANT_REVIEW, part.responseExpiredAt ?: part.updatedAt))
            }
        }
        incidents("MerchantCancellationRecord", "cancellation", "createdAt", CANCELLATION_REVIEW, parameters)
            .forEach { byOrder.getOrPut(it.orderId, ::mutableListOf).add(AdminOrderQueueSignal(AdminOrderQueueReason.MERCHANT_REVIEW, it.since)) }
        incidents("DeliveryMission", "mission", "updatedAt", DELIVERY_PROBLEM, parameters)
            .forEach { byOrder.getOrPut(it.orderId, ::mutableListOf).add(AdminOrderQueueSignal(AdminOrderQueueReason.DELIVERY_PROBLEM, it.since)) }
        relayIncidents(parameters)
            .forEach { byOrder.getOrPut(it.orderId, ::mutableListOf).add(AdminOrderQueueSignal(AdminOrderQueueReason.RELAY_PROBLEM, it.since)) }

        // A multi-merchant order is a single work item. Keep the earliest deadline for each stage.
        return byOrder.mapValues { (_, signals) ->
            signals.groupBy(AdminOrderQueueSignal::reason).values.map { reasonSignals ->
                reasonSignals.minWith(compareBy({ it.dueAt ?: Instant.MAX }, { it.since }))
            }
        }
    }

    private fun incidents(entity: String, alias: String, timestamp: String, condition: String, parameters: Map<String, Any?>) =
        query("""
            select $alias.orderId, min($alias.$timestamp) from $entity $alias
            where $alias.orderId in :orderIds and ($condition) group by $alias.orderId
        """.trimIndent(), AdminOrderQueueIncident::class.java, parameters).resultList

    private fun relayIncidents(parameters: Map<String, Any?>) =
        query("""
            select parcel.orderId, coalesce(max(event.createdAt), parcel.updatedAt)
            from RelayParcelRecord parcel
            left join RelayCustodyEventRecord event on event.relayParcelId = parcel.id and (
                (parcel.status = Delayed and event.type = Delay) or
                (parcel.status = ReturnToSellerReview and event.type = Review) or
                (parcel.status = Problem and event.type = Problem)
            )
            where parcel.orderId in :orderIds and ($RELAY_PROBLEM)
            group by parcel.id, parcel.orderId, parcel.updatedAt
        """.trimIndent(), AdminOrderQueueIncident::class.java, parameters).resultList

    private fun referencesFor(kind: PublicReferenceKind, ids: List<String>): Map<String, String> {
        if (ids.isEmpty()) return emptyMap()
        return query(
            "select ref from PublicReferenceRecord ref where ref.kind = :kind and ref.internalId in :ids",
            PublicReferenceRecord::class.java,
            mapOf("kind" to kind.name, "ids" to ids.distinct()),
        ).resultList.associate { it.internalId to it.publicReference }
    }

    private fun <T> query(hql: String, resultType: Class<T>, parameters: Map<String, Any?>) =
        entities.createQuery(hql, resultType).apply { parameters.forEach { (name, value) -> setParameter(name, value) } }
}

@RestController
class AdminOrderQueueController(private val service: AdminOrderQueueService) {
    @GetMapping("/api/admin/web/orders/queue")
    fun queue(
        authentication: Authentication?,
        @RequestParam(defaultValue = "all") view: String,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(required = false) q: String?,
    ): ResponseEntity<Any> = adminControlRead(authentication) {
        val queue = when (view.lowercase()) {
            "all" -> AdminOrderQueueView.ALL
            "pending" -> AdminOrderQueueView.PENDING
            "attention" -> AdminOrderQueueView.ATTENTION
            else -> null
        }
        requireApiInput(queue != null) { "view must be all, pending or attention." }
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.page(requireNotNull(queue), page, q))
    }
}
