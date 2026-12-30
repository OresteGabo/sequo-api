package dev.orestegabo.sequo_api.domain.admin

import dev.orestegabo.sequo_api.domain.delivery.DeliveryIncidentReason
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionEvent
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionIdempotencyKeyRepository
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionPickupLookup
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionRecordStatus
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionRepository
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionService
import dev.orestegabo.sequo_api.domain.delivery.DeliveryProblemResolutionAction
import dev.orestegabo.sequo_api.domain.delivery.DeliveryProblemResolutionRepository
import dev.orestegabo.sequo_api.domain.delivery.RiderPickupZoneCatalog
import org.springframework.data.domain.PageRequest
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import java.time.Instant
import java.time.ZoneId

enum class AdminIncidentStatus { OPEN, RESOLVED }

data class AdminIncidentQueueDto(
    val updatedAt: Instant,
    val historyStartsAt: Instant,
    val resolvedToday: Long,
    val zones: List<AdminIncidentZoneDto>,
    val incidents: List<AdminIncidentQueueEntryDto>,
)

data class AdminIncidentZoneDto(val id: String, val name: String)

data class AdminIncidentQueueEntryDto(
    val id: String,
    val missionId: String,
    val orderId: String,
    val courierId: String?,
    val riderName: String?,
    val status: AdminIncidentStatus,
    val missionStatus: DeliveryMissionRecordStatus,
    val reasonCode: DeliveryIncidentReason?,
    val pickupZoneId: String?,
    val reportedAt: Instant?,
    val hasLocation: Boolean,
    val photoAttached: Boolean,
    val requestParcelTransfer: Boolean,
    val resolution: AdminIncidentResolutionDto?,
)

data class AdminIncidentResolutionDto(
    val action: DeliveryProblemResolutionAction,
    val reason: String,
    val resolvedAt: Instant,
    val replacementCourierId: String?,
)

@Service
class AdminIncidentQueueService(
    private val missions: DeliveryMissionRepository,
    private val delivery: DeliveryMissionService,
    private val reports: DeliveryMissionIdempotencyKeyRepository,
    private val resolutions: DeliveryProblemResolutionRepository,
    private val pickup: DeliveryMissionPickupLookup,
    private val zones: RiderPickupZoneCatalog,
) {
    @Transactional(readOnly = true)
    fun snapshot(): AdminIncidentQueueDto {
        val now = Instant.now()
        val today = now.atZone(ZoneId.of("Africa/Lome")).toLocalDate()
        val startOfToday = today.atStartOfDay(ZoneId.of("Africa/Lome")).toInstant()
        val historyStartsAt = today.minusDays(6).atStartOfDay(ZoneId.of("Africa/Lome")).toInstant()
        return AdminIncidentQueueDto(
            updatedAt = now,
            historyStartsAt = historyStartsAt,
            resolvedToday = resolutions.countByResolvedAtBetween(startOfToday, now),
            zones = zones.zones.map { AdminIncidentZoneDto(it.id, it.name) },
            incidents = openIncidents() + recentResolutions(historyStartsAt, now),
        )
    }

    private fun openIncidents(): List<AdminIncidentQueueEntryDto> {
        val current = missions.findByStatusInOrderByUpdatedAtDesc(setOf(DeliveryMissionRecordStatus.PROBLEM_REPORTED))
        val currentIds = current.map { requireNotNull(it.id) }
        val located = if (currentIds.isEmpty()) emptySet() else reports.findCurrentReportPins(
            currentIds, DeliveryMissionRecordStatus.PROBLEM_REPORTED, DeliveryMissionEvent.ReportProblem,
        ).mapTo(hashSetOf()) { it.missionId }
        return (current + missions.findUnresolvedCancellationCandidates()).mapNotNull { mission ->
            val incident = delivery.incidentForQueue(mission) ?: return@mapNotNull null
            val missionId = requireNotNull(mission.id)
            AdminIncidentQueueEntryDto(
                id = "open:$missionId:${incident.reportedAt ?: "custody"}",
                missionId = missionId,
                orderId = mission.orderId,
                courierId = mission.courierId,
                riderName = mission.courier?.user?.displayName,
                status = AdminIncidentStatus.OPEN,
                missionStatus = mission.status,
                reasonCode = incident.reasonCode,
                pickupZoneId = pickup.zoneFor(mission),
                reportedAt = incident.reportedAt,
                hasLocation = missionId in located,
                photoAttached = mission.status == DeliveryMissionRecordStatus.PROBLEM_REPORTED && incident.photoAttached,
                requestParcelTransfer = incident.requestParcelTransfer,
                resolution = null,
            )
        }.sortedWith(compareByDescending<AdminIncidentQueueEntryDto> { it.reportedAt }.thenBy { it.id })
    }

    private fun recentResolutions(from: Instant, through: Instant): List<AdminIncidentQueueEntryDto> =
        resolutions.findByResolvedAtBetweenOrderByResolvedAtDescIdAsc(from, through, PageRequest.ofSize(100)).mapNotNull { record ->
            val mission = record.mission ?: return@mapNotNull null
            AdminIncidentQueueEntryDto(
                id = "resolved:${requireNotNull(record.id)}",
                missionId = record.missionId,
                orderId = mission.orderId,
                courierId = null,
                riderName = null,
                status = AdminIncidentStatus.RESOLVED,
                missionStatus = mission.status,
                reasonCode = null,
                pickupZoneId = pickup.zoneFor(mission),
                reportedAt = null,
                hasLocation = false,
                photoAttached = false,
                requestParcelTransfer = false,
                resolution = AdminIncidentResolutionDto(record.action, record.reason, record.resolvedAt, record.replacementCourierId),
            )
        }
}

@RestController
class AdminIncidentQueueController(private val incidents: AdminIncidentQueueService) {
    @GetMapping("/api/admin/web/incident-queue")
    fun snapshot(authentication: Authentication?): ResponseEntity<Any> = adminControlRead(authentication) {
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(incidents.snapshot())
    }
}
