package dev.orestegabo.sequo_api.domain.delivery

import dev.orestegabo.sequo_api.domain.reference.PublicReferenceRegistry

import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.User
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecord
import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecordRepository
import dev.orestegabo.sequo_api.domain.order.CustomerOrderStatus
import dev.orestegabo.sequo_api.domain.party.CourierRecord
import dev.orestegabo.sequo_api.domain.payment.PaymentValidationStatus
import dev.orestegabo.sequo_api.domain.settlement.SettlementCourierRecordRepository
import dev.orestegabo.sequo_api.domain.settlement.courierWorkforce
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Instant

enum class RiderUnavailableReason(internal val code: String, internal val message: String) {
    ACCOUNT_UNAVAILABLE("courier_unavailable", "An active linked courier account is required for a new assignment."),
    PAUSED("courier_paused", "Courier is paused and cannot receive delivery missions."),
    WORKFORCE_UNSET("courier_workforce_unknown", "Review the courier workforce before assigning."),
    VEHICLE_UNSUPPORTED("courier_vehicle_unknown", "A supported courier vehicle is required."),
    SELF_PAUSED("courier_self_paused", "Courier has stopped accepting new offers."),
    AT_CAPACITY("courier_capacity_exhausted", "Courier already has an active mission."),
}

data class RiderWorkAvailability(
    val canTakeNewWork: Boolean,
    val reason: RiderUnavailableReason?,
    val availableForOffers: Boolean,
    val canChangeAvailability: Boolean,
)

/** Shared by automated policy selection and explicit operator assignment. Capacity remains one. */
@Service
class CourierDispatchEligibility(
    private val users: UserRepository,
    private val availability: CourierAvailabilityService,
    private val missions: DeliveryMissionRepository,
    private val orders: CustomerOrderRecordRepository,
    private val pickup: DeliveryMissionPickupLookup,
    private val zonePreferences: RiderZonePreferencesService,
) {
    internal val reservedStatuses = setOf(DeliveryMissionRecordStatus.CREATED, DeliveryMissionRecordStatus.OFFERED_TO_COURIER,
        DeliveryMissionRecordStatus.ACCEPTED_BY_COURIER, DeliveryMissionRecordStatus.PICKED_UP_FROM_SELLER, DeliveryMissionRecordStatus.PROBLEM_REPORTED)

    fun profileReason(courier: CourierRecord?, at: Instant = Instant.now()): RiderUnavailableReason? {
        val user = courier?.userId?.let { users.findById(it).orElse(null) }
        return profileReason(courier, user) { availability.isPaused(requireNotNull(courier).id, at) }
    }

    internal fun profileReason(courier: CourierRecord?, user: User?, isPaused: () -> Boolean): RiderUnavailableReason? {
        if (courier == null || courier.status != "ACTIVE" || user == null || !user.active || !user.status.canAuthenticate() || RoleCode.COURIER !in user.roles) {
            return RiderUnavailableReason.ACCOUNT_UNAVAILABLE
        }
        if (isPaused()) return RiderUnavailableReason.PAUSED
        if (courierWorkforce(courier.workforceType) == null) return RiderUnavailableReason.WORKFORCE_UNSET
        if (DeliveryVehicleType.entries.none { it.name.equals(courier.vehicleType, true) }) return RiderUnavailableReason.VEHICLE_UNSUPPORTED
        if (!courier.availableForOffers) return RiderUnavailableReason.SELF_PAUSED
        return null
    }

    fun rejection(courier: CourierRecord?, mission: DeliveryMission, at: Instant = Instant.now()): DeliveryMissionServiceResult.Rejected? {
        if (courier == null) return reject("courier_not_found", "Select an existing courier.")
        return dispatchRejection(courier, mission, orders.findById(mission.orderId).orElse(null), at) {
            matchesPickup(courier.id, mission)
        }
    }

    private fun dispatchRejection(
        courier: CourierRecord,
        mission: DeliveryMission,
        order: CustomerOrderRecord?,
        at: Instant,
        allowsPickup: () -> Boolean,
    ): DeliveryMissionServiceResult.Rejected? {
        profileReason(courier, at)?.let { return reject(it.code, it.message) }
        if (!allowsPickup()) return reject("courier_pickup_zone_disabled", "This pickup zone is turned off in the rider's delivery preferences.")
        if (order != null && dev.orestegabo.sequo_api.domain.testaccess.isNoFundsTestOrder(order.paymentReference) != dev.orestegabo.sequo_api.domain.testaccess.isSeededTestRider(courier.id))
            return reject("test_order_rider_boundary", "Test orders require seeded test riders; ordinary orders require ordinary riders.")
        if (missions.countByCourierIdAndStatusInAndIdNot(courier.id, reservedStatuses, requireNotNull(mission.id)) != 0L) {
            return RiderUnavailableReason.AT_CAPACITY.let { reject(it.code, it.message) }
        }
        return null
    }

    fun matchesPickup(courierId: String, mission: DeliveryMission): Boolean =
        zonePreferences.allowsPickup(courierId, pickup.zoneFor(mission))

    fun matchesOpenOffer(courier: CourierRecord, mode: DeliveryMissionRecordMode, subscriberPriority: Boolean): Boolean =
        DeliveryAssignmentPolicy().canAssign(mode.assignmentChannel(), subscriberPriority, configuredCourier(courier))

    fun candidates(couriers: List<CourierRecord>, mission: DeliveryMission, order: CustomerOrderRecord, at: Instant): List<AvailableCourier> {
        val matchingZones = zonePreferences.allowedCouriers(couriers.map { it.id }, pickup.zoneFor(mission))
        return couriers.filter { courier -> dispatchRejection(courier, mission, order, at) { courier.id in matchingZones } == null }
            .map(::configuredCourier)
    }

    private fun configuredCourier(courier: CourierRecord): AvailableCourier =
        AvailableCourier(courier.id, requireNotNull(courierWorkforce(courier.workforceType)),
            DeliveryVehicleType.entries.first { it.name.equals(courier.vehicleType, true) }, 1)

    private fun reject(code: String, message: String) = DeliveryMissionServiceResult.Rejected(code, message)
}

/** HTTP operations verify paid persisted ownership context; legacy domain records remain readable. */
@Service
class GuardedDeliveryAssignmentService(
    private val missions: DeliveryMissionRepository,
    private val couriers: SettlementCourierRecordRepository,
    private val orders: CustomerOrderRecordRepository,
    private val eligibility: CourierDispatchEligibility,
    private val delivery: DeliveryMissionService,
    private val audit: DeliveryAdminAudit,
    private val policy: PersistedDeliveryAssignmentService,
    private val availability: CourierAvailabilityService,
    private val references: PublicReferenceRegistry? = null,
) {
    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun assign(missionId: String, courierId: String, actor: String, reason: String? = null, key: String? = null, reassign: Boolean = false): DeliveryMissionServiceResult {
        if (courierId.isBlank()) return reject("missing_courier", "Courier id is required.")
        val mission = missions.lockForAction(missionId) ?: return reject("mission_not_found", "Delivery mission was not found.")
        val intent = audit.intent("DELIVERY_MISSION", missionId, if (reassign) "REASSIGN_COURIER" else "ASSIGN_COURIER", actor, courierId, reason, key)
        if (audit.replay(intent)) return DeliveryMissionServiceResult.Success(mission.toSnapshot(references), "Recorded action retained.")
        // Replay never resets a proof/acceptance timestamp or applies today's workforce to an old assignment.
        if (mission.courierId == courierId && mission.assignedAt != null) {
            audit.record(intent, mission.courierId, mission.courierId)
            return DeliveryMissionServiceResult.Success(mission.toSnapshot(references), "Existing assignment retained.")
        }
        if (reassign && mission.status !in DeliveryMissionService.reassignableStatuses) return reject("mission_not_reassignable", "Only missions before pickup can be reassigned.")
        if (!reassign && (mission.status != DeliveryMissionRecordStatus.CREATED || mission.courierId != null)) return reject("invalid_mission_state", "Use explicit reassignment for a mission already assigned.")
        paidOrderRejection(mission)?.let { return it }
        // Same courier-row lock is used by policy selection and administrator workforce updates.
        val courier = couriers.lockForAdministration(courierId)
        eligibility.rejection(courier, mission)?.let { return it }
        val before = mission.courierId
        val result = if (reassign) delivery.reassignCourier(missionId, courierId) else delivery.assignCourier(missionId, courierId)
        if (result is DeliveryMissionServiceResult.Success) audit.record(intent, before, result.mission.courierId)
        return result
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun offer(missionId: String, actor: String, reason: String? = null, key: String? = null): DeliveryMissionServiceResult {
        val mission = missions.lockForAction(missionId) ?: return reject("mission_not_found", "Delivery mission was not found.")
        val intent = audit.intent("DELIVERY_MISSION", missionId, "OFFER_MISSION", actor, "OFFERED_TO_COURIER", reason, key)
        if (audit.replay(intent)) return DeliveryMissionServiceResult.Success(mission.toSnapshot(references), "Recorded action retained.")
        val before = mission.status.name
        val result = offerAssignedMission(mission, actor, Instant.now())
        if (result is DeliveryMissionServiceResult.Success) audit.record(intent, before, result.mission.status.name)
        return result
    }

    @Transactional(propagation = Propagation.MANDATORY)
    internal fun offerAutomaticallyAssignedMission(missionId: String, at: Instant): DeliveryMissionServiceResult {
        val mission = missions.lockForAction(missionId) ?: return reject("mission_not_found", "Delivery mission was not found.")
        return offerAssignedMission(mission, "automatic-delivery-dispatch", at)
    }

    private fun offerAssignedMission(mission: DeliveryMission, actor: String, at: Instant): DeliveryMissionServiceResult {
        paidOrderRejection(mission)?.let { return it }
        val courierId = mission.courierId ?: return reject("courier_assignment_required", "Assign an eligible courier before offering this mission.")
        eligibility.rejection(couriers.lockForAdministration(courierId), mission, at)?.let { return it }
        return delivery.transition(requireNotNull(mission.id), actor, DeliveryMissionEvent.OfferToCourier, at = at)
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun assignPolicy(missionId: String, actor: String, reason: String?, key: String?): DeliveryMissionServiceResult {
        val mission = missions.lockForAction(missionId) ?: return reject("mission_not_found", "Delivery mission was not found.")
        val intent = audit.intent("DELIVERY_MISSION", missionId, "ASSIGN_POLICY", actor, null, reason, key)
        if (audit.replay(intent)) return DeliveryMissionServiceResult.Success(mission.toSnapshot(references), "Recorded action retained.")
        val before = mission.courierId
        val result = policy.assign(missionId)
        if (result is DeliveryMissionServiceResult.Success) audit.record(intent, before, result.mission.courierId)
        return result
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun pause(courierId: String, actor: String, reason: String, pausedUntil: Instant?, key: String?): CourierAvailabilitySnapshot {
        requireNotNull(couriers.lockForAdministration(courierId)) { "Select an existing courier." }
        val desired = pausedUntil?.let { "PAUSED until $it" } ?: "PAUSED"
        val intent = audit.intent("COURIER_AVAILABILITY", courierId, "PAUSE_COURIER", actor, desired, reason, key)
        if (audit.replay(intent)) return availability.get(courierId)
        val before = availability.get(courierId).status.name
        val result = availability.pause(courierId, actor, intent.reason, pausedUntil)
        audit.record(intent, before, desired)
        return result
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun unpause(courierId: String, actor: String, reason: String?, key: String?): CourierAvailabilitySnapshot {
        requireNotNull(couriers.lockForAdministration(courierId)) { "Select an existing courier." }
        val intent = audit.intent("COURIER_AVAILABILITY", courierId, "UNPAUSE_COURIER", actor, "ACTIVE", reason, key)
        if (audit.replay(intent)) return availability.get(courierId)
        val before = availability.get(courierId).status.name
        val result = availability.unpause(courierId, actor)
        audit.record(intent, before, result.status.name)
        return result
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun resolve(missionId: String, actor: String, action: DeliveryProblemResolutionAction, reason: String, replacement: String?): DeliveryMissionServiceResult {
        val mission = missions.lockForAction(missionId) ?: return reject("mission_not_found", "Delivery mission was not found.")
        if (action == DeliveryProblemResolutionAction.REQUEUE_FOR_DISPATCH) {
            paidOrderRejection(mission)?.let { return it }
            replacement?.let { eligibility.rejection(couriers.lockForAdministration(it), mission)?.let { rejection -> return rejection } }
        }
        return delivery.resolveProblem(missionId, actor, action, reason, replacement)
    }

    private fun paidOrderRejection(mission: DeliveryMission): DeliveryMissionServiceResult.Rejected? {
        val order = orders.findById(mission.orderId).orElse(null)
            ?: return reject("order_unverified_for_assignment", "Legacy order payment is unavailable; review it before a new assignment. Existing records remain readable.")
        return if (order.paymentStatus == PaymentValidationStatus.Validated && order.orderStatus == CustomerOrderStatus.ACCEPTED_FOR_FULFILLMENT) null
        else reject("order_not_paid_active", "Only a paid active order may enter dispatch.")
    }
    private fun reject(code: String, message: String) = DeliveryMissionServiceResult.Rejected(code, message)
}
