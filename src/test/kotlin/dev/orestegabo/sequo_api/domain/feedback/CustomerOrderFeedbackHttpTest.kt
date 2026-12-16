package dev.orestegabo.sequo_api.domain.feedback

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.auth.JwtService
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.User
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import dev.orestegabo.sequo_api.domain.auth.UserSession
import dev.orestegabo.sequo_api.domain.commerce.CommerceMerchantRepository
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMission
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionRecordDestination
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionRecordMode
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionRecordStatus
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionRepository
import dev.orestegabo.sequo_api.domain.delivery.MerchantSubOrder
import dev.orestegabo.sequo_api.domain.delivery.MerchantSubOrderRepository
import dev.orestegabo.sequo_api.domain.delivery.MerchantSubOrderStatus
import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecord
import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecordRepository
import dev.orestegabo.sequo_api.domain.order.CustomerOrderStatus
import dev.orestegabo.sequo_api.domain.order.CustomerPickupConfirmationRecord
import dev.orestegabo.sequo_api.domain.order.CustomerPickupConfirmationRepository
import dev.orestegabo.sequo_api.domain.order.FulfillmentPriority
import dev.orestegabo.sequo_api.domain.order.OrderRoute
import dev.orestegabo.sequo_api.domain.order.OrderServiceLevel
import dev.orestegabo.sequo_api.domain.order.PendingPaymentCheckoutRecord
import dev.orestegabo.sequo_api.domain.order.PendingPaymentCheckoutRepository
import dev.orestegabo.sequo_api.domain.order.PendingPaymentCheckoutStatus
import dev.orestegabo.sequo_api.domain.party.CourierRecord
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import dev.orestegabo.sequo_api.domain.payment.PaymentValidationStatus
import dev.orestegabo.sequo_api.domain.settlement.SettlementCourierRecordRepository
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
internal class CustomerOrderFeedbackHttpTest @Autowired constructor(
    private val users: UserRepository,
    private val jwt: JwtService,
    private val merchants: CommerceMerchantRepository,
    private val couriers: SettlementCourierRecordRepository,
    private val orders: CustomerOrderRecordRepository,
    private val checkouts: PendingPaymentCheckoutRepository,
    private val parts: MerchantSubOrderRepository,
    private val missions: DeliveryMissionRepository,
    private val pickups: CustomerPickupConfirmationRepository,
) {
    @LocalServerPort private var port: Int = 0
    private val client = HttpClient.newHttpClient()
    private val json = ObjectMapper()
    private val handoffAt = Instant.parse("2026-01-03T10:00:00Z")

    @Test
    fun feedbackIsPrivateAndDuplicateSubmissionsDoNotOverwrite() {
        val customer = user()
        val otherCustomer = user()
        val courier = user(RoleCode.COURIER)
        val merchant = merchants.save(MerchantRecord(id = id(), name = "Test Market"))
        val confirmedCourier = couriers.save(CourierRecord(id = id(), userId = requireNotNull(courier.id)))
        val delivered = order(customer)
        merchantPart(delivered, merchant, MerchantSubOrderStatus.HANDED_TO_COURIER)
        mission(delivered, confirmedCourier, courier)
        val auth = token(customer)

        assertEquals(403, call().statusCode())
        assertEquals(403, call(token(courier)).statusCode())
        assertTrue(list(token(otherCustomer)).isEmpty)
        val pending = list(auth)
        assertEquals(setOf(merchant.id, confirmedCourier.id), pending.map { it["targetId"].asText() }.toSet())
        assertTrue(pending.all { it.path("rating").isNull })
        val body = payload(delivered, "MERCHANT", merchant.id, "5")
        assertEquals(404, call(token(otherCustomer), body).statusCode())
        assertEquals(404, call(auth, payload(delivered, "COURIER", merchant.id, "4")).statusCode())
        assertEquals(400, call(auth, payload(delivered, "MERCHANT", merchant.id, "4.5")).statusCode())
        assertEquals(400, call(auth, payload(delivered, "MERCHANT", merchant.id, "0")).statusCode())

        val first = client.sendAsync(request(auth, body), HttpResponse.BodyHandlers.ofString())
        val retry = client.sendAsync(request(auth, body), HttpResponse.BodyHandlers.ofString())
        val saved = first.get(10, TimeUnit.SECONDS)
        val repeated = retry.get(10, TimeUnit.SECONDS)
        assertEquals(200, saved.statusCode(), saved.body())
        assertEquals(saved.statusCode(), repeated.statusCode(), repeated.body())
        assertEquals(saved.body(), repeated.body())
        assertEquals("no-store", saved.headers().firstValue("cache-control").orElse(null))
        assertEquals(409, call(auth, payload(delivered, "MERCHANT", merchant.id, "4")).statusCode())
        assertEquals(200, call(auth, payload(delivered, "COURIER", confirmedCourier.id, "4")).statusCode())

        val submitted = list(auth)
        assertEquals(2, submitted.size())
        assertEquals(setOf(4, 5), submitted.map { it["rating"].asInt() }.toSet())
        assertTrue(submitted.all { it["comment"].asText() == "Helpful and kind" && it["submittedAt"].isTextual })
        assertTrue(submitted.all { !it.has("customerId") && !it.has("email") })
        assertTrue(list(token(otherCustomer)).isEmpty)
    }

    @Test
    fun onlyFinishedMerchantPartsAndProvenCustomerFacingCourierWorkAreEligible() {
        val customer = user()
        val market = merchants.save(MerchantRecord(id = id(), name = "Pickup Market"))
        val rejected = merchants.save(MerchantRecord(id = id(), name = "Rejected Market"))
        val courier = user(RoleCode.COURIER)
        val courierProfile = couriers.save(CourierRecord(id = id(), userId = courier.id))
        val confirmedPickup = order(customer, route = OrderRoute.Pickup)
        merchantPart(confirmedPickup, market, MerchantSubOrderStatus.PACKED_READY)
        val customerId = requireNotNull(customer.id)
        pickups.save(CustomerPickupConfirmationRecord(
            orderId = confirmedPickup.id, customerId = customerId, actorUserId = customerId,
            idempotencyKey = id(), confirmedAt = handoffAt,
        ))
        val delivered = order(customer)
        merchantPart(delivered, rejected, MerchantSubOrderStatus.CANCELLED)
        mission(delivered, courierProfile, customer)
        val inFlight = order(customer, status = CustomerOrderStatus.ACCEPTED_FOR_FULFILLMENT)
        merchantPart(inFlight, market, MerchantSubOrderStatus.HANDED_TO_COURIER)
        val auth = token(customer)

        val pending = list(auth).single()
        assertEquals("MERCHANT", pending["kind"].asText())
        assertEquals(confirmedPickup.id, pending["orderId"].asText())
        assertEquals(market.id, pending["targetId"].asText())
        assertEquals(404, call(auth, payload(delivered, "MERCHANT", rejected.id, "5")).statusCode())
        assertEquals(404, call(auth, payload(delivered, "COURIER", courierProfile.id, "5")).statusCode())
        assertEquals(404, call(auth, payload(inFlight, "MERCHANT", market.id, "5")).statusCode())
    }

    private fun user(role: RoleCode = RoleCode.CUSTOMER) = users.save(User(
        name = "Fixture ${role.name.lowercase()}", email = "${id()}@fixture.invalid", roles = mutableSetOf(role),
    ))

    private fun token(user: User) = jwt.generateAccessToken(UserSession(requireNotNull(user.id), user.email, user.provider, user.roles))

    private fun order(customer: User, status: CustomerOrderStatus = CustomerOrderStatus.DELIVERED, route: OrderRoute = OrderRoute.FastDelivery): CustomerOrderRecord {
        val customerId = requireNotNull(customer.id)
        val checkout = checkouts.save(PendingPaymentCheckoutRecord(
            checkoutId = id(), customerId = customerId, paymentProvider = "yas_togo", paymentReference = id(),
            amountCfa = 1500, requestPayload = "{}", pricingPayload = "{}", status = PendingPaymentCheckoutStatus.COMPLETED,
            createdAt = handoffAt, updatedAt = handoffAt,
        ))
        return orders.save(CustomerOrderRecord(
            id = id(), checkoutId = checkout.checkoutId, customerId = customerId, serviceLevel = OrderServiceLevel.Regular,
            route = route, fulfillmentPriority = FulfillmentPriority.Standard, requiresConsolidation = false,
            customerFacingStatus = "Fixture", itemSubtotalCfa = 1100, deliveryFeeCfa = 400, totalCfa = 1500,
            paymentProvider = checkout.paymentProvider, paymentReference = checkout.paymentReference, providerReference = null,
            paymentStatus = PaymentValidationStatus.Validated, orderStatus = status,
            deliveredAt = handoffAt.takeIf { status == CustomerOrderStatus.DELIVERED }, createdAt = handoffAt, updatedAt = handoffAt,
        ))
    }

    private fun merchantPart(order: CustomerOrderRecord, merchant: MerchantRecord, status: MerchantSubOrderStatus) = parts.save(MerchantSubOrder(
        subOrderCode = id(), orderId = order.id, merchantId = merchant.id, status = status, packageCount = 1,
        packedReadyAt = handoffAt, handedToCourierAt = handoffAt.takeIf { status == MerchantSubOrderStatus.HANDED_TO_COURIER },
    ))

    private fun mission(order: CustomerOrderRecord, courier: CourierRecord, actor: User) = missions.save(DeliveryMission(
        deliveryCode = id(), orderId = order.id, courierId = courier.id, deliveryMode = DeliveryMissionRecordMode.EXPRESS,
        destinationType = DeliveryMissionRecordDestination.CUSTOMER_ADDRESS, status = DeliveryMissionRecordStatus.DELIVERED_TO_CUSTOMER,
        deliveredAt = handoffAt, dropoffProofActorId = actor.id,
    ))

    private fun list(token: String): JsonNode {
        val response = call(token)
        assertEquals(200, response.statusCode(), response.body())
        return json.readTree(response.body())
    }

    private fun payload(order: CustomerOrderRecord, kind: String, targetId: String, score: String) =
        """{"orderId":"${order.id}","kind":"$kind","targetId":"$targetId","rating":$score,"comment":"Helpful\r\nand\tkind"}"""

    private fun call(token: String? = null, body: String? = null) = client.send(request(token, body), HttpResponse.BodyHandlers.ofString())

    private fun request(token: String? = null, body: String? = null) = HttpRequest.newBuilder(URI("http://localhost:$port/api/customer/order-feedback")).apply {
        if (token != null) header("Authorization", "Bearer $token")
        if (body != null) header("Content-Type", "application/json").PUT(HttpRequest.BodyPublishers.ofString(body))
    }.build()

    private fun id() = UUID.randomUUID().toString()
}
