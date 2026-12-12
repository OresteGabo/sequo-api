package dev.orestegabo.sequo_api.domain.delivery

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.auth.AuthProvider
import dev.orestegabo.sequo_api.domain.auth.JwtService
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.User
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import dev.orestegabo.sequo_api.domain.auth.UserSession
import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecord
import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecordRepository
import dev.orestegabo.sequo_api.domain.order.CustomerOrderStatus
import dev.orestegabo.sequo_api.domain.order.FulfillmentPriority
import dev.orestegabo.sequo_api.domain.order.OrderRoute
import dev.orestegabo.sequo_api.domain.order.OrderServiceLevel
import dev.orestegabo.sequo_api.domain.party.CourierRecord
import dev.orestegabo.sequo_api.domain.payment.PaymentValidationStatus
import dev.orestegabo.sequo_api.domain.settlement.SettlementCourierRecordRepository
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.SecureRandom
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.JdbcTemplate

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["spring.datasource.url=jdbc:h2:mem:customer_delivery_pin;DB_CLOSE_DELAY=-1"],
)
class CustomerDeliveryPinHttpTest @Autowired constructor(
    private val users: UserRepository,
    private val jwt: JwtService,
    private val orders: CustomerOrderRecordRepository,
    private val missions: DeliveryMissionRepository,
    private val couriers: SettlementCourierRecordRepository,
    private val pins: DeliveryPinRepository,
    private val jdbc: JdbcTemplate,
) {
    @LocalServerPort private var port = 0
    private val client = HttpClient.newHttpClient()
    private val json = ObjectMapper().findAndRegisterModules()

    @Test
    fun onlyOwnerCanOpenStablePinForTheirActiveDirectDelivery() {
        val delivery = fixture()
        val bystander = account(RoleCode.CUSTOMER)
        val unrelated = fixture(owner = bystander)
        assertEquals(403, request("POST", delivery.pinPath).statusCode())
        expectCode(404, "delivery_not_found", request("POST", delivery.pinPath, bystander.token))
        expectCode(404, "delivery_not_found", request("POST", delivery.pinPath, delivery.rider.token))
        expectCode(404, "delivery_not_found",
            request("POST", "/api/orders/${unrelated.orderId}/deliveries/${delivery.mission.deliveryCode}/delivery-pin", bystander.token))
        expectCode(404, "delivery_not_found",
            request("POST", "/api/orders/${delivery.orderId}/deliveries/${delivery.mission.id}/delivery-pin", delivery.owner.token))

        val concurrent = List(3) {
            CompletableFuture.supplyAsync { request("POST", delivery.pinPath, delivery.owner.token) }
        }.map { it.join() }
        val issued = concurrent.map(::readCredential)
        assertTrue(issued.all { it["pin"].asText().matches(Regex("[0-9]{6}")) })
        assertTrue(issued.all { it == issued.first() })
        assertTrue(readCredential(request("POST", delivery.pinPath, delivery.owner.token)) == issued.first())
        val stored = pins.findAll().single { it.deliveryMissionId == delivery.mission.id }
        assertNotNull(stored.recipientNonce)
        assertTrue(stored.pinHash.startsWith("hmac-sha256:"))
        assertTrue(stored.pinHash != issued.first()["pin"].asText())
        assertNull(stored.usedAt)
        assertEquals(0, stored.attemptCount)
        for (path in listOf("/api/orders", "/api/orders/${delivery.orderId}")) {
            val tracking = request("GET", path, delivery.owner.token)
            assertEquals(200, tracking.statusCode())
            assertTrue(json.readTree(tracking.body()).findValues("pin").isEmpty())
            assertTrue(json.readTree(tracking.body()).findValues("recipientNonce").isEmpty())
        }
        val route = request("GET", "/api/rider/missions/${delivery.mission.id}", delivery.rider.token)
        assertEquals(200, route.statusCode())
        assertTrue(json.readTree(route.body()).findValues("pin").isEmpty())

        val raw = issued.first()["pin"].asText()
        val first = complete(delivery, raw, "first")
        assertEquals(200, first.statusCode())
        val repeat = complete(delivery, raw, "first")
        assertEquals(200, repeat.statusCode())
        assertEquals(1, pins.findById(requireNotNull(stored.id)).orElseThrow().attemptCount)
        assertNotNull(pins.findById(requireNotNull(stored.id)).orElseThrow().usedAt)
        assertEquals(CustomerOrderStatus.DELIVERED, orders.findById(delivery.orderId).orElseThrow().orderStatus)
        expectCode(409, "delivery_pin_unavailable", request("POST", delivery.pinPath, delivery.owner.token))
    }

    @Test
    fun customerCannotIssueBeforePickupOrForOtherDestinationsOrUnpaidOrder() {
        val cases = listOf(
            fixture(status = DeliveryMissionRecordStatus.ACCEPTED_BY_COURIER),
            fixture(destination = DeliveryMissionRecordDestination.RELAY_POINT),
            fixture(destination = DeliveryMissionRecordDestination.SEQUO_CONSOLIDATION),
            fixture(payment = PaymentValidationStatus.Pending),
        )
        for (delivery in cases) {
            expectCode(409, "delivery_pin_unavailable", request("POST", delivery.pinPath, delivery.owner.token))
            assertFalse(pins.existsByDeliveryMissionId(requireNotNull(delivery.mission.id)))
        }
    }

    @Test
    fun exhaustedPinDoesNotResetOnRevealAndExpiredPinCanBeReplacedOnce() {
        val delivery = fixture()
        val raw = readCredential(request("POST", delivery.pinPath, delivery.owner.token))["pin"].asText()
        val missionId = requireNotNull(delivery.mission.id)
        val credential = requireNotNull(pins.findFirstByDeliveryMissionIdOrderByCreatedAtDesc(missionId))
        val credentialId = requireNotNull(credential.id)
        val wrong = if (raw == "000000") "000001" else "000000"
        repeat(5) { expectCode(400, "invalid_delivery_pin", complete(delivery, wrong, "wrong-$it")) }
        expectCode(400, "delivery_pin_attempts_exhausted", complete(delivery, raw, "locked"))
        expectCode(409, "delivery_pin_attempts_exhausted", request("POST", delivery.pinPath, delivery.owner.token))
        assertEquals(400, manualPin(delivery, account(RoleCode.ADMIN), syntheticPin()).statusCode())
        assertEquals(5, pins.findById(credentialId).orElseThrow().attemptCount)

        jdbc.update("update delivery_pins set expires_at = ? where id = ?", Timestamp.from(Instant.now().minusSeconds(1)), credentialId)
        expectCode(400, "delivery_pin_expired", complete(delivery, raw, "expired"))
        val renewed = readCredential(request("POST", delivery.pinPath, delivery.owner.token))
        assertTrue(renewed["pin"].asText() != raw)
        assertTrue(readCredential(request("POST", delivery.pinPath, delivery.owner.token)) == renewed)
        assertEquals(2, pins.findAll().count { it.deliveryMissionId == missionId })
        expectCode(400, "invalid_delivery_pin", complete(delivery, raw, "superseded"))
        assertEquals(200, complete(delivery, renewed["pin"].asText(), "renewed").statusCode())
        val retired = pins.findById(credentialId).orElseThrow()
        assertNull(retired.usedAt)
        assertEquals(5, retired.attemptCount)
    }

    @Test
    fun existingOperationsPinRemainsRedeemableAndIsNotRevealedByCustomerEndpoint() {
        val delivery = fixture()
        val raw = syntheticPin()
        assertEquals(200, manualPin(delivery, account(RoleCode.ADMIN), raw).statusCode())
        expectCode(409, "delivery_pin_managed_by_support", request("POST", delivery.pinPath, delivery.owner.token))
        assertEquals(200, complete(delivery, raw, "legacy").statusCode())
        assertEquals(200, complete(delivery, raw, "legacy").statusCode())
        val stored = pins.findAll().single { it.deliveryMissionId == delivery.mission.id }
        assertNotNull(stored.usedAt)
        assertNull(stored.recipientNonce)
    }

    private fun readCredential(response: HttpResponse<String>): JsonNode {
        assertEquals(200, response.statusCode())
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElse(""))
        return json.readTree(response.body())
    }

    private fun expectCode(status: Int, code: String, response: HttpResponse<String>) {
        assertEquals(status, response.statusCode())
        assertEquals(code, json.readTree(response.body())["code"].asText())
    }

    private fun manualPin(delivery: Fixture, admin: Account, pin: String) = request(
        "POST", "/api/delivery/missions/${delivery.mission.id}/delivery-pin", admin.token,
        mapOf("rawPin" to pin, "expiresAt" to Instant.now().plusSeconds(3600).toString()),
    )

    private fun complete(delivery: Fixture, pin: String, attempt: String) = request(
        "POST", "/api/rider/missions/${delivery.mission.id}/delivery/complete", delivery.rider.token,
        mapOf("deliveryPin" to pin, "idempotencyKey" to "complete-${delivery.mission.id}-$attempt"),
    )

    private fun request(method: String, path: String, token: String? = null, body: Map<String, String>? = null): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(URI.create("http://localhost:$port$path"))
        token?.let { builder.header("Authorization", "Bearer $it") }
        val publisher = body?.let {
            builder.header("Content-Type", "application/json")
            HttpRequest.BodyPublishers.ofString(json.writeValueAsString(it))
        } ?: HttpRequest.BodyPublishers.noBody()
        return client.send(builder.method(method, publisher).build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun fixture(
        owner: Account = account(RoleCode.CUSTOMER),
        status: DeliveryMissionRecordStatus = DeliveryMissionRecordStatus.PICKED_UP_FROM_SELLER,
        destination: DeliveryMissionRecordDestination = DeliveryMissionRecordDestination.CUSTOMER_ADDRESS,
        payment: PaymentValidationStatus = PaymentValidationStatus.Validated,
    ): Fixture {
        val fixtureId = UUID.randomUUID().toString()
        val order = CustomerOrderRecord(
            id = "order-$fixtureId",
            checkoutId = "checkout-$fixtureId",
            customerId = owner.id,
            serviceLevel = OrderServiceLevel.Regular,
            route = OrderRoute.FastDelivery,
            fulfillmentPriority = FulfillmentPriority.Standard,
            requiresConsolidation = false,
            customerFacingStatus = "Paid fixture order",
            itemSubtotalCfa = 1500,
            deliveryFeeCfa = 500,
            totalCfa = 2000,
            paymentProvider = "yas_togo",
            paymentReference = "fixture-$fixtureId",
            providerReference = null,
            paymentStatus = payment,
            orderStatus = CustomerOrderStatus.ACCEPTED_FOR_FULFILLMENT,
            createdAt = Instant.now(),
            updatedAt = Instant.now(),
        )
        orders.save(order)
        val rider = account(RoleCode.COURIER)
        val courier = couriers.save(CourierRecord(id = "courier-$fixtureId", userId = rider.id, workforceType = "FREELANCER", vehicleType = "MOTO"))
        val now = Instant.now()
        val mission = missions.save(DeliveryMission(
            deliveryCode = "DP-$fixtureId",
            orderId = order.id,
            courierId = courier.id,
            deliveryMode = DeliveryMissionRecordMode.STANDARD,
            destinationType = destination,
            status = status,
            assignedAt = now.minusSeconds(120),
            acceptedAt = now.minusSeconds(60),
            pickupAt = now.takeIf { status == DeliveryMissionRecordStatus.PICKED_UP_FROM_SELLER },
            createdAt = now,
            updatedAt = now,
        ))
        return Fixture(owner, rider, order.id, mission)
    }

    private fun account(role: RoleCode): Account {
        val user = users.save(User(email = "${UUID.randomUUID()}@fixture.invalid", provider = AuthProvider.EMAIL, roles = mutableSetOf(role)))
        val id = requireNotNull(user.id)
        return Account(id, jwt.generateAccessToken(UserSession(id, user.email, user.provider, setOf(role))))
    }

    private fun syntheticPin() = SecureRandom().nextInt(1_000_000).toString().padStart(6, '0')

    private class Account(val id: String, val token: String)
    private class Fixture(val owner: Account, val rider: Account, val orderId: String, val mission: DeliveryMission) {
        val pinPath = "/api/orders/$orderId/deliveries/${mission.deliveryCode}/delivery-pin"
    }
}
