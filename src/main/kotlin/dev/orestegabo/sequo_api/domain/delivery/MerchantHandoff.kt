package dev.orestegabo.sequo_api.domain.delivery

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo.reference.PublicReferenceKind
import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecord
import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecordRepository
import dev.orestegabo.sequo_api.domain.order.CustomerOrderStatus
import dev.orestegabo.sequo_api.domain.order.CustomerPickupConfirmationRepository
import dev.orestegabo.sequo_api.domain.order.OrderRoute
import dev.orestegabo.sequo_api.domain.payment.PaymentValidationStatus
import dev.orestegabo.sequo_api.domain.reference.PublicReferenceRegistry
import dev.orestegabo.sequo_api.domain.relay.RelayPointRepository
import java.time.Instant
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

enum class MerchantHandoffState {
    NOT_READY,
    WAITING_FOR_DISPATCH,
    WAITING_FOR_RIDER,
    READY_FOR_RIDER,
    WAITING_FOR_CONSOLIDATION,
    READY_FOR_CUSTOMER,
    COLLECTED,
    ON_HOLD,
    UNAVAILABLE,
}

@JsonInclude(JsonInclude.Include.NON_NULL)
data class MerchantHandoffSnapshot(
    val subOrderId: String,
    val merchantId: String,
    val mode: MerchantFulfillmentMode,
    val state: MerchantHandoffState,
    val packageCount: Int,
    val reference: String,
    val collectedAt: Instant? = null,
    val reasonCode: String? = null,
    val deliveryReference: String? = null,
    val relayName: String? = null,
)

sealed interface MerchantHandoffLookup {
    data class Found(val snapshot: MerchantHandoffSnapshot) : MerchantHandoffLookup
    data object NotFound : MerchantHandoffLookup
    data object Forbidden : MerchantHandoffLookup
}

@Service
class MerchantHandoffService(
    private val parts: MerchantSubOrderRepository,
    private val orders: CustomerOrderRecordRepository,
    private val missions: DeliveryMissionRepository,
    private val manifests: ConsolidationManifestRepository,
    private val cancellations: MerchantCancellationRepository,
    private val customerPickups: CustomerPickupConfirmationRepository,
    private val relayPoints: RelayPointRepository,
    private val references: PublicReferenceRegistry,
) {
    private val json = ObjectMapper()

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun get(subOrderId: String, merchantId: String): MerchantHandoffLookup {
        val part = parts.findById(subOrderId).orElse(null) ?: return MerchantHandoffLookup.NotFound
        if (part.merchantId != merchantId) return MerchantHandoffLookup.Forbidden
        val parent = orders.findById(part.orderId).orElse(null)
        if (parent?.paymentStatus != PaymentValidationStatus.Validated) return MerchantHandoffLookup.NotFound

        val linked = missions.findByMerchantSubOrderId(subOrderId)?.takeIf { it.orderId == parent.id }
        val mode = parent.merchantFulfillmentMode(linked?.destinationType)
        val mission = linked?.takeIf { it.destinationType == mode.riderDestination() }
        val state = if (linked != null && mission == null && mode != MerchantFulfillmentMode.CUSTOMER_PICKUP) {
            HandoffState(MerchantHandoffState.UNAVAILABLE, "ROUTE_UNAVAILABLE")
        } else evaluate(parent, part, subOrderId, mode, mission)
        val showDeliveryReference = state.state in setOf(MerchantHandoffState.READY_FOR_RIDER, MerchantHandoffState.COLLECTED)
        val deliveryReference = mission?.id?.takeIf { showDeliveryReference }?.let {
            references.findReference(PublicReferenceKind.DELIVERY, it)
        }
        return MerchantHandoffLookup.Found(MerchantHandoffSnapshot(
            subOrderId = subOrderId,
            merchantId = part.merchantId,
            mode = mode,
            state = state.state,
            packageCount = part.packageCount,
            reference = references.findReference(PublicReferenceKind.MERCHANT_ORDER, subOrderId) ?: part.subOrderCode,
            collectedAt = state.collectedAt,
            reasonCode = state.reasonCode,
            deliveryReference = deliveryReference,
            relayName = mission?.takeIf { mode == MerchantFulfillmentMode.RELAY_PICKUP }?.publicRelayName(),
        ))
    }

    private fun evaluate(
        parent: CustomerOrderRecord,
        part: MerchantSubOrder,
        subOrderId: String,
        mode: MerchantFulfillmentMode,
        mission: DeliveryMission?,
    ): HandoffState {
        val customerPickup = mode == MerchantFulfillmentMode.CUSTOMER_PICKUP
        val collectedAt = if (customerPickup) {
            customerPickups.findByOrderIdOrderByConfirmedAtAsc(parent.id).firstOrNull { it.customerId == parent.customerId }?.confirmedAt
        } else mission?.recordedMerchantPickupAt()
        if (collectedAt != null) return HandoffState(MerchantHandoffState.COLLECTED, collectedAt = collectedAt)
        if (parent.orderStatus != CustomerOrderStatus.ACCEPTED_FOR_FULFILLMENT ||
            part.status in setOf(MerchantSubOrderStatus.CANCELLED, MerchantSubOrderStatus.REJECTED)) {
            return HandoffState(MerchantHandoffState.UNAVAILABLE, "ORDER_INACTIVE")
        }
        if (cancellations.existsBySubOrderIdAndOutcome(subOrderId, MerchantCancellationOutcome.REVIEW_REQUESTED) ||
            (mission == null && cancellations.existsByOrderIdAndOutcome(parent.id, MerchantCancellationOutcome.REVIEW_REQUESTED))) {
            return HandoffState(MerchantHandoffState.ON_HOLD, "CANCELLATION_REVIEW")
        }
        if (mission == null && parts.existsByOrderIdAndResponseDisposition(parent.id, MerchantResponseDeadlineService.OPERATIONS_REVIEW_REQUIRED)) {
            return HandoffState(MerchantHandoffState.ON_HOLD, "RESPONSE_REVIEW")
        }
        if (part.status == MerchantSubOrderStatus.HANDED_TO_COURIER) {
            return HandoffState(MerchantHandoffState.UNAVAILABLE, "CUSTODY_UNVERIFIED")
        }
        if (part.status != MerchantSubOrderStatus.PACKED_READY || part.packageCount <= 0) {
            return HandoffState(MerchantHandoffState.NOT_READY)
        }
        if (customerPickup) {
            val allReady = parts.findByOrderId(parent.id).all { it.status == MerchantSubOrderStatus.PACKED_READY && it.packageCount > 0 }
            return if (allReady) HandoffState(MerchantHandoffState.READY_FOR_CUSTOMER)
            else HandoffState(MerchantHandoffState.NOT_READY, "WAITING_FOR_OTHER_PACKAGES")
        }
        if (mode == MerchantFulfillmentMode.SEQUO_CONSOLIDATION) {
            val manifest = manifests.findByOrderId(parent.id)
            if (manifest?.status == ConsolidationStatus.Cancelled) return HandoffState(MerchantHandoffState.UNAVAILABLE, "ROUTE_UNAVAILABLE")
            if (manifest?.hasReadySellerHandoff(part, json) != true) {
                val otherPackagesPending = parts.findByOrderId(parent.id).any {
                    it.id != subOrderId && (it.status != MerchantSubOrderStatus.PACKED_READY || it.packageCount <= 0)
                }
                return HandoffState(MerchantHandoffState.WAITING_FOR_CONSOLIDATION,
                    "WAITING_FOR_OTHER_PACKAGES".takeIf { otherPackagesPending },
                )
            }
        }
        return when (mission?.status) {
            null -> HandoffState(MerchantHandoffState.WAITING_FOR_DISPATCH)
            DeliveryMissionRecordStatus.CREATED, DeliveryMissionRecordStatus.OFFERED_TO_COURIER -> HandoffState(MerchantHandoffState.WAITING_FOR_RIDER)
            DeliveryMissionRecordStatus.ACCEPTED_BY_COURIER -> if (mission.courierId != null && mission.acceptedAt != null) {
                HandoffState(MerchantHandoffState.READY_FOR_RIDER)
            } else HandoffState(MerchantHandoffState.UNAVAILABLE, "DISPATCH_UNAVAILABLE")
            DeliveryMissionRecordStatus.PROBLEM_REPORTED -> HandoffState(MerchantHandoffState.ON_HOLD, "DISPATCH_REVIEW")
            DeliveryMissionRecordStatus.CANCELLED -> HandoffState(MerchantHandoffState.UNAVAILABLE, "DISPATCH_UNAVAILABLE")
            else -> HandoffState(MerchantHandoffState.UNAVAILABLE, "CUSTODY_UNVERIFIED")
        }
    }

    private fun DeliveryMission.publicRelayName(): String? =
        relayDestinationPayload?.let { payload -> runCatching { json.readTree(payload).path("name").textValue() }.getOrNull() }
            ?.takeIf(String::isNotBlank)
            ?: relayPointId?.let { relayPoints.findById(it).orElse(null)?.name }

    private fun DeliveryMission.recordedMerchantPickupAt(): Instant? = pickupAt?.takeIf {
        courierId != null && !pickupProofActorId.isNullOrBlank() && !pickupProofMetadata.isNullOrBlank()
    }

    private data class HandoffState(
        val state: MerchantHandoffState,
        val reasonCode: String? = null,
        val collectedAt: Instant? = null,
    )
}

internal fun CustomerOrderRecord.merchantFulfillmentMode(destination: DeliveryMissionRecordDestination?): MerchantFulfillmentMode =
    when (route) {
        OrderRoute.FastDelivery -> if (requiresConsolidation && destination != DeliveryMissionRecordDestination.CUSTOMER_ADDRESS)
            MerchantFulfillmentMode.SEQUO_CONSOLIDATION else MerchantFulfillmentMode.HOME_DELIVERY
        OrderRoute.GroupedSequo -> MerchantFulfillmentMode.SEQUO_CONSOLIDATION
        OrderRoute.Pickup -> MerchantFulfillmentMode.CUSTOMER_PICKUP
        OrderRoute.PointDeRelai -> MerchantFulfillmentMode.RELAY_PICKUP
    }

internal fun MerchantFulfillmentMode.riderDestination(): DeliveryMissionRecordDestination? = when (this) {
    MerchantFulfillmentMode.HOME_DELIVERY -> DeliveryMissionRecordDestination.CUSTOMER_ADDRESS
    MerchantFulfillmentMode.RELAY_PICKUP -> DeliveryMissionRecordDestination.RELAY_POINT
    MerchantFulfillmentMode.SEQUO_CONSOLIDATION -> DeliveryMissionRecordDestination.SEQUO_CONSOLIDATION
    MerchantFulfillmentMode.CUSTOMER_PICKUP -> null
}

internal fun ConsolidationManifestRecord.hasReadySellerHandoff(part: MerchantSubOrder, json: ObjectMapper): Boolean =
    status == ConsolidationStatus.ReadyForSequoPickup && json.readTree(sellerPackagesJson).any {
        it.path("subOrderId").textValue() == part.id && it.path("merchantId").textValue() == part.merchantId &&
            it.path("ready").asBoolean() && !it.path("collected").asBoolean() && it.path("packageCount").asInt() == part.packageCount
    }
