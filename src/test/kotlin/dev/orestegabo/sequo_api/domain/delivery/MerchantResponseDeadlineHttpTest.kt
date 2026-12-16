package dev.orestegabo.sequo_api.domain.delivery

import dev.orestegabo.sequo_api.support.assertPersistentJsonEquals
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import dev.orestegabo.sequo_api.domain.auth.*
import dev.orestegabo.sequo_api.domain.catalog.CatalogProductKind
import dev.orestegabo.sequo_api.domain.catalog.ProductRecord
import dev.orestegabo.sequo_api.domain.commerce.CommerceMerchantRepository
import dev.orestegabo.sequo_api.domain.commerce.CommerceProductRepository
import dev.orestegabo.sequo_api.domain.notification.*
import dev.orestegabo.sequo_api.domain.order.*
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import dev.orestegabo.sequo_api.domain.payment.*
import dev.orestegabo.sequo_api.domain.pricing.DeliveryPricingService
import dev.orestegabo.sequo_api.domain.returns.ReturnJourneyFixtures
import dev.orestegabo.sequo_api.domain.testaccess.TEST_ORDER_REFERENCE
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.*

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "spring.datasource.url=jdbc:h2:mem:merchant_response_deadlines;DB_CLOSE_DELAY=-1",
    "sequo.merchant-fulfillment.response-deadline.scheduler.enabled=false",
    "sequo.merchant-fulfillment.expiry-refund.scheduler.enabled=false",
    "sequo.kkiapay.enabled=true",
    "sequo.kkiapay.sandbox=false",
    "sequo.kkiapay.live-approved=true",
    "sequo.kkiapay.refunds-enabled=true",
    "sequo.kkiapay.public-key=fixture-public-key-123456",
    "sequo.kkiapay.private-key=fixture-private-key-123456",
    "sequo.kkiapay.secret-key=fixture-secret-key-12345678",
    "sequo.kkiapay.webhook-secret=fixture-webhook-secret-12345678901234567890",
])
class MerchantResponseDeadlineHttpTest @Autowired constructor(
    private val service: MerchantFulfillmentService,
    private val deadlines: MerchantResponseDeadlineService,
    private val expiryRefunds: OrderExpiryRefundService,
    private val paymentSessions: KkiapayCheckoutSessionRepository,
    private val parts: MerchantSubOrderRepository,
    private val orders: CustomerOrderRecordRepository,
    private val events: CustomerOrderEventRecordRepository,
    private val users: UserRepository,
    private val memberships: MerchantMembershipRepository,
    private val merchants: CommerceMerchantRepository,
    private val products: CommerceProductRepository,
    private val pending: PendingPaymentCheckoutService,
    private val pendingRows: PendingPaymentCheckoutRepository,
    private val fulfillment: OrderFulfillmentPersistenceService,
    private val auth: AuthService,
    private val jwt: JwtService,
    private val worker: NotificationOutboxWorker,
    private val inbox: NotificationMessageRepository,
    private val recipients: MerchantOrderNotificationRecipients,
    private val dispatch: DeliveryReadinessDispatchService,
    private val jdbc: JdbcTemplate,
    private val limiter: InMemoryRateLimiter,
    private val transactions: PlatformTransactionManager,
) {
    companion object {
        @JvmStatic @DynamicPropertySource
        fun isolatedPostgres(registry: DynamicPropertyRegistry) {
            val url = System.getenv("SEQUO_MERCHANT_RESPONSE_TEST_URL") ?: return
            require(url.matches(Regex("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/sequo_response_fixture_[a-z0-9_]+"))) {
                "Use a disposable local merchant response fixture database."
            }
            registry.add("spring.datasource.url") { url }
            registry.add("spring.datasource.username") { "sequo_fixture" }
            registry.add("spring.datasource.password") { "" }
            registry.add("spring.datasource.driver-class-name") { "org.postgresql.Driver" }
            registry.add("spring.jpa.database-platform") { "org.hibernate.dialect.PostgreSQLDialect" }
            registry.add("spring.jpa.hibernate.ddl-auto") { "validate" }
            registry.add("spring.flyway.enabled") { "true" }
        }
    }

    @LocalServerPort private var port = 0
    @MockitoBean private lateinit var paymentGateway: KkiapayGateway
    private val json = ObjectMapper()
    @BeforeEach fun resetLimiter() { limiter.resetForTests() }

    @Test fun newPaidPartsSnapshotWindowsAndAcceptanceBeforeDeadlineSurvivesLaterScans() {
        val fixture = paidOrder()
        val row = fixture.parts.single()
        assertEquals(Duration.ofMinutes(15), Duration.between(row.createdAt, row.responseDeadlineAt))
        assertEquals(Duration.ofSeconds(60), Duration.between(row.createdAt, row.alertUntilAt))
        assertEquals(row.responseDeadlineAt, row.sellerResponseDueAt)
        assertEquals("PENDING", row.responseState)
        assertNotNull(row.serverNow)
        assertEquals(row.responseDeadlineAt, service.sla(row.id)?.sellerResponseDueAt)
        assertIs<MerchantFulfillmentServiceResult.Success>(service.accept(row.id, row.merchantId, row.responseDeadlineAt!!.minusNanos(1)))
        deadlines.enforce(at = row.responseDeadlineAt.plusSeconds(1))
        assertEquals(MerchantSubOrderStatus.ACCEPTED, service.get(row.id)?.status)
        assertEquals(CustomerOrderStatus.ACCEPTED_FOR_FULFILLMENT, orders.findById(fixture.orderId).orElseThrow().orderStatus)
        assertNull(service.get(row.id)?.responseExpiredAt)
    }

    @Test fun storedFortyFiveSecondTenMinuteSnapshotsKeepTheirOriginalDeadlineAfterDefaultChange() {
        val fixture = paidOrder()
        val row = fixture.parts.single()
        val createdAt = requireNotNull(row.createdAt).truncatedTo(java.time.temporal.ChronoUnit.MICROS)
        val originalAlert = createdAt.plusSeconds(45)
        val originalDeadline = createdAt.plus(Duration.ofMinutes(10))
        // Isolated test record representing an already-stored earlier-policy snapshot, not a runtime backfill.
        jdbc.update("update merchant_sub_orders set alert_until_at=?, response_deadline_at=?, seller_response_due_at=? where id=?",
            java.sql.Timestamp.from(originalAlert), java.sql.Timestamp.from(originalDeadline), java.sql.Timestamp.from(originalDeadline), row.id)
        val beforeVersion = parts.findById(row.id).orElseThrow().version
        val first = read("/api/merchant/sub-orders/${row.id}?merchantId=${row.merchantId}", fixture.owners.single())
        val repeated = service.get(row.id)!!
        assertEquals(originalAlert, Instant.parse(first["alertUntilAt"].asText()))
        assertEquals(originalDeadline, Instant.parse(first["responseDeadlineAt"].asText()))
        assertEquals(originalAlert, repeated.alertUntilAt)
        assertEquals(originalDeadline, repeated.responseDeadlineAt)
        assertEquals(originalDeadline, repeated.sellerResponseDueAt)
        assertEquals(beforeVersion, parts.findById(row.id).orElseThrow().version)
        // The new 15-minute default must not extend the existing 10-minute acceptance boundary.
        val expired = assertIs<MerchantFulfillmentServiceResult.Rejected>(service.accept(row.id, row.merchantId, originalDeadline))
        assertEquals("merchant_response_deadline_expired", expired.code)
        assertEquals(originalDeadline, service.get(row.id)?.responseExpiredAt)
        assertEquals(originalAlert, service.get(row.id)?.alertUntilAt)
        assertEquals(originalDeadline, service.get(row.id)?.responseDeadlineAt)
    }

    @Test fun acceptanceAtDeadlineExpiresOnceAndUnsupportedProviderNeedsRefundReview() {
        val fixture = paidOrder()
        val row = fixture.parts.single()
        val at = row.responseDeadlineAt!!
        val refused = assertIs<MerchantFulfillmentServiceResult.Rejected>(service.accept(row.id, row.merchantId, at))
        assertEquals("merchant_response_deadline_expired", refused.code)
        val stored = orders.findById(fixture.orderId).orElseThrow()
        assertEquals(CustomerOrderStatus.CANCELLED, stored.orderStatus)
        assertEquals(PaymentValidationStatus.Validated, stored.paymentStatus)
        assertEquals(PendingPaymentCheckoutStatus.COMPLETED, pendingRows.findById(stored.checkoutId).orElseThrow().status)
        val expired = requireNotNull(service.get(row.id))
        assertEquals(MerchantSubOrderStatus.CANCELLED, expired.status)
        assertEquals("EXPIRED", expired.responseState)
        assertEquals("ORDER_CANCELLED", expired.responseExpiryDisposition)
        assertEquals(at, expired.responseExpiredAt)
        val read = read("/api/orders/${fixture.orderId}", fixture.customer)
        assertEquals("CANCELLED", read["order"]["orderStatus"].asText())
        assertEquals("Validated", read["order"]["paymentStatus"].asText())
        assertEquals(MerchantResponseDeadlineService.CANCELLED_MESSAGE, read["order"]["customerFacingStatus"].asText())
        assertEquals("REVIEW_REQUIRED", read.path("refundStatus").asText())
        assertTrue(read["timeline"].any { it["eventType"].asText() == "MERCHANT_RESPONSE_EXPIRED" })
        deadlines.enforce(at = at.plusSeconds(5))
        service.accept(row.id, row.merchantId, at.plusSeconds(5))
        assertEquals(at, service.get(row.id)?.responseExpiredAt)
        assertEquals(1, events.findByOrderIdOrderByCreatedAtAsc(fixture.orderId).count { it.eventType == CustomerOrderEventType.MERCHANT_RESPONSE_EXPIRED })
    }

    @Test fun fullExpiryQueuesOneVerifiedRefundAndShowsProviderSubmission() {
        val fixture = paidOrder(2, payment = FixturePayment.LiveKkiapay)
        val due = fixture.parts.maxOf { requireNotNull(it.responseDeadlineAt) }
        val session = mockVerifiedPayment(fixture)
        Mockito.`when`(paymentGateway.refund(session.transactionId!!.removePrefix("live:"))).thenAnswer {
            val committed = orders.findById(fixture.orderId).orElseThrow()
            assertEquals(CustomerOrderStatus.CANCELLED, committed.orderStatus)
            assertEquals(OrderExpiryRefundState.SUBMITTING, committed.expiryRefundState)
            true
        }

        deadlines.enforce(at = due)
        Mockito.verifyNoInteractions(paymentGateway)
        val queued = read("/api/orders/${fixture.orderId}", fixture.customer)
        assertEquals(OrderExpiryRefundState.QUEUED, orders.findById(fixture.orderId).orElseThrow().expiryRefundState)
        assertEquals("INSTRUCTION_RECORDED", queued.path("refundStatus").asText())
        assertEquals(queued.path("order").path("totalCfa").asInt(), queued.path("refundAmountCfa").asInt())

        val gate = CountDownLatch(1)
        val workers = List(2) {
            CompletableFuture.supplyAsync { gate.await(); expiryRefunds.run(at = due.plusSeconds(1)) }
        }
        gate.countDown()
        workers.forEach { it.get(10, TimeUnit.SECONDS) }
        expiryRefunds.run(at = due.plusSeconds(30))

        val transactionId = session.transactionId!!.removePrefix("live:")
        Mockito.verify(paymentGateway).verify(transactionId)
        Mockito.verify(paymentGateway).refund(transactionId)
        Mockito.verifyNoMoreInteractions(paymentGateway)
        val submitted = read("/api/orders/${fixture.orderId}", fixture.customer)
        assertEquals("SUBMITTED", submitted.path("refundStatus").asText())
        assertEquals(queued.path("refundAmountCfa"), submitted.path("refundAmountCfa"))
        assertNotNull(Instant.parse(submitted.path("refundUpdatedAt").asText()))
        assertEquals("CANCELLED", submitted.path("order").path("orderStatus").asText())
        assertEquals("Validated", submitted.path("order").path("paymentStatus").asText())
    }

    @Test fun rollingBackExpiryCannotLeaveARefundToSubmit() {
        val fixture = paidOrder(payment = FixturePayment.LiveKkiapay)
        val row = fixture.parts.single()
        val due = requireNotNull(row.responseDeadlineAt)
        TransactionTemplate(transactions).executeWithoutResult { transaction ->
            val order = requireNotNull(orders.lockForCompletion(fixture.orderId))
            val part = requireNotNull(parts.lockForAction(row.id))
            assertNotNull(deadlines.expireLocked(order, part, due))
            assertEquals(OrderExpiryRefundState.QUEUED, order.expiryRefundState)
            transaction.setRollbackOnly()
        }
        expiryRefunds.run(at = due.plusSeconds(1))
        val order = orders.findById(fixture.orderId).orElseThrow()
        assertEquals(CustomerOrderStatus.ACCEPTED_FOR_FULFILLMENT, order.orderStatus)
        assertNull(order.expiryRefundState)
        assertNull(service.get(row.id)?.responseExpiredAt)
        Mockito.verifyNoInteractions(paymentGateway)
        assertIs<MerchantFulfillmentServiceResult.Success>(service.accept(row.id, row.merchantId, due.minusSeconds(1)))
    }

    @Test fun noFundsTestOrderAndSandboxNeverSubmitRefunds() {
        for (payment in listOf(FixturePayment.NoFunds, FixturePayment.SandboxKkiapay)) {
            val fixture = paidOrder(payment = payment)
            val due = requireNotNull(fixture.parts.single().responseDeadlineAt)
            deadlines.enforce(at = due)
            expiryRefunds.run(at = due.plusSeconds(1))
            val detail = read("/api/orders/${fixture.orderId}", fixture.customer)
            assertEquals("CANCELLED", detail.path("order").path("orderStatus").asText())
            assertEquals("NOT_APPLICABLE", detail.path("refundStatus").asText())
            assertFalse(detail.hasNonNull("refundAmountCfa"))
        }
        Mockito.verifyNoInteractions(paymentGateway)
    }

    @Test fun uncertainRefundAndMismatchedPaymentStayForReviewWithoutAnotherAttempt() {
        for (originalAmountMatches in listOf(true, false)) {
            val fixture = paidOrder(payment = FixturePayment.LiveKkiapay)
            val due = requireNotNull(fixture.parts.single().responseDeadlineAt)
            val session = mockVerifiedPayment(fixture, extraCfa = if (originalAmountMatches) 0 else 1)
            val transactionId = session.transactionId!!.removePrefix("live:")
            if (originalAmountMatches) Mockito.`when`(paymentGateway.refund(transactionId)).thenReturn(false)
            deadlines.enforce(at = due)
            expiryRefunds.run(at = due.plusSeconds(1))
            expiryRefunds.run(at = due.plusSeconds(2))
            Mockito.verify(paymentGateway).verify(transactionId)
            Mockito.verify(paymentGateway, Mockito.times(if (originalAmountMatches) 1 else 0)).refund(transactionId)
            val detail = read("/api/orders/${fixture.orderId}", fixture.customer)
            assertEquals("REVIEW_REQUIRED", detail.path("refundStatus").asText())
            assertEquals("CANCELLED", detail.path("order").path("orderStatus").asText())
            assertEquals(OrderExpiryRefundState.REVIEW_REQUIRED, orders.findById(fixture.orderId).orElseThrow().expiryRefundState)
        }
        Mockito.verifyNoMoreInteractions(paymentGateway)
    }

    @Test fun legacyUntimedAndAlreadyRejectedPartsNeverGetRetroactiveAutoCancellation() {
        val legacy = paidOrder().parts.single()
        jdbc.update("update merchant_sub_orders set response_deadline_at=null, alert_until_at=null, seller_response_due_at=? where id=?",
            java.sql.Timestamp.from(Instant.now().minusSeconds(86400)), legacy.id)
        val rejected = paidOrder().parts.single()
        assertIs<MerchantFulfillmentServiceResult.Success>(service.reject(rejected.id, rejected.merchantId, "Unavailable", rejected.responseDeadlineAt!!.minusSeconds(1)))
        deadlines.enforce(at = Instant.now().plusSeconds(864000))
        assertEquals("LEGACY_UNTIMED", service.get(legacy.id)?.responseState)
        assertEquals(MerchantSubOrderStatus.MERCHANT_PENDING, service.get(legacy.id)?.status)
        assertIs<MerchantFulfillmentServiceResult.Success>(service.accept(legacy.id, legacy.merchantId, Instant.now().plusSeconds(864001)))
        assertEquals(MerchantSubOrderStatus.REJECTED, service.get(rejected.id)?.status)
        assertNull(service.get(rejected.id)?.responseExpiredAt)
    }

    @Test fun repairingAnOldPaidOrderDoesNotOptItsNewPartIntoAutomaticCancellation() {
        val fixture = paidOrder()
        val existing = fixture.parts.single()
        val repair = service.create(CreateMerchantSubOrderCommand("repair-${UUID.randomUUID()}", fixture.orderId,
            existing.merchantId, 3000), Instant.now())
        assertNull(repair.responseDeadlineAt)
        assertNull(repair.alertUntilAt)
        assertEquals("LEGACY_UNTIMED", repair.responseState)
    }

    @Test fun fullyUnconfirmedGroupedOrderCancelsAllPendingPartsButKeepsPaidEvidence() {
        val fixture = paidOrder(2)
        val due = fixture.parts.maxOf { it.responseDeadlineAt!! }
        deadlines.enforce(at = due)
        assertEquals(CustomerOrderStatus.CANCELLED, orders.findById(fixture.orderId).orElseThrow().orderStatus)
        assertEquals(PaymentValidationStatus.Validated, orders.findById(fixture.orderId).orElseThrow().paymentStatus)
        assertTrue(service.listForOrder(fixture.orderId).all { it.status == MerchantSubOrderStatus.CANCELLED })
        assertEquals(1, events.findByOrderIdOrderByCreatedAtAsc(fixture.orderId).count { it.eventType == CustomerOrderEventType.MERCHANT_RESPONSE_EXPIRED })
        deadlines.enforce(at = due.plusSeconds(30))
        assertEquals(1, events.findByOrderIdOrderByCreatedAtAsc(fixture.orderId).count { it.eventType == CustomerOrderEventType.MERCHANT_RESPONSE_EXPIRED })
    }

    @Test fun partiallyAcceptedOrderPreservesConfirmedWorkAndRequiresOperationsBeforeDispatch() {
        val fixture = paidOrder(2, route = OrderRoute.FastDelivery, payment = FixturePayment.LiveKkiapay)
        val confirmed = fixture.parts[0]
        val missed = fixture.parts[1]
        val due = fixture.parts.maxOf { it.responseDeadlineAt!! }
        service.accept(confirmed.id, confirmed.merchantId, due.minusSeconds(1))
        service.markPacked(confirmed.id, confirmed.merchantId, 1, due.minusSeconds(1))
        deadlines.enforce(at = due)
        assertEquals(MerchantSubOrderStatus.PACKED_READY, service.get(confirmed.id)?.status)
        assertEquals("OPERATIONS_REVIEW_REQUIRED", service.get(missed.id)?.responseExpiryDisposition)
        val order = orders.findById(fixture.orderId).orElseThrow()
        assertEquals(CustomerOrderStatus.ACCEPTED_FOR_FULFILLMENT, order.orderStatus)
        assertEquals(PaymentValidationStatus.Validated, order.paymentStatus)
        assertEquals("Shop confirmation expired. SEQUO is reviewing the order.", order.customerFacingStatus)
        expiryRefunds.run(at = due.plusSeconds(1))
        Mockito.verifyNoInteractions(paymentGateway)
        val detail = read("/api/orders/${fixture.orderId}", fixture.customer)
        assertEquals("REVIEW_REQUIRED", detail.path("refundStatus").asText())
        assertFalse(detail.hasNonNull("refundAmountCfa"))
        val run = dispatch.dispatchReadySubOrders()
        assertTrue(run.createdMissions.none { it.orderId == fixture.orderId })
        assertTrue(run.skippedSubOrders.any { it.orderId == fixture.orderId && it.reason == "merchant_response_expired_operations_review_required" })
    }

    @Test fun acceptAndTimeoutSerializeOnTheSameParentWithoutRevivingAnExpiredOrder() {
        val fixture = paidOrder()
        val row = fixture.parts.single()
        val due = row.responseDeadlineAt!!
        val gate = CountDownLatch(1)
        val acceptance = CompletableFuture.supplyAsync { gate.await(); service.accept(row.id, row.merchantId, due.minusNanos(1)) }
        val expiry = CompletableFuture.supplyAsync { gate.await(); deadlines.enforce(at = due) }
        gate.countDown()
        val accepted = acceptance.join()
        expiry.join()
        val final = service.get(row.id)!!
        when (accepted) {
            is MerchantFulfillmentServiceResult.Success -> {
                assertEquals(MerchantSubOrderStatus.ACCEPTED, final.status)
                assertNull(final.responseExpiredAt)
                assertEquals(CustomerOrderStatus.ACCEPTED_FOR_FULFILLMENT, orders.findById(fixture.orderId).orElseThrow().orderStatus)
            }
            is MerchantFulfillmentServiceResult.Rejected -> {
                assertEquals("merchant_response_deadline_expired", accepted.code)
                assertEquals("EXPIRED", final.responseState)
                assertEquals(CustomerOrderStatus.CANCELLED, orders.findById(fixture.orderId).orElseThrow().orderStatus)
            }
        }
        assertEquals(PaymentValidationStatus.Validated, orders.findById(fixture.orderId).orElseThrow().paymentStatus)
    }

    @Test fun merchantScopeAndManualEnforcementRemainServerControlled() {
        val own = paidOrder()
        val foreign = paidOrder()
        val row = own.parts.single()
        val body = json.writeValueAsString(mapOf("merchantId" to row.merchantId))
        assertEquals(403, call("POST", "/api/merchant/sub-orders/${row.id}/accept", foreign.owners.single(), body).statusCode())
        assertEquals(403, call("POST", "/api/merchant/sub-orders/response-deadlines/enforce", own.customer, "{}").statusCode())
        assertEquals(403, call("POST", "/api/merchant/sub-orders/response-deadlines/enforce", own.owners.single(), "{}").statusCode())
        assertEquals(MerchantSubOrderStatus.MERCHANT_PENDING, service.get(row.id)?.status)
        val admin = users.save(User(email="response-admin-${UUID.randomUUID()}@fixture.invalid", roles=mutableSetOf(RoleCode.ADMIN)))
        val response = call("POST", "/api/merchant/sub-orders/response-deadlines/enforce", admin,
            "{\"limit\":100,\"evaluatedAt\":\"2999-01-01T00:00:00Z\"}")
        assertTrue(response.statusCode() in setOf(200,400))
        assertEquals(MerchantSubOrderStatus.MERCHANT_PENDING, service.get(row.id)?.status)
        jdbc.update("update merchant_sub_orders set response_deadline_at=? where id=?", java.sql.Timestamp.from(Instant.now().minusSeconds(1)), row.id)
        val expiredAccept = call("POST", "/api/merchant/sub-orders/${row.id}/accept", own.owners.single(), body)
        assertEquals(400, expiredAccept.statusCode())
        assertEquals("merchant_response_deadline_expired", json.readTree(expiredAccept.body())["code"].asText())
    }

    @Test fun timelySoleMerchantRefusalCancelsParentWithCanonicalReplayAndNoRefund() {
        val fixture = paidOrder()
        val row = fixture.parts.single()
        val body = json.writeValueAsString(mapOf("merchantId" to row.merchantId, "reason" to "Cannot fulfil this order."))
        val path = "/api/merchant/sub-orders/${row.id}/reject"
        val first = call("POST", path, fixture.owners.single(), body)
        assertEquals(200, first.statusCode())
        val refused = json.readTree(first.body())
        assertEquals("REJECTED", refused["responseState"].asText())
        assertEquals("ORDER_CANCELLED", refused["responseDisposition"].asText())
        assertTrue(refused["responseExpiredAt"].isNull)
        assertTrue(refused["responseExpiryDisposition"].isNull)
        val parent = orders.findById(fixture.orderId).orElseThrow()
        assertEquals(CustomerOrderStatus.CANCELLED, parent.orderStatus)
        assertEquals(PaymentValidationStatus.Validated, parent.paymentStatus)
        assertTrue(parent.effectiveCustomerFacingStatus().contains("declined"))
        assertTrue(parent.effectiveCustomerFacingStatus().contains("no refund"))
        val audit = events.findByOrderIdOrderByCreatedAtAsc(fixture.orderId).single { it.eventType == CustomerOrderEventType.MERCHANT_RESPONSE_REJECTED }
        assertEquals(fixture.owners.single().id, audit.actorUserId)
        val repeated = call("POST", path, fixture.owners.single(), body)
        assertEquals(200, repeated.statusCode())
        assertPersistentJsonEquals(refused["updatedAt"], json.readTree(repeated.body())["updatedAt"])
        assertEquals(1, events.findByOrderIdOrderByCreatedAtAsc(fixture.orderId).count { it.eventType == CustomerOrderEventType.MERCHANT_RESPONSE_REJECTED })
        val changed = json.writeValueAsString(mapOf("merchantId" to row.merchantId, "reason" to "Changed refusal."))
        val conflict = call("POST", path, fixture.owners.single(), changed)
        assertEquals(409, conflict.statusCode())
        assertEquals("merchant_response_conflict", json.readTree(conflict.body()).path("code").asText())
        val sameReason = json.writeValueAsString(mapOf("merchantId" to row.merchantId, "reason" to "  Cannot fulfil this order.  "))
        val normalized = call("POST", path, fixture.owners.single(), sameReason)
        assertEquals(200, normalized.statusCode())
        assertPersistentJsonEquals(refused.path("updatedAt"), json.readTree(normalized.body()).path("updatedAt"))
    }

    @Test fun partialRefusalPreservesAcceptedWorkAndBlocksFurtherReadinessDispatch() {
        val fixture = paidOrder(2, route = OrderRoute.FastDelivery)
        val confirmed = fixture.parts[0]
        val declined = fixture.parts[1]
        service.accept(confirmed.id, confirmed.merchantId)
        service.markPacked(confirmed.id, confirmed.merchantId, 1)
        assertIs<MerchantFulfillmentServiceResult.Success>(service.reject(declined.id, declined.merchantId, "Unavailable"))
        assertIs<MerchantFulfillmentServiceResult.Success>(service.reject(declined.id, declined.merchantId, "Unavailable"))
        assertEquals(MerchantSubOrderStatus.PACKED_READY, service.get(confirmed.id)?.status)
        assertEquals("REJECTED", service.get(declined.id)?.responseState)
        assertEquals("OPERATIONS_REVIEW_REQUIRED", service.get(declined.id)?.responseDisposition)
        assertNull(service.get(declined.id)?.responseExpiredAt)
        val parent = orders.findById(fixture.orderId).orElseThrow()
        assertEquals(CustomerOrderStatus.ACCEPTED_FOR_FULFILLMENT, parent.orderStatus)
        assertEquals(PaymentValidationStatus.Validated, parent.paymentStatus)
        assertTrue(parent.customerFacingStatus.contains("was refused; SEQUO review"))
        assertTrue(dispatch.dispatchReadySubOrders().createdMissions.none { it.orderId == fixture.orderId })
        val history = read("/api/orders", fixture.customer).single()
        assertEquals("ACCEPTED_FOR_FULFILLMENT", history.path("order").path("orderStatus").asText())
        assertTrue(history.path("orderUnderReview").asBoolean())
        assertEquals(setOf("PACKED_READY", "REJECTED"), history.path("merchantSubOrders").map { it.path("status").asText() }.toSet())
        assertTrue(history.path("merchantSubOrders").none { it.has("rejectionReason") })
        assertEquals("NOT_RECORDED", history.path("refundStatus").asText())
        val ownPart = read("/api/merchant/sub-orders/${confirmed.id}", fixture.owners[0])
        assertTrue(ownPart.path("orderUnderReview").asBoolean())
        assertEquals("PACKED_READY", ownPart.path("status").asText())
        assertFalse(ownPart.toString().contains(declined.merchantId))
        assertEquals(403, call("GET", "/api/merchant/sub-orders/${declined.id}", fixture.owners[0]).statusCode())
        assertTrue(history.path("timeline").any { it.path("eventType").asText() == "MERCHANT_RESPONSE_REJECTED" })
        dispatchCustomerNotifications()
        val notice = buyerNotices(fixture).single { it.path("eventType").asText() == "MERCHANT_REJECTED_ORDER" }
        assertEquals("sequo://orders/${fixture.orderId}", notice.path("actionUrl").asText())
        val payload = json.readTree(notice.path("payload").asText()) as com.fasterxml.jackson.databind.node.ObjectNode
        assertEquals("OPERATIONS_REVIEW_REQUIRED", payload.path("responseDisposition").asText())
        assertFalse(payload.has("rejectionReason"))
        val noticeId = notice.path("id").asText()
        // Simulate an inbox record already persisted before the buyer projection changed.
        jdbc.update("update notification_messages set payload = ? where id = ?",
            payload.put("rejectionReason", "Legacy internal refusal note").toString(), noticeId)
        val legacyRead = read("/api/notifications/inbox/$noticeId?appFamily=SEQUO_CUSTOMER", fixture.customer)
        assertFalse(json.readTree(legacyRead.path("payload").asText()).has("rejectionReason"))
        assertEquals(1, events.findByOrderIdOrderByCreatedAtAsc(fixture.orderId).count { it.eventType == CustomerOrderEventType.MERCHANT_RESPONSE_REJECTED })
    }

    @Test fun concurrentAcceptAndRefusalCannotLeaveAcceptedWorkUnderAnAutoCancelledParent() {
        val fixture = paidOrder()
        val row = fixture.parts.single()
        val gate = CountDownLatch(1)
        val path = "/api/merchant/sub-orders/${row.id}"
        val owner = fixture.owners.single()
        val accept = CompletableFuture.supplyAsync {
            gate.await()
            call("POST", "$path/accept", owner, """{"merchantId":"${row.merchantId}"}""")
        }
        val refuse = CompletableFuture.supplyAsync {
            gate.await()
            call("POST", "$path/reject", owner, """{"merchantId":"${row.merchantId}","reason":"Cannot fulfil"}""")
        }
        gate.countDown()
        val results = listOf(accept.join(), refuse.join())
        assertEquals(listOf(200, 409), results.map { it.statusCode() }.sorted())
        assertEquals("merchant_response_conflict", json.readTree(results.single { it.statusCode() == 409 }.body()).path("code").asText())
        val stored = service.get(row.id)!!
        val parent = orders.findById(fixture.orderId).orElseThrow()
        if (stored.status == MerchantSubOrderStatus.ACCEPTED) {
            assertEquals(CustomerOrderStatus.ACCEPTED_FOR_FULFILLMENT, parent.orderStatus)
            assertNull(stored.responseDisposition)
        } else {
            assertEquals(MerchantSubOrderStatus.REJECTED, stored.status)
            assertEquals(CustomerOrderStatus.CANCELLED, parent.orderStatus)
            assertEquals("ORDER_CANCELLED", stored.responseDisposition)
        }
        assertEquals(PaymentValidationStatus.Validated, parent.paymentStatus)
    }

    @Test fun committedAcceptWithLostReplyIsRecoverableAndDoesNotNotifyTwice() {
        val fixture = paidOrder()
        val row = fixture.parts.single()
        val owner = fixture.owners.single()
        val path = "/api/merchant/sub-orders/${row.id}"
        val body = """{"merchantId":"${row.merchantId}"}"""
        val proxy = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val actualStatus = CompletableFuture<Int>()
        val releaseProxy = CountDownLatch(1)
        proxy.createContext("/accept") { exchange ->
            try {
                val forwarded = exchange.requestBody.readBytes().decodeToString()
                actualStatus.complete(call("POST", "$path/accept", owner, forwarded).statusCode())
                // The real API has answered the proxy. This client receives no response headers.
                releaseProxy.await(10, TimeUnit.SECONDS)
            } catch (failure: Exception) {
                actualStatus.completeExceptionally(failure)
            } finally {
                exchange.close()
            }
        }
        proxy.start()
        try {
            val request = HttpRequest.newBuilder(URI("http://127.0.0.1:${proxy.address.port}/accept"))
                .timeout(Duration.ofSeconds(1)).POST(HttpRequest.BodyPublishers.ofString(body)).build()
            assertFailsWith<HttpTimeoutException> {
                HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.discarding())
            }
            assertEquals(200, actualStatus.get(8, TimeUnit.SECONDS))
        } finally {
            releaseProxy.countDown()
            proxy.stop(0)
        }
        val accepted = read(path, owner)
        assertEquals("ACCEPTED", accepted.path("status").asText())
        assertTrue(Instant.parse(accepted.path("acceptedAt").asText()) < row.responseDeadlineAt!!)
        val replays = List(2) { CompletableFuture.supplyAsync { call("POST", "$path/accept", owner, body) } }
        replays.map { it.join() }.forEach { response ->
            assertEquals(200, response.statusCode())
            assertPersistentJsonEquals(accepted.path("acceptedAt"), json.readTree(response.body()).path("acceptedAt"))
        }
        assertEquals(200, call("POST", "$path/start-preparation", owner, body).statusCode())
        assertEquals(200, call("POST", "$path/mark-packed", owner, """{"merchantId":"${row.merchantId}","packageCount":1}""").statusCode())
        val packedReplay = call("POST", "$path/accept", owner, body)
        assertEquals(200, packedReplay.statusCode())
        assertEquals("PACKED_READY", json.readTree(packedReplay.body()).path("status").asText())
        dispatchCustomerNotifications()
        val acceptedNotice = buyerNotices(fixture).single { it.path("eventType").asText() == "MERCHANT_ACCEPTED_ORDER" }
        assertEquals("sequo://orders/${fixture.orderId}", acceptedNotice.path("actionUrl").asText())
        assertEquals("Validated", read("/api/orders", fixture.customer).single().path("order").path("paymentStatus").asText())
    }

    @Test fun buyerHistoryAndNotificationsKeepRefusalExpiryAndOtherCancellationDistinct() {
        val refused = paidOrder()
        val expired = paidOrder()
        val manuallyCancelled = paidOrder()
        val row = refused.parts.single()
        val owner = refused.owners.single()
        val path = "/api/merchant/sub-orders/${row.id}/reject"
        for (invalidReason in listOf("", "   ")) {
            val invalid = call("POST", path, owner, json.writeValueAsString(mapOf("merchantId" to row.merchantId, "reason" to invalidReason)))
            assertEquals(400, invalid.statusCode())
            assertEquals("MERCHANT_PENDING", read("/api/merchant/sub-orders/${row.id}", owner).path("status").asText())
        }
        val refusal = call("POST", path, owner, """{"merchantId":"${row.merchantId}","reason":"Cannot fulfil"}""")
        assertEquals(200, refusal.statusCode())
        val missed = expired.parts.single()
        assertIs<MerchantFulfillmentServiceResult.Rejected>(service.reject(missed.id, missed.merchantId, "Too late", missed.responseDeadlineAt!!))
        // Historical manual cancellation fixture, without any merchant response event.
        orders.findById(manuallyCancelled.orderId).orElseThrow().also {
            it.orderStatus = CustomerOrderStatus.CANCELLED
            it.customerFacingStatus = "Cancelled by Sequo operations in fixture history."
            orders.saveAndFlush(it)
        }
        parts.findById(manuallyCancelled.parts.single().id).orElseThrow().also {
            it.status = MerchantSubOrderStatus.CANCELLED
            parts.saveAndFlush(it)
        }
        fun history(fixture: Fixture): Set<String> {
            val detail = read("/api/orders", fixture.customer).single()
            assertEquals("CANCELLED", detail.path("order").path("orderStatus").asText())
            assertEquals("Validated", detail.path("order").path("paymentStatus").asText())
            return detail.path("timeline").map { it.path("eventType").asText() }.filter { it.startsWith("MERCHANT_RESPONSE_") }.toSet()
        }
        assertEquals(setOf("MERCHANT_RESPONSE_REJECTED"), history(refused))
        assertEquals(setOf("MERCHANT_RESPONSE_EXPIRED"), history(expired))
        assertTrue(history(manuallyCancelled).isEmpty())
        assertEquals("CANCELLED", read("/api/merchant/sub-orders/${manuallyCancelled.parts.single().id}",
            manuallyCancelled.owners.single()).path("responseState").asText())
        assertEquals(404, call("GET", "/api/orders/${refused.orderId}", expired.customer).statusCode())
        dispatchCustomerNotifications()
        val refusalNotice = buyerNotices(refused).single { it.path("eventType").asText() == "MERCHANT_REJECTED_ORDER" }
        assertEquals("sequo://orders/${refused.orderId}", refusalNotice.path("actionUrl").asText())
        val refusalData = json.readTree(refusalNotice.path("payload").asText())
        assertEquals("ORDER_CANCELLED", refusalData.path("responseDisposition").asText())
        assertTrue(refusalData.path("responseExpiredAt").isMissingNode)
        val expiryNotice = buyerNotices(expired).single { it.path("eventType").asText() == "MERCHANT_SLA_WARNING" }
        assertEquals("sequo://orders/${expired.orderId}", expiryNotice.path("actionUrl").asText())
        val expiryData = json.readTree(expiryNotice.path("payload").asText())
        assertEquals("ORDER_CANCELLED", expiryData.path("disposition").asText())
        assertEquals(missed.responseDeadlineAt, Instant.parse(expiryData.path("responseExpiredAt").asText()))
        assertTrue(buyerNotices(manuallyCancelled).none {
            it.path("eventType").asText() in setOf("MERCHANT_REJECTED_ORDER", "MERCHANT_SLA_WARNING")
        })
    }

    private fun dispatchCustomerNotifications() {
        repeat(12) { if (worker.dispatchReady("merchant-response-buyer-$it", 20).claimedEvents == 0) return }
    }

    private fun buyerNotices(fixture: Fixture): JsonNode = read("/api/notifications/inbox?appFamily=SEQUO_CUSTOMER", fixture.customer)

    @Test fun differentMerchantsAcceptAndTimeoutShareTheParentLock() {
        val fixture = paidOrder(2)
        val missed = fixture.parts[0]
        val confirmed = fixture.parts[1]
        val deadline = missed.responseDeadlineAt!!
        val gate = CountDownLatch(1)
        val accept = CompletableFuture.supplyAsync { gate.await(); service.accept(confirmed.id, confirmed.merchantId, deadline.minusNanos(1)) }
        val expire = CompletableFuture.supplyAsync { gate.await(); deadlines.enforce(at = deadline) }
        gate.countDown()
        val result = accept.join(); expire.join()
        val parent = orders.findById(fixture.orderId).orElseThrow()
        if (result is MerchantFulfillmentServiceResult.Success) {
            assertEquals(MerchantSubOrderStatus.ACCEPTED, service.get(confirmed.id)?.status)
            assertEquals(CustomerOrderStatus.ACCEPTED_FOR_FULFILLMENT, parent.orderStatus)
            assertEquals("OPERATIONS_REVIEW_REQUIRED", service.get(missed.id)?.responseDisposition)
        } else {
            assertEquals(CustomerOrderStatus.CANCELLED, parent.orderStatus)
            assertTrue(service.listForOrder(fixture.orderId).all { it.status == MerchantSubOrderStatus.CANCELLED })
        }
        assertEquals(PaymentValidationStatus.Validated, parent.paymentStatus)
    }

    @Test fun closedParentCannotStarveAnActiveDueOrderAtTheScanLimit() {
        val closed = paidOrder()
        val active = paidOrder()
        orders.findById(closed.orderId).orElseThrow().also { it.orderStatus = CustomerOrderStatus.CANCELLED; orders.save(it) }
        val at = Instant.now()
        jdbc.update("update merchant_sub_orders set response_deadline_at=? where id=?", java.sql.Timestamp.from(at.minusSeconds(2)), closed.parts.single().id)
        jdbc.update("update merchant_sub_orders set response_deadline_at=? where id=?", java.sql.Timestamp.from(at.minusSeconds(1)), active.parts.single().id)
        val run = deadlines.enforce(limit=1,at=at)
        assertEquals(listOf(active.parts.single().id),run.expired.map { it.subOrderId })
        assertNull(service.get(closed.parts.single().id)?.responseExpiredAt)
        assertEquals(CustomerOrderStatus.CANCELLED,orders.findById(active.orderId).orElseThrow().orderStatus)
    }

    @Test fun aRefusalAtTheDeadlineRecordsExpiryRatherThanBackdatingAResponse() {
        val fixture = paidOrder()
        val row = fixture.parts.single()
        val result = assertIs<MerchantFulfillmentServiceResult.Rejected>(service.reject(row.id,row.merchantId,"Too late",row.responseDeadlineAt!!))
        assertEquals("merchant_response_deadline_expired",result.code)
        assertEquals("EXPIRED",service.get(row.id)?.responseState)
        assertEquals(1,events.findByOrderIdOrderByCreatedAtAsc(fixture.orderId).count { it.eventType == CustomerOrderEventType.MERCHANT_RESPONSE_EXPIRED })
        assertTrue(events.findByOrderIdOrderByCreatedAtAsc(fixture.orderId).none { it.eventType == CustomerOrderEventType.MERCHANT_RESPONSE_REJECTED })
    }

    @Test fun newPaidOrderInboxTargetsActualActiveMerchantUsersAndNeverOtherMerchant() {
        val activeStaff = users.save(User(email="response-staff-${UUID.randomUUID()}@fixture.invalid"))
        val inactiveStaff = users.save(User(email="response-inactive-${UUID.randomUUID()}@fixture.invalid", active=false))
        val inactiveMembership = users.save(User(email="response-unbound-${UUID.randomUUID()}@fixture.invalid"))
        val fixture = paidOrder(2, beforeOrder = { merchantIds ->
            memberships.save(MerchantMembership(userId=activeStaff.id!!, merchantId=merchantIds[0], role=RoleCode.MERCHANT_STAFF))
            memberships.save(MerchantMembership(userId=inactiveStaff.id!!, merchantId=merchantIds[0], role=RoleCode.MERCHANT_STAFF))
            memberships.save(MerchantMembership(userId=inactiveMembership.id!!, merchantId=merchantIds[0], role=RoleCode.MERCHANT_STAFF,active=false))
        })
        val first = fixture.parts[0]
        val second = fixture.parts[1]
        assertTrue(fixture.owners[0].id in recipients.users(first.merchantId))
        assertTrue(activeStaff.id in recipients.users(first.merchantId))
        assertFalse(inactiveStaff.id in recipients.users(first.merchantId))
        assertFalse(inactiveMembership.id in recipients.users(first.merchantId))
        assertFalse(fixture.owners[1].id in recipients.users(first.merchantId))
        val dispatched = List(5) { worker.dispatchReady("deadline-inbox-fixture-$it", 20) }
        assertTrue(dispatched.all { run -> run.failedEventIds.none { it in setOf("${first.id}:incoming-paid:0", "${second.id}:incoming-paid:0") } })
        val firstInboxPath = "/api/notifications/inbox?merchantId=${first.merchantId}"
        val secondInboxPath = "/api/notifications/inbox?merchantId=${second.merchantId}"
        val firstInbox = read(firstInboxPath, fixture.owners[0])
        val secondInbox = read(secondInboxPath, fixture.owners[1])
        assertTrue(firstInbox.any { it["eventId"].asText() == "${first.id}:incoming-paid:0" })
        assertTrue(firstInbox.none { it["eventId"].asText() == "${second.id}:incoming-paid:0" })
        assertTrue(secondInbox.any { it["eventId"].asText() == "${second.id}:incoming-paid:0" })
        assertTrue(read(firstInboxPath, activeStaff).any { it["eventId"].asText() == "${first.id}:incoming-paid:0" })
        assertTrue(inbox.findByRecipientUserIdOrderByCreatedAtDesc(inactiveStaff.id!!).isEmpty())
        assertEquals(403, call("GET", firstInboxPath, inactiveMembership).statusCode())
        assertTrue(inbox.findByRecipientUserIdOrderByCreatedAtDesc(inactiveMembership.id!!).isEmpty())
        val message = firstInbox.first { it["eventId"].asText() == "${first.id}:incoming-paid:0" }
        val messagePath = "/api/notifications/inbox/${message["id"].asText()}/read?merchantId=${second.merchantId}"
        assertEquals(404, call("PATCH", messagePath, fixture.owners[1]).statusCode())
        worker.dispatchReady("deadline-inbox-fixture-repeat",20)
        assertEquals(1, read(firstInboxPath, fixture.owners[0]).count { it["eventId"].asText() == "${first.id}:incoming-paid:0" })
    }

    private data class Fixture(val customer: User, val owners: List<User>, val orderId: String, val parts: List<MerchantSubOrderSnapshot>)
    private enum class FixturePayment { Yas, LiveKkiapay, SandboxKkiapay, NoFunds }

    private fun mockVerifiedPayment(fixture: Fixture, extraCfa: Int = 0): KkiapayCheckoutSession {
        val order = orders.findById(fixture.orderId).orElseThrow()
        val session = requireNotNull(paymentSessions.findByCheckoutId(order.checkoutId))
        val transactionId = requireNotNull(session.transactionId).removePrefix("live:")
        Mockito.`when`(paymentGateway.verify(transactionId)).thenReturn(KkiapayTransaction(
            transactionId, "SUCCESS", order.totalCfa + extraCfa, session.id, order.createdAt, "mixx-tg"))
        return session
    }

    private fun paidOrder(count: Int = 1, route: OrderRoute = if(count > 1) OrderRoute.GroupedSequo else OrderRoute.FastDelivery,
        payment: FixturePayment = FixturePayment.Yas, beforeOrder: ((List<String>) -> Unit)? = null): Fixture {
        val id = UUID.randomUUID().toString()
        val customer = users.save(User(email="response-customer-$id@fixture.invalid"))
        val owners = (0 until count).map { users.save(User(email="response-owner-$id-$it@fixture.invalid", roles=mutableSetOf(RoleCode.MERCHANT_OWNER))) }
        val lines = owners.mapIndexed { index, owner ->
            val merchantId="response-merchant-$id-$index"
            val productId="response-product-$id-$index"
            merchants.save(MerchantRecord(merchantId, owner.id, name="Response fixture merchant $index"))
            memberships.save(MerchantMembership(userId=owner.id!!, merchantId=merchantId, role=RoleCode.MERCHANT_OWNER))
            products.save(ProductRecord(productId, merchantId, name="Response fixture item",kind=CatalogProductKind.GenericSealedItem,basePriceCfa=3000,category="general"))
            OrderLineRequest(productId,merchantId,"Response fixture merchant","Response fixture item",OrderProductCategory.GenericSealedItem,1,3000,photoEvidence=ProductPhotoEvidence.GenericCatalogImage)
        }
        beforeOrder?.invoke(lines.map { it.sellerId })
        val checkout="response-checkout-$id"
        val request=OrderProcessingRequest(checkout,customer.id!!,OrderServiceLevel.Regular,route,lines,1.0,
            paymentProvider=SequoPaymentProviders.YasTogo,paymentReference=checkout)
        val processor=RegularOrderProcessor(PaymentProcessor(listOf(YasTogoPaymentMethod(validateHandler={PaymentValidationResult.validated(it.paymentReference)}))),DeliveryPricingService())
        val accepted=processor.process(request) as OrderProcessingResult.AcceptedForFulfillment
        val paidRequest = when (payment) {
            FixturePayment.Yas -> request
            FixturePayment.LiveKkiapay -> request.copy(paymentProvider = SequoPaymentProviders.Kkiapay)
            FixturePayment.SandboxKkiapay -> request.copy(paymentProvider = SequoPaymentProviders.Kkiapay,
                paymentReference = KKIAPAY_SANDBOX_REFERENCE + checkout)
            FixturePayment.NoFunds -> request.copy(paymentReference = TEST_ORDER_REFERENCE + checkout)
        }
        val providerReference = when (payment) {
            FixturePayment.LiveKkiapay -> "live:fixture-$id"
            FixturePayment.SandboxKkiapay -> "sandbox:fixture-$id"
            else -> paidRequest.paymentReference
        }
        val now = Instant.now()
        val pendingRow = pending.recordCartCheckout(paidRequest, accepted.order.pricing, PendingPaymentCheckoutStatus.COMPLETED, now)
        if (paidRequest.paymentProvider == SequoPaymentProviders.Kkiapay) {
            pendingRow.providerReference = providerReference
            pendingRows.save(pendingRow)
            paymentSessions.save(KkiapayCheckoutSession(UUID.randomUUID().toString(), checkout,
                payment == FixturePayment.SandboxKkiapay, now, now.plusSeconds(1200), providerReference))
        }
        val paidOrder = if (payment == FixturePayment.Yas) accepted
            else paidRequest.toAcceptedForFulfillment(accepted.order.pricing, providerReference)
        val stored = fulfillment.persistAcceptedOrder(paidRequest, paidOrder, now)
        return Fixture(customer,owners,stored.order.id,service.listForOrder(stored.order.id).sortedBy { it.merchantId })
    }
    private fun token(user: User)=jwt.generateAccessToken(auth.accountSession(users.findById(user.id!!).orElseThrow()))
    private fun call(method: String,path: String,user: User,body: String?=null)=ReturnJourneyFixtures.request(port,method,path,token(user),body)
    private fun read(path: String,user: User)=call("GET",path,user).let {
        assertEquals(200,it.statusCode(),"Read failed: $path");json.readTree(it.body())
    }
}
