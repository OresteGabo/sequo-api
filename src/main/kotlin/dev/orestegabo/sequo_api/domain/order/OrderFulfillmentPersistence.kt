package dev.orestegabo.sequo_api.domain.order

import com.fasterxml.jackson.annotation.JsonInclude
import dev.orestegabo.sequo.reference.PublicReferenceKind
import dev.orestegabo.sequo_api.domain.reference.PublicReferenceRegistry
import dev.orestegabo.sequo_api.domain.reference.referenceOrNull

import dev.orestegabo.sequo_api.domain.delivery.CreateMerchantSubOrderCommand
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionRecordStatus
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionSnapshot
import dev.orestegabo.sequo_api.domain.delivery.MerchantCancellationOutcome
import dev.orestegabo.sequo_api.domain.delivery.MerchantCancellationRepository
import dev.orestegabo.sequo_api.domain.delivery.MerchantCancellationService
import dev.orestegabo.sequo_api.domain.delivery.MerchantSubOrder
import dev.orestegabo.sequo_api.domain.delivery.MerchantSubOrderStatus
import dev.orestegabo.sequo_api.domain.delivery.responseState
import dev.orestegabo.sequo_api.domain.delivery.MerchantFulfillmentService
import dev.orestegabo.sequo_api.domain.delivery.MerchantResponseDeadlineService
import dev.orestegabo.sequo_api.domain.delivery.MerchantSubOrderRepository
import dev.orestegabo.sequo_api.domain.delivery.MerchantSubOrderSnapshot
import dev.orestegabo.sequo_api.domain.catalog.ProductRecord
import dev.orestegabo.sequo_api.domain.commerce.MAX_FOOD_PREPARATION_NOTE_LENGTH
import dev.orestegabo.sequo_api.domain.commission.MerchantCommissionConfigurationService
import dev.orestegabo.sequo_api.domain.notification.NotificationEventType
import dev.orestegabo.sequo_api.domain.notification.NotificationWorkflowEvent
import dev.orestegabo.sequo_api.domain.payment.PaymentValidationStatus
import dev.orestegabo.sequo_api.domain.relay.RelayParcelRecordRepository
import dev.orestegabo.sequo_api.domain.relay.RelayParcelStatus
import dev.orestegabo.sequo_api.domain.relay.isRelayRiderPickupAttempt
import dev.orestegabo.sequo_api.domain.returns.ReturnRequestRecord
import dev.orestegabo.sequo_api.domain.returns.ReturnRequestRecordRepository
import dev.orestegabo.sequo_api.domain.returns.ReturnStatus
import dev.orestegabo.sequo_api.domain.settlement.DeliveryShortfallCommand
import dev.orestegabo.sequo_api.domain.settlement.MerchantPayoutAccrualCommand
import dev.orestegabo.sequo_api.domain.settlement.SettlementPersistenceService
import dev.orestegabo.sequo_api.domain.settlement.SettlementWorkflowType
import dev.orestegabo.sequo_api.domain.testaccess.isNoFundsTestOrder
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.FetchType
import jakarta.persistence.ForeignKey
import jakarta.persistence.Id
import jakarta.persistence.JoinColumn
import jakarta.persistence.ManyToOne
import jakarta.persistence.OneToOne
import jakarta.persistence.Table
import jakarta.persistence.Version
import dev.orestegabo.sequo_api.domain.auth.User
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionRepository
import dev.orestegabo.sequo_api.domain.delivery.DeliveryTrackingSnapshot
import dev.orestegabo.sequo_api.domain.delivery.toTrackingSnapshot
import java.time.Instant
import java.security.MessageDigest
import java.util.Base64
import org.springframework.context.ApplicationEventPublisher
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

enum class CustomerOrderStatus {
    ACCEPTED_FOR_FULFILLMENT,
    DELIVERED,
    CANCELLED,
    RETURN_REQUESTED,
    REFUNDED,
}

enum class CustomerOrderEventType {
    ACCEPTED_FOR_FULFILLMENT,
    MERCHANT_RESPONSE_EXPIRED,
    MERCHANT_RESPONSE_REJECTED,
    MERCHANT_CANCELLED_ORDER,
    MERCHANT_CANCELLATION_REVIEW_REQUESTED,
    DELIVERED,
    RETURN_WINDOW_OPENED,
}

@Entity
@Table(name = "customer_orders")
class CustomerOrderRecord(
    @Id val id: String,
    @Column(name = "checkout_id", nullable = false, unique = true) val checkoutId: String,
    @OneToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "checkout_id", insertable = false, updatable = false, foreignKey = ForeignKey(name = "fk_customer_orders_checkout"))
    val checkout: PendingPaymentCheckoutRecord? = null,
    @Column(name = "customer_id", nullable = false) val customerId: String,
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "customer_id", insertable = false, updatable = false, foreignKey = ForeignKey(name = "fk_customer_orders_customer"))
    val customer: User? = null,
    @Enumerated(EnumType.STRING) @Column(name = "service_level", nullable = false) val serviceLevel: OrderServiceLevel,
    @Enumerated(EnumType.STRING) @Column(nullable = false) var route: OrderRoute,
    @Enumerated(EnumType.STRING) @Column(name = "fulfillment_priority", nullable = false) val fulfillmentPriority: FulfillmentPriority,
    @Column(name = "requires_consolidation", nullable = false) var requiresConsolidation: Boolean,
    @Column(name = "customer_facing_status", nullable = false) var customerFacingStatus: String,
    @Column(name = "item_subtotal_cfa", nullable = false) val itemSubtotalCfa: Int,
    @Column(name = "delivery_fee_cfa", nullable = false) val deliveryFeeCfa: Int,
    @Column(name = "total_cfa", nullable = false) val totalCfa: Int,
    @Column(name = "payment_provider", nullable = false) val paymentProvider: String,
    @Column(name = "payment_reference", nullable = false) val paymentReference: String,
    @Column(name = "provider_reference") val providerReference: String?,
    @Enumerated(EnumType.STRING) @Column(name = "payment_status", nullable = false) val paymentStatus: PaymentValidationStatus,
    @Enumerated(EnumType.STRING) @Column(name = "order_status", nullable = false) var orderStatus: CustomerOrderStatus,
    @Column(name = "delivered_at") var deliveredAt: Instant? = null,
    @Column(name = "return_window_ends_at") var returnWindowEndsAt: Instant? = null,
    @Column(name = "created_at", nullable = false) val createdAt: Instant,
    @Column(name = "updated_at", nullable = false) var updatedAt: Instant,
    @Version @Column(nullable = false) var version: Long = 0,
    @Enumerated(EnumType.STRING) @Column(name = "expiry_refund_state") var expiryRefundState: OrderExpiryRefundState? = null,
    @Column(name = "expiry_refund_updated_at") var expiryRefundUpdatedAt: Instant? = null,
) {
    fun paidItemSubtotalCfa(): Int = (totalCfa - deliveryFeeCfa).coerceIn(0, itemSubtotalCfa)

    fun effectiveCustomerFacingStatus(): String = when (orderStatus) {
        CustomerOrderStatus.ACCEPTED_FOR_FULFILLMENT -> customerFacingStatus
        CustomerOrderStatus.DELIVERED -> "Delivered"
        CustomerOrderStatus.CANCELLED -> when (customerFacingStatus) {
            MerchantResponseDeadlineService.CANCELLED_MESSAGE, MerchantResponseDeadlineService.LEGACY_CANCELLED_MESSAGE ->
                MerchantResponseDeadlineService.CANCELLED_MESSAGE
            MerchantResponseDeadlineService.REJECTED_CANCELLED_MESSAGE, MerchantCancellationService.CUSTOMER_CANCELLED_MESSAGE ->
                customerFacingStatus
            else -> "Cancelled"
        }
        CustomerOrderStatus.RETURN_REQUESTED -> "Return requested"
        CustomerOrderStatus.REFUNDED -> "Refunded"
    }
}

@Entity
@Table(name = "order_events")
class CustomerOrderEventRecord(
    @Id val id: String,
    @Column(name = "order_id", nullable = false) val orderId: String,
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "order_id", insertable = false, updatable = false, foreignKey = ForeignKey(name = "fk_order_events_order"))
    val order: CustomerOrderRecord? = null,
    @Enumerated(EnumType.STRING) @Column(name = "event_type", nullable = false) val eventType: CustomerOrderEventType,
    @Column(name = "source_type", nullable = false) val sourceType: String,
    @Column(name = "source_id", nullable = false) val sourceId: String,
    @Column(name = "actor_user_id") val actorUserId: String?,
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "actor_user_id", insertable = false, updatable = false, foreignKey = ForeignKey(name = "fk_order_events_actor_user"))
    val actorUser: User? = null,
    @Column(nullable = true, length = 1000) val metadata: String?,
    @Column(name = "created_at", nullable = false) val createdAt: Instant,
)

@Entity
@Table(name = "customer_order_lines")
class CustomerOrderLineRecord(
    @Id val id: String,
    @Column(name = "order_id", nullable = false) val orderId: String,
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "order_id", insertable = false, updatable = false, foreignKey = ForeignKey(name = "fk_customer_order_lines_order"))
    val order: CustomerOrderRecord? = null,
    @Column(name = "product_id", nullable = false) val productId: String,
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "product_id", insertable = false, updatable = false, foreignKey = ForeignKey(name = "fk_customer_order_lines_product"))
    val product: ProductRecord? = null,
    @Column(name = "seller_id", nullable = false) val sellerId: String,
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "seller_id", insertable = false, updatable = false, foreignKey = ForeignKey(name = "fk_customer_order_lines_seller"))
    val seller: MerchantRecord? = null,
    @Column(name = "seller_name", nullable = false) val sellerName: String,
    @Column(name = "product_name", nullable = false) val productName: String,
    @Enumerated(EnumType.STRING) @Column(nullable = false) val category: OrderProductCategory,
    @Column(nullable = false) val quantity: Int,
    @Column(name = "unit_price_cfa", nullable = false) val unitPriceCfa: Int,
    @Column(name = "negotiated_unit_price_cfa") val negotiatedUnitPriceCfa: Int?,
    @Column(name = "effective_unit_price_cfa", nullable = false) val effectiveUnitPriceCfa: Int,
    @Column(name = "line_total_cfa", nullable = false) val lineTotalCfa: Int,
    @Column(name = "photo_evidence_type", nullable = false) val photoEvidenceType: String,
    @Column(name = "line_index", nullable = false) val lineIndex: Int,
    @Column(name = "created_at", nullable = false) val createdAt: Instant,
    @Column(name = "option_label", columnDefinition = "text") val optionLabel: String? = null,
    @Column(name = "preparation_note", length = MAX_FOOD_PREPARATION_NOTE_LENGTH) val preparationNote: String? = null,
    @Column(name = "packing_snapshot", columnDefinition = "text") val packingSnapshot: String? = null,
)

@Entity
@Table(name = "order_pricing_snapshots")
class OrderPricingSnapshotRecord(
    @Id @Column(name = "order_id") val orderId: String,
    @OneToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "order_id", insertable = false, updatable = false, foreignKey = ForeignKey(name = "fk_order_pricing_snapshots_order"))
    val order: CustomerOrderRecord? = null,
    @Column(name = "checkout_id", nullable = false) val checkoutId: String,
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "checkout_id", insertable = false, updatable = false, foreignKey = ForeignKey(name = "fk_order_pricing_snapshots_checkout"))
    val checkout: PendingPaymentCheckoutRecord? = null,
    @Column(name = "customer_id", nullable = false) val customerId: String,
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "customer_id", insertable = false, updatable = false, foreignKey = ForeignKey(name = "fk_order_pricing_snapshots_customer"))
    val customer: User? = null,
    @Column(name = "pricing_version", nullable = false) val pricingVersion: String,
    @Column(name = "quote_id") val quoteId: String?,
    @Column(nullable = false) val currency: String,
    @Enumerated(EnumType.STRING) @Column(name = "service_level", nullable = false) val serviceLevel: OrderServiceLevel,
    @Enumerated(EnumType.STRING) @Column(nullable = false) val route: OrderRoute,
    @Column(name = "merchant_ids", nullable = false, length = 2000) val merchantIds: String,
    @Column(name = "item_subtotal_cfa", nullable = false) val itemSubtotalCfa: Int,
    @Column(name = "platform_margin_total_cfa", nullable = false) val platformMarginTotalCfa: Int,
    @Column(name = "service_fee_total_cfa", nullable = false) val serviceFeeTotalCfa: Int,
    @Column(name = "delivery_distance_km", nullable = false) val deliveryDistanceKm: Double,
    @Column(name = "raw_distance_meters") val rawDistanceMeters: Int?,
    @Column(name = "distance_source") val distanceSource: String?,
    @Column(name = "delivery_billable_km", nullable = false) val deliveryBillableKm: Int,
    @Column(name = "delivery_base_fee_cfa", nullable = false) val deliveryBaseFeeCfa: Int,
    @Column(name = "subscription_discount_cfa", nullable = false) val subscriptionDiscountCfa: Int,
    @Column(name = "loyalty_discount_cfa", nullable = false) val loyaltyDiscountCfa: Int = 0,
    @Column(name = "referral_credit_applied_cfa", nullable = false) val referralCreditAppliedCfa: Int,
    @Column(name = "customer_delivery_fee_cfa", nullable = false) val customerDeliveryFeeCfa: Int,
    @Column(name = "courier_fee_estimate_cfa") val courierFeeEstimateCfa: Int?,
    @Column(name = "delivery_shortfall_estimate_cfa") val deliveryShortfallEstimateCfa: Int?,
    @Column(name = "bargaining_lock_ids", length = 2000) val bargainingLockIds: String?,
    @Column(name = "total_cfa", nullable = false) val totalCfa: Int,
    @Column(name = "created_at", nullable = false) val createdAt: Instant,
    @Column(name = "welcome_credit_applied_cfa", nullable = false) val welcomeCreditAppliedCfa: Int = 0,
)

interface CustomerOrderRecordRepository : JpaRepository<CustomerOrderRecord, String> {
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @org.springframework.data.jpa.repository.Query("select o from CustomerOrderRecord o where o.id = :id")
    fun lockForCompletion(id: String): CustomerOrderRecord?

    @Query("""
        select o.id from CustomerOrderRecord o where o.expiryRefundState = :state
          and o.expiryRefundUpdatedAt <= :updatedBefore
        order by o.expiryRefundUpdatedAt, o.id
    """)
    fun findExpiryRefundOrderIds(state: OrderExpiryRefundState, updatedBefore: Instant, page: Pageable): List<String>

    fun findByCheckoutId(checkoutId: String): CustomerOrderRecord?
    fun findByCustomerIdOrderByCreatedAtDesc(customerId: String): List<CustomerOrderRecord>
    @org.springframework.data.jpa.repository.Query("""
        select count(o) > 0 from CustomerOrderRecord o
        where o.customerId = :customerId and o.itemSubtotalCfa >= :minimumSubtotalCfa
          and o.orderStatus <> :cancelledStatus and o.paymentStatus = :validatedStatus
          and substring(o.paymentReference, 1, length(:testPaymentPrefix)) <> :testPaymentPrefix
          and substring(o.paymentReference, 1, length(:sandboxPaymentPrefix)) <> :sandboxPaymentPrefix
    """)
    fun hasQualifyingPaidOrder(
        customerId: String,
        minimumSubtotalCfa: Int,
        cancelledStatus: CustomerOrderStatus,
        validatedStatus: PaymentValidationStatus,
        testPaymentPrefix: String,
        sandboxPaymentPrefix: String,
    ): Boolean
}

interface CustomerOrderLineRecordRepository : JpaRepository<CustomerOrderLineRecord, String> {
    fun findByOrderIdAndSellerIdOrderByLineIndexAsc(orderId: String, sellerId: String): List<CustomerOrderLineRecord>

    @org.springframework.data.jpa.repository.Query("select distinct l.sellerId from CustomerOrderLineRecord l where l.orderId = :orderId")
    fun findSellerIdsForOrder(orderId: String): List<String>
    fun findByOrderIdOrderByLineIndexAsc(orderId: String): List<CustomerOrderLineRecord>
}

interface CustomerOrderEventRecordRepository : JpaRepository<CustomerOrderEventRecord, String> {
    fun findByOrderIdOrderByCreatedAtAsc(orderId: String): List<CustomerOrderEventRecord>
}

interface OrderPricingSnapshotRecordRepository : JpaRepository<OrderPricingSnapshotRecord, String>

data class PersistedOrderFulfillment(
    val order: CustomerOrderSnapshot,
    val lines: List<CustomerOrderLineSnapshot>,
    val pricingSnapshot: OrderPricingAuditSnapshot?,
    val merchantSubOrders: List<MerchantSubOrderSnapshot>,
)

data class CustomerOrderSnapshot(
    val id: String,
    val checkoutId: String,
    val customerId: String,
    val serviceLevel: OrderServiceLevel,
    val route: OrderRoute,
    val fulfillmentPriority: FulfillmentPriority,
    val requiresConsolidation: Boolean,
    val customerFacingStatus: String,
    val itemSubtotalCfa: Int,
    val deliveryFeeCfa: Int,
    val totalCfa: Int,
    val paymentProvider: String,
    val paymentReference: String,
    val providerReference: String?,
    val paymentStatus: PaymentValidationStatus,
    val orderStatus: CustomerOrderStatus,
    val deliveredAt: Instant?,
    val returnWindowEndsAt: Instant?,
    val createdAt: Instant,
    val updatedAt: Instant,
    val publicReference: String? = null,
    val checkoutReference: String? = null,
    val testOrder: Boolean = false,
    val customerReference: String? = null,
)

data class CustomerOrderLineSnapshot(
    val id: String,
    val orderId: String,
    val productId: String,
    val sellerId: String,
    val sellerName: String,
    val productName: String,
    val category: OrderProductCategory,
    val quantity: Int,
    val unitPriceCfa: Int,
    val negotiatedUnitPriceCfa: Int?,
    val effectiveUnitPriceCfa: Int,
    val lineTotalCfa: Int,
    val photoEvidenceType: String,
    val lineIndex: Int,
    val orderReference: String? = null,
    val productReference: String? = null,
    val sellerReference: String? = null,
    val optionLabel: String? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val preparationNote: String? = null,
)

data class CustomerOrderEventSnapshot(
    val id: String,
    val orderId: String,
    val eventType: CustomerOrderEventType,
    val sourceType: String,
    val sourceId: String,
    val actorUserId: String?,
    val metadata: String?,
    val createdAt: Instant,
    val orderReference: String? = null,
    val actorReference: String? = null,
    val sourceReference: String? = null,
)

data class CustomerOrderTimelineItem(
    val eventType: CustomerOrderEventType,
    val createdAt: Instant,
)

data class OrderPricingAuditSnapshot(
    val orderId: String,
    val checkoutId: String,
    val customerId: String,
    val pricingVersion: String,
    val quoteId: String?,
    val currency: String,
    val serviceLevel: OrderServiceLevel,
    val route: OrderRoute,
    val merchantIds: List<String>,
    val itemSubtotalCfa: Int,
    val platformMarginTotalCfa: Int,
    val serviceFeeTotalCfa: Int,
    val deliveryDistanceKm: Double,
    val rawDistanceMeters: Int?,
    val distanceSource: String?,
    val deliveryBillableKm: Int,
    val deliveryBaseFeeCfa: Int,
    val subscriptionDiscountCfa: Int,
    val loyaltyDiscountCfa: Int = 0,
    val referralCreditAppliedCfa: Int,
    val customerDeliveryFeeCfa: Int,
    val courierFeeEstimateCfa: Int?,
    val deliveryShortfallEstimateCfa: Int?,
    val bargainingLockIds: List<String>,
    val totalCfa: Int,
    val createdAt: Instant,
    val welcomeCreditAppliedCfa: Int = 0,
)

data class CustomerOrderPricingSnapshot(
    val currency: String,
    val itemSubtotalCfa: Int,
    val serviceFeeTotalCfa: Int,
    val deliveryBaseFeeCfa: Int,
    val subscriptionDiscountCfa: Int,
    val loyaltyDiscountCfa: Int,
    val referralCreditAppliedCfa: Int,
    val welcomeCreditAppliedCfa: Int,
    val customerDeliveryFeeCfa: Int,
    val totalCfa: Int,
)

data class CustomerMerchantOrderProgress(
    val id: String,
    val merchantId: String,
    val publicReference: String?,
    val orderReference: String?,
    val status: MerchantSubOrderStatus,
    val responseState: String,
    val packageCount: Int,
    val acceptedAt: Instant?,
    val preparingAt: Instant?,
    val packedReadyAt: Instant?,
    val handedToCourierAt: Instant?,
    val cancellationReviewPending: Boolean,
)

enum class CustomerRefundStatus { NOT_RECORDED, INSTRUCTION_RECORDED, UNCONFIRMED, SUBMITTED, REVIEW_REQUIRED, NOT_APPLICABLE }
enum class CustomerReturnState { ONGOING, CLOSED }

data class CustomerOrderDetails(
    val order: CustomerOrderSnapshot,
    val lines: List<CustomerOrderLineSnapshot>,
    val merchantSubOrders: List<CustomerMerchantOrderProgress>,
    val pricingSnapshot: CustomerOrderPricingSnapshot?,
    val timeline: List<CustomerOrderTimelineItem>,
    val deliveries: List<DeliveryTrackingSnapshot> = emptyList(),
    val orderUnderReview: Boolean,
    val refundStatus: CustomerRefundStatus,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val returnState: CustomerReturnState? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val refundAmountCfa: Int? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val refundUpdatedAt: Instant? = null,
)

data class OrderFulfillmentResponse(
    val processing: OrderProcessingResult.AcceptedForFulfillment,
    val fulfillment: CustomerOrderDetails,
)

@Service
class OrderFulfillmentPersistenceService(
    private val orders: CustomerOrderRecordRepository,
    private val lines: CustomerOrderLineRecordRepository,
    private val events: CustomerOrderEventRecordRepository,
    private val pricingSnapshots: OrderPricingSnapshotRecordRepository,
    private val merchantFulfillment: MerchantFulfillmentService,
    private val commissions: MerchantCommissionConfigurationService,
    private val deliveryMissions: DeliveryMissionRepository,
    private val merchantParts: MerchantSubOrderRepository,
    private val merchantCancellations: MerchantCancellationRepository,
    private val returns: ReturnRequestRecordRepository,
    private val entityManager: jakarta.persistence.EntityManager,
    private val references: PublicReferenceRegistry? = null,
) {
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun listForCustomer(customerId: String): List<CustomerOrderDetails> {
        require(customerId.isNotBlank()) { "customerId cannot be blank." }
        val customerOrders = orders.findByCustomerIdOrderByCreatedAtDesc(customerId)
        if (customerOrders.isEmpty()) return emptyList()
        val returnsByOrder = returns.findByCustomerIdOrderByCreatedAtDesc(customerId).groupBy { it.orderId }
        return customerOrders.map { toCustomerDetails(it, returnsByOrder[it.id].orEmpty()) }
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun getForCustomer(orderId: String, customerId: String): CustomerOrderDetails? {
        require(orderId.isNotBlank()) { "orderId cannot be blank." }
        require(customerId.isNotBlank()) { "customerId cannot be blank." }
        val order = orders.findById(orderId).orElse(null) ?: return null
        if (order.customerId != customerId) return null
        val ownedReturns = returns.findByOrderIdOrderByCreatedAtDesc(order.id).filter { it.customerId == customerId }
        return toCustomerDetails(order, ownedReturns)
    }

    @Transactional(readOnly = true)
    internal fun loadPersisted(order: CustomerOrderRecord): PersistedOrderFulfillment =
        persistedSnapshot(order, merchantFulfillment.listForOrder(order.id))

    @Transactional(rollbackFor = [Exception::class])
    fun persistAcceptedOrder(
        request: OrderProcessingRequest,
        accepted: OrderProcessingResult.AcceptedForFulfillment,
        createdAt: Instant = Instant.now(),
    ): PersistedOrderFulfillment {
        val existingOrder = orders.findByCheckoutId(request.checkoutId)
        require(existingOrder == null || existingOrder.customerId == request.customerId) { "Checkout is unavailable." }
        val orderRecord = existingOrder ?: accepted.toOrderRecord(request, createdAt).also(entityManager::persist)
        if (existingOrder == null) {
            request.lines.mapIndexed { index, line -> line.toLineRecord(accepted.order.orderId, index, createdAt) }
                .forEach(lines::save)
            pricingSnapshots.save(accepted.toPricingSnapshotRecord(request, createdAt))
            events.save(
                CustomerOrderEventRecord(
                    id = "${accepted.order.orderId}:accepted",
                    orderId = accepted.order.orderId,
                    eventType = CustomerOrderEventType.ACCEPTED_FOR_FULFILLMENT,
                    sourceType = "CHECKOUT",
                    sourceId = request.checkoutId,
                    actorUserId = request.customerId,
                    metadata = if(dev.orestegabo.sequo_api.domain.testaccess.isNoFundsTestOrder(request.paymentReference)) "Test order accepted; no real funds moved." else "Paid order accepted for merchant fulfillment.",
                    createdAt = createdAt,
                )
            )
        }
        val merchantSubOrders = if (existingOrder == null) {
            createMissingMerchantSubOrders(orderRecord.id, request.lines)
        } else {
            merchantFulfillment.listForOrder(orderRecord.id)
        }

        return persistedSnapshot(orderRecord, merchantSubOrders)
    }

    private fun persistedSnapshot(order: CustomerOrderRecord, merchantSubOrders: List<MerchantSubOrderSnapshot>) =
        PersistedOrderFulfillment(
            order = order.toSnapshot(references),
            lines = lines.findByOrderIdOrderByLineIndexAsc(order.id).map { it.toSnapshot(references) },
            pricingSnapshot = pricingSnapshots.findById(order.id).orElse(null)?.toSnapshot(),
            merchantSubOrders = merchantSubOrders,
        )

    private fun toCustomerDetails(order: CustomerOrderRecord, ownedReturns: List<ReturnRequestRecord>): CustomerOrderDetails {
        val parts = merchantParts.findByOrderId(order.id)
        val merchantsByPart = parts.associate { it.id to it.merchantId }
        val hasExpiredShop = parts.any { it.responseExpiredAt != null }
        val underReview = merchantFulfillment.orderUnderReview(order)
        val cancellationReviews = if (underReview) merchantCancellations.findSubOrderIdsByOrderIdAndOutcome(
            order.id, MerchantCancellationOutcome.REVIEW_REQUESTED,
        ).toSet() else emptySet()
        val customerOrder = order.toSnapshot(references).let {
            when {
                order.orderStatus == CustomerOrderStatus.REFUNDED -> it.copy(customerFacingStatus = "Refund confirmation is unavailable.")
                order.orderStatus == CustomerOrderStatus.CANCELLED && hasExpiredShop ->
                    it.copy(customerFacingStatus = MerchantResponseDeadlineService.CANCELLED_MESSAGE)
                else -> it
            }
        }
        return CustomerOrderDetails(
            order = customerOrder,
            lines = lines.findByOrderIdOrderByLineIndexAsc(order.id).map { it.toSnapshot(references) },
            merchantSubOrders = parts.map { part ->
                part.customerProgress(customerOrder.publicReference, part.id?.let(cancellationReviews::contains) == true)
            },
            pricingSnapshot = pricingSnapshots.findById(order.id).orElse(null)?.let { pricing ->
                CustomerOrderPricingSnapshot(
                    currency = pricing.currency,
                    itemSubtotalCfa = pricing.itemSubtotalCfa,
                    serviceFeeTotalCfa = pricing.serviceFeeTotalCfa,
                    deliveryBaseFeeCfa = pricing.deliveryBaseFeeCfa,
                    subscriptionDiscountCfa = pricing.subscriptionDiscountCfa,
                    loyaltyDiscountCfa = pricing.loyaltyDiscountCfa,
                    referralCreditAppliedCfa = pricing.referralCreditAppliedCfa,
                    welcomeCreditAppliedCfa = pricing.welcomeCreditAppliedCfa,
                    customerDeliveryFeeCfa = pricing.customerDeliveryFeeCfa,
                    totalCfa = pricing.totalCfa,
                )
            },
            deliveries = deliveryMissions.findByOrderIdOrderByCreatedAtAsc(order.id).map {
                it.toTrackingSnapshot(references).customerView(merchantsByPart[it.merchantSubOrderId])
            },
            timeline = events.findByOrderIdOrderByCreatedAtAsc(order.id).map {
                CustomerOrderTimelineItem(it.eventType, it.createdAt)
            },
            orderUnderReview = underReview,
            refundStatus = refundStatus(order, ownedReturns, hasExpiredShop),
            refundAmountCfa = order.totalCfa.takeIf { order.expiryRefundState != null && it > 0 },
            refundUpdatedAt = order.expiryRefundUpdatedAt,
            returnState = when {
                ownedReturns.isEmpty() -> null
                ownedReturns.all { it.status == ReturnStatus.Rejected } -> CustomerReturnState.CLOSED
                else -> CustomerReturnState.ONGOING
            },
        )
    }

    private fun MerchantSubOrder.customerProgress(
        orderReference: String?,
        cancellationReviewPending: Boolean,
    ) = CustomerMerchantOrderProgress(
        id = requireNotNull(id),
        merchantId = merchantId,
        publicReference = references.referenceOrNull(PublicReferenceKind.MERCHANT_ORDER, id),
        orderReference = orderReference,
        status = status,
        responseState = responseState(),
        packageCount = packageCount,
        acceptedAt = acceptedAt,
        preparingAt = preparingAt,
        packedReadyAt = packedReadyAt,
        handedToCourierAt = handedToCourierAt,
        cancellationReviewPending = cancellationReviewPending,
    )

    private fun refundStatus(
        order: CustomerOrderRecord,
        ownedReturns: List<ReturnRequestRecord>,
        hasExpiredShop: Boolean,
    ): CustomerRefundStatus {
        if (hasExpiredShop && order.orderStatus in setOf(CustomerOrderStatus.CANCELLED, CustomerOrderStatus.ACCEPTED_FOR_FULFILLMENT)) {
            if (isNoFundsTestOrder(order.paymentReference) || order.totalCfa == 0) return CustomerRefundStatus.NOT_APPLICABLE
            return when (order.expiryRefundState) {
                OrderExpiryRefundState.QUEUED, OrderExpiryRefundState.SUBMITTING -> CustomerRefundStatus.INSTRUCTION_RECORDED
                OrderExpiryRefundState.SUBMITTED -> CustomerRefundStatus.SUBMITTED
                OrderExpiryRefundState.REVIEW_REQUIRED, null -> CustomerRefundStatus.REVIEW_REQUIRED
            }
        }
        if (order.orderStatus !in setOf(CustomerOrderStatus.DELIVERED, CustomerOrderStatus.RETURN_REQUESTED, CustomerOrderStatus.REFUNDED)) {
            return CustomerRefundStatus.NOT_RECORDED
        }
        return when {
            order.orderStatus == CustomerOrderStatus.REFUNDED -> CustomerRefundStatus.UNCONFIRMED
            ownedReturns.any { it.refundInstructionId != null } -> CustomerRefundStatus.INSTRUCTION_RECORDED
            ownedReturns.any { it.status == ReturnStatus.RefundPending || it.refundIdempotencyKey != null } -> CustomerRefundStatus.UNCONFIRMED
            else -> CustomerRefundStatus.NOT_RECORDED
        }
    }

    private fun createMissingMerchantSubOrders(
        orderId: String,
        orderLines: List<OrderLineRequest>,
    ): List<MerchantSubOrderSnapshot> =
        orderLines.groupBy { it.sellerId }
            .map { (merchantId, sellerLines) ->
                val legacyCode = "$orderId:$merchantId"
            val subOrderCode = if (legacyCode.length <= 64) legacyCode else {
                val digest = MessageDigest.getInstance("SHA-256").digest(legacyCode.toByteArray(Charsets.UTF_8))
                "SQ-" + Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
            }
                merchantFulfillment.findBySubOrderCode(subOrderCode)
                    ?: merchantFulfillment.create(
                        sellerLines.toSubOrderCommand(
                            orderId = orderId,
                            merchantId = merchantId,
                            subOrderCode = subOrderCode,
                            commissions = commissions,
                        ),
                        responseDeadlineEligible = true,
                    )
    }
}

@Service
class OrderDeliveryLifecycleService(
    private val orders: CustomerOrderRecordRepository,
    private val lines: CustomerOrderLineRecordRepository,
    private val events: CustomerOrderEventRecordRepository,
    private val merchantSubOrders: MerchantSubOrderRepository,
    private val settlements: SettlementPersistenceService,
    private val publisher: ApplicationEventPublisher,
    private val missions: DeliveryMissionRepository,
    @org.springframework.beans.factory.annotation.Value("\${sequo.returns.window-hours:72}") private val returnWindowHours: Long = 72,
    private val references: PublicReferenceRegistry? = null,
    private val relayParcels: RelayParcelRecordRepository? = null,
) {
    private val objectMapper = ObjectMapper()

    @Transactional
    fun markDeliveredFromMission(
        mission: DeliveryMissionSnapshot,
        actorUserId: String,
        deliveredAt: Instant = mission.deliveredAt ?: Instant.now(),
    ): CustomerOrderSnapshot? {
        if (mission.status !in deliveryTerminalStatuses) return null
        val order = orders.lockForCompletion(mission.orderId) ?: return null
        if (order.deliveredAt != null || order.orderStatus in setOf(CustomerOrderStatus.DELIVERED,
                CustomerOrderStatus.RETURN_REQUESTED, CustomerOrderStatus.REFUNDED)) {
            // Mission retries must retain the authoritative handoff and any later return/refund state.
            return order.toSnapshot(references)
        }
        if (order.orderStatus != CustomerOrderStatus.ACCEPTED_FOR_FULFILLMENT ||
            order.paymentStatus != PaymentValidationStatus.Validated
        ) return null

        val orderMissions = missions.findByOrderIdOrderByCreatedAtAsc(order.id)
        if (orderMissions.isNotEmpty()) {
            val completed = setOf(DeliveryMissionRecordStatus.DELIVERED_TO_CUSTOMER, DeliveryMissionRecordStatus.RELEASED_BY_RELAY, DeliveryMissionRecordStatus.HANDED_TO_SEQUO)
            val relayPickupParcels = if (orderMissions.any {
                it.status == DeliveryMissionRecordStatus.DEPOSITED_AT_RELAY || it.status == DeliveryMissionRecordStatus.CANCELLED
            }) {
                relayParcels?.findByOrderIdOrderByCreatedAtAsc(order.id).orEmpty().filter { it.riderPickupMissionId != null }
            } else emptyList()
            // A recorded rider handoff closes the inbound leg. Its linked outbound mission still has to finish.
            val orderMissionIds = orderMissions.mapNotNull { it.id }.toSet()
            val transferredDeposits = relayPickupParcels.filter {
                it.status == RelayParcelStatus.CollectedByCourier && it.riderPickupMissionId in orderMissionIds
            }
                .mapNotNull { it.deliveryMissionId }.toSet()
            val requiredMissions = orderMissions.filterNot { attempt ->
                attempt.status == DeliveryMissionRecordStatus.CANCELLED && relayPickupParcels.any { parcel ->
                    isRelayRiderPickupAttempt(parcel.id, attempt.deliveryCode) &&
                        (parcel.riderPickupMissionId != attempt.id || parcel.status != RelayParcelStatus.CollectedByCourier)
                }
            }
            val completedMissions = requiredMissions.filter { it.status in completed || it.id in transferredDeposits }
            val covered = completedMissions.mapNotNull { it.merchantSubOrderId }.toSet()
            if (completedMissions.size != requiredMissions.size ||
                (requiredMissions.any { it.merchantSubOrderId != null } && merchantSubOrders.findByOrderId(order.id).any { it.id !in covered })
            ) return null
        }
        if (order.route == OrderRoute.GroupedSequo && orderMissions.none { it.merchantSubOrderId == null && it.status in setOf(DeliveryMissionRecordStatus.DELIVERED_TO_CUSTOMER, DeliveryMissionRecordStatus.RELEASED_BY_RELAY) }) return null
        val returnWindowEndsAt = deliveredAt.plus(java.time.Duration.ofHours(returnWindowHours))
        order.orderStatus = CustomerOrderStatus.DELIVERED
        order.deliveredAt = deliveredAt
        order.returnWindowEndsAt = returnWindowEndsAt
        order.updatedAt = deliveredAt
        val saved = orders.save(order)

        saveEvent(
            CustomerOrderEventRecord(
                id = "${order.id}:delivered:${mission.id}",
                orderId = order.id,
                eventType = CustomerOrderEventType.DELIVERED,
                sourceType = "DELIVERY_MISSION",
                sourceId = mission.id,
                actorUserId = actorUserId,
                metadata = "Delivery mission ${mission.deliveryCode} completed.",
                createdAt = deliveredAt,
            )
        )
        saveEvent(
            CustomerOrderEventRecord(
                id = "${order.id}:return-window:${mission.id}",
                orderId = order.id,
                eventType = CustomerOrderEventType.RETURN_WINDOW_OPENED,
                sourceType = "DELIVERY_MISSION",
                sourceId = mission.id,
                actorUserId = actorUserId,
                metadata = "Return window ends at $returnWindowEndsAt.",
                createdAt = deliveredAt,
            )
        )
        accrueMerchantPayouts(saved, deliveredAt)
        publisher.publishEvent(saved.deliveryCompletedEvent(deliveredAt, returnWindowEndsAt))
        publisher.publishEvent(saved.deliveryNotificationEvent(mission, lines.findByOrderIdOrderByLineIndexAsc(order.id)))
        return saved.toSnapshot(references)
    }

    @Transactional(readOnly = true)
    fun listEvents(orderId: String): List<CustomerOrderEventSnapshot> {
        require(orderId.isNotBlank()) { "orderId is required." }
        return events.findByOrderIdOrderByCreatedAtAsc(orderId).map { it.toSnapshot(references) }
    }

    private fun saveEvent(event: CustomerOrderEventRecord) {
        if (!events.existsById(event.id)) events.save(event)
    }

    private fun accrueMerchantPayouts(order: CustomerOrderRecord, deliveredAt: Instant) {
        if(dev.orestegabo.sequo_api.domain.testaccess.isNoFundsTestOrder(order.paymentReference)) return
        merchantSubOrders.findByOrderId(order.id).forEach { subOrder ->
            val subOrderId = checkNotNull(subOrder.id) { "Persisted merchant sub-order id is required for settlement." }
            settlements.accrueMerchantPayout(
                MerchantPayoutAccrualCommand(
                    accrualId = "${order.id}:merchant-payout:$subOrderId",
                    merchantId = subOrder.merchantId,
                    orderId = order.id,
                    sourceOrderItemId = subOrderId,
                    merchantNetCfa = subOrder.merchantNetCfa,
                    commissionCfa = subOrder.commissionCfa,
                    platformMarginCfa = 0,
                    packageReceivedAt = deliveredAt,
                    workflowType = SettlementWorkflowType.DeliveryConfirmed,
                    activeReturnHold = true,
                )
            )
        }
    }

    private fun CustomerOrderRecord.deliveryNotificationEvent(
        mission: DeliveryMissionSnapshot,
        orderLines: List<CustomerOrderLineRecord>,
    ): NotificationWorkflowEvent =
        NotificationWorkflowEvent(
            eventId = "${id}:delivery-completed",
            eventType = NotificationEventType.DIRECT_DELIVERED,
            aggregateType = "ORDER",
            aggregateId = id,
            payload = objectMapper.writeValueAsString(
                mapOf(
                    "customerUserId" to customerId,
                    "merchantUserIds" to orderLines.map { it.sellerId }.distinct(),
                    "title" to "Order delivered",
                    "body" to "Order $id was delivered. The return window is open for 72 hours.",
                    "actionUrl" to "/orders/$id",
                    "messagePayload" to mapOf(
                        "orderId" to id,
                        "deliveryMissionId" to mission.id,
                        "returnWindowEndsAt" to returnWindowEndsAt.toString(),
                    ),
                )
            ),
        )
}

private fun OrderProcessingResult.AcceptedForFulfillment.toOrderRecord(
    request: OrderProcessingRequest,
    createdAt: Instant,
) = CustomerOrderRecord(
    id = order.orderId,
    checkoutId = order.checkoutId,
    customerId = request.customerId,
    serviceLevel = order.serviceLevel,
    route = order.fulfillmentPlan.route,
    fulfillmentPriority = order.fulfillmentPlan.priority,
    requiresConsolidation = order.fulfillmentPlan.requiresConsolidation,
    customerFacingStatus = order.fulfillmentPlan.customerFacingStatus,
    itemSubtotalCfa = order.pricing.itemSubtotalCfa,
    deliveryFeeCfa = order.pricing.delivery.finalDeliveryFeeCfa,
    totalCfa = order.pricing.totalCfa,
    paymentProvider = request.paymentProvider.value,
    paymentReference = request.paymentReference,
    providerReference = order.payment.providerReference,
    paymentStatus = order.payment.status,
    orderStatus = CustomerOrderStatus.ACCEPTED_FOR_FULFILLMENT,
    deliveredAt = null,
    returnWindowEndsAt = null,
    createdAt = createdAt,
    updatedAt = createdAt,
)

private fun OrderProcessingResult.AcceptedForFulfillment.toPricingSnapshotRecord(
    request: OrderProcessingRequest,
    createdAt: Instant,
) = OrderPricingSnapshotRecord(
    orderId = order.orderId,
    checkoutId = order.checkoutId,
    customerId = request.customerId,
    pricingVersion = CURRENT_ORDER_PRICING_VERSION,
    quoteId = null,
    currency = "CFA",
    serviceLevel = order.serviceLevel,
    route = order.fulfillmentPlan.route,
    merchantIds = request.lines.map { it.sellerId }.distinct().sorted().joinToString(","),
    itemSubtotalCfa = order.pricing.itemSubtotalCfa,
    platformMarginTotalCfa = 0,
    serviceFeeTotalCfa = 0,
    deliveryDistanceKm = request.deliveryDistanceKm,
    rawDistanceMeters = null,
    distanceSource = "REQUEST_DISTANCE_KM",
    deliveryBillableKm = order.pricing.delivery.billableKm,
    deliveryBaseFeeCfa = order.pricing.delivery.baseFeeCfa,
    subscriptionDiscountCfa = order.pricing.delivery.subscriptionDiscountCfa,
    loyaltyDiscountCfa = order.pricing.delivery.loyaltyDiscountCfa,
    referralCreditAppliedCfa = order.pricing.delivery.referralCreditAppliedCfa,
    customerDeliveryFeeCfa = order.pricing.delivery.finalDeliveryFeeCfa,
    courierFeeEstimateCfa = null,
    deliveryShortfallEstimateCfa = null,
    bargainingLockIds = request.lines.mapIndexedNotNull { index, line ->
        line.negotiatedUnitPriceCfa?.let { line.bargainingLockId ?: "${order.orderId}:line:$index" }
    }.joinToString(",").ifBlank { null },
    totalCfa = order.pricing.totalCfa,
    createdAt = createdAt,
    welcomeCreditAppliedCfa = order.pricing.welcomeCreditAppliedCfa,
)

private fun OrderLineRequest.toLineRecord(orderId: String, index: Int, createdAt: Instant): CustomerOrderLineRecord {
    val effectiveUnitPrice = effectiveUnitPriceCfa
    val lineTotal = Math.multiplyExact(effectiveUnitPrice, quantity)
    return CustomerOrderLineRecord(
        id = "$orderId:line:$index",
        orderId = orderId,
        productId = productId,
        sellerId = sellerId,
        sellerName = sellerName,
        productName = productName,
        category = category,
        quantity = quantity,
        unitPriceCfa = unitPriceCfa,
        negotiatedUnitPriceCfa = negotiatedUnitPriceCfa,
        effectiveUnitPriceCfa = effectiveUnitPrice,
        lineTotalCfa = lineTotal,
        photoEvidenceType = photoEvidenceType(),
        lineIndex = index,
        createdAt = createdAt,
        optionLabel = optionLabel,
        preparationNote = preparationNote,
        packingSnapshot = packingSnapshot?.toStoredPackingJson(),
    )
}

private fun List<OrderLineRequest>.toSubOrderCommand(
    orderId: String,
    merchantId: String,
    subOrderCode: String,
    commissions: MerchantCommissionConfigurationService,
): CreateMerchantSubOrderCommand {
    val subtotal = sumOf { Math.multiplyExact(it.effectiveUnitPriceCfa, it.quantity) }
    val commission = commissions.calculateForMerchant(
        merchantId = merchantId,
        baseAmountCfa = subtotal,
        platformMarginCfa = 0,
    )
    return CreateMerchantSubOrderCommand(
        subOrderCode = subOrderCode,
        orderId = orderId,
        merchantId = merchantId,
        itemSubtotalCfa = subtotal,
        commissionRateBps = commission.commissionRateBps,
        commissionCfa = commission.commissionCfa,
        merchantNetCfa = commission.merchantNetCfa,
    )
}

private fun OrderLineRequest.photoEvidenceType(): String =
    when (photoEvidence) {
        is ProductPhotoEvidence.LiveCameraCapture -> "LIVE_CAMERA_CAPTURE"
        ProductPhotoEvidence.GenericCatalogImage -> "GENERIC_CATALOG_IMAGE"
        ProductPhotoEvidence.DemoIllustration -> "DEMO_ILLUSTRATION"
        ProductPhotoEvidence.Missing -> "MISSING"
        ProductPhotoEvidence.GalleryUpload -> "GALLERY_UPLOAD"
    }

private fun CustomerOrderRecord.toSnapshot(references: PublicReferenceRegistry? = null) = CustomerOrderSnapshot(
    testOrder = dev.orestegabo.sequo_api.domain.testaccess.isNoFundsTestOrder(paymentReference),
    id = id,
    checkoutId = checkoutId,
    customerId = customerId,
    serviceLevel = serviceLevel,
    route = route,
    fulfillmentPriority = fulfillmentPriority,
    requiresConsolidation = requiresConsolidation,
    publicReference = references.referenceOrNull(PublicReferenceKind.ORDER, id),
    checkoutReference = references.referenceOrNull(PublicReferenceKind.CHECKOUT, checkoutId),
    customerReference = references.referenceOrNull(PublicReferenceKind.USER, customerId),
    customerFacingStatus = effectiveCustomerFacingStatus(),
    itemSubtotalCfa = itemSubtotalCfa,
    deliveryFeeCfa = deliveryFeeCfa,
    totalCfa = totalCfa,
    paymentProvider = paymentProvider,
    paymentReference = paymentReference,
    providerReference = providerReference,
    paymentStatus = paymentStatus,
    orderStatus = orderStatus,
    deliveredAt = deliveredAt,
    returnWindowEndsAt = returnWindowEndsAt,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

private fun CustomerOrderLineRecord.toSnapshot(references: PublicReferenceRegistry? = null) = CustomerOrderLineSnapshot(
    id = id,
    orderId = orderId,
    productId = productId,
    sellerId = sellerId,
    sellerName = sellerName,
    orderReference = references.referenceOrNull(PublicReferenceKind.ORDER, orderId),
    productReference = references.referenceOrNull(PublicReferenceKind.PRODUCT, productId),
    sellerReference = references.referenceOrNull(PublicReferenceKind.MERCHANT, sellerId),
    productName = productName,
    category = category,
    quantity = quantity,
    unitPriceCfa = unitPriceCfa,
    negotiatedUnitPriceCfa = negotiatedUnitPriceCfa,
    effectiveUnitPriceCfa = effectiveUnitPriceCfa,
    lineTotalCfa = lineTotalCfa,
    photoEvidenceType = photoEvidenceType,
    lineIndex = lineIndex,
    optionLabel = optionLabel,
    preparationNote = preparationNote,
)

private fun OrderPricingSnapshotRecord.toSnapshot() = OrderPricingAuditSnapshot(
    orderId = orderId,
    checkoutId = checkoutId,
    customerId = customerId,
    pricingVersion = pricingVersion,
    quoteId = quoteId,
    currency = currency,
    serviceLevel = serviceLevel,
    route = route,
    merchantIds = merchantIds.splitCsv(),
    itemSubtotalCfa = itemSubtotalCfa,
    platformMarginTotalCfa = platformMarginTotalCfa,
    serviceFeeTotalCfa = serviceFeeTotalCfa,
    deliveryDistanceKm = deliveryDistanceKm,
    rawDistanceMeters = rawDistanceMeters,
    distanceSource = distanceSource,
    deliveryBillableKm = deliveryBillableKm,
    deliveryBaseFeeCfa = deliveryBaseFeeCfa,
    subscriptionDiscountCfa = subscriptionDiscountCfa,
    loyaltyDiscountCfa = loyaltyDiscountCfa,
    referralCreditAppliedCfa = referralCreditAppliedCfa,
    customerDeliveryFeeCfa = customerDeliveryFeeCfa,
    courierFeeEstimateCfa = courierFeeEstimateCfa,
    deliveryShortfallEstimateCfa = deliveryShortfallEstimateCfa,
    bargainingLockIds = bargainingLockIds?.splitCsv() ?: emptyList(),
    totalCfa = totalCfa,
    createdAt = createdAt,
    welcomeCreditAppliedCfa = welcomeCreditAppliedCfa,
)

private fun CustomerOrderEventRecord.toSnapshot(references: PublicReferenceRegistry? = null) = CustomerOrderEventSnapshot(
    id = id,
    orderId = orderId,
    eventType = eventType,
    sourceType = sourceType,
    sourceId = sourceId,
    actorUserId = actorUserId,
    orderReference = references.referenceOrNull(PublicReferenceKind.ORDER, orderId),
    actorReference = references.referenceOrNull(PublicReferenceKind.USER, actorUserId),
    sourceReference = when (sourceType) {
        "DELIVERY_MISSION" -> references.referenceOrNull(PublicReferenceKind.DELIVERY, sourceId)
        "MERCHANT_SUB_ORDER" -> references.referenceOrNull(PublicReferenceKind.MERCHANT_ORDER, sourceId)
        "CHECKOUT" -> references.referenceOrNull(PublicReferenceKind.CHECKOUT, sourceId)
        else -> null
    },
    metadata = metadata,
    createdAt = createdAt,
)

private val deliveryTerminalStatuses = setOf(
    DeliveryMissionRecordStatus.DELIVERED_TO_CUSTOMER,
    DeliveryMissionRecordStatus.RELEASED_BY_RELAY,
)

private fun String.splitCsv(): List<String> =
    split(",").map { it.trim() }.filter { it.isNotBlank() }

private const val CURRENT_ORDER_PRICING_VERSION = "order-pricing-v1"
