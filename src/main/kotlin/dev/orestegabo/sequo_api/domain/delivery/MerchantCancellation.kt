package dev.orestegabo.sequo_api.domain.delivery

import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.domain.auth.AccountAccessPolicy
import dev.orestegabo.sequo_api.domain.auth.MerchantMembershipRepository
import dev.orestegabo.sequo_api.domain.notification.NotificationEventType
import dev.orestegabo.sequo_api.domain.notification.NotificationWorkflowEvent
import dev.orestegabo.sequo_api.domain.order.CustomerOrderEventRecord
import dev.orestegabo.sequo_api.domain.order.CustomerOrderEventRecordRepository
import dev.orestegabo.sequo_api.domain.order.CustomerOrderEventType
import dev.orestegabo.sequo_api.domain.order.CustomerOrderLineRecordRepository
import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecord
import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecordRepository
import dev.orestegabo.sequo_api.domain.order.CustomerOrderStatus
import dev.orestegabo.sequo_api.domain.order.OrderRoute
import dev.orestegabo.sequo_api.domain.payment.PaymentValidationStatus
import dev.orestegabo.sequo_api.domain.settlement.DeliverySettlementRecordRepository
import dev.orestegabo.sequo_api.domain.settlement.MerchantPayoutAccrualRecordRepository
import dev.orestegabo.sequo_api.domain.subscription.DeliveryBenefitsService
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.Table
import jakarta.persistence.UniqueConstraint
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import org.springframework.context.ApplicationEventPublisher
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

enum class MerchantCancellationAction { CANCEL, REQUEST_REVIEW, NONE }

enum class MerchantCancellationOutcome { CANCELLED, REVIEW_REQUESTED }

data class MerchantCancellationEligibility(val action: MerchantCancellationAction, val reasonCode: String? = null)

data class MerchantCancellationOperationDto(
    val id: String,
    val orderId: String,
    val subOrderId: String,
    val merchantId: String,
    val action: MerchantCancellationAction,
    val outcome: MerchantCancellationOutcome,
    val actorUserId: String,
    val reason: String,
    val idempotencyKey: String,
    val createdAt: Instant,
    val paymentStatus: PaymentValidationStatus = PaymentValidationStatus.Validated,
    val refundExecuted: Boolean = false,
)

data class MerchantCancellationOperationsSummary(
    val id: String,
    val orderId: String,
    val subOrderId: String,
    val merchantId: String,
    val outcome: MerchantCancellationOutcome,
    val createdAt: Instant,
)

class MerchantCancellationFailure(val status: HttpStatus, val code: String, message: String) : RuntimeException(message)

@Entity
@Table(
    name = "merchant_cancellation_operations",
    uniqueConstraints = [
        UniqueConstraint(name = "uq_merchant_cancellation_sub_order", columnNames = ["sub_order_id"]),
        UniqueConstraint(name = "uq_merchant_cancellation_retry", columnNames = ["merchant_id", "idempotency_key"]),
    ],
)
class MerchantCancellationRecord(
    @Id val id: String,
    @Column(name = "order_id", nullable = false) val orderId: String,
    @Column(name = "sub_order_id", nullable = false) val subOrderId: String,
    @Column(name = "merchant_id", nullable = false) val merchantId: String,
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 32) val action: MerchantCancellationAction,
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 32) val outcome: MerchantCancellationOutcome,
    @Column(name = "actor_user_id", nullable = false) val actorUserId: String,
    @Column(nullable = false) val reason: String,
    @Column(name = "idempotency_key", nullable = false, length = 128) val idempotencyKey: String,
    @Column(name = "created_at", nullable = false) val createdAt: Instant,
) {
    fun toDto() = MerchantCancellationOperationDto(
        id, orderId, subOrderId, merchantId, action, outcome, actorUserId, reason, idempotencyKey, createdAt,
    )
}

interface MerchantCancellationRepository : JpaRepository<MerchantCancellationRecord, String> {
    fun findBySubOrderIdAndMerchantIdOrderByCreatedAtAsc(subOrderId: String, merchantId: String): List<MerchantCancellationRecord>
    fun findBySubOrderId(subOrderId: String): MerchantCancellationRecord?
    fun findByMerchantIdAndIdempotencyKey(merchantId: String, idempotencyKey: String): MerchantCancellationRecord?
    fun existsByOrderIdAndOutcome(orderId: String, outcome: MerchantCancellationOutcome): Boolean
    fun existsBySubOrderIdAndOutcome(subOrderId: String, outcome: MerchantCancellationOutcome): Boolean

    @Query("select c.subOrderId from MerchantCancellationRecord c where c.orderId = :orderId and c.outcome = :outcome")
    fun findSubOrderIdsByOrderIdAndOutcome(orderId: String, outcome: MerchantCancellationOutcome): List<String>

    @Query("""
        select new dev.orestegabo.sequo_api.domain.delivery.MerchantCancellationOperationsSummary(
            c.id, c.orderId, c.subOrderId, c.merchantId, c.outcome, c.createdAt
        )
        from MerchantCancellationRecord c
        order by c.createdAt desc, c.id desc
    """)
    fun latestSummaries(pageable: Pageable): List<MerchantCancellationOperationsSummary>
}

@Service
class MerchantCancellationService(
    private val parts: MerchantSubOrderRepository,
    private val orders: CustomerOrderRecordRepository,
    private val lines: CustomerOrderLineRecordRepository,
    private val operations: MerchantCancellationRepository,
    private val memberships: MerchantMembershipRepository,
    private val accounts: AccountAccessPolicy,
    private val missions: DeliveryMissionRepository,
    private val manifests: ConsolidationManifestRepository,
    private val payouts: MerchantPayoutAccrualRecordRepository,
    private val settlements: DeliverySettlementRecordRepository,
    private val benefits: DeliveryBenefitsService,
    private val fulfillment: MerchantFulfillmentService,
    private val events: CustomerOrderEventRecordRepository,
    private val publisher: ApplicationEventPublisher,
) {
    private val json = ObjectMapper()

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun eligibility(subOrderId: String, merchantId: String, actorUserId: String): MerchantCancellationEligibility {
        requireMembership(merchantId, actorUserId)
        val part = scopedPart(parts.findById(subOrderId).orElse(null), merchantId)
        return evaluate(orders.findById(part.orderId).orElse(null), part)
    }

    @Transactional(readOnly = true)
    fun history(subOrderId: String, merchantId: String, actorUserId: String): List<MerchantCancellationOperationDto> {
        requireMembership(merchantId, actorUserId)
        scopedPart(parts.findById(subOrderId).orElse(null), merchantId)
        return operations.findBySubOrderIdAndMerchantIdOrderByCreatedAtAsc(subOrderId, merchantId)
            .map(MerchantCancellationRecord::toDto)
    }

    @Transactional(readOnly = true)
    fun recentOperations(page: Int, limit: Int): List<MerchantCancellationOperationsSummary> {
        require(page in 0..1000) { "page must be between 0 and 1000." }
        require(limit in 1..100) { "limit must be between 1 and 100." }
        return operations.latestSummaries(PageRequest.of(page, limit))
    }

    @Transactional
    fun submit(
        subOrderId: String,
        merchantId: String,
        actorUserId: String,
        action: MerchantCancellationAction,
        reason: String,
        idempotencyKey: String,
    ): MerchantCancellationOperationDto {
        requireMembership(merchantId, actorUserId)
        require(action != MerchantCancellationAction.NONE) { "A cancellation action is required." }
        val safeReason = ApiInputPolicy.requiredShortText(reason, "reason")
        val key = ApiInputPolicy.requiredIdempotencyKey(idempotencyKey)
        val parentId = parts.findOrderIdForAction(subOrderId) ?: notFound()
        if (parts.findMerchantIdForAction(subOrderId) != merchantId) forbidden()
        // Fulfillment, order cancellation, consolidation, and new dispatch serialize on this parent.
        val parent = orders.lockForCompletion(parentId)
        val part = scopedPart(parts.lockForAction(subOrderId), merchantId)

        operations.findByMerchantIdAndIdempotencyKey(merchantId, key)?.let { prior ->
            if (prior.subOrderId != subOrderId || prior.actorUserId != actorUserId || prior.action != action || prior.reason != safeReason)
                conflict()
            return prior.toDto()
        }
        if (operations.findBySubOrderId(subOrderId) != null) conflict()

        val eligibility = evaluate(parent, part)
        if (eligibility.action == MerchantCancellationAction.NONE) {
            throw MerchantCancellationFailure(HttpStatus.CONFLICT, "merchant_cancellation_not_allowed",
                "This order cannot be cancelled by the merchant. Refresh the order or contact SEQUO.")
        }
        if (eligibility.action != action) {
            if (eligibility.action == MerchantCancellationAction.REQUEST_REVIEW) {
                throw MerchantCancellationFailure(HttpStatus.CONFLICT, "merchant_cancellation_review_required",
                    "This order requires SEQUO review. Refresh the order before requesting review.")
            }
            conflict()
        }

        val order = requireNotNull(parent)
        val now = Instant.now().truncatedTo(ChronoUnit.MICROS)
        val outcome = if (action == MerchantCancellationAction.CANCEL) MerchantCancellationOutcome.CANCELLED
            else MerchantCancellationOutcome.REVIEW_REQUESTED
        val operation = try {
            operations.saveAndFlush(MerchantCancellationRecord(
                UUID.randomUUID().toString(), order.id, subOrderId, merchantId, action, outcome,
                actorUserId, safeReason, key, now,
            ))
        } catch (_: DataIntegrityViolationException) {
            // Different orders do not share a parent lock. The merchant-scoped key is still unique.
            conflict()
        }

        if (outcome == MerchantCancellationOutcome.CANCELLED) {
            part.status = MerchantSubOrderStatus.CANCELLED
            part.updatedAt = now
            order.orderStatus = CustomerOrderStatus.CANCELLED
            order.customerFacingStatus = CUSTOMER_CANCELLED_MESSAGE
            order.updatedAt = now
            benefits.restoreReferralCreditAfterOrderCancellation(order.checkoutId, order.customerId, now)
        } else {
            order.customerFacingStatus = CUSTOMER_REVIEW_MESSAGE
            order.updatedAt = now
        }
        val note = if (outcome == MerchantCancellationOutcome.CANCELLED)
            "Cancellation recorded before fulfillment. Review the verified payment and confirm any refund separately."
        else "Merchant requests cancellation review. Determine the operational effect before changing any fulfillment or payment state."
        fulfillment.escalate(subOrderId, actorUserId, MerchantFulfillmentEscalationReason.MERCHANT_CANCELLATION_REVIEW,
            "$note Reason: $safeReason", now)
        publishOutcome(order, operation)
        return operation.toDto()
    }

    private fun evaluate(order: CustomerOrderRecord?, part: MerchantSubOrder): MerchantCancellationEligibility {
        val subOrderId = requireNotNull(part.id)
        operations.findBySubOrderId(subOrderId)?.let {
            return unavailable(if (it.outcome == MerchantCancellationOutcome.CANCELLED)
                "CANCELLATION_ALREADY_RECORDED" else "CANCELLATION_REVIEW_PENDING")
        }
        if (order?.paymentStatus != PaymentValidationStatus.Validated) return unavailable("ORDER_NOT_PAID")
        if (order.orderStatus != CustomerOrderStatus.ACCEPTED_FOR_FULFILLMENT || order.deliveredAt != null)
            return unavailable("ORDER_NOT_ACTIVE")
        if (part.responseExpiredAt != null) return unavailable("RESPONSE_EXPIRED")
        if (part.status == MerchantSubOrderStatus.MERCHANT_PENDING) return unavailable("PENDING_REJECTION_ONLY")
        if (part.handedToCourierAt != null || part.status == MerchantSubOrderStatus.HANDED_TO_COURIER)
            return unavailable("CUSTODY_STARTED")
        if (part.acceptedAt == null || part.status !in eligibleStatuses) return unavailable("NOT_ACCEPTED")

        val orderMissions = missions.findByOrderIdOrderByCreatedAtAsc(order.id)
        if (orderMissions.any { (it.merchantSubOrderId == null || it.merchantSubOrderId == subOrderId) && it.custodyStarted() })
            return unavailable("CUSTODY_STARTED")
        if (orderMissions.isNotEmpty()) return review("DISPATCH_EXISTS")
        if (part.status != MerchantSubOrderStatus.ACCEPTED || part.preparingAt != null || part.packedReadyAt != null || part.packageCount > 0)
            return review("PREPARATION_STARTED")
        if (order.requiresConsolidation || order.route == OrderRoute.GroupedSequo || manifests.findByOrderId(order.id) != null ||
            parts.findIdsForOrder(order.id).singleOrNull() != subOrderId)
            return review("GROUPED_ORDER")
        if (order.route != OrderRoute.FastDelivery) return review("OTHER_FULFILLMENT_ROUTE")
        if (lines.findSellerIdsForOrder(order.id).singleOrNull() != part.merchantId)
            return review("ORDER_SCOPE_REQUIRES_REVIEW")
        if (payouts.existsByOrderId(order.id) || settlements.findByOrderId(order.id).isNotEmpty())
            return review("SETTLEMENT_REQUIRES_REVIEW")
        return MerchantCancellationEligibility(MerchantCancellationAction.CANCEL)
    }

    private fun publishOutcome(order: CustomerOrderRecord, operation: MerchantCancellationRecord) {
        val cancelled = operation.outcome == MerchantCancellationOutcome.CANCELLED
        val payload = mapOf(
            "orderId" to operation.orderId,
            "subOrderId" to operation.subOrderId,
            "operationId" to operation.id,
            "outcome" to operation.outcome.name,
            "paymentStatus" to PaymentValidationStatus.Validated.name,
            "refundExecuted" to false,
        )
        events.save(CustomerOrderEventRecord(
            id = "merchant-cancellation:${operation.id}",
            orderId = operation.orderId,
            eventType = if (cancelled) CustomerOrderEventType.MERCHANT_CANCELLED_ORDER
                else CustomerOrderEventType.MERCHANT_CANCELLATION_REVIEW_REQUESTED,
            sourceType = "MERCHANT_CANCELLATION",
            sourceId = operation.id,
            actorUserId = operation.actorUserId,
            metadata = json.writeValueAsString(payload),
            createdAt = operation.createdAt,
        ))
        publisher.publishEvent(NotificationWorkflowEvent(
            eventId = "merchant-cancellation:${operation.id}",
            eventType = if (cancelled) NotificationEventType.MERCHANT_CANCELLED_ORDER
                else NotificationEventType.MERCHANT_CANCELLATION_REVIEW_REQUESTED,
            aggregateType = "MERCHANT_SUB_ORDER",
            aggregateId = operation.subOrderId,
            payload = json.writeValueAsString(mapOf(
                "customerUserId" to order.customerId,
                "actionUrl" to "sequo://orders/${order.id}",
                "messagePayload" to payload,
            )),
        ))
    }

    private fun requireMembership(merchantId: String, actorUserId: String) {
        if (!accounts.canAuthenticate(actorUserId) ||
            !memberships.existsByUserIdAndMerchantIdAndActiveTrue(actorUserId, merchantId)) forbidden()
    }

    private fun scopedPart(part: MerchantSubOrder?, merchantId: String): MerchantSubOrder =
        (part ?: notFound()).also { if (it.merchantId != merchantId) forbidden() }

    private fun notFound(): Nothing = throw MerchantCancellationFailure(
        HttpStatus.NOT_FOUND, "merchant_sub_order_not_found", "Merchant sub-order was not found.",
    )

    private fun forbidden(): Nothing = throw MerchantCancellationFailure(
        HttpStatus.FORBIDDEN, "merchant_scope_mismatch", "This merchant cannot access this sub-order.",
    )

    private fun conflict(): Nothing = throw MerchantCancellationFailure(
        HttpStatus.CONFLICT, "merchant_cancellation_conflict",
        "A cancellation request was already recorded or the order changed. Refresh the order before trying again.",
    )

    private fun unavailable(code: String) = MerchantCancellationEligibility(MerchantCancellationAction.NONE, code)

    private fun review(code: String) = MerchantCancellationEligibility(MerchantCancellationAction.REQUEST_REVIEW, code)

    private fun DeliveryMission.custodyStarted(): Boolean =
        pickupAt != null || relayDepositedAt != null || deliveredAt != null || status in custodyStatuses

    companion object {
        const val CUSTOMER_CANCELLED_MESSAGE = "Cancelled by the merchant."
        private const val CUSTOMER_REVIEW_MESSAGE = "SEQUO is reviewing a merchant cancellation request."
        private val eligibleStatuses = setOf(MerchantSubOrderStatus.ACCEPTED, MerchantSubOrderStatus.PREPARING, MerchantSubOrderStatus.PACKED_READY)
        private val custodyStatuses = setOf(DeliveryMissionRecordStatus.PICKED_UP_FROM_SELLER,
            DeliveryMissionRecordStatus.DEPOSITED_AT_RELAY, DeliveryMissionRecordStatus.HANDED_TO_SEQUO,
            DeliveryMissionRecordStatus.DELIVERED_TO_CUSTOMER, DeliveryMissionRecordStatus.RELEASED_BY_RELAY)
    }
}
