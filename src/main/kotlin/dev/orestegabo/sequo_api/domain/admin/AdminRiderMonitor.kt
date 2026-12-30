package dev.orestegabo.sequo_api.domain.admin

import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.domain.delivery.RiderZonePreferencesService
import dev.orestegabo.sequo_api.domain.notification.DeviceFcmTokenRepository
import dev.orestegabo.sequo_api.domain.notification.DeviceFcmTokenStatus
import dev.orestegabo.sequo_api.domain.notification.DeviceRegistrationActivity
import dev.orestegabo.sequo_api.domain.notification.NotificationAppFamily
import dev.orestegabo.sequo_api.domain.settlement.SettlementCourierRecordRepository
import org.springframework.data.domain.PageRequest
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RestController

data class AdminRiderMonitorDto(
    val pickupZones: List<AdminRiderPickupZoneDto>,
    val deviceRegistration: DeviceRegistrationActivity?,
)

data class AdminRiderPickupZoneDto(val id: String, val name: String, val enabled: Boolean)

@Service
class AdminRiderMonitorService(
    private val couriers: SettlementCourierRecordRepository,
    private val zonePreferences: RiderZonePreferencesService,
    private val devices: DeviceFcmTokenRepository,
) {
    @Transactional(readOnly = true)
    fun monitor(courierId: String): AdminRiderMonitorDto? {
        val courier = couriers.findById(courierId).orElse(null) ?: return null
        val preferences = zonePreferences.preferencesForCourier(courier.id)
        val disabledZoneIds = preferences.disabledZoneIds.toSet()
        val registration = courier.userId?.let { userId ->
            devices.findRegistrationActivity(
                userId,
                NotificationAppFamily.SEQUO_RIDER,
                DeviceFcmTokenStatus.ACTIVE,
                PageRequest.ofSize(1),
            ).firstOrNull()
        }
        return AdminRiderMonitorDto(
            pickupZones = preferences.zones.map { AdminRiderPickupZoneDto(it.id, it.name, it.id !in disabledZoneIds) },
            deviceRegistration = registration,
        )
    }
}

@RestController
class AdminRiderMonitorController(private val service: AdminRiderMonitorService) {
    @GetMapping("/api/admin/web/rider-roster/{courierId}/monitor")
    fun monitor(authentication: Authentication?, @PathVariable courierId: String): ResponseEntity<Any> =
        adminControlRead(authentication) {
            service.monitor(ApiInputPolicy.requiredIdentifier(courierId, "courierId"))
                ?.let { ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(it) }
                ?: ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build()
        }
}
