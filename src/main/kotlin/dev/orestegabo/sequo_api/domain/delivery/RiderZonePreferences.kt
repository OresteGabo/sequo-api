package dev.orestegabo.sequo_api.domain.delivery

import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.api.ApiStatusException
import dev.orestegabo.sequo_api.api.requireApiInput
import dev.orestegabo.sequo_api.domain.party.CourierRecord
import dev.orestegabo.sequo_api.domain.settlement.SettlementCourierRecordRepository
import jakarta.persistence.CollectionTable
import jakarta.persistence.Column
import jakarta.persistence.ElementCollection
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.JoinColumn
import jakarta.persistence.Table
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

data class RiderZonePreferencesView(
    val zones: List<RiderPickupZoneView>,
    val disabledZoneIds: List<String>,
    val version: Long,
)

data class UpdateRiderZonePreferencesRequest(val disabledZoneIds: List<String>, val expectedVersion: Long? = null)

@Entity
@Table(name = "rider_zone_preferences")
internal class RiderZonePreferenceRecord(
    @Id @Column(name = "courier_id", nullable = false) val courierId: String,
    @Column(name = "revision", nullable = false) var revision: Long,
    @ElementCollection
    @CollectionTable(name = "rider_zone_opt_outs", joinColumns = [JoinColumn(name = "courier_id")])
    @Column(name = "zone_id", nullable = false, length = 64)
    val optOuts: MutableSet<String> = linkedSetOf(),
)

internal interface RiderZonePreferencesRepository : JpaRepository<RiderZonePreferenceRecord, String> {
    @Query("select p from RiderZonePreferenceRecord p left join fetch p.optOuts where p.courierId = :courierId")
    fun findSnapshot(courierId: String): RiderZonePreferenceRecord?

    @Query("select p.courierId from RiderZonePreferenceRecord p join p.optOuts z where p.courierId in :courierIds and z = :zoneId")
    fun couriersOptedOut(courierIds: Collection<String>, zoneId: String): Set<String>
}

@Service
class RiderZonePreferencesService internal constructor(
    private val couriers: SettlementCourierRecordRepository,
    private val preferences: RiderZonePreferencesRepository,
    private val catalog: RiderPickupZoneCatalog,
) {
    @Transactional(readOnly = true)
    fun ownPreferences(userId: String): RiderZonePreferencesView {
        val courier = requireLinkedCourier(couriers.findByUserId(userId))
        return preferencesForCourier(courier.id)
    }

    @Transactional(readOnly = true)
    fun preferencesForCourier(courierId: String): RiderZonePreferencesView = view(preferences.findSnapshot(courierId))

    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun updateOwnPreferences(userId: String, request: UpdateRiderZonePreferencesRequest): RiderZonePreferencesView {
        requireApiInput(request.expectedVersion != null && request.expectedVersion >= 0) {
            "Pass the nonnegative version from your current zone preferences."
        }
        requireApiInput(request.disabledZoneIds.size <= catalog.zoneIds.size) { "Too many pickup zones were provided." }
        val requested = request.disabledZoneIds.map { ApiInputPolicy.requiredIdentifier(it, "zoneId") }.toSet()
        requireApiInput(requested.size == request.disabledZoneIds.size && requested.all(catalog.zoneIds::contains)) {
            "Choose distinct pickup zones from the current catalog."
        }

        // The same courier lock is used for accepting and assigning offers.
        val courier = requireLinkedCourier(couriers.lockByUserId(userId))
        val stored = preferences.findSnapshot(courier.id)
        val current = view(stored)
        if (requested == current.disabledZoneIds.toSet()) return current
        if (request.expectedVersion != current.version) {
            throw ApiStatusException(HttpStatus.CONFLICT, "Your pickup zone preferences changed. Refresh and try again.")
        }

        val record = stored ?: RiderZonePreferenceRecord(courierId = courier.id, revision = 0)
        record.revision = current.version + 1
        record.optOuts.removeAll(catalog.zoneIds)
        record.optOuts.addAll(requested)
        if (stored == null) preferences.save(record)
        return view(record)
    }

    @Transactional(readOnly = true)
    fun allowsPickup(courierId: String, zoneId: String?): Boolean {
        val knownZone = zoneId?.takeIf(catalog.zoneIds::contains) ?: return true
        return courierId !in preferences.couriersOptedOut(listOf(courierId), knownZone)
    }

    @Transactional(readOnly = true)
    fun allowedCouriers(courierIds: Collection<String>, zoneId: String?): Set<String> {
        val knownZone = zoneId?.takeIf(catalog.zoneIds::contains)
        if (courierIds.isEmpty() || knownZone == null) return courierIds.toSet()
        return courierIds.toSet() - preferences.couriersOptedOut(courierIds, knownZone)
    }

    private fun view(record: RiderZonePreferenceRecord?) = RiderZonePreferencesView(
        catalog.zones,
        catalog.zoneIds.filter { it in record?.optOuts.orEmpty() },
        record?.revision ?: 0,
    )

    private fun requireLinkedCourier(courier: CourierRecord?): CourierRecord = courier
        ?: throw ApiStatusException(HttpStatus.NOT_FOUND, "A linked rider account is required for pickup zone preferences.")
}

@RestController
@RequestMapping("/api/rider/zones/preferences")
class RiderZonePreferencesController(
    private val preferences: RiderZonePreferencesService,
    private val delivery: DeliveryMissionService,
) {
    @GetMapping
    fun view(@AuthenticationPrincipal riderUserId: String): ResponseEntity<RiderZonePreferencesView> =
        response(preferences.ownPreferences(riderUserId))

    @PutMapping
    fun update(
        @AuthenticationPrincipal riderUserId: String,
        @RequestBody request: UpdateRiderZonePreferencesRequest,
    ): ResponseEntity<RiderZonePreferencesView> {
        val view = preferences.updateOwnPreferences(riderUserId, request)
        // Offer work locks missions before couriers. Release pending assignments after the preference commits.
        delivery.releaseExcludedPendingAssignments(riderUserId)
        return response(view)
    }

    private fun response(view: RiderZonePreferencesView) = ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(view)
}
