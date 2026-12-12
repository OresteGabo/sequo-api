package dev.orestegabo.sequo_api.domain.delivery

import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo.reference.PublicReferenceKind
import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.domain.auth.AccountAccessPolicy
import dev.orestegabo.sequo_api.domain.auth.MerchantMembershipRepository
import dev.orestegabo.sequo_api.domain.auth.RoleGroups
import dev.orestegabo.sequo_api.domain.auth.UserRepository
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
import dev.orestegabo.sequo_api.domain.reference.PublicReferenceRegistry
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

enum class MerchantCancellationReviewDecision { CONTINUE_FULFILLMENT, CANCEL_ORDER }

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
    val reviewDecision: MerchantCancellationReviewDecision? = null,
    val reviewedAt: Instant? = null,
)

data class MerchantCancellationOperationsSummary(
    val id: String,
    val orderId: String,
    val subOrderId: String,
    val merchantId: String,
    val outcome: MerchantCancellationOutcome,
    val createdAt: Instant,
    val orderReference: String,
    val merchantOrderReference: String,
    val merchantReference: String,
    val requestedReason: String,
    val reviewStatus: String?,
    val availableReviewDecisions: List<MerchantCancellationReviewDecision>,
    val reviewResolution: MerchantCancellationReviewDto?,
)

data class MerchantCancellationReviewRequest(
    val decision: MerchantCancellationReviewDecision,
    val reason: String,
    val idempotencyKey: String,
)

data class MerchantCancellationReviewDto(
    val decision: MerchantCancellationReviewDecision,
    val reason: String,
    val actorUserId: String,
    val actorReference: String,
    val idempotencyKey: String,
    val reviewedAt: Instant,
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

@Entity
@Table(name = "merchant_cancellation_review_resolutions")
@org.hibernate.annotations.Immutable
class MerchantCancellationReviewRecord(
    @Id @Column(name = "operation_id") val operationId: String,
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 32) val decision: MerchantCancellationReviewDecision,
    @Column(name = "actor_user_id", nullable = false) val actorUserId: String,
    @Column(nullable = false, length = 1000) val reason: String,
    @Column(name = "idempotency_key", nullable = false, length = 128) val idempotencyKey: String,
    @Column(name = "reviewed_at", nullable = false) val reviewedAt: Instant,
)

interface MerchantCancellationReviewRepository : JpaRepository<MerchantCancellationReviewRecord, String>

private const val EFFECTIVE_CANCELLATION_OUTCOME = """
    ((c.outcome = :outcome and not exists (
        select r.operationId from MerchantCancellationReviewRecord r where r.operationId = c.id
    )) or (:outcome = dev.orestegabo.sequo_api.domain.delivery.MerchantCancellationOutcome.CANCELLED and exists (
        select r.operationId from MerchantCancellationReviewRecord r where r.operationId = c.id
        and r.decision = dev.orestegabo.sequo_api.domain.delivery.MerchantCancellationReviewDecision.CANCEL_ORDER
    )))
"""

interface MerchantCancellationRepository : JpaRepository<MerchantCancellationRecord, String> {
    fun findBySubOrderIdAndMerchantIdOrderByCreatedAtAsc(subOrderId: String, merchantId: String): List<MerchantCancellationRecord>
    fun findBySubOrderId(subOrderId: String): MerchantCancellationRecord?
    fun findByMerchantIdAndIdempotencyKey(merchantId: String, idempotencyKey: String): MerchantCancellationRecord?
    @Query("select count(c) > 0 from MerchantCancellationRecord c where c.orderId = :orderId and " + EFFECTIVE_CANCELLATION_OUTCOME)
    fun existsByOrderIdAndOutcome(orderId: String, outcome: MerchantCancellationOutcome): Boolean

    @Query("select count(c) > 0 from MerchantCancellationRecord c where c.subOrderId = :subOrderId and " + EFFECTIVE_CANCELLATION_OUTCOME)
    fun existsBySubOrderIdAndOutcome(subOrderId: String, outcome: MerchantCancellationOutcome): Boolean

    @Query("select c.subOrderId from MerchantCancellationRecord c where c.orderId = :orderId and " + EFFECTIVE_CANCELLATION_OUTCOME)
    fun findSubOrderIdsByOrderIdAndOutcome(orderId: String, outcome: MerchantCancellationOutcome): List<String>

    fun findAllByOrderByCreatedAtDescIdDesc(pageable: Pageable): List<MerchantCancellationRecord>
}

@Service
class MerchantCancellationService(
    private val parts: MerchantSubOrderRepository,
    private val orders: CustomerOrderRecordRepository,
    private val lines: CustomerOrderLineRecordRepository,
    private val operations: MerchantCancellationRepository,
    private val reviews: MerchantCancellationReviewRepository,
    private val users: UserRepository,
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
    private val references: PublicReferenceRegistry,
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
            .map(::merchantOperation)
    }

    @Transactional(readOnly = true)
    fun recentOperations(page: Int, limit: Int): List<MerchantCancellationOperationsSummary> {
        require(page in 0..1000) { "page must be between 0 and 1000." }
        require(limit in 1..100) { "limit must be between 1 and 100." }
        val latest = operations.findAllByOrderByCreatedAtDescIdDesc(PageRequest.of(page, limit))
        val reviewed = reviews.findAllById(latest.map { it.id }).associateBy { it.operationId }
        return latest.map { summarize(it, reviewed[it.id]) }
    }

    @Transactional(readOnly = true)
    fun operation(operationId: String): MerchantCancellationOperationsSummary {
        val operation = reviewCase(operationId)
        return summarize(operation, reviews.findById(operationId).orElse(null))
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun resolve(
        operationId: String,
        actorUserId: String,
        request: MerchantCancellationReviewRequest,
    ): MerchantCancellationOperationsSummary {
        val actor = users.lockCheckoutOwner(actorUserId)
        if (actor == null || !accounts.canAuthenticate(actor) || actor.roles.none { it in RoleGroups.AdminOnly }) {
            throw MerchantCancellationFailure(HttpStatus.FORBIDDEN, "merchant_cancellation_review_forbidden",
                "Current Operations, Staff manager or Owner access is required.")
        }
        val reason = ApiInputPolicy.requiredLongText(request.reason, "reason", 1000)
        val key = ApiInputPolicy.requiredIdempotencyKey(request.idempotencyKey)
        val operation = reviewCase(operationId)
        // Use the same parent and part locks as fulfillment and the original merchant request.
        val order = orders.lockForCompletion(operation.orderId) ?: notFound()
        val part = scopedPart(parts.lockForAction(operation.subOrderId), operation.merchantId)
        reviews.findById(operationId).orElse(null)?.let { prior ->
            if (prior.actorUserId != actorUserId || prior.decision != request.decision ||
                prior.reason != reason || prior.idempotencyKey != key) reviewConflict()
            return summarize(operation, prior)
        }
        if (operation.outcome != MerchantCancellationOutcome.REVIEW_REQUESTED) reviewConflict()
        if (request.decision == MerchantCancellationReviewDecision.CANCEL_ORDER && !canApproveCancellation(order, part)) {
            throw MerchantCancellationFailure(HttpStatus.CONFLICT, "merchant_cancellation_unsafe_to_cancel",
                "This order cannot be cancelled through this review. Check fulfillment and payment records before deciding.")
        }

        val now = Instant.now().truncatedTo(ChronoUnit.MICROS)
        val resolution = reviews.saveAndFlush(MerchantCancellationReviewRecord(
            operationId, request.decision, actorUserId, reason, key, now,
        ))
        if (request.decision == MerchantCancellationReviewDecision.CANCEL_ORDER) {
            markCancelled(order, part, now)
            publishApprovedCancellation(order, operation, resolution)
        } else if (order.customerFacingStatus == CUSTOMER_REVIEW_MESSAGE &&
            !operations.existsByOrderIdAndOutcome(order.id, MerchantCancellationOutcome.REVIEW_REQUESTED)) {
            order.customerFacingStatus = if (fulfillment.orderUnderReview(order)) "SEQUO is reviewing this order."
                else continuedCustomerMessage(order.route)
            order.updatedAt = now
        }
        return summarize(operation, resolution)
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
            return merchantOperation(prior)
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
            markCancelled(order, part, now)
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
            return when {
                it.outcome == MerchantCancellationOutcome.CANCELLED -> unavailable("CANCELLATION_ALREADY_RECORDED")
                else -> when (reviews.findById(it.id).orElse(null)?.decision) {
                    MerchantCancellationReviewDecision.CANCEL_ORDER -> unavailable("CANCELLATION_ALREADY_RECORDED")
                    MerchantCancellationReviewDecision.CONTINUE_FULFILLMENT -> unavailable("CANCELLATION_REVIEW_RESOLVED")
                    null -> unavailable("CANCELLATION_REVIEW_PENDING")
                }
            }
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

    private fun canApproveCancellation(order: CustomerOrderRecord, part: MerchantSubOrder): Boolean =
        order.paymentStatus == PaymentValidationStatus.Validated &&
            order.orderStatus == CustomerOrderStatus.ACCEPTED_FOR_FULFILLMENT && order.deliveredAt == null &&
            order.route == OrderRoute.FastDelivery && !order.requiresConsolidation &&
            part.status in eligibleStatuses && part.acceptedAt != null && part.responseExpiredAt == null &&
            part.handedToCourierAt == null &&
            parts.findIdsForOrder(order.id).singleOrNull() == part.id &&
            lines.findSellerIdsForOrder(order.id).singleOrNull() == part.merchantId &&
            missions.findByOrderIdOrderByCreatedAtAsc(order.id).isEmpty() && manifests.findByOrderId(order.id) == null &&
            !payouts.existsByOrderId(order.id) && settlements.findByOrderId(order.id).isEmpty()

    private fun summarize(
        operation: MerchantCancellationRecord,
        resolution: MerchantCancellationReviewRecord?,
    ): MerchantCancellationOperationsSummary {
        val open = operation.outcome == MerchantCancellationOutcome.REVIEW_REQUESTED && resolution == null
        val decisions = if (open) buildList {
            add(MerchantCancellationReviewDecision.CONTINUE_FULFILLMENT)
            val order = orders.findById(operation.orderId).orElse(null)
            val part = parts.findById(operation.subOrderId).orElse(null)
            if (order != null && part != null && canApproveCancellation(order, part)) add(MerchantCancellationReviewDecision.CANCEL_ORDER)
        } else emptyList()
        return MerchantCancellationOperationsSummary(
            id = operation.id,
            orderId = operation.orderId,
            subOrderId = operation.subOrderId,
            merchantId = operation.merchantId,
            outcome = operation.outcome,
            createdAt = operation.createdAt,
            orderReference = references.reference(PublicReferenceKind.ORDER, operation.orderId),
            merchantOrderReference = references.reference(PublicReferenceKind.MERCHANT_ORDER, operation.subOrderId),
            merchantReference = references.reference(PublicReferenceKind.MERCHANT, operation.merchantId),
            requestedReason = operation.reason,
            reviewStatus = if (open) "OPEN" else resolution?.decision?.name,
            availableReviewDecisions = decisions,
            reviewResolution = resolution?.let {
                MerchantCancellationReviewDto(it.decision, it.reason, it.actorUserId,
                    references.reference(PublicReferenceKind.USER, it.actorUserId), it.idempotencyKey, it.reviewedAt)
            },
        )
    }

    private fun merchantOperation(operation: MerchantCancellationRecord): MerchantCancellationOperationDto {
        val resolution = reviews.findById(operation.id).orElse(null)
        return operation.toDto().copy(reviewDecision = resolution?.decision, reviewedAt = resolution?.reviewedAt)
    }

    private fun markCancelled(order: CustomerOrderRecord, part: MerchantSubOrder, at: Instant) {
        part.status = MerchantSubOrderStatus.CANCELLED
        part.updatedAt = at
        order.orderStatus = CustomerOrderStatus.CANCELLED
        order.customerFacingStatus = CUSTOMER_CANCELLED_MESSAGE
        order.updatedAt = at
        benefits.restoreReferralCreditAfterOrderCancellation(order.checkoutId, order.customerId, at)
    }

    private fun continuedCustomerMessage(route: OrderRoute): String = when (route) {
        OrderRoute.FastDelivery -> "Paid, waiting for seller preparation"
        OrderRoute.GroupedSequo -> "Paid, waiting for Sequo consolidation"
        OrderRoute.Pickup -> "Paid, waiting for pickup readiness"
        OrderRoute.PointDeRelai -> "Paid, waiting for Point de Relai routing"
    }

    private fun reviewCase(operationId: String): MerchantCancellationRecord =
        operations.findById(operationId).orElseThrow {
            MerchantCancellationFailure(HttpStatus.NOT_FOUND, "merchant_cancellation_case_not_found", "Cancellation case was not found.")
        }

    private fun reviewConflict(): Nothing = throw MerchantCancellationFailure(
        HttpStatus.CONFLICT, "merchant_cancellation_already_resolved", "This case has already been resolved. Refresh its recorded review.",
    )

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
        publishNotice(order, operation, "merchant-cancellation:${operation.id}",
            if (cancelled) NotificationEventType.MERCHANT_CANCELLED_ORDER else NotificationEventType.MERCHANT_CANCELLATION_REVIEW_REQUESTED,
            payload)
    }

    private fun publishApprovedCancellation(
        order: CustomerOrderRecord,
        operation: MerchantCancellationRecord,
        resolution: MerchantCancellationReviewRecord,
    ) {
        val eventId = "merchant-cancellation-resolution:${operation.id}"
        val payload = mapOf(
            "orderId" to operation.orderId,
            "subOrderId" to operation.subOrderId,
            "operationId" to operation.id,
            "reviewDecision" to resolution.decision.name,
            "paymentStatus" to PaymentValidationStatus.Validated.name,
            "refundExecuted" to false,
        )
        events.save(CustomerOrderEventRecord(
            id = eventId,
            orderId = order.id,
            eventType = CustomerOrderEventType.MERCHANT_CANCELLED_ORDER,
            sourceType = "MERCHANT_CANCELLATION",
            sourceId = operation.id,
            actorUserId = resolution.actorUserId,
            metadata = json.writeValueAsString(payload),
            createdAt = resolution.reviewedAt,
        ))
        publishNotice(order, operation, eventId, NotificationEventType.MERCHANT_CANCELLED_ORDER, payload)
    }

    private fun publishNotice(
        order: CustomerOrderRecord,
        operation: MerchantCancellationRecord,
        eventId: String,
        eventType: NotificationEventType,
        payload: Map<String, Any>,
    ) {
        publisher.publishEvent(NotificationWorkflowEvent(
            eventId = eventId,
            eventType = eventType,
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
