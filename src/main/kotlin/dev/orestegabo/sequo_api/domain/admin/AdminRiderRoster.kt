package dev.orestegabo.sequo_api.domain.admin

import dev.orestegabo.sequo_api.domain.delivery.CourierAvailabilityService
import dev.orestegabo.sequo_api.domain.delivery.CourierDispatchEligibility
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionRecordDestination
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionRecordMode
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionRecordStatus
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionRepository
import dev.orestegabo.sequo_api.domain.delivery.DeliveryWorkforceType
import dev.orestegabo.sequo_api.domain.delivery.RiderUnavailableReason
import dev.orestegabo.sequo_api.domain.settlement.SettlementCourierRecordRepository
import dev.orestegabo.sequo_api.domain.settlement.courierWorkforce
import java.time.Instant
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

enum class AdminRiderDispatchStatus { AVAILABLE, ASSIGNED, INCIDENT, PAUSED, UNAVAILABLE }

data class AdminRiderRosterDto(val riders: List<AdminRiderRosterEntryDto>)

data class AdminRiderRosterEntryDto(
    val id: String,
    val userId: String?,
    val displayName: String?,
    val status: String,
    val workforceType: DeliveryWorkforceType?,
    val vehicleType: String?,
    val dispatchStatus: AdminRiderDispatchStatus,
    val unavailableReason: RiderUnavailableReason?,
    val paused: Boolean,
    val pausedUntil: Instant?,
    val missions: List<AdminRiderRosterMissionDto>,
    val completedMissionCount: Long,
)

data class AdminRiderRosterMissionDto(
    val id: String,
    val orderId: String,
    val status: DeliveryMissionRecordStatus,
    val deliveryMode: DeliveryMissionRecordMode,
    val destinationType: DeliveryMissionRecordDestination,
    val updatedAt: Instant,
)

@Service
class AdminRiderRosterService(
    private val couriers: SettlementCourierRecordRepository,
    private val missions: DeliveryMissionRepository,
    private val availability: CourierAvailabilityService,
    private val eligibility: CourierDispatchEligibility,
) {
    @Transactional(readOnly = true)
    fun roster(): AdminRiderRosterDto {
        val at = Instant.now()
        val pausesByCourier = availability.activePauses(at).associateBy { it.courierId }
        val assignmentsByCourier = missions.findCourierAssignments(eligibility.reservedStatuses).groupBy { it.courierId }
        val completedByCourier = missions.countMissionsByCourier(completedStatuses).associateBy { it.courierId }

        return AdminRiderRosterDto(couriers.findAllForRoster().map { courier ->
            val pause = pausesByCourier[courier.id]
            val assignments = assignmentsByCourier[courier.id].orEmpty()
            val profileReason = eligibility.profileReason(courier, courier.user) { pause != null }
            val dispatchStatus = when {
                assignments.any { it.status == DeliveryMissionRecordStatus.PROBLEM_REPORTED } -> AdminRiderDispatchStatus.INCIDENT
                assignments.isNotEmpty() -> AdminRiderDispatchStatus.ASSIGNED
                profileReason == RiderUnavailableReason.PAUSED -> AdminRiderDispatchStatus.PAUSED
                profileReason != null -> AdminRiderDispatchStatus.UNAVAILABLE
                else -> AdminRiderDispatchStatus.AVAILABLE
            }
            AdminRiderRosterEntryDto(
                id = courier.id,
                userId = courier.userId,
                displayName = courier.user?.displayName,
                status = courier.status,
                workforceType = courierWorkforce(courier.workforceType),
                vehicleType = courier.vehicleType,
                dispatchStatus = dispatchStatus,
                unavailableReason = profileReason ?: RiderUnavailableReason.AT_CAPACITY.takeIf { assignments.isNotEmpty() },
                paused = pause != null,
                pausedUntil = pause?.pausedUntil,
                missions = assignments.sortedBy { it.status != DeliveryMissionRecordStatus.PROBLEM_REPORTED }.map { mission ->
                    AdminRiderRosterMissionDto(
                        id = mission.id,
                        orderId = mission.orderId,
                        status = mission.status,
                        deliveryMode = mission.deliveryMode,
                        destinationType = mission.destinationType,
                        updatedAt = mission.updatedAt,
                    )
                },
                completedMissionCount = completedByCourier[courier.id]?.missionCount ?: 0L,
            )
        })
    }

    private companion object {
        val completedStatuses = setOf(
            DeliveryMissionRecordStatus.DELIVERED_TO_CUSTOMER,
            DeliveryMissionRecordStatus.RELEASED_BY_RELAY,
        )
    }
}

@RestController
class AdminRiderRosterController(private val service: AdminRiderRosterService) {
    @GetMapping("/api/admin/web/rider-roster")
    fun roster(authentication: Authentication?): ResponseEntity<Any> = adminControlRead(authentication) {
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.roster())
    }
}
