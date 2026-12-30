package dev.orestegabo.sequo_api.domain.admin

import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.auth.AuthProvider
import dev.orestegabo.sequo_api.domain.auth.JwtService
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.User
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import dev.orestegabo.sequo_api.domain.auth.UserSession
import dev.orestegabo.sequo_api.domain.delivery.RiderZonePreferencesService
import dev.orestegabo.sequo_api.domain.delivery.UpdateRiderZonePreferencesRequest
import dev.orestegabo.sequo_api.domain.notification.DeviceFcmToken
import dev.orestegabo.sequo_api.domain.notification.DeviceFcmTokenRepository
import dev.orestegabo.sequo_api.domain.notification.DeviceFcmTokenStatus
import dev.orestegabo.sequo_api.domain.notification.NotificationAppFamily
import dev.orestegabo.sequo_api.domain.notification.NotificationPlatform
import dev.orestegabo.sequo_api.domain.party.CourierRecord
import dev.orestegabo.sequo_api.domain.settlement.SettlementCourierRecordRepository
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AdminRiderMonitorHttpTest @Autowired constructor(
    private val users: UserRepository,
    private val couriers: SettlementCourierRecordRepository,
    private val jwt: JwtService,
    private val preferences: RiderZonePreferencesService,
    private val devices: DeviceFcmTokenRepository,
) {
    @LocalServerPort private var port = 0
    private val client = HttpClient.newHttpClient()
    private val json = ObjectMapper()

    @Test
    fun showsEffectiveZonesAndOnlyTheLatestActiveRegistrationForTheSelectedRider() {
        val rider = actor(RoleCode.COURIER)
        val riderId = requireNotNull(rider.id)
        val otherRider = actor(RoleCode.COURIER)
        val courier = couriers.save(CourierRecord("monitor-rider", userId = riderId))
        preferences.updateOwnPreferences(riderId, UpdateRiderZonePreferencesRequest(listOf("agoe-nyive"), 0))
        val at = Instant.parse("2026-11-08T09:00:00Z")
        devices.saveAll(listOf(
            registration(riderId, "older-rider-version", at.minusSeconds(1)),
            registration(riderId, "2.4.1", at),
            registration(riderId, "unknown-registration-time", null),
            registration(riderId, "revoked-rider-version", at.plusSeconds(1), status = DeviceFcmTokenStatus.REVOKED),
            registration(riderId, "customer-version", at.plusSeconds(2), family = NotificationAppFamily.SEQUO_CUSTOMER),
            registration(requireNotNull(otherRider.id), "other-rider-version", at.plusSeconds(3)),
        ))

        val response = get(courier.id, actor(RoleCode.STAFF_MANAGER))
        assertEquals(200, response.statusCode(), response.body())
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow())
        val body = json.readTree(response.body())
        assertEquals(setOf("pickupZones", "deviceRegistration"), body.fieldNames().asSequence().toSet())
        assertEquals(6, body["pickupZones"].size())
        assertEquals(listOf("agoe-nyive"), body["pickupZones"].filterNot { it["enabled"].asBoolean() }.map { it["id"].asText() })
        assertEquals(json.readTree("""{"platform":"ANDROID","appVersion":"2.4.1","lastRegisteredAt":"$at"}"""), body["deviceRegistration"])
    }

    @Test
    fun requiresAnAdminRoleAndReturnsDefaultsForLegacyAndUnregisteredRiders() {
        val unlinked = couriers.save(CourierRecord("monitor-unlinked-rider"))
        val rider = actor(RoleCode.COURIER)
        val linked = couriers.save(CourierRecord("monitor-unregistered-rider", userId = rider.id))
        val admin = actor(RoleCode.ADMIN)

        for (courier in listOf(unlinked, linked)) {
            val response = get(courier.id, admin)
            assertEquals(200, response.statusCode(), response.body())
            val body = json.readTree(response.body())
            assertEquals(6, body["pickupZones"].size())
            assertTrue(body["pickupZones"].all { it["enabled"].asBoolean() })
            assertTrue(body["deviceRegistration"].isNull)
        }
        val missing = get("unknown-rider", actor(RoleCode.SUPER_ADMIN))
        assertEquals(404, missing.statusCode())
        assertEquals("no-store", missing.headers().firstValue("Cache-Control").orElseThrow())
        assertTrue(get(linked.id).statusCode() in setOf(401, 403))
        assertEquals(403, get(linked.id, rider).statusCode())
        assertEquals(403, get(linked.id, actor(RoleCode.SUPPORT_AGENT)).statusCode())
    }

    private fun actor(role: RoleCode): User = users.save(User(email = "${UUID.randomUUID()}@fixture.invalid", roles = mutableSetOf(role)))

    private fun registration(
        userId: String,
        version: String,
        registeredAt: Instant?,
        family: NotificationAppFamily = NotificationAppFamily.SEQUO_RIDER,
        status: DeviceFcmTokenStatus = DeviceFcmTokenStatus.ACTIVE,
    ) = DeviceFcmToken(
        userId = userId,
        deviceId = "private-device-$version",
        appFamily = family,
        platform = NotificationPlatform.ANDROID,
        fcmTokenHash = "private-hash-$version",
        fcmTokenCiphertext = "private-ciphertext-$version",
        appVersion = version,
        status = status,
        lastSeenAt = registeredAt,
    )

    private fun get(courierId: String, actor: User? = null): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI("http://localhost:$port/api/admin/web/rider-roster/$courierId/monitor"))
        actor?.let {
            val token = jwt.generateAccessToken(UserSession(requireNotNull(it.id), null, AuthProvider.EMAIL, it.roles))
            request.header("Authorization", "Bearer $token")
        }
        return client.send(request.GET().build(), HttpResponse.BodyHandlers.ofString())
    }
}
