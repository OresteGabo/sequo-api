package dev.orestegabo.sequo_api.domain.admin

import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.delivery.ConsolidationReceivingSite
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMission
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionEvent
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionIdempotencyKeyRepository
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionPickupLookup
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionRecordDestination
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionRecordMode
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionRecordStatus
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionRepository
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionService
import dev.orestegabo.sequo_api.domain.delivery.RiderPickupZoneCatalog
import dev.orestegabo.sequo_api.domain.delivery.coarseOfferPoint
import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecordRepository
import dev.orestegabo.sequo_api.domain.order.PendingPaymentCheckoutRepository
import dev.orestegabo.sequo_api.domain.order.readPendingRequest
import dev.orestegabo.sequo_api.domain.party.RelayPointRecord
import dev.orestegabo.sequo_api.domain.relay.RelayPointRepository
import dev.orestegabo.sequo_api.domain.relay.readRelayDestination
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import java.time.Instant

data class AdminLiveFleetDto(
    val updatedAt: Instant,
    val riders: List<AdminFleetRiderDto>,
    val missions: List<AdminFleetMissionDto>,
    val hubs: List<AdminFleetHubDto>,
    val zones: List<AdminFleetZoneDto>,
)

data class AdminFleetRiderDto(
    val id: String,
    val displayName: String?,
    val status: String,
    val dispatchStatus: AdminRiderDispatchStatus,
    val vehicleType: String?,
)

data class AdminFleetMissionDto(
    val id: String,
    val orderId: String,
    val courierId: String?,
    val status: DeliveryMissionRecordStatus,
    val deliveryMode: DeliveryMissionRecordMode,
    val destinationType: DeliveryMissionRecordDestination,
    val pickupZoneId: String?,
    val relayPointId: String?,
    val pickup: AdminFleetPoint?,
    val dropoff: AdminFleetPoint?,
    val incident: AdminFleetIncidentPoint?,
    val updatedAt: Instant,
)

data class AdminFleetHubDto(
    val id: String,
    val name: String,
    val city: String?,
    val neighborhood: String?,
    val zoneId: String?,
    val latitude: Double,
    val longitude: Double,
)

data class AdminFleetZoneDto(val id: String, val name: String)
data class AdminFleetPoint(val latitude: Double, val longitude: Double)
data class AdminFleetIncidentPoint(val latitude: Double, val longitude: Double, val reportedAt: Instant)

@Service
class AdminLiveFleetService(
    private val roster: AdminRiderRosterService,
    private val missions: DeliveryMissionRepository,
    private val reports: DeliveryMissionIdempotencyKeyRepository,
    private val orders: CustomerOrderRecordRepository,
    private val checkouts: PendingPaymentCheckoutRepository,
    private val pickup: DeliveryMissionPickupLookup,
    private val relayPoints: RelayPointRepository,
    private val consolidation: ConsolidationReceivingSite,
    private val zones: RiderPickupZoneCatalog,
) {
    private val json = ObjectMapper()

    @Transactional(readOnly = true)
    fun snapshot(): AdminLiveFleetDto {
        val active = missions.findByStatusInOrderByUpdatedAtDesc(DeliveryMissionService.activeOperationalStatuses)
        val sites = relayPoints.findAll().associateBy { it.id }
        val homeDropoffs = homeDropoffs(active)
        val incidentIds = active.filter { it.status == DeliveryMissionRecordStatus.PROBLEM_REPORTED }.map { requireNotNull(it.id) }
        val incidentPins = if (incidentIds.isEmpty()) emptyMap() else reports.findCurrentReportPins(
            incidentIds, DeliveryMissionRecordStatus.PROBLEM_REPORTED, DeliveryMissionEvent.ReportProblem,
        ).associateBy { it.missionId }
        val consolidationStop = consolidation.receivingSite()?.let { mapPoint(it.latitude, it.longitude) }
        return AdminLiveFleetDto(
            updatedAt = Instant.now(),
            riders = roster.roster().riders.map {
                AdminFleetRiderDto(it.id, it.displayName, it.status, it.dispatchStatus, it.vehicleType)
            },
            missions = active.map { mission ->
                val id = requireNotNull(mission.id)
                val pickupSite = pickup.operatorPickupSite(mission)
                val pickupZoneId = if (mission.merchantSubOrderId != null) pickup.zoneFor(mission)
                    else zones.resolve(city = pickupSite?.city, neighborhood = pickupSite?.neighborhood)
                val relayPointId = mission.relayPointId.takeIf { mission.destinationType == DeliveryMissionRecordDestination.RELAY_POINT }
                val dropoff = when (mission.destinationType) {
                    DeliveryMissionRecordDestination.CUSTOMER_ADDRESS -> homeDropoffs[mission.orderId]
                    DeliveryMissionRecordDestination.RELAY_POINT -> relayDropoff(mission, relayPointId?.let(sites::get))
                    DeliveryMissionRecordDestination.SEQUO_CONSOLIDATION -> consolidationStop
                }
                val incident = incidentPins[id]?.takeIf { it.reportedAt == mission.updatedAt }?.let {
                    mapPoint(it.latitude, it.longitude)?.let { coords ->
                        AdminFleetIncidentPoint(coords.latitude, coords.longitude, it.reportedAt)
                    }
                }
                AdminFleetMissionDto(
                    id = id,
                    orderId = mission.orderId,
                    courierId = mission.courierId,
                    status = mission.status,
                    deliveryMode = mission.deliveryMode,
                    destinationType = mission.destinationType,
                    pickupZoneId = pickupZoneId,
                    relayPointId = relayPointId,
                    pickup = pickupSite?.let { mapPoint(it.latitude, it.longitude) },
                    dropoff = dropoff,
                    incident = incident,
                    updatedAt = mission.updatedAt,
                )
            },
            hubs = sites.values.sortedWith(compareBy({ it.name }, { it.id })).mapNotNull { site ->
                if (site.status != "ACTIVE") return@mapNotNull null
                mapPoint(site.latitude, site.longitude)?.let {
                    AdminFleetHubDto(
                        site.id, site.name, site.city, site.neighborhood,
                        zones.resolve(site.city, site.neighborhood), it.latitude, it.longitude,
                    )
                }
            },
            zones = zones.zones.map { AdminFleetZoneDto(it.id, it.name) },
        )
    }

    private fun homeDropoffs(active: List<DeliveryMission>): Map<String, AdminFleetPoint> {
        val orderIds = active.filter { it.destinationType == DeliveryMissionRecordDestination.CUSTOMER_ADDRESS }
            .mapTo(linkedSetOf()) { it.orderId }
        if (orderIds.isEmpty()) return emptyMap()
        val homeOrders = orders.findAllById(orderIds)
        val checkoutById = checkouts.findAllById(homeOrders.map { it.checkoutId }).associateBy { it.checkoutId }
        return homeOrders.mapNotNull { order ->
            val checkout = checkoutById[order.checkoutId]?.takeIf { it.customerId == order.customerId } ?: return@mapNotNull null
            // Fleet maps show a coarse destination area. Exact addresses stay in the individual order.
            val snapshot = runCatching { json.readPendingRequest(checkout.requestPayload) }.getOrNull()
                ?.takeIf { it.checkoutId == order.checkoutId && it.customerId == order.customerId }
            val destination = snapshot?.homeDestination ?: return@mapNotNull null
            val point = coarseOfferPoint(destination.latitude, destination.longitude) ?: return@mapNotNull null
            order.id to AdminFleetPoint(point.latitude, point.longitude)
        }.toMap()
    }

    private fun relayDropoff(mission: DeliveryMission, site: RelayPointRecord?): AdminFleetPoint? {
        val payload = mission.relayDestinationPayload ?: return site?.let { mapPoint(it.latitude, it.longitude) }
        val destination = runCatching { readRelayDestination(payload) }.getOrNull()
            ?.takeIf { it.id == mission.relayPointId } ?: return null
        return mapPoint(destination.latitude, destination.longitude)
    }
}

private fun mapPoint(latitude: Double?, longitude: Double?): AdminFleetPoint? =
    if (latitude != null && longitude != null && latitude in -90.0..90.0 && longitude in -180.0..180.0 &&
        (latitude != 0.0 || longitude != 0.0)
    ) AdminFleetPoint(latitude, longitude) else null

@RestController
class AdminLiveFleetController(private val fleet: AdminLiveFleetService) {
    @GetMapping("/api/admin/web/live-fleet")
    fun snapshot(authentication: Authentication?): ResponseEntity<Any> = adminControlRead(authentication) {
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(fleet.snapshot())
    }
}
