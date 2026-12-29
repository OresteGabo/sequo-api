package dev.orestegabo.sequo_api.domain.relay

import dev.orestegabo.sequo_api.config.ApiRequestContext
import dev.orestegabo.sequo_api.domain.auth.RoleGroups
import dev.orestegabo.sequo_api.domain.auth.hasAnyRole
import dev.orestegabo.sequo_api.domain.delivery.*
import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecordRepository
import dev.orestegabo.sequo_api.domain.order.OrderDeliveryLifecycleService
import dev.orestegabo.sequo_api.domain.hub.*
import java.time.Instant
import java.time.temporal.ChronoUnit
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException

data class RelayDeadlines(val feeStartsAt: Instant?, val reviewDueAt: Instant, val storageFeeEligible: Boolean,
    val reviewDue: Boolean, val feePolicyKnown: Boolean)

fun RelayParcel.deadlines(now: Instant = Instant.now()): RelayDeadlines? = depositedAt?.let { deposit ->
    val unresolved = hasUnresolvedCustody()
    val reviewDueAt = deposit.plusSeconds(30L * 86400)
    RelayDeadlines(feeStartsAt, reviewDueAt, unresolved && feeStartsAt?.let(now::isAfter) == true,
        unresolved && !now.isBefore(reviewDueAt), feeStartsAt != null)
}

internal fun RelayParcel.nextOverdueBoundary(now: Instant): Instant? {
    if (!hasUnresolvedCustody()) return null
    val deadlines = deadlines(now) ?: return null
    // Review is due at the boundary. Fees are eligible strictly after their boundary.
    val feeEligibility = deadlines.feeStartsAt?.takeUnless(now::isAfter)?.plusNanos(1)
    val reviewEligibility = deadlines.reviewDueAt.takeIf(now::isBefore)
    return listOfNotNull(feeEligibility, reviewEligibility).minOrNull()
}

private fun RelayParcel.hasUnresolvedCustody(): Boolean =
    pickedUpAt == null && collectedAt == null && !status.hasClearedRelayCustody

@Service
class RelayPickupOperations(private val service: RelayParcelApplicationService,
    private val persistence: RelayParcelPersistenceService, private val records: RelayParcelRecordRepository, private val missions: DeliveryMissionRepository,
    private val delivery: DeliveryMissionService, private val lifecycle: OrderDeliveryLifecycleService,
    private val orders: CustomerOrderRecordRepository, private val lockers: RelayLockerRepository, private val access: RelayOperatorAccess) {
    @Transactional
    fun release(parcelId: String, relayPointId: String, actor: Authentication, rawNumericCode: String?, rawQrNonce: String?,
        identityDocumentMatched: Boolean, eventId: String, idempotencyKey: String): RelayParcelServiceResult {
        val reference = records.reference(parcelId) ?: return rejected("parcel_not_found", "Parcel is unavailable.")
        reference.orderId?.let { orders.lockForCompletion(it) }
        val mission = reference.deliveryMissionId?.let {
            requireNotNull(missions.lockForAction(it)) { "Linked delivery mission requires operational review." }
        }
        val preview = requireNotNull(persistence.lockParcel(parcelId))
        if (preview.relayPointId != relayPointId) throw ResponseStatusException(HttpStatus.FORBIDDEN)
        access.requireCurrentOperator(actor, preview.relayPointId)
        val actorUserId = actor.name
        if (mission != null) require(mission.orderId == preview.orderId && mission.destinationType == DeliveryMissionRecordDestination.RELAY_POINT &&
            (mission.relayPointId == null || mission.relayPointId == relayPointId) && mission.status in setOf(
                DeliveryMissionRecordStatus.DEPOSITED_AT_RELAY, DeliveryMissionRecordStatus.RELEASED_BY_RELAY)) { "Delivery and parcel custody disagree; contact SEQUO." }
        // Identity remains mandatory on this public route even for older optional-identity records.
        if (!identityDocumentMatched && persistence.findPickupCode(parcelId)?.identityCheckRequired == false) return rejected("identity_check_failed", "Identity validation is required before relay release.")
        val result = service.verifyPickup(parcelId, relayPointId, actorUserId, rawNumericCode, rawQrNonce,
            identityDocumentMatched, eventId, idempotencyKey)
        if (result is RelayParcelServiceResult.Accepted && mission != null) {
            if (mission.status != DeliveryMissionRecordStatus.RELEASED_BY_RELAY) {
                val key = "relay-release:" + java.security.MessageDigest.getInstance("SHA-256").digest(parcelId.toByteArray()).toHexString()
                val completed = delivery.transitionIdempotent(requireNotNull(mission.id), actorUserId,
                    DeliveryMissionEvent.RelayReleasesToCustomer, key, "Pickup credential and identity checked at relay.",
                    relayPickupValidated = true, identityValidated = true, at = requireNotNull(result.value.parcel.pickedUpAt))
                require(completed is DeliveryMissionServiceResult.Success) { "Delivery could not be completed; custody release was rolled back." }
                lifecycle.markDeliveredFromMission(completed.mission, actorUserId)
            }
        }
        return result
    }

    @Transactional
    fun review(parcelId: String, actor: Authentication, eventId: String, key: String, note: String): RelayParcelServiceResult {
        val parcel = persistence.lockParcel(parcelId) ?: return rejected("parcel_not_found", "Parcel is unavailable.")
        access.requireCurrentOperator(actor, parcel.relayPointId)
        parcel.replayCustody(RelayCustodyEventType.Review, key, eventId, actor.name, note)?.let { return it }
        val deadline = parcel.deadlines()
        require(deadline?.let { it.storageFeeEligible || it.reviewDue } == true) { "Parcel is not overdue." }
        require(!persistence.eventExists(eventId)) { "Event identifier already exists." }
        val event = RelayCustodyEvent(eventId, parcelId, actor.name, RelayCustodyEventType.Review, note, key, Instant.now())
        persistence.saveProblem(parcel, event)
        return RelayParcelServiceResult.Accepted(RelayParcelAccepted(parcel, event = event))
    }

    @Transactional
    fun <T> mutateAsCurrentOperator(parcelId: String, actor: Authentication, action: (RelayParcel) -> T): T {
        val parcel = persistence.lockParcel(parcelId) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
        access.requireCurrentOperator(actor, parcel.relayPointId)
        return action(parcel)
    }

    @Transactional
    fun <T> mutateMissionAsCurrentOperator(
        missionId: String,
        actor: Authentication,
        requiresCustomerHandoff: Boolean = false,
        action: () -> T,
    ): T {
        if (!actor.isAuthenticated || !actor.hasAnyRole(RoleGroups.RelayOperators))
            throw ResponseStatusException(HttpStatus.FORBIDDEN)
        // Keep the order → mission → parcel → site sequence used for physical handoffs.
        val mission = delivery.lockMissionForCustomerProof(missionId)
        if (!actor.hasAnyRole(RoleGroups.AdminOnly)) {
            if (mission == null) throw ResponseStatusException(HttpStatus.FORBIDDEN)
            val parcels = records.lockForMissionAction(missionId)
            if (parcels.isEmpty() || (requiresCustomerHandoff && parcels.any { it.status != RelayParcelStatus.PickedUp }))
                throw ResponseStatusException(HttpStatus.FORBIDDEN)
            parcels.map { it.relayPointId }.toSortedSet().forEach { access.requireCurrentOperator(actor, it) }
        }
        return action()
    }

    @Transactional
    fun returnToSeller(parcelId: String, actorUserId: String, eventId: String, idempotencyKey: String, metadata: String, returnedAt: Instant?): RelayParcelServiceResult {
        val reference = records.reference(parcelId) ?: return rejected("parcel_not_found", "Parcel is unavailable.")
        reference.orderId?.let { orders.lockForCompletion(it) }
        val mission = reference.deliveryMissionId?.let { missions.lockForAction(it) }
        val preview = requireNotNull(persistence.lockParcel(parcelId))
        val result = service.returnToSeller(parcelId, actorUserId, eventId, idempotencyKey, metadata, returnedAt)
        if (result is RelayParcelServiceResult.Accepted && result.value.parcel.status == RelayParcelStatus.ReturnedToSeller &&
            preview.status != RelayParcelStatus.ReturnedToSeller
        ) {
            val recordedAt = requireNotNull(result.value.parcel.collectedAt)
            if (mission != null && mission.status != DeliveryMissionRecordStatus.CANCELLED) {
                require(delivery.cancel(requireNotNull(mission.id), actorUserId, "Relay seller return: $metadata", recordedAt) is DeliveryMissionServiceResult.Success)
            }
            preview.lockerId?.let { lockers.lockForDeposit(it) }?.takeIf {
                it.relayPointId == preview.relayPointId && it.status == HubLockerStatus.OCCUPIED &&
                    it.availabilityReason == HubLockerAvailabilityReason.SYSTEM_OCCUPIED
            }?.let {
                it.status = HubLockerStatus.AVAILABLE
                it.availabilityReason = HubLockerAvailabilityReason.OPERATOR_CONFIRMED_AVAILABLE
                it.updatedAt = recordedAt
                it.updatedByUserId = actorUserId
                lockers.save(it)
            }
        }
        return result
    }
    private fun rejected(code: String, message: String) = RelayParcelServiceResult.Rejected(RelayParcelRejection(code, message))
}

private val custodyLogger = LoggerFactory.getLogger(RelayPickupOperations::class.java)

internal fun RelayParcel.replayCustody(
    type: RelayCustodyEventType,
    key: String,
    eventId: String,
    actorId: String,
    metadata: String,
    occurredAt: Instant? = null,
): RelayParcelServiceResult? {
    val event = custodyEvents.firstOrNull { it.type == type && it.idempotencyKey == key } ?: return null
    if (event.id != eventId || event.actorUserId != actorId || event.metadata != metadata ||
        (occurredAt != null && occurredAt.truncatedTo(ChronoUnit.MICROS) != event.createdAt)
    ) return relayRetryConflict(id, type)
    return RelayParcelServiceResult.Accepted(RelayParcelAccepted(this, event = event))
}

internal fun relayRetryConflict(parcelId: String, type: RelayCustodyEventType): RelayParcelServiceResult.Rejected {
    custodyLogger.atWarn().addKeyValue("operation", type.name).addKeyValue("parcelId", parcelId)
        .addKeyValue("reasonCode", "relay_retry_conflict").addKeyValue("requestId", ApiRequestContext.currentId())
        .log("Relay custody retry rejected")
    return RelayParcelServiceResult.Rejected(
        RelayParcelRejection("relay_retry_conflict", "This retry differs from the recorded relay custody action."),
    )
}
