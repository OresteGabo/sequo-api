package dev.orestegabo.sequo_api.domain.relay

import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo.reference.PublicReferenceKind
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.hasRole
import dev.orestegabo.sequo_api.domain.delivery.CreateDeliveryMissionCommand
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMission
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionRecordDestination
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionRecordMode
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionRecordStatus
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionRepository
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionService
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionServiceResult
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionSnapshot
import dev.orestegabo.sequo_api.domain.delivery.OperatorPickupSource
import dev.orestegabo.sequo_api.domain.hub.HubLockerAvailabilityReason
import dev.orestegabo.sequo_api.domain.hub.HubLockerStatus
import dev.orestegabo.sequo_api.domain.hub.RelayLockerRepository
import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecord
import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecordRepository
import dev.orestegabo.sequo_api.domain.order.CustomerOrderStatus
import dev.orestegabo.sequo_api.domain.order.PendingPaymentCheckoutRepository
import dev.orestegabo.sequo_api.domain.order.readPendingRequest
import dev.orestegabo.sequo_api.domain.payment.PaymentValidationStatus
import dev.orestegabo.sequo_api.domain.reference.PublicReferenceRegistry
import dev.orestegabo.sequo_api.domain.reference.referenceOrNull
import java.security.MessageDigest
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

data class RelayRiderPickupView(
    val missionId: String,
    val missionReference: String?,
    val missionStatus: DeliveryMissionRecordStatus,
    val courierId: String?,
    val courierReference: String?,
    val assignmentAttempt: Long?,
    val customerReleaseBlocked: Boolean,
    val canReleaseToRider: Boolean,
)

class RelayRiderPickupException(val status: HttpStatus, val code: String, message: String) : RuntimeException(message)

private fun relayPickupCodePrefix(parcelId: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(parcelId.encodeToByteArray()).toHexString()
    return "RELAY-COLLECTION-${digest.take(24)}-"
}

internal fun isRelayRiderPickupAttempt(parcelId: String, deliveryCode: String): Boolean {
    val prefix = relayPickupCodePrefix(parcelId)
    return deliveryCode.startsWith(prefix) && deliveryCode.removePrefix(prefix).toLongOrNull()?.let { it > 0 } == true
}

@Service
class RelayRiderPickupService(
    private val records: RelayParcelRecordRepository,
    private val parcels: RelayParcelPersistenceService,
    private val orders: CustomerOrderRecordRepository,
    private val missions: DeliveryMissionRepository,
    private val delivery: DeliveryMissionService,
    private val pendingCheckouts: PendingPaymentCheckoutRepository,
    private val points: RelayPointRepository,
    private val lockers: RelayLockerRepository,
    private val references: PublicReferenceRegistry,
) {
    private val mapper = ObjectMapper()

    @Transactional(readOnly = true)
    fun view(parcel: RelayParcel, actor: Authentication): RelayRiderPickupView? {
        val missionId = parcel.riderPickupMissionId ?: return null
        val mission = missions.findById(missionId).orElse(null) ?: return null
        val awaitingHandoff = parcel.status.awaitingPickup && parcel.collectedAt == null
        val assignmentAttempt = mission.offerAttempt.takeIf {
            mission.status == DeliveryMissionRecordStatus.ACCEPTED_BY_COURIER && mission.courierId != null
        }
        val managesSite = actor.hasRole(RoleCode.RELAY_PARTNER) && points.findById(parcel.relayPointId).orElse(null)
            ?.let { it.status == "ACTIVE" && it.operatorUserId == actor.name } == true
        return RelayRiderPickupView(
            missionId = missionId,
            missionReference = references.referenceOrNull(PublicReferenceKind.DELIVERY, missionId),
            missionStatus = mission.status,
            courierId = mission.courierId,
            courierReference = references.referenceOrNull(PublicReferenceKind.COURIER, mission.courierId),
            assignmentAttempt = assignmentAttempt,
            customerReleaseBlocked = awaitingHandoff && mission.status != DeliveryMissionRecordStatus.CANCELLED,
            canReleaseToRider = awaitingHandoff && assignmentAttempt != null && managesSite,
        )
    }

    @Transactional
    fun reserve(parcelId: String, actorUserId: String, customerApproved: Boolean, reason: String): DeliveryMissionSnapshot {
        if (!customerApproved) fail(HttpStatus.BAD_REQUEST, "relay_pickup_approval_required", "Record the customer's agreement before dispatching a relay pickup.")
        val reference = records.reference(parcelId) ?: missing()
        // The customer release takes the same locks in the same order.
        val order = reference.orderId?.let(orders::lockForCompletion) ?: unavailable()
        val inbound = reference.deliveryMissionId?.let(missions::lockForAction) ?: unavailable()
        val parcel = records.lockForPickup(parcelId) ?: missing()
        val current = parcel.riderPickupMissionId?.let { missions.findById(it).orElse(null) ?: unavailable() }
        if (current != null && current.status != DeliveryMissionRecordStatus.CANCELLED) {
            if (current.orderId != order.id || !isRelayRiderPickupAttempt(parcelId, current.deliveryCode)) unavailable()
            return delivery.get(requireNotNull(current.id)) ?: unavailable()
        }
        requireCurrentCustody(parcel, inbound, order)
        if (points.findById(parcel.relayPointId).orElse(null)?.status != "ACTIVE") unavailable()
        val home = pendingCheckouts.findById(order.checkoutId).orElse(null)?.requestPayload
            ?.let(mapper::readPendingRequest)?.homeDestination
        if (home == null || home.addressId.isBlank()) {
            fail(HttpStatus.CONFLICT, "relay_pickup_home_destination_required", "A verified home destination from the paid order is required for rider collection.")
        }
        val at = Instant.now().truncatedTo(ChronoUnit.MICROS)
        val created = delivery.create(
            CreateDeliveryMissionCommand(
                deliveryCode = relayPickupCodePrefix(parcelId) + (parcel.version + 1),
                orderId = order.id,
                deliveryMode = DeliveryMissionRecordMode.STANDARD,
                destinationType = DeliveryMissionRecordDestination.CUSTOMER_ADDRESS,
            ),
            at,
        )
        parcel.riderPickupMissionId = created.id
        parcel.updatedAt = at
        parcels.appendRiderCustodyEvent(
            RelayCustodyEvent(UUID.randomUUID().toString(), parcelId, actorUserId, RelayCustodyEventType.RiderPickupReserved, reason, null, at),
        )
        return created
    }

    @Transactional
    fun handoff(
        parcelId: String,
        missionId: String,
        courierId: String,
        assignmentAttempt: Long,
        actorUserId: String,
        proof: String,
        idempotencyKey: String,
    ): RelayParcelAccepted {
        val reference = records.reference(parcelId) ?: missing()
        val order = reference.orderId?.let(orders::lockForCompletion) ?: unavailable()
        val inbound = reference.deliveryMissionId?.let(missions::lockForAction) ?: unavailable()
        if (reference.riderPickupMissionId != missionId) unavailable()
        val outbound = missions.lockForAction(missionId) ?: unavailable()
        val record = records.lockForPickup(parcelId) ?: missing()
        val site = points.lockForAdministration(record.relayPointId)
        if (site == null || site.status != "ACTIVE" || site.operatorUserId != actorUserId) {
            fail(HttpStatus.FORBIDDEN, "relay_operator_scope", "Only the assigned relay operator may confirm physical rider handoff.")
        }
        if (record.riderPickupMissionId != missionId || outbound.orderId != order.id ||
            outbound.courierId != courierId || outbound.offerAttempt != assignmentAttempt
        ) unavailable()
        val parcel = parcels.findParcel(parcelId) ?: missing()
        val prior = parcel.custodyEvents.firstOrNull {
            it.type == RelayCustodyEventType.RiderCollection && it.idempotencyKey == idempotencyKey
        }
        if (prior != null) {
            if (record.status != RelayParcelStatus.CollectedByCourier || prior.actorUserId != actorUserId || prior.metadata != proof) {
                fail(HttpStatus.CONFLICT, "relay_pickup_idempotency_conflict", "This confirmation key already belongs to another handoff.")
            }
            return RelayParcelAccepted(parcel, event = prior)
        }
        requireCurrentCustody(record, inbound, order)
        val at = Instant.now().truncatedTo(ChronoUnit.MICROS)
        if (delivery.completeOperatorPickup(missionId, courierId, assignmentAttempt, actorUserId, proof, OperatorPickupSource.RELAY_POINT, at)
            !is DeliveryMissionServiceResult.Success
        ) unavailable()
        val event = RelayCustodyEvent(
            UUID.randomUUID().toString(), parcelId, actorUserId, RelayCustodyEventType.RiderCollection, proof, idempotencyKey, at,
        )
        record.status = RelayParcelStatus.CollectedByCourier
        record.collectedAt = at
        record.updatedAt = at
        parcels.appendRiderCustodyEvent(event)
        record.lockerId?.let(lockers::lockForDeposit)?.takeIf {
            it.relayPointId == record.relayPointId && it.status == HubLockerStatus.OCCUPIED &&
                it.availabilityReason == HubLockerAvailabilityReason.SYSTEM_OCCUPIED
        }?.let {
            it.status = HubLockerStatus.AVAILABLE
            it.availabilityReason = HubLockerAvailabilityReason.OPERATOR_CONFIRMED_AVAILABLE
            it.updatedByUserId = actorUserId
            it.updatedAt = at
        }
        return RelayParcelAccepted(
            parcel.copy(status = record.status, collectedAt = at, updatedAt = at, custodyEvents = parcel.custodyEvents + event),
            event = event,
        )
    }

    private fun requireCurrentCustody(parcel: RelayParcelRecord, inbound: DeliveryMission, order: CustomerOrderRecord) {
        if (parcel.orderId != order.id || parcel.deliveryMissionId != inbound.id || inbound.orderId != order.id ||
            inbound.destinationType != DeliveryMissionRecordDestination.RELAY_POINT || inbound.relayPointId != parcel.relayPointId ||
            inbound.status != DeliveryMissionRecordStatus.DEPOSITED_AT_RELAY || parcel.returnId != null ||
            !parcel.status.awaitingPickup || parcel.depositedAt == null || parcel.pickedUpAt != null || parcel.collectedAt != null ||
            order.paymentStatus != PaymentValidationStatus.Validated || order.orderStatus != CustomerOrderStatus.ACCEPTED_FOR_FULFILLMENT
        ) unavailable()
    }

    private fun missing(): Nothing = fail(HttpStatus.NOT_FOUND, "parcel_not_found", "Relay parcel was not found.")
    private fun unavailable(): Nothing =
        fail(HttpStatus.CONFLICT, "relay_rider_pickup_unavailable", "Parcel custody or rider assignment changed. Refresh and verify the current handoff.")

    private fun fail(status: HttpStatus, code: String, message: String): Nothing =
        throw RelayRiderPickupException(status, code, message)
}
