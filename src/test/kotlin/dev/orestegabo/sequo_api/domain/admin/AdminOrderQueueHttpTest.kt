package dev.orestegabo.sequo_api.domain.admin

import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo.reference.PublicReferenceKind
import dev.orestegabo.sequo_api.domain.auth.JwtService
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.User
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import dev.orestegabo.sequo_api.domain.auth.UserSession
import dev.orestegabo.sequo_api.domain.commerce.CommerceMerchantRepository
import dev.orestegabo.sequo_api.domain.commerce.MerchantStorefrontRecord
import dev.orestegabo.sequo_api.domain.commerce.MerchantStorefrontRepository
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMission
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionRecordDestination
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionRecordMode
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionRecordStatus
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionRepository
import dev.orestegabo.sequo_api.domain.delivery.MerchantCancellationAction
import dev.orestegabo.sequo_api.domain.delivery.MerchantCancellationOutcome
import dev.orestegabo.sequo_api.domain.delivery.MerchantCancellationRecord
import dev.orestegabo.sequo_api.domain.delivery.MerchantCancellationRepository
import dev.orestegabo.sequo_api.domain.delivery.MerchantCancellationReviewDecision
import dev.orestegabo.sequo_api.domain.delivery.MerchantCancellationReviewRecord
import dev.orestegabo.sequo_api.domain.delivery.MerchantCancellationReviewRepository
import dev.orestegabo.sequo_api.domain.delivery.MerchantResponseDeadlineService
import dev.orestegabo.sequo_api.domain.delivery.MerchantSubOrder
import dev.orestegabo.sequo_api.domain.delivery.MerchantSubOrderRepository
import dev.orestegabo.sequo_api.domain.delivery.MerchantSubOrderStatus
import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecord
import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecordRepository
import dev.orestegabo.sequo_api.domain.order.CustomerOrderStatus
import dev.orestegabo.sequo_api.domain.order.FulfillmentPriority
import dev.orestegabo.sequo_api.domain.order.OrderRoute
import dev.orestegabo.sequo_api.domain.order.OrderServiceLevel
import dev.orestegabo.sequo_api.domain.order.PendingPaymentCheckoutRecord
import dev.orestegabo.sequo_api.domain.order.PendingPaymentCheckoutRepository
import dev.orestegabo.sequo_api.domain.order.PendingPaymentCheckoutStatus
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import dev.orestegabo.sequo_api.domain.party.RelayPointRecord
import dev.orestegabo.sequo_api.domain.payment.PaymentValidationStatus
import dev.orestegabo.sequo_api.domain.reference.PublicReferenceRegistry
import dev.orestegabo.sequo_api.domain.relay.RelayCustodyEventRecord
import dev.orestegabo.sequo_api.domain.relay.RelayCustodyEventRecordRepository
import dev.orestegabo.sequo_api.domain.relay.RelayCustodyEventType
import dev.orestegabo.sequo_api.domain.relay.RelayParcelCategory
import dev.orestegabo.sequo_api.domain.relay.RelayParcelRecord
import dev.orestegabo.sequo_api.domain.relay.RelayParcelRecordRepository
import dev.orestegabo.sequo_api.domain.relay.RelayParcelStatus
import dev.orestegabo.sequo_api.domain.relay.RelayPointRepository
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AdminOrderQueueHttpTest @Autowired constructor(
    private val service: AdminOrderQueueService,
    private val users: UserRepository,
    private val jwt: JwtService,
    private val merchants: CommerceMerchantRepository,
    private val storefronts: MerchantStorefrontRepository,
    private val orders: CustomerOrderRecordRepository,
    private val checkouts: PendingPaymentCheckoutRepository,
    private val parts: MerchantSubOrderRepository,
    private val cancellations: MerchantCancellationRepository,
    private val reviews: MerchantCancellationReviewRepository,
    private val missions: DeliveryMissionRepository,
    private val relayPoints: RelayPointRepository,
    private val parcels: RelayParcelRecordRepository,
    private val custodyEvents: RelayCustodyEventRecordRepository,
    private val references: PublicReferenceRegistry,
) {
    @LocalServerPort private var port = 0
    private val client = HttpClient.newHttpClient()
    private val json = ObjectMapper()
    private val at = Instant.now().minusSeconds(3600).truncatedTo(ChronoUnit.SECONDS)

    @Test
    fun queuesUseRecordedDeadlinesAndCurrentIncidentsAcrossAllOrders() {
        val operator = user("operator", RoleCode.STAFF_MANAGER)
        val customer = user("customer", RoleCode.CUSTOMER)
        val support = user("support", RoleCode.SUPPORT_AGENT)
        val customerId = requireNotNull(customer.id)
        val older = at.minusSeconds(604800)
        val futureDue = at.plusSeconds(600)
        merchants.save(MerchantRecord(id = "queue-shop", name = "Fixture shop"))
        merchants.save(MerchantRecord(id = "queue-other-shop", name = "Other shop"))
        storefronts.save(MerchantStorefrontRecord(merchantId = "queue-shop", contactPhone = "+99912345678"))
        storefronts.save(MerchantStorefrontRecord(merchantId = "queue-other-shop", contactPhone = "+99987654321"))
        val merchantReference = references.reference(PublicReferenceKind.MERCHANT, "queue-shop")

        order("unanswered", customerId, older)
        part("unanswered", MerchantSubOrderStatus.MERCHANT_PENDING, older, response = at)
        order("packing", customerId, older.plusSeconds(1))
        part("packing", MerchantSubOrderStatus.PREPARING, older, packing = at.minusSeconds(4))
        part("packing", MerchantSubOrderStatus.ACCEPTED, older.plusSeconds(1),
            packing = Instant.now().plusSeconds(86_400), merchantId = "queue-other-shop")

        order("future", customerId, at.minusSeconds(1200))
        part("future", MerchantSubOrderStatus.MERCHANT_PENDING, at.minusSeconds(1200), sellerSla = at.minusSeconds(10), response = futureDue)
        order("untimed", customerId, older)
        part("untimed", MerchantSubOrderStatus.MERCHANT_PENDING, older)

        order("response-review", customerId, older)
        part("response-review", MerchantSubOrderStatus.REJECTED, older,
            disposition = MerchantResponseDeadlineService.OPERATIONS_REVIEW_REQUIRED)

        order("cancellation", customerId, older)
        val toCancel = part("cancellation", MerchantSubOrderStatus.PACKED_READY, older)
        cancellations.save(MerchantCancellationRecord(
            "queue-cancellation", "cancellation", requireNotNull(toCancel.id), "queue-shop",
            MerchantCancellationAction.REQUEST_REVIEW, MerchantCancellationOutcome.REVIEW_REQUESTED,
            requireNotNull(operator.id), "Test-review-only reason", "queue-cancellation-once", at,
        ))
        order("rider", customerId, older)
        val delivery = missions.save(DeliveryMission(
            deliveryCode = "queue-mission", orderId = "rider", deliveryMode = DeliveryMissionRecordMode.STANDARD,
            destinationType = DeliveryMissionRecordDestination.CUSTOMER_ADDRESS, status = DeliveryMissionRecordStatus.PROBLEM_REPORTED,
            createdAt = older, updatedAt = at, problemMetadata = "private rider notes",
        ))
        order("relay", customerId, older)
        relayPoints.save(RelayPointRecord(id = "queue-relay", name = "Fixture relay"))
        parcels.save(RelayParcelRecord(
            id = "queue-parcel", relayPointId = "queue-relay", orderId = "relay", category = RelayParcelCategory.GeneralGoods,
            status = RelayParcelStatus.Delayed, createdAt = older, updatedAt = at,
        ))

        custodyEvents.save(RelayCustodyEventRecord(
            id = "queue-relay-delay-event", relayParcelId = "queue-parcel", type = RelayCustodyEventType.Delay,
            metadata = "private custody metadata", createdAt = at.minusSeconds(30),
        ))

        repeat(51) { index -> order("complete-$index", customerId, at.plusSeconds(index.toLong()), CustomerOrderStatus.DELIVERED) }
        part("complete-0", MerchantSubOrderStatus.MERCHANT_PENDING, older, response = older)

        val beforeDeadline = service.page(AdminOrderQueueView.ATTENTION, 0, null, at.minusSeconds(1))
        assertEquals(5L, beforeDeadline.total)
        assertEquals(at, beforeDeadline.nextDeadlineAt)

        val attention = service.page(AdminOrderQueueView.ATTENTION, 0, null, at)
        assertEquals(6L, attention.total)
        assertEquals(2L, attention.pendingCount)
        assertEquals(futureDue, attention.nextDeadlineAt)
        val signals = attention.rows.associate { row -> row.order.id to row.queueSignals.single() }
        assertEquals(
            mapOf(
                "unanswered" to AdminOrderQueueReason.MERCHANT_RESPONSE,
                "packing" to AdminOrderQueueReason.PREPARATION,
                "response-review" to AdminOrderQueueReason.MERCHANT_REVIEW,
                "cancellation" to AdminOrderQueueReason.MERCHANT_REVIEW,
                "rider" to AdminOrderQueueReason.DELIVERY_PROBLEM,
                "relay" to AdminOrderQueueReason.RELAY_PROBLEM,
            ),
            signals.mapValues { it.value.reason },
        )
        assertEquals(at, signals["unanswered"]?.dueAt)
        assertEquals(at.minusSeconds(4), signals["packing"]?.dueAt)
        assertEquals(at, signals["rider"]?.since)
        assertEquals(at.minusSeconds(30), signals["relay"]?.since)
        assertTrue(signals.values.all { it.merchantContacts.isEmpty() })
        val withContacts = service.page(AdminOrderQueueView.ATTENTION, 0, null, at, includeMerchantContacts = true)
        val affectedContacts = withContacts.rows.associate { it.order.id to it.queueSignals.single().merchantContacts }
        val expectedContact = AdminOrderQueueMerchantContact("Fixture shop", merchantReference, "+99912345678")
        listOf("unanswered", "packing", "response-review", "cancellation").forEach { orderId ->
            assertEquals(listOf(expectedContact), affectedContacts[orderId])
        }
        assertEquals(emptyList(), affectedContacts["rider"])
        assertEquals(emptyList(), affectedContacts["relay"])
        val pending = service.page(AdminOrderQueueView.PENDING, 0, null, at)
        assertEquals(listOf("untimed", "future"), pending.rows.map { it.order.id })
        assertNull(pending.rows.first().queueSignals.single().dueAt)
        val firstPage = service.page(AdminOrderQueueView.ALL, 0, null, at)
        assertEquals(59L, firstPage.total)
        assertEquals(50, firstPage.rows.size)
        assertFalse(firstPage.rows.any { it.order.id == "unanswered" })
        assertTrue(service.page(AdminOrderQueueView.ALL, 1, null, at).rows.any { it.order.id == "unanswered" })

        assertEquals(CustomerOrderStatus.ACCEPTED_FOR_FULFILLMENT, orders.findById("unanswered").orElseThrow().orderStatus)
        assertNull(references.findReference(PublicReferenceKind.ORDER, "unanswered"))
        assertEquals(403, get("?view=attention", customer).statusCode())
        assertEquals(403, get("?view=attention", support).statusCode())
        assertTrue(get("?view=attention", null).statusCode() in setOf(401, 403))
        assertEquals(400, get("?view=missing", operator).statusCode())
        val response = get("?view=attention", operator)
        assertEquals(200, response.statusCode(), response.body())
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow())
        val wire = json.readTree(response.body())
        assertEquals(7, wire["rows"].size())
        assertTrue(wire["rows"].any { it["id"].asText() == "unanswered" })
        assertFalse(response.body().contains("private-payment-reference"))
        assertFalse(response.body().contains("private rider notes"))
        assertFalse(response.body().contains("private custody metadata"))
        assertFalse(response.body().contains("merchantContacts"))
        val contactsResponse = get("?view=attention&includeMerchantContacts=true", operator)
        assertEquals(200, contactsResponse.statusCode())
        val packingWire = json.readTree(contactsResponse.body())["rows"].first { it["id"].asText() == "packing" }
        val packingContacts = packingWire["queueSignals"].single()["merchantContacts"]
        assertEquals("+99912345678", packingContacts.single()["phoneNumber"].asText())
        assertFalse(get("?view=all&page=1&includeMerchantContacts=true", operator).body().contains("merchantContacts"))
        assertEquals(403, get("?view=attention&includeMerchantContacts=true", support).statusCode())
        assertNull(references.findReference(PublicReferenceKind.ORDER, "unanswered"))

        assertEquals(403, get("", customer, "attention-count").statusCode())
        val countResponse = get("", operator, "attention-count")
        assertEquals(200, countResponse.statusCode())
        assertEquals("no-store", countResponse.headers().firstValue("Cache-Control").orElseThrow())
        val count = json.readTree(countResponse.body())
        assertEquals(7L, count["attentionCount"].asLong())
        assertTrue(count["nextDeadlineAt"].isTextual)
        assertFalse(count.has("rows"))

        val reference = references.reference(PublicReferenceKind.ORDER, "unanswered")
        val normalized = reference.lowercase().replace("-", "")
        val filtered = json.readTree(get("?view=attention&q=$normalized", operator).body())
        assertEquals(1L, filtered["total"].asLong())
        assertEquals(7L, filtered["attentionCount"].asLong())
        assertEquals(reference, filtered["rows"].single()["publicReference"].asText())
        val partial = reference.takeLast(5).lowercase()
        val byPartial = json.readTree(get("?view=attention&q=$partial", operator).body())
        assertEquals(reference, byPartial["rows"].single()["publicReference"].asText())
        val wildcard = json.readTree(get("?view=attention&q=%25_", operator).body())
        assertEquals(0L, wildcard["total"].asLong())
        val customerRef = references.reference(PublicReferenceKind.USER, customerId)
        val customerSearch = json.readTree(get("?view=attention&q=$customerRef", operator).body())
        assertEquals(7L, customerSearch["total"].asLong())
        assertEquals(customerRef, customerSearch["rows"].first()["customerReference"].asText())

        reviews.save(MerchantCancellationReviewRecord(
            "queue-cancellation", MerchantCancellationReviewDecision.CONTINUE_FULFILLMENT,
            "Test resolution", requireNotNull(operator.id), "queue-resolution-once", at,
        ))
        delivery.status = DeliveryMissionRecordStatus.CANCELLED
        missions.save(delivery)
        val afterResolution = service.page(AdminOrderQueueView.ATTENTION, 0, null, at)
        assertEquals(4L, afterResolution.total)
        assertEquals(4L, afterResolution.pendingCount)
    }

    private fun user(name: String, role: RoleCode): User =
        users.save(User(email = "$name-queue@fixture.invalid", name = name, roles = mutableSetOf(role)))

    private fun order(id: String, customerId: String, createdAt: Instant,
        status: CustomerOrderStatus = CustomerOrderStatus.ACCEPTED_FOR_FULFILLMENT,
    ) {
        val checkoutId = "$id-checkout"
        checkouts.save(PendingPaymentCheckoutRecord(checkoutId, customerId, paymentProvider = "yas_togo",
            paymentReference = "private-payment-reference-$id", amountCfa = 1500, requestPayload = "{}", pricingPayload = "{}",
            status = PendingPaymentCheckoutStatus.COMPLETED, createdAt = createdAt, updatedAt = createdAt))
        orders.save(CustomerOrderRecord(id, checkoutId, customerId = customerId, serviceLevel = OrderServiceLevel.Regular,
            route = OrderRoute.FastDelivery, fulfillmentPriority = FulfillmentPriority.Standard, requiresConsolidation = false,
            customerFacingStatus = "Paid, waiting for seller preparation", itemSubtotalCfa = 1000, deliveryFeeCfa = 500, totalCfa = 1500,
            paymentProvider = "yas_togo", paymentReference = "private-payment-reference-$id", providerReference = "private-provider-$id",
            paymentStatus = PaymentValidationStatus.Validated, orderStatus = status, createdAt = createdAt, updatedAt = createdAt))
    }

    private fun part(orderId: String, status: MerchantSubOrderStatus, createdAt: Instant, response: Instant? = null,
        sellerSla: Instant? = null, packing: Instant? = null, disposition: String? = null,
        merchantId: String = "queue-shop",
    ): MerchantSubOrder = parts.save(MerchantSubOrder(
        subOrderCode = "$orderId-${status.name}", orderId = orderId, merchantId = merchantId, status = status,
        sellerResponseDueAt = sellerSla, responseDeadlineAt = response, packingDueAt = packing,
        responseDisposition = disposition, createdAt = createdAt, updatedAt = createdAt,
    ))

    private fun get(query: String, user: User?, resource: String = "queue"): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/admin/web/orders/$resource$query"))
        if (user != null) {
            val token = jwt.generateAccessToken(UserSession(requireNotNull(user.id), user.email, user.provider, user.roles))
            request.header("Authorization", "Bearer $token")
        }
        return client.send(request.GET().build(), HttpResponse.BodyHandlers.ofString())
    }
}
