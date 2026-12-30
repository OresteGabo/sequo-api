package dev.orestegabo.sequo_api.domain.delivery

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.auth.AuthProvider
import dev.orestegabo.sequo_api.domain.auth.InMemoryRateLimiter
import dev.orestegabo.sequo_api.domain.auth.JwtService
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.User
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import dev.orestegabo.sequo_api.domain.auth.UserSession
import dev.orestegabo.sequo_api.domain.party.CourierRecord
import dev.orestegabo.sequo_api.domain.settlement.SettlementCourierRecordRepository
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["spring.datasource.url=jdbc:h2:mem:rider_zone_preferences_http;DB_CLOSE_DELAY=-1"],
)
class RiderZonePreferencesHttpTest @Autowired constructor(
    private val users: UserRepository,
    private val couriers: SettlementCourierRecordRepository,
    private val jwt: JwtService,
    private val preferences: RiderZonePreferencesService,
    private val rateLimiter: InMemoryRateLimiter,
) {
    @LocalServerPort private var port = 0
    private val json = ObjectMapper()
    private val client = HttpClient.newHttpClient()
    private val path = "/api/rider/zones/preferences"

    @BeforeEach
    fun resetRequestBudget() = rateLimiter.resetForTests()

    @Test
    fun defaultsToAllZonesAndPersistsOnlyTheOwnersOptOuts() {
        val rider = actor(RoleCode.COURIER, linked = true)
        val other = actor(RoleCode.COURIER, linked = true)
        val customer = actor(RoleCode.CUSTOMER)
        val unlinked = actor(RoleCode.COURIER)
        val body = update(0, "tokoin-universite", "baguida-port")
        assertEquals(401, call("GET").statusCode())
        assertEquals(403, call("PUT", customer, body).statusCode())
        assertEquals(404, call("GET", unlinked).statusCode())

        val default = read(call("GET", rider))
        assertEquals(0L, default["version"].asLong())
        assertTrue(default["disabledZoneIds"].isEmpty())
        assertEquals(6, default["zones"].size())
        val firstZone = default["zones"].first()
        assertEquals("Tokoin / Université", firstZone["name"].asText())
        assertEquals(listOf("Tokoin", "Wuiti", "Bè-Klikamé"), firstZone["neighborhoods"].map(JsonNode::asText))

        val saved = read(call("PUT", rider, body))
        assertEquals(1L, saved["version"].asLong())
        assertEquals(listOf("tokoin-universite", "baguida-port"), saved["disabledZoneIds"].map(JsonNode::asText))
        assertEquals(saved, read(call("GET", rider)))
        assertEquals(default, read(call("GET", other, requestPath = "$path?courierId=${rider.courierId}")))

        val courierId = requireNotNull(rider.courierId)
        val otherCourierId = requireNotNull(other.courierId)
        assertFalse(preferences.allowsPickup(courierId, "tokoin-universite"))
        assertTrue(preferences.allowsPickup(courierId, "amoutive-be"))
        assertTrue(preferences.allowsPickup(courierId, null))
        assertTrue(preferences.allowsPickup(courierId, "retired-zone"))
        assertEquals(setOf(otherCourierId), preferences.allowedCouriers(listOf(courierId, otherCourierId), "baguida-port"))
        assertEquals(setOf(courierId, otherCourierId), preferences.allowedCouriers(listOf(courierId, otherCourierId), null))
    }

    @Test
    fun rejectsInvalidAndStaleChangesWhileReplayingTheSameSelectionSafely() {
        val rider = actor(RoleCode.COURIER, linked = true)
        assertEquals(400, call("PUT", rider, update(0, "unknown")).statusCode())
        assertEquals(400, call("PUT", rider, update(0, "baguida-port", "baguida-port")).statusCode())
        assertEquals(400, call("PUT", rider, update(-1, "baguida-port")).statusCode())
        assertEquals(400, call("PUT", rider, """{"disabledZoneIds":["baguida-port"]}""").statusCode())
        assertEquals(400, call("PUT", rider, """{"disabledZoneIds":["baguida-port"],"expectedVersion":null}""").statusCode())
        val first = read(call("PUT", rider, update(0, "agoe-nyive")))
        assertEquals(first, read(call("PUT", rider, update(0, "agoe-nyive"))))
        assertEquals(409, call("PUT", rider, update(0, "tokoin-universite")).statusCode())
        assertEquals(first, read(call("GET", rider)))
        val cleared = read(call("PUT", rider, update(1)))
        assertEquals(2L, cleared["version"].asLong())
        assertTrue(cleared["disabledZoneIds"].isEmpty())
        assertTrue(preferences.allowsPickup(requireNotNull(rider.courierId), "agoe-nyive"))
    }

    @Test
    fun onlyOneConcurrentConflictingPreferenceUpdateWins() {
        val rider = actor(RoleCode.COURIER, linked = true)
        val first = client.sendAsync(request("PUT", rider, update(0, "tokoin-universite")), HttpResponse.BodyHandlers.ofString())
        val second = client.sendAsync(request("PUT", rider, update(0, "baguida-port")), HttpResponse.BodyHandlers.ofString())
        val responses = listOf(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS))
        assertEquals(setOf(200, 409), responses.map(HttpResponse<String>::statusCode).toSet())
        val accepted = read(responses.single { it.statusCode() == 200 })
        assertEquals(1L, accepted["version"].asLong())
        assertEquals(accepted, read(call("GET", rider)))
    }

    private fun actor(role: RoleCode, linked: Boolean = false): Actor {
        val user = users.save(User(email = "zones-${UUID.randomUUID()}@fixture.invalid", provider = AuthProvider.EMAIL, roles = mutableSetOf(role)))
        val userId = requireNotNull(user.id)
        val courierId = if (linked) "courier-$userId" else null
        courierId?.let { couriers.save(CourierRecord(it, userId = userId, workforceType = "FREELANCER")) }
        return Actor(jwt.generateAccessToken(UserSession(userId, user.email, user.provider, setOf(role), emptySet())), courierId)
    }

    private fun update(version: Long, vararg disabledIds: String): String = json.writeValueAsString(mapOf(
        "expectedVersion" to version, "disabledZoneIds" to disabledIds,
    ))

    private fun read(response: HttpResponse<String>): JsonNode {
        assertEquals(200, response.statusCode(), response.body())
        assertTrue(response.headers().firstValue("Cache-Control").orElse("").contains("no-store"))
        return json.readTree(response.body())
    }

    private fun call(method: String, actor: Actor? = null, body: String? = null, requestPath: String = path): HttpResponse<String> =
        client.send(request(method, actor, body, requestPath), HttpResponse.BodyHandlers.ofString())

    private fun request(method: String, actor: Actor?, body: String?, requestPath: String = path): HttpRequest =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$requestPath")).apply {
            actor?.let { header("Authorization", "Bearer ${it.token}") }
            body?.let { header("Content-Type", "application/json") }
            method(method, body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody())
        }.build()

    private data class Actor(val token: String, val courierId: String?)
}
