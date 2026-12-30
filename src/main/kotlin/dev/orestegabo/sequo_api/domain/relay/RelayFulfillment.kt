package dev.orestegabo.sequo_api.domain.relay

import dev.orestegabo.sequo.reference.PublicReferenceKind
import dev.orestegabo.sequo_api.domain.reference.PublicReferenceRegistry
import dev.orestegabo.sequo_api.domain.reference.referenceOrNull
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.api.requireApiInput
import dev.orestegabo.sequo_api.domain.auth.*
import dev.orestegabo.sequo_api.domain.delivery.*
import dev.orestegabo.sequo_api.domain.hub.*
import dev.orestegabo.sequo_api.domain.order.*
import dev.orestegabo.sequo_api.domain.payment.PaymentValidationStatus
import java.security.MessageDigest
import java.time.Instant
import java.time.temporal.ChronoUnit
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.*

internal fun relayDepositParcelId(missionId: String): String = "mission-$missionId"

@Service
class RelayFulfillmentService(private val missions: DeliveryMissionRepository, private val delivery: DeliveryMissionService,
    private val orders: CustomerOrderRecordRepository, private val eligibility: RelayOrderEligibilityService,
    private val availability: RelayAvailabilityService, private val lockers: RelayLockerRepository, private val grids: RelayLockerGridRepository,
    private val credentials: RelayCustomerPickupService,
    private val parcels: RelayParcelApplicationService, private val parcelRecords: RelayParcelRecordRepository,
    private val administrativeUsers: dev.orestegabo.sequo_api.domain.auth.UserRepository,
    private val references: PublicReferenceRegistry? = null) {
    private fun eligibleOrder(order: CustomerOrderRecord): Boolean =
        order.paymentStatus == PaymentValidationStatus.Validated &&
            order.orderStatus == CustomerOrderStatus.ACCEPTED_FOR_FULFILLMENT &&
            relayCategoriesAllowed(eligibility.categories(order.id))

    @Transactional
    fun deposit(missionId: String, actor: String, relayPointId: String?, lockerCode: String?, proof: String?, key: String?): DeliveryMissionServiceResult {
        return depositInternal(missionId, actor, relayPointId, lockerCode, proof, key, false)
    }

    @Transactional
    fun depositBySequo(missionId: String, actor: String, relayPointId: String, lockerCode: String, proof: String, key: String): DeliveryMissionServiceResult {
        val user = administrativeUsers.findById(actor).orElse(null)
        require(user != null && user.active && user.status.canAuthenticate() && user.roles.any { it in RoleGroups.AdminOnly }) { "An active administrator is required." }
        val result = depositInternal(missionId, actor, relayPointId, lockerCode, proof, key, true)
        if (result is DeliveryMissionServiceResult.Rejected) throw IllegalArgumentException(result.message)
        return result
    }

    private fun depositInternal(
        missionId: String,
        actor: String,
        relayPointId: String?,
        lockerCode: String?,
        proof: String?,
        key: String?,
        bySequo: Boolean,
    ): DeliveryMissionServiceResult {
        // Use the common order → mission → relay → slot lock order.
        val orderId = missions.orderReference(missionId)
            ?: return rejected("mission_not_found", "Delivery mission was not found.")
        val order = orders.lockForCompletion(orderId)
            ?: return rejected("relay_order_unavailable", "The order is no longer available for relay delivery.")
        val mission = missions.lockForAction(missionId)
            ?: return rejected("mission_not_found", "Delivery mission was not found.")
        if (!bySequo && (mission.courierId == null || mission.courierId != delivery.courierIdForActor(actor))) {
            return rejected("courier_scope_mismatch", "Only the assigned courier may deposit this parcel.")
        }
        if (mission.destinationType != DeliveryMissionRecordDestination.RELAY_POINT) {
            return rejected("unsupported_delivery_destination", "This mission is not assigned to a relay.")
        }
        if (relayPointId.isNullOrBlank() || relayPointId != mission.relayPointId) {
            return rejected("relay_destination_mismatch", "Use the relay assigned to this mission.")
        }
        if (key.isNullOrBlank() || key.length > 128) {
            return rejected("invalid_idempotency_key", "A stable deposit retry key is required.")
        }
        val slotCode = lockerCode?.trim().orEmpty()
        if (slotCode.isEmpty()) return rejected("relay_slot_required", "Enter the relay storage slot code.")
        val depositProof = proof?.trim().orEmpty()
        if (depositProof.isEmpty()) return rejected("relay_deposit_proof_required", "Confirm the physical relay handoff.")
        val depositCode = MessageDigest.getInstance("SHA-256").digest("$missionId:$key".toByteArray()).toHexString()
        val existing = parcelRecords.findByDeliveryMissionId(missionId)
        if (existing.isNotEmpty()) {
            val parcel = existing.singleOrNull()
            val recordedSlot = parcel?.lockerId?.let { lockers.findById(it).orElse(null)?.lockerCode }
            if (parcel == null || parcel.relayPointId != relayPointId || parcel.depositCode != depositCode ||
                recordedSlot != slotCode || mission.relayDepositProofActorId != actor ||
                mission.relayDepositProofMetadata?.trim() != depositProof
            ) {
                return rejected("relay_deposit_conflict", "This request differs from the recorded deposit; refresh the mission.")
            }
            return DeliveryMissionServiceResult.Success(
                mission.toSnapshot(references).withParcelReference(parcel.id),
                "Relay deposit already recorded.",
            )
        }
        if (mission.status != DeliveryMissionRecordStatus.PICKED_UP_FROM_SELLER ||
            (bySequo && mission.pickupAt == null) || mission.relayDepositedAt != null || mission.deliveredAt != null
        ) {
            return rejected("invalid_mission_transition", "Recorded pickup and rider custody are required before relay deposit.")
        }
        if (!eligibleOrder(order)) {
            return rejected("relay_order_unavailable", "The order is no longer available for relay delivery.")
        }
        val at = Instant.now().truncatedTo(ChronoUnit.MICROS)
        when (availability.depositAvailability(relayPointId, mission.relayReroutedAt != null, at)) {
            RelayDepositAvailability.UNAVAILABLE ->
                return rejected("relay_site_unavailable", "This relay cannot receive parcels. Report a problem to operations.")
            RelayDepositAvailability.CLOSED ->
                return rejected("relay_site_closed", "This relay is closed. Report a problem to operations.")
            RelayDepositAvailability.AVAILABLE -> Unit
        }
        val locked = lockers.lockForSiteDeposit(relayPointId, slotCode)
        if (locked == null || locked.status == HubLockerStatus.MAINTENANCE || locked.adminBlocked ||
            !grids.existsByIdAndRelayPointIdAndActiveTrue(locked.relayLockerGridId, relayPointId)
        ) {
            return rejected("relay_slot_unavailable", "This storage slot is unavailable at the assigned relay.")
        }
        if (locked.status == HubLockerStatus.OCCUPIED || parcelRecords.hasActiveLockerCustody(locked.id)) {
            return rejected("relay_slot_occupied", "This storage slot is occupied. Ask the relay for a free slot.")
        }
        val result = if (bySequo) delivery.sequoDepositsAtRelay(missionId, actor, depositProof, at)
            else delivery.transitionIdempotent(missionId, actor, DeliveryMissionEvent.CourierDepositsAtRelay, key, depositProof, at = at)
        val recorded = when (result) {
            is DeliveryMissionServiceResult.Rejected -> return result
            is DeliveryMissionServiceResult.Success -> result
        }
        // An older low-level transition could have written a retry record without making a parcel.
        if (mission.relayDepositedAt != at) {
            return rejected("relay_deposit_conflict", "Refresh the mission before recording relay custody.")
        }
        val parcelId = relayDepositParcelId(missionId)
        val created = parcels.createParcel(RelayParcelCreateCommand(
            parcelId, relayPointId, orderId = order.id, deliveryMissionId = missionId,
            category = RelayParcelCategory.GeneralGoods, depositCode = depositCode,
            availableLockers = listOf(RelayLocker(locked.id, relayPointId, true, false)), createdAt = at,
        ), actor)
        check(created is RelayParcelServiceResult.Accepted) { "Relay custody could not be recorded." }
        locked.status = HubLockerStatus.OCCUPIED
        locked.availabilityReason = HubLockerAvailabilityReason.SYSTEM_OCCUPIED
        locked.updatedByUserId = actor
        locked.updatedAt = at
        lockers.save(locked)
        credentials.issue(parcelId, now = at)
        return recorded.copy(mission = recorded.mission.withParcelReference(parcelId))
    }

    private fun DeliveryMissionSnapshot.withParcelReference(parcelId: String): DeliveryMissionSnapshot =
        copy(relayParcelReference = references.referenceOrNull(PublicReferenceKind.PARCEL, parcelId))

    private fun rejected(code: String, message: String) = DeliveryMissionServiceResult.Rejected(code, message)

    @Transactional
    fun reroute(missionId: String, actor: String, request: RelayRerouteRequest): DeliveryMissionSnapshot {
        require(request.customerApproved && request.reason.isNotBlank() && request.reason.length <= 2000 &&
            request.idempotencyKey.isNotBlank() && request.idempotencyKey.length <= 128) { "Customer approval, reason and retry key are required." }
        val orderId = requireNotNull(missions.orderReference(missionId)) { "Mission is unavailable." }
        val order = requireNotNull(orders.lockForCompletion(orderId)) { "Order is unavailable." }
        val mission = requireNotNull(missions.lockForAction(missionId)) { "Mission is unavailable." }
        if (mission.relayRerouteKey == request.idempotencyKey) {
            require(mission.relayRerouteActorId == actor && mission.relayPointId == request.relayPointId &&
                mission.relayRerouteReason == request.reason) { "Reroute retry conflicts with original approval." }
            return mission.toSnapshot(references)
        }
        require(mission.status == DeliveryMissionRecordStatus.PROBLEM_REPORTED && mission.pickupAt != null &&
            mission.courierId != null && mission.relayDepositedAt == null && mission.deliveredAt == null &&
            parcelRecords.findByDeliveryMissionId(missionId).isEmpty()) { "Reroute requires a reported failed handoff with the parcel still in rider custody." }
        requireApiInput(!delivery.hasActiveLostParcelReport(mission)) {
            "A lost parcel must be investigated before a new delivery route can be approved."
        }
        when (mission.destinationType) {
            DeliveryMissionRecordDestination.CUSTOMER_ADDRESS -> Unit
            DeliveryMissionRecordDestination.RELAY_POINT -> {
                require(request.expectedRelayPointId != null && request.expectedRelayPointId == mission.relayPointId &&
                    request.expectedUpdatedAt == mission.updatedAt) { "The relay route changed; reload before approving a reroute." }
                require(request.relayPointId != mission.relayPointId) { "Choose a different relay point." }
            }
            DeliveryMissionRecordDestination.SEQUO_CONSOLIDATION -> throw IllegalArgumentException("This destination type cannot be rerouted to a relay.")
        }
        require(eligibleOrder(order)) { "The order is not paid, active and eligible for relay delivery." }
        val destination = availability.requireAvailable(request.relayPointId, reroute = true)
        val at = Instant.now().truncatedTo(ChronoUnit.MICROS)
        mission.relayPointId = destination.id
        mission.relayDestinationPayload = ObjectMapper().writeValueAsString(destination)
        mission.destinationType = DeliveryMissionRecordDestination.RELAY_POINT
        mission.deliveryMode = DeliveryMissionRecordMode.RELAY
        mission.relayRerouteActorId = actor
        mission.relayRerouteKey = request.idempotencyKey
        mission.relayRerouteReason = request.reason
        mission.relayReroutedAt = at
        mission.status = DeliveryMissionRecordStatus.PICKED_UP_FROM_SELLER
        mission.updatedAt = at
        return missions.save(mission).also(delivery::publishRiderRelayReroute).toSnapshot(references)
    }
}

data class RelayRerouteRequest(
    val relayPointId: String,
    val customerApproved: Boolean,
    val reason: String,
    val idempotencyKey: String,
    val expectedRelayPointId: String? = null,
    val expectedUpdatedAt: Instant? = null,
)

@RestController
class RelayRerouteController(private val relay: RelayFulfillmentService) {
    @PostMapping("/api/delivery/missions/{missionId}/relay-reroute")
    fun reroute(authentication: Authentication?, @PathVariable missionId: String, @RequestBody request: RelayRerouteRequest): ResponseEntity<Any> =
        if (authentication == null) ResponseEntity.status(401).build()
        else if (!authentication.hasAnyRole(RoleGroups.AdminOnly)) ResponseEntity.status(403).build()
        else ResponseEntity.ok(relay.reroute(missionId, authentication.name, request))
}
