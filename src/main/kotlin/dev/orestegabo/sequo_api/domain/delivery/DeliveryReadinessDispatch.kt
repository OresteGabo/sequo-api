package dev.orestegabo.sequo_api.domain.delivery

import dev.orestegabo.sequo_api.domain.order.readPricingSnapshot

import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecordRepository
import dev.orestegabo.sequo_api.domain.order.CustomerOrderStatus
import dev.orestegabo.sequo_api.domain.payment.PaymentValidationStatus
import dev.orestegabo.sequo_api.domain.order.OrderRoute
import dev.orestegabo.sequo_api.domain.order.OrderServiceLevel
import dev.orestegabo.sequo_api.domain.order.readPendingRequest
import java.security.MessageDigest
import java.time.Instant
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

data class DeliveryDispatchRunResult(
    val dispatchRunId: String? = null,
    val scannedReadySubOrders: Int,
    val createdMissions: List<DeliveryMissionSnapshot>,
    val existingMissions: List<DeliveryMissionSnapshot>,
    val skippedSubOrders: List<DeliveryDispatchSkippedSubOrder>,
)

data class DeliveryDispatchSkippedSubOrder(
    val subOrderId: String,
    val orderId: String,
    val merchantId: String,
    val reason: String,
)

@Service
class DeliveryReadinessDispatchService(
    private val subOrders: MerchantSubOrderRepository,
    private val missions: DeliveryMissionRepository,
    private val dispatchRuns: DeliveryDispatchRunRepository,
    private val deliveryMissionService: DeliveryMissionService,
    private val orders: CustomerOrderRecordRepository,
    private val pending: dev.orestegabo.sequo_api.domain.order.PendingPaymentCheckoutRepository,
    private val manifests: ConsolidationManifestRepository,
    private val merchantCancellations: MerchantCancellationRepository,
) {
    @Transactional
    fun dispatchReadySubOrders(limit: Int = 50, at: Instant = Instant.now()): DeliveryDispatchRunResult {
        require(limit in 1..200) { "limit must be between 1 and 200." }
        val readySubOrders = subOrders.findTop200ByStatusOrderByUpdatedAtAsc(MerchantSubOrderStatus.PACKED_READY)
            .take(limit)
        val created = mutableListOf<DeliveryMissionSnapshot>()
        val existing = mutableListOf<DeliveryMissionSnapshot>()
        val skipped = mutableListOf<DeliveryDispatchSkippedSubOrder>()

        readySubOrders.forEach { subOrder ->
            val subOrderId = requireNotNull(subOrder.id)
            missions.findByMerchantSubOrderId(subOrderId)?.let {
                existing += deliveryMissionService.missionSnapshot(it)
                return@forEach
            }
            val order = orders.lockForCompletion(subOrder.orderId)
            if (order == null) {
                skipped += subOrder.skipped("order_not_found")
                return@forEach
            }
            if (order.paymentStatus != PaymentValidationStatus.Validated ||
                order.orderStatus != CustomerOrderStatus.ACCEPTED_FOR_FULFILLMENT
            ) {
                skipped += subOrder.skipped("order_not_paid_or_active")
                return@forEach
            }
            missions.findByMerchantSubOrderId(subOrderId)?.let {
                existing += deliveryMissionService.missionSnapshot(it)
                return@forEach
            }
            if (merchantCancellations.existsByOrderIdAndOutcome(order.id, MerchantCancellationOutcome.REVIEW_REQUESTED)) {
                skipped += subOrder.skipped("merchant_cancellation_review_required")
                return@forEach
            }
            if (subOrders.existsByOrderIdAndResponseDisposition(order.id, MerchantResponseDeadlineService.OPERATIONS_REVIEW_REQUIRED)) {
                skipped += subOrder.skipped("merchant_response_expired_operations_review_required")
                return@forEach
            }
            if (order.route == OrderRoute.GroupedSequo || (order.requiresConsolidation && order.route == OrderRoute.FastDelivery)) {
                val manifest = manifests.findByOrderId(order.id)
                // Keep already-dispatched legacy home legs on their original route.
                val legacyDirectDelivery = order.route == OrderRoute.FastDelivery &&
                    missions.findByOrderIdOrderByCreatedAtAsc(order.id).any { it.destinationType == DeliveryMissionRecordDestination.CUSTOMER_ADDRESS }
                if (!legacyDirectDelivery && (manifest == null || order.route != OrderRoute.GroupedSequo ||
                    manifest.status != ConsolidationStatus.ReadyForSequoPickup)) {
                    skipped += subOrder.skipped("awaiting_consolidation_approval")
                    return@forEach
                }
            }
            val plan = order.route.dispatchPlan()
            if (plan == null) {
                skipped += subOrder.skipped("customer_pickup_does_not_need_courier_mission")
                return@forEach
            }
            val checkout = pending.findById(order.checkoutId).orElse(null)
            val request = checkout?.requestPayload?.let { com.fasterxml.jackson.databind.ObjectMapper().readPendingRequest(it) }
            // Preserve the existing undiscounted delivery estimate for courier assignment;
            // customer benefits are borne by SEQUO, not deducted from independent courier pay.
            val courierEstimate = request?.deliveryOption?.scheduledPricing?.distanceBaseFeeCfa
                ?: checkout?.pricingPayload?.let { com.fasterxml.jackson.databind.ObjectMapper().readPricingSnapshot(it).delivery.baseFeeCfa }
                ?: order.deliveryFeeCfa
            created += deliveryMissionService.create(
                CreateDeliveryMissionCommand(
                    deliveryCode = subOrder.deliveryCode(subOrderId),
                    orderId = subOrder.orderId,
                    merchantSubOrderId = subOrderId,
                    deliveryMode = request?.deliveryOption?.missionMode ?: plan.modeFor(order.serviceLevel),
                    deliveryOption = request?.deliveryOption,
                    subscriberPriority = request?.subscriberPriority ?: false,
                    destinationType = plan.destination,
                    relayDestination = request?.relayDestination,
                    customerDeliveryFeeCfa = order.deliveryFeeCfa,
                    courierFeeCfa = courierEstimate,
                    shortfallCfa = (courierEstimate - order.deliveryFeeCfa).coerceAtLeast(0),
                ),
                at = at,
            )
        }

        val result = DeliveryDispatchRunResult(
            scannedReadySubOrders = readySubOrders.size,
            createdMissions = created,
            existingMissions = existing,
            skippedSubOrders = skipped,
        )
        val dispatchRun = dispatchRuns.save(result.toRecord(at))
        return result.copy(dispatchRunId = requireNotNull(dispatchRun.id))
    }
}

private fun DeliveryDispatchRunResult.toRecord(createdAt: Instant): DeliveryDispatchRunRecord =
    DeliveryDispatchRunRecord(
        scannedReadySubOrders = scannedReadySubOrders,
        createdMissionIds = createdMissions.map { it.id }.joinToString(","),
        existingMissionIds = existingMissions.map { it.id }.joinToString(","),
        skippedSubOrderIds = skippedSubOrders.map { it.subOrderId }.joinToString(","),
        skippedReasons = skippedSubOrders.map { it.reason }.distinct().joinToString(","),
        createdAt = createdAt,
    )

private data class DispatchPlan(
    val destination: DeliveryMissionRecordDestination,
    val regularMode: DeliveryMissionRecordMode,
    val primeMode: DeliveryMissionRecordMode = regularMode,
) {
    fun modeFor(serviceLevel: OrderServiceLevel): DeliveryMissionRecordMode =
        if (serviceLevel == OrderServiceLevel.Regular) regularMode else primeMode
}

private fun OrderRoute.dispatchPlan(): DispatchPlan? =
    when (this) {
        OrderRoute.FastDelivery -> DispatchPlan(
            destination = DeliveryMissionRecordDestination.CUSTOMER_ADDRESS,
            regularMode = DeliveryMissionRecordMode.EXPRESS,
            primeMode = DeliveryMissionRecordMode.STANDARD,
        )
        OrderRoute.GroupedSequo -> DispatchPlan(
            destination = DeliveryMissionRecordDestination.SEQUO_CONSOLIDATION,
            regularMode = DeliveryMissionRecordMode.PROGRAMMED,
        )
        OrderRoute.PointDeRelai -> DispatchPlan(
            destination = DeliveryMissionRecordDestination.RELAY_POINT,
            regularMode = DeliveryMissionRecordMode.RELAY,
        )
        OrderRoute.Pickup -> null
    }

private fun MerchantSubOrder.skipped(reason: String) = DeliveryDispatchSkippedSubOrder(
    subOrderId = requireNotNull(id),
    orderId = orderId,
    merchantId = merchantId,
    reason = reason,
)

private fun MerchantSubOrder.deliveryCode(subOrderId: String): String =
    "DLV-${"$orderId:$subOrderId".sha256Hex().take(24)}"

private fun String.sha256Hex(): String =
    MessageDigest.getInstance("SHA-256")
        .digest(toByteArray())
        .joinToString("") { "%02x".format(it) }
