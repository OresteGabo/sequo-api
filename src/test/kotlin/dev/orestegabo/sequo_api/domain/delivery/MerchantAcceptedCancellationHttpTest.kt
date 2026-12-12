package dev.orestegabo.sequo_api.domain.delivery

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.auth.AuthService
import dev.orestegabo.sequo_api.domain.auth.InMemoryRateLimiter
import dev.orestegabo.sequo_api.domain.auth.JwtService
import dev.orestegabo.sequo_api.domain.auth.MerchantMembership
import dev.orestegabo.sequo_api.domain.auth.MerchantMembershipRepository
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.User
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import dev.orestegabo.sequo_api.domain.catalog.CatalogProductKind
import dev.orestegabo.sequo_api.domain.catalog.ProductRecord
import dev.orestegabo.sequo_api.domain.commerce.CommerceMerchantRepository
import dev.orestegabo.sequo_api.domain.commerce.CommerceProductRepository
import dev.orestegabo.sequo_api.domain.notification.NotificationOutboxWorker
import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecordRepository
import dev.orestegabo.sequo_api.domain.order.PendingPaymentCheckoutRepository
import dev.orestegabo.sequo_api.domain.order.PendingPaymentCheckoutStatus
import dev.orestegabo.sequo_api.domain.party.CourierRecord
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import dev.orestegabo.sequo_api.domain.payment.PaymentValidationStatus
import dev.orestegabo.sequo_api.domain.payment.PaymentWebhookFixtureConfiguration
import dev.orestegabo.sequo_api.domain.platform.CustomerAddressKind
import dev.orestegabo.sequo_api.domain.platform.CustomerAddressRecord
import dev.orestegabo.sequo_api.domain.platform.CustomerAddressRepository
import dev.orestegabo.sequo_api.domain.platform.ReferralCreditStatus
import dev.orestegabo.sequo_api.domain.platform.ReferralDeliveryCreditRecord
import dev.orestegabo.sequo_api.domain.platform.ReferralDeliveryCreditRepository
import dev.orestegabo.sequo_api.domain.returns.ReturnJourneyFixtures
import dev.orestegabo.sequo_api.domain.settlement.SettlementCourierRecordRepository
import dev.orestegabo.sequo_api.domain.subscription.DeliveryBenefitApplicationRepository
import dev.orestegabo.sequo_api.domain.subscription.DeliveryBenefitApplicationStatus
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource

@Import(PaymentWebhookFixtureConfiguration::class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "spring.datasource.url=jdbc:h2:mem:merchant_accepted_cancellation;DB_CLOSE_DELAY=-1",
    "sequo.cart.straight-line-dispatch-origin=0,0",
    "sequo.merchant-fulfillment.response-deadline.scheduler.enabled=false",
    "sequo.notifications.outbox-worker.enabled=false",
    "sequo.notifications.provider-delivery-worker.enabled=false",
])
class MerchantAcceptedCancellationHttpTest @Autowired constructor(
    private val context: ApplicationContext,
    private val auth: AuthService,
    private val jwt: JwtService,
    private val users: UserRepository,
    private val merchants: CommerceMerchantRepository,
    private val memberships: MerchantMembershipRepository,
    private val products: CommerceProductRepository,
    private val addresses: CustomerAddressRepository,
    private val orders: CustomerOrderRecordRepository,
    private val pendingCheckouts: PendingPaymentCheckoutRepository,
    private val credits: ReferralDeliveryCreditRepository,
    private val benefits: DeliveryBenefitApplicationRepository,
    private val missions: DeliveryMissionRepository,
    private val couriers: SettlementCourierRecordRepository,
    private val dispatch: DeliveryReadinessDispatchService,
    private val worker: NotificationOutboxWorker,
    private val jdbc: JdbcTemplate,
    private val rateLimiter: InMemoryRateLimiter,
) {
    companion object {
        private val fixtureSigningValue = "isolated-cancellation-${UUID.randomUUID()}"

        @JvmStatic @DynamicPropertySource
        fun isolatedFixtures(registry: DynamicPropertyRegistry) {
            registry.add("sequo.wallets.yas-togo.webhook-secret") { fixtureSigningValue }
            val postgres = System.getenv("SEQUO_MERCHANT_CANCELLATION_TEST_URL") ?: return
            require(postgres.matches(Regex("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/sequo_cancel_fixture_[a-z0-9_]+"))) {
                "Use a disposable local merchant cancellation fixture database."
            }
            registry.add("spring.datasource.url") { postgres }
            registry.add("spring.datasource.username") { "sequo_fixture" }
            registry.add("spring.datasource.password") { "" }
            registry.add("spring.datasource.driver-class-name") { "org.postgresql.Driver" }
            registry.add("spring.jpa.database-platform") { "org.hibernate.dialect.PostgreSQLDialect" }
            registry.add("spring.jpa.hibernate.ddl-auto") { "validate" }
            registry.add("spring.flyway.enabled") { "true" }
        }
    }

    @LocalServerPort private var port = 0
    private val json = ObjectMapper()
    private val http = HttpClient.newHttpClient()

    @BeforeEach
    fun resetLimiter() = rateLimiter.resetForTests()

    @Test
    fun soloAcceptedCancellationReplaysOnceAndRestoresCreditWithoutRefundingPayment() {
        val order = verifiedOrder(withCredit = true)
        val part = order.parts.single()
        accept(part)
        assertEquals("CANCEL", eligibility(part).path("action").asText())
        val credit = assertNotNull(order.creditId)
        assertEquals(0, credits.findById(credit).orElseThrow().remainingCfa)
        assertEquals(DeliveryBenefitApplicationStatus.APPLIED, benefits.findById(order.checkoutId).orElseThrow().status)

        val key = "cancel-${UUID.randomUUID()}"
        val attempts = List(2) { CompletableFuture.supplyAsync { change(part, "CANCEL", key, actor = part.shop.staff) } }
        val replies = attempts.map { operation(it.join()) }
        val cancellation = replies.first()
        assertEquals("CANCELLED", cancellation.path("outcome").asText())
        assertEquals(cancellation, replies.last())
        assertEquals(cancellation, operation(change(part, "CANCEL", key, "  Fixture order cannot be prepared.  ", part.shop.staff)))
        assertEquals(order.orderId, cancellation.path("orderId").asText())
        assertEquals(part.id, cancellation.path("subOrderId").asText())
        assertEquals(part.shop.id, cancellation.path("merchantId").asText())
        assertEquals("Validated", cancellation.path("paymentStatus").asText())
        Instant.parse(cancellation.path("createdAt").asText())
        assertEquals(part.shop.staff.id, cancellation.path("actorUserId").asText())
        assertEquals("Fixture order cannot be prepared.", cancellation.path("reason").asText())
        assertTrue(cancellation.path("refundExecuted").isBoolean)
        assertFalse(cancellation.path("refundExecuted").asBoolean())
        val conflicting = change(part, "CANCEL", key, "Different fixture reason.", part.shop.staff)
        assertEquals(409, conflicting.statusCode())
        assertEquals("merchant_cancellation_conflict", json.readTree(conflicting.body()).path("code").asText())
        assertEquals(409, change(part, "CANCEL", key, actor = part.shop.owner).statusCode())
        assertEquals(409, change(part, "REQUEST_REVIEW", key, actor = part.shop.staff).statusCode())
        assertEquals(409, change(part, "CANCEL", "other-${UUID.randomUUID()}", actor = part.shop.staff).statusCode())
        assertEquals(cancellation.path("id"), history(part).single().path("id"))
        val historyPath = "${part.path}/cancellation/history?merchantId=${part.shop.id}"
        assertEquals(cancellation.path("id"), read("$historyPath&idempotencyKey=$key", part.shop.staff).single().path("id"))
        assertTrue(read("$historyPath&idempotencyKey=missing-fixture-key", part.shop.staff).isEmpty)

        val cancelled = legacyDetail(part)
        assertEquals("CANCELLED", cancelled.path("status").asText())
        assertEquals("CANCELLED", cancelled.path("responseState").asText())
        assertTrue(cancelled.path("responseExpiredAt").isNull || cancelled.path("responseExpiredAt").isMissingNode)
        assertEquals(2, cancelled.path("lines").single().path("quantity").asInt())
        assertEquals("NONE", eligibility(part).path("action").asText())
        assertEquals("CANCELLATION_ALREADY_RECORDED", eligibility(part).path("reasonCode").asText())
        assertEscalation(part, part.shop.staff)
        val historyRow = read("/api/merchant/sub-orders?merchantId=${part.shop.id}&history=true", part.shop.owner)
            .single { it.path("id").asText() == part.id }
        assertEquals(cancelled.path("publicReference"), historyRow.path("publicReference"))
        assertEquals(cancelled.path("lines"), historyRow.path("lines"))
        assertEquals("CANCELLED", historyRow.path("orderStatus").asText())
        assertEquals("Validated", historyRow.path("orderPaymentStatus").asText())
        assertEquals(200, credits.findById(credit).orElseThrow().remainingCfa)
        assertEquals(DeliveryBenefitApplicationStatus.RELEASED, benefits.findById(order.checkoutId).orElseThrow().status)
        assertEquals(202, webhook(order.callback).statusCode())
        assertEquals(200, credits.findById(credit).orElseThrow().remainingCfa)
        assertPaidOrder(order, "CANCELLED", "MERCHANT_CANCELLED_ORDER")
        assertTrue(dispatch.dispatchReadySubOrders().createdMissions.none { it.orderId == order.orderId })
        assertBuyerNotice(order, "MERCHANT_CANCELLED_ORDER")
    }

    @Test
    fun groupedOrderRequestsReviewAndPreservesBothConfirmedParts() {
        val order = verifiedOrder(shopCount = 2)
        val first = order.parts.first()
        val second = order.parts.last()
        order.parts.forEach(::accept)
        pack(second)
        assertEquals("REQUEST_REVIEW", eligibility(first).path("action").asText())
        assertEquals("GROUPED_ORDER", eligibility(first).path("reasonCode").asText())
        val direct = change(first, "CANCEL")
        assertEquals(409, direct.statusCode())
        assertEquals("merchant_cancellation_review_required", json.readTree(direct.body()).path("code").asText())
        val key = "group-review-${UUID.randomUUID()}"
        val review = operation(change(first, "REQUEST_REVIEW", key))
        assertEquals("REVIEW_REQUESTED", review.path("outcome").asText())
        assertEquals(review, operation(change(first, "REQUEST_REVIEW", key)))
        assertEquals(review, history(first).single())
        assertEquals("CANCELLATION_REVIEW_PENDING", eligibility(first).path("reasonCode").asText())
        assertEscalation(first, first.shop.owner)
        val operationsPath = "/api/merchant/sub-orders/cancellation-operations?page=0&limit=50"
        assertEquals(403, request("GET", operationsPath, first.shop.owner).statusCode())
        val summary = read(operationsPath, actor(RoleCode.SUPPORT_AGENT)).single { it.path("id") == review.path("id") }
        for (field in listOf("id", "orderId", "subOrderId", "merchantId", "outcome", "createdAt")) {
            assertEquals(review.path(field), summary.path(field))
        }
        assertEquals("OPEN", summary.path("reviewStatus").asText())
        assertEquals(listOf("CONTINUE_FULFILLMENT"), summary.path("availableReviewDecisions").map { it.asText() })
        assertEquals(legacyDetail(first).path("publicReference"), summary.path("merchantOrderReference"))
        assertEquals("Fixture order cannot be prepared.", summary.path("requestedReason").asText())
        assertTrue(history(second).isEmpty)
        val firstVendor = legacyDetail(first)
        val secondVendor = legacyDetail(second)
        assertEquals("ACCEPTED", firstVendor.path("status").asText())
        assertEquals("PACKED_READY", secondVendor.path("status").asText())
        assertTrue(firstVendor.path("orderUnderReview").asBoolean())
        assertTrue(secondVendor.path("orderUnderReview").asBoolean())
        assertFalse(secondVendor.toString().contains(first.shop.id))
        val buyer = read("/api/orders/${order.orderId}", order.buyer)
        assertTrue(buyer.path("orderUnderReview").asBoolean())
        assertEquals("NOT_RECORDED", buyer.path("refundStatus").asText())
        assertEquals(first.id, buyer.path("merchantSubOrders").single {
            it.path("cancellationReviewPending").asBoolean()
        }.path("id").asText())
        assertFalse(buyer.toString().contains("Fixture order cannot be prepared."))
        assertEquals(403, request("GET", "${first.path}/cancellation/history?merchantId=${second.shop.id}", second.shop.owner).statusCode())
        assertEquals(403, request("GET", "${first.path}/cancellation?merchantId=${first.shop.id}", second.shop.staff).statusCode())
        val dispatchResult = dispatch.dispatchReadySubOrders()
        assertTrue(dispatchResult.createdMissions.none { it.orderId == order.orderId })
        assertEquals("merchant_cancellation_review_required", dispatchResult.skippedSubOrders.single { it.subOrderId == second.id }.reason)
        assertPaidOrder(order, "ACCEPTED_FOR_FULFILLMENT", "MERCHANT_CANCELLATION_REVIEW_REQUESTED")
        assertBuyerNotice(order, "MERCHANT_CANCELLATION_REVIEW_REQUESTED")
    }

    @Test
    fun ownerReleasesHoldWithAuditedReadbackWithoutClearingAnotherMerchantReview() {
        val order = verifiedOrder(shopCount = 2)
        order.parts.forEach(::accept)
        val firstCase = cancellationCase(order.parts.first())
        val secondCase = cancellationCase(order.parts.last())
        val owner = actor(RoleCode.SUPER_ADMIN)
        val legacySupport = actor(RoleCode.SUPPORT_AGENT)
        assertEquals(403, request("GET", firstCase, order.buyer).statusCode())
        assertEquals(403, resolveReview(firstCase, legacySupport, "CONTINUE_FULFILLMENT").statusCode())
        assertEquals(409, resolveReview(firstCase, owner, "CANCEL_ORDER").statusCode())
        assertEquals("OPEN", read(firstCase, owner).path("reviewStatus").asText())

        val key = "review-${UUID.randomUUID()}"
        val replies = List(2) {
            CompletableFuture.supplyAsync { resolveReview(firstCase, owner, "CONTINUE_FULFILLMENT", key) }
        }.map { operation(it.join()) }
        assertEquals(replies.first(), replies.last())
        val confirmed = read(firstCase, owner)
        assertEquals(replies.first(), confirmed)
        assertEquals("CONTINUE_FULFILLMENT", confirmed.path("reviewStatus").asText())
        assertEquals("REVIEW_REQUESTED", confirmed.path("outcome").asText())
        assertEquals(key, confirmed.path("reviewResolution").path("idempotencyKey").asText())
        assertEquals(owner.id, confirmed.path("reviewResolution").path("actorUserId").asText())
        assertTrue(confirmed.path("reviewResolution").hasNonNull("actorReference"))
        assertEquals(409, resolveReview(firstCase, actor(RoleCode.ADMIN), "CONTINUE_FULFILLMENT", key).statusCode())
        assertEquals("CANCELLATION_REVIEW_RESOLVED", eligibility(order.parts.first()).path("reasonCode").asText())
        assertTrue(read("/api/orders/${order.orderId}", order.buyer).path("orderUnderReview").asBoolean())

        operation(resolveReview(secondCase, actor(RoleCode.STAFF_MANAGER), "CONTINUE_FULFILLMENT"))
        assertEquals("CONTINUE_FULFILLMENT", read(secondCase, owner).path("reviewStatus").asText())
        val released = read("/api/orders/${order.orderId}", order.buyer)
        assertFalse(released.path("orderUnderReview").asBoolean())
        assertTrue(released.path("merchantSubOrders").none { it.path("cancellationReviewPending").asBoolean() })
        assertFalse(released.toString().contains("Fixture operational decision"))
        pack(order.parts.first())
        assertPaidOrder(order, "ACCEPTED_FOR_FULFILLMENT")
    }

    @Test
    fun ownerCanCancelPreparedSoloOrderWithoutRecordingARefundOrPayable() {
        val order = verifiedOrder(withCredit = true)
        val part = order.parts.single()
        accept(part)
        pack(part)
        val case = cancellationCase(part)
        val owner = actor(RoleCode.SUPER_ADMIN)
        assertTrue(read(case, owner).path("availableReviewDecisions").any { it.asText() == "CANCEL_ORDER" })
        assertEquals("CANCEL_ORDER", operation(resolveReview(case, owner, "CANCEL_ORDER")).path("reviewStatus").asText())
        assertEquals("CANCELLED", legacyDetail(part).path("status").asText())
        assertEquals("CANCELLATION_ALREADY_RECORDED", eligibility(part).path("reasonCode").asText())
        assertTrue(read(case, owner).path("availableReviewDecisions").isEmpty)
        assertEquals(200, credits.findById(requireNotNull(order.creditId)).orElseThrow().remainingCfa)
        assertPaidOrder(order, "CANCELLED", "MERCHANT_CANCELLED_ORDER")
        assertBuyerNotice(order, "MERCHANT_CANCELLED_ORDER")
    }

    @Test
    fun activeDispatchRemainsAllocatedWhileCancellationIsReviewed() {
        val order = verifiedOrder()
        val part = order.parts.single()
        accept(part)
        pack(part)
        val courierAccount = actor(RoleCode.COURIER)
        val courier = couriers.saveAndFlush(CourierRecord("fixture-courier-${UUID.randomUUID()}", userId = courierAccount.id,
            workforceType = "FREELANCER", vehicleType = "MOTO"))
        val now = Instant.now()
        val offered = missions.saveAndFlush(DeliveryMission(
            deliveryCode = "fixture-cancel-${UUID.randomUUID()}", orderId = order.orderId,
            courierId = courier.id, deliveryMode = DeliveryMissionRecordMode.EXPRESS,
            destinationType = DeliveryMissionRecordDestination.CUSTOMER_ADDRESS,
            status = DeliveryMissionRecordStatus.OFFERED_TO_COURIER, assignedAt = now,
        ))
        val missionId = requireNotNull(offered.id)
        val riderPath = "/api/rider/missions/$missionId"
        assertEquals(200, request("POST", "$riderPath/accept", courierAccount).statusCode())
        val assigned = missions.findById(missionId).orElseThrow()
        assertEquals(DeliveryMissionRecordStatus.ACCEPTED_BY_COURIER, assigned.status)
        assertEquals(courier.id, assigned.courierId)
        assertEquals(null, assigned.merchantSubOrderId)
        assertEquals("REQUEST_REVIEW", eligibility(part).path("action").asText())
        assertEquals("DISPATCH_EXISTS", eligibility(part).path("reasonCode").asText())
        assertEquals(409, change(part, "CANCEL").statusCode())
        val review = operation(change(part, "REQUEST_REVIEW"))
        assertEquals("REVIEW_REQUESTED", review.path("outcome").asText())
        val handoff = read("${part.path}/handoff?merchantId=${part.shop.id}", part.shop.owner)
        assertEquals("ON_HOLD", handoff.path("state").asText())
        assertEquals("CANCELLATION_REVIEW", handoff.path("reasonCode").asText())
        assertFalse(handoff.hasNonNull("collectedAt"))
        val pickupPaths = listOf("$riderPath/pickup/complete", "/api/delivery/missions/$missionId/pickup")
        for (path in pickupPaths) {
            val blocked = request("POST", path, courierAccount, mapOf(
                "expectedAssignmentAt" to requireNotNull(assigned.acceptedAt).toString(),
                "proofMetadata" to "Fixture physical pickup",
                "idempotencyKey" to "fixture-pickup-${UUID.randomUUID()}",
            ))
            assertEquals(400, blocked.statusCode())
            assertEquals("merchant_cancellation_review_required", json.readTree(blocked.body()).path("code").asText())
        }
        val manualDispatch = request("POST", "/api/delivery/missions", actor(RoleCode.ADMIN), mapOf(
            "deliveryCode" to "fresh-dispatch-${UUID.randomUUID()}",
            "orderId" to order.orderId,
            "merchantSubOrderId" to part.id,
            "deliveryMode" to "EXPRESS",
            "destinationType" to "CUSTOMER_ADDRESS",
            "customerDeliveryFeeCfa" to 0,
            "courierFeeCfa" to 0,
            "shortfallCfa" to 0,
            "subscriberPriority" to false,
        ))
        assertEquals(409, manualDispatch.statusCode())
        assertEquals("merchant_cancellation_review_required", json.readTree(manualDispatch.body()).path("code").asText())
        val unchanged = missions.findByOrderIdOrderByCreatedAtAsc(order.orderId).single()
        assertEquals(missionId, unchanged.id)
        assertEquals(DeliveryMissionRecordStatus.ACCEPTED_BY_COURIER, unchanged.status)
        assertEquals(courier.id, unchanged.courierId)
        assertEquals(assigned.offerAttempt, unchanged.offerAttempt)
        assertEquals(assigned.version, unchanged.version)
        assertEquals(null, unchanged.pickupAt)
        assertEquals("PACKED_READY", legacyDetail(part).path("status").asText())
        assertPaidOrder(order, "ACCEPTED_FOR_FULFILLMENT", "MERCHANT_CANCELLATION_REVIEW_REQUESTED")
        val case = "/api/merchant/sub-orders/cancellation-operations/${review.path("id").asText()}"
        val owner = actor(RoleCode.SUPER_ADMIN)
        assertEquals(409, resolveReview(case, owner, "CANCEL_ORDER").statusCode())
        operation(resolveReview(case, owner, "CONTINUE_FULFILLMENT"))
        val pickup = request("POST", pickupPaths.first(), courierAccount, mapOf(
            "expectedAssignmentAt" to requireNotNull(assigned.acceptedAt).toString(),
            "proofMetadata" to "Fixture physical pickup after SEQUO review",
            "idempotencyKey" to "fixture-pickup-${UUID.randomUUID()}",
        ))
        assertEquals(200, pickup.statusCode(), pickup.body())
    }

    @Test
    fun pendingAndHandedOffOrdersRejectCancellationAndShopScopeCannotBeForged() {
        val pending = verifiedOrder()
        val part = pending.parts.single()
        assertEquals("NONE", eligibility(part).path("action").asText())
        assertEquals("PENDING_REJECTION_ONLY", eligibility(part).path("reasonCode").asText())
        for (action in listOf("CANCEL", "REQUEST_REVIEW")) assertEquals(409, change(part, action).statusCode())
        assertEquals("MERCHANT_PENDING", legacyDetail(part).path("status").asText())
        assertEquals(403, change(part, "CANCEL", actor = pending.buyer).statusCode())
        assertEquals(403, change(part, "CANCEL", actor = actor(RoleCode.ADMIN)).statusCode())
        assertEquals(404, request("GET", "/api/merchant/sub-orders/${UUID.randomUUID()}/cancellation?merchantId=${part.shop.id}", part.shop.owner).statusCode())

        val handed = verifiedOrder()
        val handedPart = handed.parts.single()
        accept(handedPart)
        assertEquals(400, change(handedPart, "CANCEL", reason = "  ").statusCode())
        assertEquals(400, change(handedPart, "CANCEL", key = "").statusCode())
        assertEquals(403, change(handedPart, "CANCEL", actor = part.shop.owner).statusCode())
        assertEquals(403, request("POST", "${handedPart.path}/cancellation", part.shop.owner,
            mapOf("merchantId" to part.shop.id, "action" to "CANCEL", "reason" to "Fixture scope mismatch.", "idempotencyKey" to "wrong-${UUID.randomUUID()}")).statusCode())
        val removed = actor(RoleCode.MERCHANT_STAFF, handedPart.shop.id)
        val revoked = memberships.findAllByUserIdAndActiveTrue(removed.id).single { it.merchantId == handedPart.shop.id }
        revoked.active = false
        memberships.saveAndFlush(revoked)
        assertEquals(403, change(handedPart, "CANCEL", actor = removed).statusCode())
        pack(handedPart)
        val handoffPath = "${handedPart.path}/handoff"
        val merchantBody = mapOf("merchantId" to handedPart.shop.id)
        assertEquals(409, request("POST", handoffPath, handedPart.shop.owner, merchantBody).statusCode())
        val courierAccount = actor(RoleCode.COURIER)
        val courier = couriers.saveAndFlush(CourierRecord("fixture-courier-${UUID.randomUUID()}", userId = courierAccount.id,
            workforceType = "FREELANCER", vehicleType = "MOTO"))
        val offered = missions.saveAndFlush(DeliveryMission(
            deliveryCode = "fixture-custody-${UUID.randomUUID()}", orderId = handed.orderId, merchantSubOrderId = handedPart.id,
            courierId = courier.id, deliveryMode = DeliveryMissionRecordMode.EXPRESS,
            destinationType = DeliveryMissionRecordDestination.CUSTOMER_ADDRESS,
            status = DeliveryMissionRecordStatus.OFFERED_TO_COURIER, assignedAt = Instant.now(),
        ))
        val riderPath = "/api/rider/missions/${offered.id}"
        assertEquals(200, request("POST", "$riderPath/accept", courierAccount).statusCode())
        assertEquals(200, request("POST", "$riderPath/pickup/complete", courierAccount,
            mapOf("proofMetadata" to "Fixture physical pickup", "idempotencyKey" to "fixture-pickup-${offered.id}")).statusCode())
        assertEquals(200, request("POST", handoffPath, handedPart.shop.owner, merchantBody).statusCode())
        assertEquals("HANDED_TO_COURIER", legacyDetail(handedPart).path("status").asText())
        assertEquals("NONE", eligibility(handedPart).path("action").asText())
        assertEquals("CUSTODY_STARTED", eligibility(handedPart).path("reasonCode").asText())
        for (action in listOf("CANCEL", "REQUEST_REVIEW")) assertEquals(409, change(handedPart, action).statusCode())
        assertTrue(history(handedPart).isEmpty)
        assertTrue(history(part).isEmpty)
        assertPaidOrder(handed, "ACCEPTED_FOR_FULFILLMENT")
    }

    @Test
    fun concurrentCancelAndPackingProduceOnlyOneCompatibleOutcome() {
        val order = verifiedOrder()
        val part = order.parts.single()
        accept(part)
        val gate = CountDownLatch(1)
        val cancel = CompletableFuture.supplyAsync {
            gate.await()
            change(part, "CANCEL")
        }
        val pack = CompletableFuture.supplyAsync {
            gate.await()
            request("POST", "${part.path}/mark-packed", part.shop.staff, mapOf("merchantId" to part.shop.id, "packageCount" to 2))
        }
        gate.countDown()
        val cancelResponse = cancel.join()
        val packingResponse = pack.join()
        assertEquals(1, listOf(cancelResponse, packingResponse).count { it.statusCode() == 200 })
        if (cancelResponse.statusCode() == 200) {
            assertTrue(packingResponse.statusCode() in setOf(400, 409))
            assertEquals("CANCELLED", history(part).single().path("outcome").asText())
            assertEquals("CANCELLED", legacyDetail(part).path("status").asText())
            assertPaidOrder(order, "CANCELLED", "MERCHANT_CANCELLED_ORDER")
        } else {
            assertEquals(409, cancelResponse.statusCode())
            assertEquals("PACKED_READY", legacyDetail(part).path("status").asText())
            assertEquals("REQUEST_REVIEW", eligibility(part).path("action").asText())
            assertTrue(history(part).isEmpty)
            assertPaidOrder(order, "ACCEPTED_FOR_FULFILLMENT")
        }
    }

    private class Actor(val id: String, val bearer: String)
    private data class Shop(val id: String, val owner: Actor, val staff: Actor, val productId: String)
    private data class Part(val id: String, val shop: Shop) {
        val path: String get() = "/api/merchant/sub-orders/$id"
    }
    private data class PaidOrder(val orderId: String, val checkoutId: String, val amount: Int, val buyer: Actor,
        val parts: List<Part>, val callback: String, val creditId: String?)

    private fun actor(role: RoleCode, merchantId: String? = null): Actor {
        val user = users.saveAndFlush(User(email = "cancel-${UUID.randomUUID()}@fixture.invalid", roles = mutableSetOf(role)))
        val id = requireNotNull(user.id)
        merchantId?.let { memberships.saveAndFlush(MerchantMembership(userId = id, merchantId = it, role = role)) }
        return Actor(id, jwt.generateAccessToken(auth.accountSession(user)))
    }

    private fun verifiedOrder(shopCount: Int = 1, withCredit: Boolean = false): PaidOrder {
        val buyer = actor(RoleCode.CUSTOMER)
        val creditId = if (withCredit) {
            val qualifyingOrder = ReturnJourneyFixtures.order(context, Instant.now().minusSeconds(10))
            credits.saveAndFlush(ReferralDeliveryCreditRecord(
                "cancel-credit-${UUID.randomUUID()}", buyer.id, qualifyingOrder.owner.id, 200, ReferralCreditStatus.AVAILABLE,
                approvalReference = "Synthetic qualifying delivery", qualifyingOrderId = qualifyingOrder.orderId,
            )).id
        } else null
        val shops = List(shopCount) {
            val merchantId = "cancel-shop-${UUID.randomUUID()}"
            val productId = "cancel-product-${UUID.randomUUID()}"
            merchants.saveAndFlush(MerchantRecord(merchantId, name = "Fixture cancellation shop"))
            val owner = actor(RoleCode.MERCHANT_OWNER, merchantId)
            val staff = actor(RoleCode.MERCHANT_STAFF, merchantId)
            products.saveAndFlush(ProductRecord(productId, merchantId, name = "Fixture sealed item", category = "general",
                kind = CatalogProductKind.GenericSealedItem, basePriceCfa = 3000, imageUrl = "https://fixture.invalid/item.jpg"))
            assertEquals(200, request("PUT", "/api/cart/items", buyer, mapOf("productId" to productId, "quantity" to 2)).statusCode())
            Shop(merchantId, owner, staff, productId)
        }
        val address = addresses.saveAndFlush(CustomerAddressRecord(
            "cancel-address-${UUID.randomUUID()}", buyer.id, CustomerAddressKind.HOME, "Fixture home", "Fixture recipient",
            "+22890000000", "Lomé", latitude = 0.0, longitude = 0.01,
        ))
        val quote = read("/api/cart/quote?addressId=${address.id}", buyer)
        if (withCredit) assertEquals(200, quote.path("referralCreditAppliedCfa").asInt())
        val submission = request("POST", "/api/orders/checkouts", buyer, mapOf(
            "addressId" to address.id, "quoteRevision" to quote.path("revision").asText(), "paymentProvider" to "yas_togo",
        ))
        assertEquals(202, submission.statusCode())
        val checkout = json.readTree(submission.body())
        val checkoutId = checkout.path("checkoutId").asText()
        val amount = checkout.path("totalCfa").asInt()
        val callback = json.writeValueAsString(mapOf(
            "eventId" to "cancel-payment-${UUID.randomUUID()}", "checkoutId" to checkoutId, "paymentReference" to checkoutId,
            "providerReference" to "cancel-proof-${UUID.randomUUID()}", "status" to "VALIDATED", "currency" to "XOF",
            "amountCfa" to amount, "occurredAt" to Instant.now().toString(),
        ))
        assertEquals(202, webhook(callback).statusCode())
        val paid = assertNotNull(orders.findByCheckoutId(checkoutId))
        val parts = shops.map { shop ->
            val part = read("/api/merchant/sub-orders?merchantId=${shop.id}", shop.owner).single { it.path("orderId").asText() == paid.id }
            assertEquals(shop.productId, part.path("lines").single().path("productId").asText())
            Part(part.path("id").asText(), shop)
        }
        val fixture = PaidOrder(paid.id, checkoutId, amount, buyer, parts, callback, creditId)
        assertPaidOrder(fixture, "ACCEPTED_FOR_FULFILLMENT")
        return fixture
    }

    private fun assertPaidOrder(order: PaidOrder, orderStatus: String, expectedEvent: String? = null) {
        val stored = assertNotNull(orders.findByCheckoutId(order.checkoutId))
        assertEquals(order.orderId, stored.id)
        assertEquals(PaymentValidationStatus.Validated, stored.paymentStatus)
        assertEquals(order.amount, stored.totalCfa)
        assertEquals(PendingPaymentCheckoutStatus.COMPLETED, pendingCheckouts.findById(order.checkoutId).orElseThrow().status)
        assertEquals(1, jdbc.queryForObject("select count(*) from payment_transaction_claims where checkout_id=?", Int::class.java, order.checkoutId))
        assertEquals(0, jdbc.queryForObject("select count(*) from return_requests where order_id=? and refund_instruction_id is not null", Int::class.java, order.orderId))
        assertEquals(0, jdbc.queryForObject("select count(*) from merchant_payout_accruals where order_id=?", Int::class.java, order.orderId))
        assertEquals(0, jdbc.queryForObject("select count(*) from delivery_settlements where order_id=?", Int::class.java, order.orderId))
        val details = read("/api/orders/${order.orderId}", order.buyer)
        assertEquals(orderStatus, details.path("order").path("orderStatus").asText())
        assertEquals("Validated", details.path("order").path("paymentStatus").asText())
        assertEquals("NOT_RECORDED", details.path("refundStatus").asText())
        if (orderStatus == "CANCELLED") assertFalse(details.path("orderUnderReview").asBoolean())
        val eventTypes = details.path("timeline").map { it.path("eventType").asText() }
        if (expectedEvent != null) assertEquals(1, eventTypes.count { it == expectedEvent })
        assertFalse("MERCHANT_RESPONSE_REJECTED" in eventTypes || "MERCHANT_RESPONSE_EXPIRED" in eventTypes)
    }

    private fun eligibility(part: Part) = read("${part.path}/cancellation?merchantId=${part.shop.id}", part.shop.owner)
    private fun history(part: Part) = read("${part.path}/cancellation/history?merchantId=${part.shop.id}", part.shop.owner)
    private fun legacyDetail(part: Part) = read(part.path, part.shop.owner)
    private fun cancellationCase(part: Part): String {
        val review = operation(change(part, "REQUEST_REVIEW"))
        return "/api/merchant/sub-orders/cancellation-operations/${review.path("id").asText()}"
    }
    private fun resolveReview(path: String, actor: Actor, decision: String, key: String = "review-${UUID.randomUUID()}") =
        request("POST", "$path/resolution", actor, mapOf("decision" to decision,
            "reason" to "Fixture operational decision", "idempotencyKey" to key))
    private fun accept(part: Part) {
        assertEquals(200, request("POST", "${part.path}/accept", part.shop.owner, mapOf("merchantId" to part.shop.id)).statusCode())
    }
    private fun pack(part: Part) {
        assertEquals(200, request("POST", "${part.path}/mark-packed", part.shop.owner, mapOf("merchantId" to part.shop.id, "packageCount" to 2)).statusCode())
    }
    private fun change(part: Part, action: String, key: String = "cancel-${UUID.randomUUID()}",
        reason: String = "Fixture order cannot be prepared.", actor: Actor = part.shop.owner) =
        request("POST", "${part.path}/cancellation", actor, mapOf("merchantId" to part.shop.id,
            "action" to action, "reason" to reason, "idempotencyKey" to key))
    private fun operation(response: HttpResponse<String>): JsonNode {
        assertEquals(200, response.statusCode())
        return json.readTree(response.body())
    }
    private fun assertEscalation(part: Part, cancellationActor: Actor) {
        val escalation = read("${part.path}/escalations", actor(RoleCode.ADMIN)).single()
        assertEquals("MERCHANT_CANCELLATION_REVIEW", escalation.path("reason").asText())
        assertEquals(cancellationActor.id, escalation.path("actorUserId").asText())
        assertTrue(escalation.path("note").asText().contains("Fixture order cannot be prepared."))
    }

    private fun assertBuyerNotice(order: PaidOrder, eventType: String) {
        drainInbox()
        val inbox = read("/api/notifications/inbox?appFamily=SEQUO_CUSTOMER", order.buyer)
        val alert = inbox.single { it.path("eventType").asText() == eventType }
        assertEquals("sequo://orders/${order.orderId}", alert.path("actionUrl").asText())
        assertFalse(alert.toString().contains("Fixture order cannot be prepared."))
        assertTrue(inbox.none { it.path("eventType").asText() in setOf("REFUND_TRIGGERED", "MERCHANT_REJECTED_ORDER", "MERCHANT_SLA_WARNING") })
    }
    private fun drainInbox() {
        repeat(12) { if (worker.dispatchReady("merchant-cancel-fixture-$it").claimedEvents == 0) return }
    }
    private fun read(path: String, actor: Actor): JsonNode {
        val response = request("GET", path, actor)
        assertEquals(200, response.statusCode(), "GET $path")
        return json.readTree(response.body())
    }
    private fun request(method: String, path: String, actor: Actor, body: Map<String, Any>? = null): HttpResponse<String> =
        ReturnJourneyFixtures.request(port, method, path, actor.bearer, body?.let(json::writeValueAsString))

    private fun webhook(payload: String): HttpResponse<String> {
        val at = Instant.now().epochSecond
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(fixtureSigningValue.toByteArray(), "HmacSHA256"))
        val signature = mac.doFinal("$at.$payload".toByteArray()).toHexString()
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/payments/webhooks/yas_togo"))
            .header("Content-Type", "application/json")
            .header("X-Sequo-Webhook-Timestamp", at.toString())
            .header("X-Sequo-Webhook-Signature", signature)
            .POST(HttpRequest.BodyPublishers.ofString(payload)).build()
        return http.send(request, HttpResponse.BodyHandlers.ofString())
    }
}
