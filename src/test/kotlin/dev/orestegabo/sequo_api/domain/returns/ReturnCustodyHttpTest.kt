package dev.orestegabo.sequo_api.domain.returns

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.auth.*
import dev.orestegabo.sequo_api.domain.delivery.MerchantSubOrderRepository
import dev.orestegabo.sequo_api.domain.order.CustomerOrderLineRecordRepository
import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecordRepository
import dev.orestegabo.sequo_api.domain.order.CustomerOrderStatus
import dev.orestegabo.sequo_api.domain.order.OrderProductCategory
import dev.orestegabo.sequo_api.domain.order.OrderRoute
import dev.orestegabo.sequo_api.domain.relay.RelayParcelCategory
import dev.orestegabo.sequo_api.domain.relay.RelayPointRepository
import dev.orestegabo.sequo_api.domain.payment.*
import dev.orestegabo.sequo_api.domain.settlement.MerchantPayoutAccrualCommand
import dev.orestegabo.sequo_api.domain.settlement.SettlementLedgerEntryRecordRepository
import dev.orestegabo.sequo_api.domain.settlement.SettlementPersistenceService
import dev.orestegabo.sequo_api.domain.settlement.SettlementResult
import dev.orestegabo.sequo_api.domain.settlement.SettlementWorkflowType
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CompletableFuture
import kotlin.test.*
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ApplicationContext
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import org.springframework.test.util.AopTestUtils
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.web.server.ResponseStatusException

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["spring.datasource.url=jdbc:h2:mem:return_custody_http;DB_CLOSE_DELAY=-1"],
)
class ReturnCustodyHttpTest @Autowired constructor(
    private val context: ApplicationContext,
    private val returns: ReturnRequestRecordRepository,
    private val orders: CustomerOrderRecordRepository,
    private val rateLimiter: InMemoryRateLimiter,
) {
    companion object {
        @JvmStatic @org.springframework.test.context.DynamicPropertySource
        fun isolatedPostgres(registry: org.springframework.test.context.DynamicPropertyRegistry) {
            val url = System.getenv("SEQUO_RETURN_CUSTODY_TEST_URL") ?: return
            require(url.matches(Regex("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/sequo_task14_[a-z0-9_]+"))) {
                "Use a disposable local return custody fixture database."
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

    @MockitoBean(name = "returnClock") private lateinit var returnClock: Clock
    @MockitoSpyBean private lateinit var returnPolicy: CustomerReturnPolicy
    @MockitoSpyBean(name = "yasTogoPaymentProviderAdapter") private lateinit var yasAdapter: YasTogoPaymentProviderAdapter
    @MockitoSpyBean(name = "moovAfricaPaymentProviderAdapter") private lateinit var moovAdapter: MoovAfricaPaymentProviderAdapter
    @LocalServerPort private var port = 0
    private val json = ObjectMapper()
    private val now = Instant.parse("2026-09-02T10:00:00Z")

    @org.junit.jupiter.api.BeforeEach
    fun resetFixtures() {
        rateLimiter.resetForTests()
        time(now)
        context.getBean(RelayPointRepository::class.java).findAll().forEach {
            it.status = "INACTIVE"; context.getBean(RelayPointRepository::class.java).save(it)
        }
    }

    @Test
    fun returnDropoffTransactionRejectsAPreviouslyAssignedRelayOperator() {
        val relay = ReturnJourneyFixtures.relayWithOperator(context)
        val fixture = ReturnJourneyFixtures.order(context, now.minusSeconds(3600))
        val returnId = "custody-return-${UUID.randomUUID()}"
        val created = post("/api/returns", fixture.owner.token, ReturnJourneyFixtures.body(returnId, fixture.orderId))
        val pin = created["returnPin"].asText()
        val replacement = ReturnCustodyFixtures.actor(context, RoleCode.RELAY_PARTNER)
        val points = context.getBean(RelayPointRepository::class.java)
        val site = points.findById(relay.id).orElseThrow()
        site.operatorUserId = replacement.id
        points.saveAndFlush(site)

        val previous = UsernamePasswordAuthenticationToken(relay.operator.id, null, listOf(RoleCode.RELAY_PARTNER.toGrantedAuthority()))
        val service = context.getBean(ReturnPersistenceService::class.java)
        val key = "dropoff-$returnId"
        val command = PersistedRelayDropoffCommand(returnId, relay.id, pin, operatorId = relay.operator.id,
            idempotencyKey = key, metadata = "Operator verified the packaged return.")
        assertEquals(403, assertFailsWith<ResponseStatusException> { service.recordRelayDropoff(command, previous) }.statusCode.value())
        assertNull(returns.findById(returnId).orElseThrow().droppedAt)

        post("/api/returns/$returnId/relay-dropoff", replacement.token, ReturnCustodyFixtures.dropoffBody(relay.id, pin, key))
        val admin = ReturnCustodyFixtures.actor(context, RoleCode.ADMIN)
        val dropoff = get("/api/returns/$returnId", admin.token)["history"].single { it["action"].asText() == "RELAY_DROPOFF" }
        assertEquals(replacement.id, dropoff["actorUserId"].asText())
        assertEquals(403, assertFailsWith<ResponseStatusException> { service.recordRelayDropoff(command, previous) }.statusCode.value())
    }

    @Test
    fun physicalCustodyAndAcceptedInspectionPrecedeOnePendingRefundInstruction() {
        val relay = ReturnJourneyFixtures.relayWithOperator(context)
        val fixture = ReturnJourneyFixtures.order(context, now.minusSeconds(3600))
        val collector = ReturnCustodyFixtures.actor(context, RoleCode.STAFF_MANAGER)
        val receiver = ReturnCustodyFixtures.actor(context, RoleCode.ADMIN)
        val legacySupport = ReturnCustodyFixtures.actor(context, RoleCode.SUPPORT_AGENT)
        val admin = ReturnCustodyFixtures.actor(context, RoleCode.ADMIN)
        val merchantId = context.getBean(CustomerOrderLineRecordRepository::class.java).findByOrderIdOrderByLineIndexAsc(fixture.orderId).single().sellerId
        val vendor = ReturnCustodyFixtures.actor(context, RoleCode.MERCHANT_OWNER, merchantId)
        val id = "custody-return-${UUID.randomUUID()}"
        accruePayout(fixture.orderId, merchantId, returnHold = true, disputeHold = false)
        val eligible = get("/api/returns/orders/${fixture.orderId}/eligibility", fixture.owner.token)
        assertTrue(eligible["eligible"].asBoolean())
        val created = post("/api/returns", fixture.owner.token, ReturnJourneyFixtures.body(id, fixture.orderId))
        val merchantPath = "/api/returns/merchant?merchantId=$merchantId"
        fun merchantCustody() = get(merchantPath, vendor.token).single()["custodyState"].asText()
        val createdForMerchant = get(merchantPath, vendor.token).single()
        assertEquals(merchantId, createdForMerchant["merchantId"].asText())
        assertEquals("AWAITING_DROPOFF", createdForMerchant["custodyState"].asText())
        assertEquals("NONE", createdForMerchant["sellerAction"].asText())
        assertEquals("RETURN_HOLD", createdForMerchant["payoutEffect"].asText())
        assertFalse(createdForMerchant["eligibility"]["eligible"].asBoolean())
        assertEquals("return_already_requested", createdForMerchant["eligibility"]["code"].asText())
        assertEquals(eligible["returnWindowEndsAt"], createdForMerchant["eligibility"]["returnWindowEndsAt"])
        val pin = created["returnPin"].asText()
        val root = "/api/returns/$id"
        val collection = ReturnCustodyFixtures.collectionBody("collection-$id")
        val receipt = ReturnCustodyFixtures.receiptBody("receipt-$id")
        val inspection = ReturnCustodyFixtures.inspectionBody("inspection-$id")
        val refund = ReturnCustodyFixtures.refundBody(3000, "refund-$id")
        val startingHistory = get(root, admin.token)["history"].size()
        assertEquals(400, call("POST", "$root/refund", admin.token, refund).statusCode())
        assertEquals(400, call("POST", "$root/physical-receipt", receiver.token, receipt).statusCode())
        assertEquals(id, get(root, legacySupport.token)["id"].asText())
        for (token in listOf(fixture.owner.token, vendor.token, relay.operator.token, legacySupport.token)) {
            for ((endpoint, body) in listOf("collection" to collection, "physical-receipt" to receipt, "inspection" to inspection, "refund" to refund)) {
                assertEquals(403, call("POST", "$root/$endpoint", token, body).statusCode())
            }
        }

        time(now.plusSeconds(60))
        post("$root/relay-dropoff", relay.operator.token, ReturnCustodyFixtures.dropoffBody(relay.id, pin, "dropoff-$id"))
        audit(get(root, admin.token), relay.operator.id, now.plusSeconds(60), startingHistory + 1)
        assertEquals("WITH_RELAY", merchantCustody())
        assertEquals(id, get("/api/returns/relay?relayPointId=${relay.id}", relay.operator.token).single()["id"].asText())
        assertEquals(403, call("GET", "/api/returns/relay?relayPointId=forged-other-site", relay.operator.token).statusCode())
        assertEquals(400, call("POST", "$root/refund", admin.token, refund).statusCode())
        assertEquals(400, call("POST", "$root/physical-receipt", receiver.token, receipt).statusCode())
        time(now.plusSeconds(120))
        val collected = post("$root/collection", collector.token, collection)
        assertEquals("CollectedBySequo", collected["status"].asText())
        assertEquals(collector.id, collected["collectingOperatorId"].asText())
        assertEquals(now.plusSeconds(120), Instant.parse(collected["collectedBySequoAt"].asText()))
        audit(get(root, admin.token), collector.id, now.plusSeconds(120), startingHistory + 2)
        assertEquals("COLLECTED_BY_SEQUO", merchantCustody())
        assertEquals(400, call("POST", "$root/refund", admin.token, refund).statusCode())
        assertEquals(200, call("POST", "$root/collection", collector.token, collection).statusCode())
        time(now.plusSeconds(180))
        val received = post("$root/physical-receipt", receiver.token, receipt)
        assertEquals("ReceivedBySequo", received["status"].asText())
        assertEquals(receiver.id, received["receivingOperatorId"].asText())
        assertEquals(now.plusSeconds(180), Instant.parse(received["receivedBySequoAt"].asText()))
        audit(get(root, admin.token), receiver.id, now.plusSeconds(180), startingHistory + 3)
        assertEquals("RECEIVED_BY_SEQUO", merchantCustody())
        assertEquals(400, call("POST", "$root/refund", admin.token, refund).statusCode())
        assertEquals(200, call("POST", "$root/physical-receipt", receiver.token, receipt).statusCode())
        assertDenied(call("POST", "$root/physical-receipt", receiver.token, receipt.replace("Packaging arrived sealed.", "Changed evidence on replay.")))
        time(now.plusSeconds(240))
        val inspected = post("$root/inspection", admin.token, inspection)
        assertEquals("ACCEPTED", inspected["inspectionDecision"].asText())
        assertEquals(admin.id, inspected["inspectingOperatorId"].asText())
        assertEquals(now.plusSeconds(240), Instant.parse(inspected["inspectedAt"].asText()))
        audit(get(root, admin.token), admin.id, now.plusSeconds(240), startingHistory + 4)
        assertEquals(200, call("POST", "$root/inspection", admin.token, inspection).statusCode())
        assertDenied(call("POST", "$root/inspection", admin.token, inspection.replace("ACCEPTED", "REJECTED")))

        time(now.plusSeconds(300))
        val responses = (1..2).map { index -> CompletableFuture.supplyAsync {
            call("POST", "$root/refund", admin.token, ReturnCustodyFixtures.refundBody(3000, "refund-$id-$index"))
        } }.map { it.join() }
        responses.forEach { assertEquals(200, it.statusCode(), it.body()) }
        val states = responses.map { json.readTree(it.body()) }
        val instruction = states.first()["refundInstruction"]
        assertEquals(1, states.map { it["refundInstruction"]["id"].asText() }.toSet().size)
        assertEquals(3000, instruction["amountCfa"].asInt())
        assertEquals("XOF", instruction["currency"].asText())
        assertEquals("REQUESTED", instruction["status"].asText())
        assertEquals("NOT_SUBMITTED", instruction["paymentStatus"].asText())
        assertEquals(admin.id, instruction["requestedByUserId"].asText())
        assertEquals(now.plusSeconds(300), Instant.parse(instruction["requestedAt"].asText()))
        assertEquals("RefundPending", states.first()["status"].asText())
        assertEquals("UNCONFIGURED", states.first()["refundDeadlineState"].asText())
        assertTrue(states.first().path("refundDueAt").isNull || states.first().path("refundDueAt").isMissingNode)
        audit(get(root, admin.token), admin.id, now.plusSeconds(300), startingHistory + 5)
        assertEquals(200, call("POST", "$root/refund", admin.token, ReturnCustodyFixtures.refundBody(3000, "refund-$id-1")).statusCode())
        assertDenied(call("POST", "$root/refund", admin.token, ReturnCustodyFixtures.refundBody(2500, "refund-$id-1")))
        assertDenied(call("POST", "$root/refund", admin.token, ReturnCustodyFixtures.refundBody(2500, "different-refund-$id")))
        assertEquals(startingHistory + 5, get(root, admin.token)["history"].size())
        assertEquals(CustomerOrderStatus.RETURN_REQUESTED, orders.findById(fixture.orderId).orElseThrow().orderStatus)
        assertEquals(ReturnStatus.RefundPending, returns.findById(id).orElseThrow().status)
        val customer = get(root, fixture.owner.token)
        assertEquals("RefundPending", customer["status"].asText())
        assertEquals("NOT_SUBMITTED", customer["refundInstruction"]["paymentStatus"].asText())
        val orderDetail = get("/api/orders/${fixture.orderId}", fixture.owner.token)
        assertEquals("RETURN_REQUESTED", orderDetail["order"]["orderStatus"].asText())
        assertEquals("Validated", orderDetail["order"]["paymentStatus"].asText())
        assertEquals("INSTRUCTION_RECORDED", orderDetail["refundStatus"].asText())
        assertEquals("ONGOING", orderDetail["returnState"].asText())
        assertFalse(orderDetail.toString().contains(instruction["id"].asText()))
        val merchant = get("/api/returns/merchant?merchantId=$merchantId", vendor.token).single()
        assertEquals(id, merchant["id"].asText())
        assertEquals("RefundPending", merchant["status"].asText())
        assertEquals("REQUESTED", merchant["refundInstructionState"].asText())
        assertEquals("NOT_SUBMITTED", merchant["refundPaymentStatus"].asText())
        assertEquals("Validated", merchant["orderPaymentStatus"].asText())
        assertEquals("RECEIVED_BY_SEQUO", merchant["custodyState"].asText())
        assertEquals("RETURN_HOLD", merchant["payoutEffect"].asText())
        assertEquals(now.plusSeconds(240), Instant.parse(merchant["inspectedAt"].asText()))
        assertEquals(now.plusSeconds(300), Instant.parse(merchant["refundInstructedAt"].asText()))
        assertEquals(now.plusSeconds(300), Instant.parse(merchant["updatedAt"].asText()))
        assertEquals(1, merchant["lines"].single()["quantity"].asInt())
        for (privateField in listOf("customerId", "returnPin", "returnPinHash", "reason", "history", "requestedRefundCfa",
            "refundAmountCfa", "refundInstruction", "conditionAssessment", "receivingOperatorId", "relayPointId"))
            assertFalse(merchant.has(privateField), privateField)
        assertEquals(403, call("GET", "/api/returns/merchant?merchantId=forged-other-merchant", vendor.token).statusCode())
    }

    @Test
    fun mixedShopReturnContainsOnlyOwnPaidItemsAndRecordedPayoutHolds() {
        val fixture = ReturnJourneyFixtures.order(context, now.minusSeconds(3600), mixed = true)
        val lines = context.getBean(CustomerOrderLineRecordRepository::class.java).findByOrderIdOrderByLineIndexAsc(fixture.orderId)
        val firstShop = lines.first().sellerId
        val secondShop = lines.last().sellerId
        val owner = ReturnCustodyFixtures.actor(context, RoleCode.MERCHANT_OWNER, firstShop)
        val staff = ReturnCustodyFixtures.actor(context, RoleCode.MERCHANT_STAFF, secondShop)
        val id = "mixed-return-${UUID.randomUUID()}"
        post("/api/returns", fixture.owner.token, ReturnJourneyFixtures.body(id, fixture.orderId))
        accruePayout(fixture.orderId, secondShop, returnHold = false, disputeHold = true)
        val firstPath = "/api/returns/merchant?merchantId=$firstShop"
        val secondPath = "/api/returns/merchant?merchantId=$secondShop"
        val firstReturn = get(firstPath, owner.token).single()
        val secondReturn = get(secondPath, staff.token).single()

        assertEquals(id, firstReturn["id"].asText())
        assertEquals(id, secondReturn["id"].asText())
        assertEquals(firstShop, firstReturn["merchantId"].asText())
        assertEquals(secondShop, secondReturn["merchantId"].asText())
        assertEquals(lines.first().productId, firstReturn["lines"].single()["productId"].asText())
        assertEquals(lines.last().productId, secondReturn["lines"].single()["productId"].asText())
        assertEquals("Fixture two-pack", secondReturn["lines"].single()["optionLabel"].asText())
        assertFalse(firstReturn.toString().contains(lines.last().productName))
        assertFalse(secondReturn.toString().contains(lines.first().productName))
        assertEquals("NO_PAYOUT_RECORD", firstReturn["payoutEffect"].asText())
        assertEquals("DISPUTE_HOLD", secondReturn["payoutEffect"].asText())
        assertEquals(403, call("GET", firstPath, staff.token).statusCode())
        assertEquals(403, call("GET", secondPath, owner.token).statusCode())
        assertEquals(403, call("GET", firstPath, fixture.owner.token).statusCode())

        accruePayout(fixture.orderId, firstShop, returnHold = true, disputeHold = true)
        assertEquals("BOTH_HOLDS", get(firstPath, owner.token).single()["payoutEffect"].asText())

        val memberships = context.getBean(MerchantMembershipRepository::class.java)
        val removed = memberships.findAllByUserIdAndActiveTrue(staff.id).single()
        removed.active = false
        memberships.save(removed)
        assertEquals(403, call("GET", secondPath, staff.token).statusCode())
    }

    @Test
    fun merchantCoordinationAppearsOnlyForConfiguredSellerManagedPickup() {
        val fixture = ReturnJourneyFixtures.order(context, now.minusSeconds(3600), route = OrderRoute.Pickup)
        val merchantId = context.getBean(CustomerOrderLineRecordRepository::class.java)
            .findByOrderIdOrderByLineIndexAsc(fixture.orderId).single().sellerId
        val vendor = ReturnCustodyFixtures.actor(context, RoleCode.MERCHANT_OWNER, merchantId)
        val merchantPath = "/api/returns/merchant?merchantId=$merchantId"
        val id = "seller-managed-return-${UUID.randomUUID()}"
        post("/api/returns", fixture.owner.token, ReturnJourneyFixtures.body(id, fixture.orderId))
        val pending = get(merchantPath, vendor.token).single()
        assertEquals("AWAITING_SEQUO_INSTRUCTIONS", pending["custodyState"].asText())
        assertEquals("NONE", pending["sellerAction"].asText())
        accruePayout(fixture.orderId, merchantId, returnHold = false, disputeHold = false)
        assertEquals("NO_HOLD_RECORDED", get(merchantPath, vendor.token).single()["payoutEffect"].asText())

        Mockito.doReturn(ClickAndCollectReturnMode.SELLER_MANAGED).`when`(returnPolicy).clickAndCollectMode
        val sellerManaged = get(merchantPath, vendor.token).single()
        assertEquals("AWAITING_SELLER_COORDINATION", sellerManaged["custodyState"].asText())
        assertEquals("COORDINATE_CUSTOMER_MANAGED_RETURN", sellerManaged["sellerAction"].asText())
        assertEquals(403, call("POST", "/api/returns/$id/physical-receipt", vendor.token,
            ReturnCustodyFixtures.receiptBody("merchant-receipt-$id")).statusCode())

        // An older record may have receipt evidence even if it missed the status transition.
        returns.save(returns.findById(id).orElseThrow().apply { receivedBySequoAt = now })
        val legacyReceipt = get(merchantPath, vendor.token).single()
        assertEquals("RECEIVED_BY_SEQUO", legacyReceipt["custodyState"].asText())
        assertEquals("NONE", legacyReceipt["sellerAction"].asText())
    }

    private fun accruePayout(orderId: String, merchantId: String, returnHold: Boolean, disputeHold: Boolean) {
        val part = context.getBean(MerchantSubOrderRepository::class.java).findByOrderId(orderId).single { it.merchantId == merchantId }
        val result = context.getBean(SettlementPersistenceService::class.java).accrueMerchantPayout(MerchantPayoutAccrualCommand(
            accrualId = "return-fixture-payout-${part.id}",
            merchantId = merchantId,
            orderId = orderId,
            sourceOrderItemId = requireNotNull(part.id),
            merchantNetCfa = part.merchantNetCfa,
            commissionCfa = part.commissionCfa,
            platformMarginCfa = 0,
            packageReceivedAt = now.minusSeconds(3600),
            workflowType = SettlementWorkflowType.DeliveryConfirmed,
            activeReturnHold = returnHold,
            activeDisputeHold = disputeHold,
        ))
        assertIs<SettlementResult.Accrued>(result)
    }

    @Test
    fun rejectedInspectionAndIneligibleRelayIntakeCannotAuthorizeRefund() {
        val relay = ReturnJourneyFixtures.relayWithOperator(context)
        val operations = ReturnCustodyFixtures.actor(context, RoleCode.ADMIN)
        val admin = ReturnCustodyFixtures.actor(context, RoleCode.ADMIN)
        val food = ReturnJourneyFixtures.order(context, now.minusSeconds(3600), OrderProductCategory.GenericSealedItem,
            relayCategory = RelayParcelCategory.Food)
        val manual = post("/api/returns", food.owner.token,
            ReturnJourneyFixtures.body("manual-return-${UUID.randomUUID()}", food.orderId))
        assertEquals("Requested", manual["status"].asText())
        val manualId = manual["id"].asText()
        assertEquals(400, call("POST", "/api/returns/$manualId/relay-dropoff", relay.operator.token,
            ReturnCustodyFixtures.dropoffBody(relay.id, "123456", "ineligible-$manualId")).statusCode())
        assertEquals(ReturnStatus.Requested, returns.findById(manualId).orElseThrow().status)

        val fixture = ReturnJourneyFixtures.order(context, now.minusSeconds(3600))
        val created = post("/api/returns", fixture.owner.token, ReturnJourneyFixtures.body("rejected-return-${UUID.randomUUID()}", fixture.orderId))
        val id = created["id"].asText(); val root = "/api/returns/$id"
        post("$root/relay-dropoff", relay.operator.token, ReturnCustodyFixtures.dropoffBody(relay.id, created["returnPin"].asText(), "dropoff-$id"))
        post("$root/collection", operations.token, ReturnCustodyFixtures.collectionBody("collection-$id"))
        post("$root/physical-receipt", operations.token, ReturnCustodyFixtures.receiptBody("receipt-$id"))
        val inspected = post("$root/inspection", operations.token, ReturnCustodyFixtures.inspectionBody("inspection-$id", "REJECTED"))
        assertEquals("Rejected", inspected["status"].asText())
        assertEquals("REJECTED", inspected["inspectionDecision"].asText())
        val orderDetail = get("/api/orders/${fixture.orderId}", fixture.owner.token)
        assertEquals("CLOSED", orderDetail["returnState"].asText())
        val historyRow = get("/api/orders", fixture.owner.token).single { it["order"]["id"].asText() == fixture.orderId }
        assertEquals("CLOSED", historyRow["returnState"].asText())
        assertEquals(400, call("POST", "$root/refund", admin.token, ReturnCustodyFixtures.refundBody(3000, "refund-$id")).statusCode())
        assertTrue(get(root, admin.token).path("refundInstruction").isNull || get(root, admin.token).path("refundInstruction").isMissingNode)
        assertEquals(CustomerOrderStatus.RETURN_REQUESTED, orders.findById(fixture.orderId).orElseThrow().orderStatus)
    }

    @Test
    fun legacyReceiptEvidenceRemainsDistinctFromLaterInspectionAndCanBeReplayed() {
        val fixture = ReturnJourneyFixtures.order(context, now.minusSeconds(3600))
        val receiver = ReturnCustodyFixtures.actor(context, RoleCode.ADMIN)
        val inspector = ReturnCustodyFixtures.actor(context, RoleCode.ADMIN)
        val id = "legacy-receipt-${UUID.randomUUID()}"
        val originalAssessment = "Original receipt noted sealed external packaging."
        legacyReturn(fixture, id, receiver.id).also {
            it.conditionAssessment = originalAssessment
            returns.saveAndFlush(it)
        }
        val inspection = json.writeValueAsString(mapOf("decision" to "ACCEPTED", "conditionAssessment" to "Inspection attributed the defect to SEQUO.",
            "responsibility" to "Sequo", "idempotencyKey" to "inspection-$id"))
        val inspected = post("/api/returns/$id/inspection", inspector.token, inspection)
        assertEquals(originalAssessment, inspected["receiptConditionAssessment"].asText())
        assertEquals("Merchant", inspected["receiptResponsibility"].asText())
        assertEquals("Inspection attributed the defect to SEQUO.", inspected["conditionAssessment"].asText())
        assertEquals("Sequo", inspected["responsibility"].asText())
        assertTrue(inspected.path("collectedBySequoAt").isNull || inspected.path("collectedBySequoAt").isMissingNode)
        val receiptRetry = json.writeValueAsString(mapOf("conditionAssessment" to originalAssessment, "responsibility" to "Merchant",
            "idempotencyKey" to "legacy-receipt-$id"))
        val retried = post("/api/returns/$id/physical-receipt", receiver.token, receiptRetry)
        assertEquals(originalAssessment, retried["receiptConditionAssessment"].asText())
        assertEquals("Inspection attributed the defect to SEQUO.", retried["conditionAssessment"].asText())
        assertEquals(inspected["history"].size(), retried["history"].size())
        assertEquals(now.minusSeconds(60), Instant.parse(retried["receivedBySequoAt"].asText()))
    }

    @Test
    fun aLegacyRefundOnAnotherReturnForTheSameOrderRequiresReconciliation() {
        val fixture = ReturnJourneyFixtures.order(context, now.minusSeconds(3600))
        val admin = ReturnCustodyFixtures.actor(context, RoleCode.ADMIN)
        val legacyId = "legacy-refund-${UUID.randomUUID()}"
        val newerId = "newer-return-${UUID.randomUUID()}"
        legacyReturn(fixture, legacyId, admin.id, ReturnStatus.RefundPending).also {
            it.refundIdempotencyKey = "already-triggered-$legacyId"; it.refundAmountCfa = 1000
            returns.saveAndFlush(it)
        }
        legacyReturn(fixture, newerId, admin.id).also {
            it.inspectionDecision = ReturnInspectionDecision.ACCEPTED
            it.inspectedAt = now.minusSeconds(30); it.inspectingOperatorId = admin.id
            returns.saveAndFlush(it)
        }
        val response = call("POST", "/api/returns/$newerId/refund", admin.token, ReturnCustodyFixtures.refundBody(3000, "refund-$newerId"))
        assertEquals(400, response.statusCode(), response.body())
        assertEquals("order_refund_review_required", json.readTree(response.body())["code"].asText())
        assertNull(returns.findById(newerId).orElseThrow().refundInstructionId)
        assertEquals(ReturnStatus.ReceivedBySequo, returns.findById(newerId).orElseThrow().status)
        val legacy = returns.findById(legacyId).orElseThrow()
        assertEquals("already-triggered-$legacyId", legacy.refundIdempotencyKey)
        assertEquals(1000, legacy.refundAmountCfa)
        assertNull(legacy.refundInstructionId)
        val trackingPath = "/api/orders/${fixture.orderId}"
        assertEquals("UNCONFIRMED", get(trackingPath, fixture.owner.token)["refundStatus"].asText())
        orders.findById(fixture.orderId).orElseThrow().also {
            it.orderStatus = CustomerOrderStatus.REFUNDED
            orders.saveAndFlush(it)
        }
        val legacyTracked = get(trackingPath, fixture.owner.token)
        assertEquals("UNCONFIRMED", legacyTracked["refundStatus"].asText())
        assertEquals("Refund confirmation is unavailable.", legacyTracked["order"]["customerFacingStatus"].asText())
    }

    @Test
    fun unreadableHistoryBlocksEveryCustodyMutationAndReadsWithoutDisclosureOrPartialInstruction() {
        val admin = ReturnCustodyFixtures.actor(context, RoleCode.ADMIN)
        val relay = ReturnJourneyFixtures.relayWithOperator(context)
        val foreignCustomer = ReturnCustodyFixtures.actor(context, RoleCode.CUSTOMER)
        val sentinel = "PRIVATE_STORED_RETURN_HISTORY"
        val duplicateKeyHistory = """[{"action":"LEGACY_CUSTODY_NOTE","createdAt":"2026-09-02T09:57:00Z","actorUserId":"${admin.id}","metadata":"$sentinel","metadata":"last value","idempotencyKey":"legacy-note","intentHash":"legacy-intent"}]"""
        for (history in listOf("{\"$sentinel\":", "{\"$sentinel\":true}", "[] {\"$sentinel\":true}", "[{\"action\":\"$sentinel\"}]", duplicateKeyHistory)) {
            val fixture = ReturnJourneyFixtures.order(context, now.minusSeconds(3600))
            val id = "unreadable-history-${UUID.randomUUID()}"
            eligibleLegacyReturn(fixture, id, admin.id).also { it.custodyHistoryJson = history; returns.saveAndFlush(it) }
            try {
                val actions = listOf(
                    Triple("relay-dropoff", relay.operator.token, ReturnCustodyFixtures.dropoffBody(relay.id, "123456", "dropoff-$id")),
                    Triple("collection", admin.token, ReturnCustodyFixtures.collectionBody("collection-$id")),
                    Triple("physical-receipt", admin.token, ReturnCustodyFixtures.receiptBody("receipt-$id")),
                    Triple("inspection", admin.token, ReturnCustodyFixtures.inspectionBody("inspection-$id")),
                    Triple("refund", admin.token, ReturnCustodyFixtures.refundBody(3000, "refund-$id")),
                )
                for ((action, token, body) in actions) {
                    val response = call("POST", "/api/returns/$id/$action", token, body)
                    assertEquals(400, response.statusCode(), response.body())
                    assertEquals("return_history_review_required", json.readTree(response.body())["code"].asText())
                    assertFalse(response.body().contains(sentinel))
                }
                for (token in listOf(admin.token, fixture.owner.token)) {
                    val response = call("GET", "/api/returns/$id", token)
                    assertEquals(400, response.statusCode(), response.body())
                    assertTrue(response.body().contains("operator review"))
                    assertFalse(response.body().contains(sentinel))
                }
                for (token in listOf(foreignCustomer.token, relay.operator.token)) {
                    val response = call("GET", "/api/returns/$id", token)
                    assertEquals(403, response.statusCode(), response.body())
                    assertFalse(response.body().contains(sentinel))
                    assertFalse(response.body().contains("operator review"))
                }
                val unchanged = returns.findById(id).orElseThrow()
                assertEquals(ReturnStatus.ReceivedBySequo, unchanged.status)
                assertEquals(history, unchanged.custodyHistoryJson)
                assertEquals(ReturnInspectionDecision.ACCEPTED, unchanged.inspectionDecision)
                assertEquals(now.minusSeconds(30), unchanged.inspectedAt)
                assertNull(unchanged.collectedBySequoAt)
                assertNull(unchanged.refundInstructionId)
                assertNull(unchanged.refundIdempotencyKey)
                assertNull(unchanged.refundAmountCfa)
            } finally {
                returns.findById(id).orElseThrow().also {
                    it.custodyHistoryJson = "[]"; returns.saveAndFlush(it)
                }
            }
        }
    }

    @Test
    fun checkedAuditWriteFailureRollsBackRefundIntentAndInstructionFields() {
        val fixture = ReturnJourneyFixtures.order(context, now.minusSeconds(3600))
        val admin = ReturnCustodyFixtures.actor(context, RoleCode.ADMIN)
        val id = "checked-audit-failure-${UUID.randomUUID()}"
        eligibleLegacyReturn(fixture, id, admin.id)
        val service = context.getBean(ReturnPersistenceService::class.java)
        val target = AopTestUtils.getUltimateTargetObject<ReturnPersistenceService>(service)
        val original = ReflectionTestUtils.getField(target, "objectMapper") as ObjectMapper
        val failing = Mockito.spy(original)
        val failure = object : com.fasterxml.jackson.core.JsonProcessingException("PRIVATE_AUDIT_WRITE_FAILURE") {}
        Mockito.doThrow(failure).`when`(failing).writeValueAsString(Mockito.any<Any>())
        ReflectionTestUtils.setField(target, "objectMapper", failing)
        try {
            assertFailsWith<com.fasterxml.jackson.core.JsonProcessingException> {
                service.triggerRefund(PersistedRefundTriggerCommand(id, 3000, "refund-$id", admin.id))
            }
        } finally {
            ReflectionTestUtils.setField(target, "objectMapper", original)
        }
        val retained = returns.findById(id).orElseThrow()
        assertEquals(ReturnStatus.ReceivedBySequo, retained.status)
        assertEquals("[]", retained.custodyHistoryJson)
        assertNull(retained.refundIdempotencyKey)
        assertNull(retained.refundAmountCfa)
        assertNull(retained.refundInstructionId)
        assertNull(retained.refundInstructedAt)
        assertNull(retained.refundInstructingOperatorId)
    }

    @Test
    fun concurrentEligibleLegacyReturnsAuthorizeOneInternalInstructionAndNeverSendMoney() {
        val fixture = ReturnJourneyFixtures.order(context, now.minusSeconds(3600))
        val firstAdmin = ReturnCustodyFixtures.actor(context, RoleCode.ADMIN)
        val secondAdmin = ReturnCustodyFixtures.actor(context, RoleCode.ADMIN)
        val ids = listOf("legacy-concurrent-${UUID.randomUUID()}", "legacy-concurrent-${UUID.randomUUID()}")
        val originalNode = json.readTree("""{"action":"LEGACY_CUSTODY_NOTE","createdAt":"2026-09-02T09:57:00+00:00","actorUserId":"${firstAdmin.id}","metadata":"Original receipt note","idempotencyKey":"legacy-note","intentHash":"legacy-intent","legacyEvidenceLabel":"preserve-me"}""")
        val originalHistory = "[$originalNode]"
        ids.forEach { id -> eligibleLegacyReturn(fixture, id, firstAdmin.id).also {
            it.custodyHistoryJson = originalHistory; returns.saveAndFlush(it)
        } }
        val ledger = context.getBean(SettlementLedgerEntryRecordRepository::class.java)
        val beforeLedger = ledger.count()
        val responses = ids.zip(listOf(firstAdmin, secondAdmin)).map { (id, actor) -> CompletableFuture.supplyAsync {
            call("POST", "/api/returns/$id/refund", actor.token, ReturnCustodyFixtures.refundBody(3000, "refund-$id"))
        } }.map { it.join() }
        assertEquals(1, responses.count { it.statusCode() == 200 })
        assertEquals(1, responses.count { it.statusCode() == 400 })
        val denied = responses.single { it.statusCode() == 400 }
        assertEquals("order_refund_review_required", json.readTree(denied.body())["code"].asText())
        val records = ids.map { returns.findById(it).orElseThrow() }
        val winner = records.single { it.refundInstructionId != null }
        val loser = records.single { it.refundInstructionId == null }
        assertEquals(ReturnStatus.RefundPending, winner.status)
        assertEquals(ReturnStatus.ReceivedBySequo, loser.status)
        assertEquals(originalHistory, loser.custodyHistoryJson)
        assertEquals(originalNode, json.readTree(winner.custodyHistoryJson).first())
        val canonical = get("/api/returns/${winner.id}", firstAdmin.token)
        assertEquals("REQUESTED", canonical["refundInstruction"]["status"].asText())
        assertEquals("NOT_SUBMITTED", canonical["refundInstruction"]["paymentStatus"].asText())
        val uuid = canonical["refundInstruction"]["id"].asText()
        val count = canonical["history"].size()
        for (key in listOf("refund-${winner.id}", "new-key-${winner.id}")) {
            val retry = post("/api/returns/${winner.id}/refund", firstAdmin.token, ReturnCustodyFixtures.refundBody(3000, key))
            assertEquals(uuid, retry["refundInstruction"]["id"].asText())
            assertEquals(count, retry["history"].size())
        }
        assertEquals(400, call("POST", "/api/returns/${winner.id}/refund", firstAdmin.token,
            ReturnCustodyFixtures.refundBody(2500, "changed-${winner.id}")).statusCode())
        assertEquals(400, call("POST", "/api/returns/${loser.id}/refund", firstAdmin.token,
            ReturnCustodyFixtures.refundBody(3000, "retry-${loser.id}")).statusCode())
        assertEquals(uuid, returns.findById(winner.id).orElseThrow().refundInstructionId)
        assertEquals(CustomerOrderStatus.RETURN_REQUESTED, orders.findById(fixture.orderId).orElseThrow().orderStatus)
        assertEquals(beforeLedger, ledger.count())
        for (adapter in listOf<PaymentProviderAdapter>(yasAdapter, moovAdapter)) {
            assertTrue(Mockito.mockingDetails(adapter).invocations.none {
                it.method.name in setOf("issueRefundInstruction", "issuePayoutInstruction")
            })
        }
    }

    @Test
    fun staffReadPrecedenceIsPreservedForAccountsThatAlsoHaveTheCustomerRole() {
        val first = ReturnJourneyFixtures.order(context, now.minusSeconds(3600))
        val second = ReturnJourneyFixtures.order(context, now.minusSeconds(3600))
        val firstId = "dual-role-return-${UUID.randomUUID()}"
        val secondId = "dual-role-return-${UUID.randomUUID()}"
        post("/api/returns", first.owner.token, ReturnJourneyFixtures.body(firstId, first.orderId))
        post("/api/returns", second.owner.token, ReturnJourneyFixtures.body(secondId, second.orderId))
        val staff = context.getBean(UserRepository::class.java).save(User(email = "dual-role-${UUID.randomUUID()}@fixture.invalid",
            provider = AuthProvider.EMAIL, roles = mutableSetOf(RoleCode.CUSTOMER, RoleCode.ADMIN)))
        val token = ReturnJourneyFixtures.token(context, requireNotNull(staff.id))
        val all = get("/api/returns", token).map { it["id"].asText() }.toSet()
        assertTrue(firstId in all && secondId in all)
        val filtered = get("/api/returns?customerId=${first.owner.id}", token)
        assertEquals(firstId, filtered.single()["id"].asText())
        assertEquals(first.owner.id, filtered.single()["customerId"].asText())
        val requested = get("/api/returns?status=Requested", token).map { it["id"].asText() }.toSet()
        assertTrue(firstId in requested && secondId in requested)
    }

    private fun legacyReturn(fixture: ReturnJourneyOrder, id: String, receiverId: String,
        status: ReturnStatus = ReturnStatus.ReceivedBySequo): ReturnRequestRecord {
        orders.findById(fixture.orderId).orElseThrow().also {
            it.orderStatus = CustomerOrderStatus.RETURN_REQUESTED; orders.save(it)
        }
        return ReturnRequestRecord(id = id, orderId = fixture.orderId, customerId = fixture.owner.id,
            status = status, reason = "Legacy returned item.", requestedRefundCfa = 3000,
            returnPinHash = Sha256ReturnPinHasher().hash("123456"), droppedAt = now.minusSeconds(120),
            receivedBySequoAt = now.minusSeconds(60), receivingOperatorId = receiverId,
            conditionAssessment = "Legacy receipt and condition note.", responsibility = RefundResponsibility.Merchant,
            receiptIdempotencyKey = "legacy-receipt-$id", createdAt = now.minusSeconds(180), updatedAt = now.minusSeconds(60))
    }

    private fun eligibleLegacyReturn(fixture: ReturnJourneyOrder, id: String, operator: String): ReturnRequestRecord =
        legacyReturn(fixture, id, operator).also {
            it.inspectionDecision = ReturnInspectionDecision.ACCEPTED
            it.inspectedAt = now.minusSeconds(30); it.inspectingOperatorId = operator
            returns.saveAndFlush(it)
        }

    private fun audit(state: JsonNode, actor: String, at: Instant, count: Int) {
        assertEquals(count, state["history"].size())
        val event = state["history"].last()
        assertEquals(actor, event["actorUserId"].asText())
        assertEquals(at, Instant.parse(event["createdAt"].asText()))
        assertTrue(event["action"].asText().isNotBlank())
    }
    private fun time(at: Instant) {
        Mockito.`when`(returnClock.instant()).thenReturn(at)
        Mockito.`when`(returnClock.zone).thenReturn(ZoneOffset.UTC)
    }
    private fun assertDenied(response: HttpResponse<String>) = assertTrue(response.statusCode() in setOf(400, 403, 409), response.body())
    private fun get(path: String, token: String) = parse(call("GET", path, token))
    private fun post(path: String, token: String, body: String) = parse(call("POST", path, token, body))
    private fun parse(response: HttpResponse<String>): JsonNode {
        assertEquals(200, response.statusCode(), response.body())
        return json.readTree(response.body())
    }
    private fun call(method: String, path: String, token: String, body: String? = null) = ReturnJourneyFixtures.request(port, method, path, token, body)
}

internal object ReturnCustodyFixtures {
    private val json = ObjectMapper()
    fun actor(context: ApplicationContext, role: RoleCode, merchantId: String? = null): ReturnJourneyActor {
        val user = context.getBean(UserRepository::class.java).save(User(email = "custody-${UUID.randomUUID()}@fixture.invalid",
            provider = AuthProvider.EMAIL, roles = mutableSetOf(role)))
        val id = requireNotNull(user.id)
        merchantId?.let { context.getBean(MerchantMembershipRepository::class.java).save(MerchantMembership(userId = id, merchantId = it, role = role)) }
        val token = context.getBean(JwtService::class.java).generateAccessToken(UserSession(id, user.email, user.provider, setOf(role), setOfNotNull(merchantId)))
        return ReturnJourneyActor(id, token)
    }
    fun dropoffBody(relayId: String, pin: String, key: String) = json.writeValueAsString(mapOf(
        "relayPointId" to relayId, "rawReturnPin" to pin, "idempotencyKey" to key,
        "metadata" to "Operator verified the packaged return.", "droppedAt" to "1900-01-01T00:00:00Z", "actorUserId" to "forged-actor"))
    fun collectionBody(key: String) = json.writeValueAsString(mapOf("idempotencyKey" to key,
        "metadata" to "SEQUO collected the packaged return from relay.", "collectedAt" to "1900-01-01T00:00:00Z", "actorUserId" to "forged-actor"))
    fun receiptBody(key: String) = json.writeValueAsString(mapOf("idempotencyKey" to key,
        "conditionAssessment" to "Packaging arrived sealed.", "responsibility" to "Merchant", "receivedAt" to "1900-01-01T00:00:00Z", "operatorId" to "forged-actor"))
    fun inspectionBody(key: String, decision: String = "ACCEPTED") = json.writeValueAsString(mapOf("idempotencyKey" to key,
        "conditionAssessment" to "Correct returned product physically inspected.", "responsibility" to "Merchant", "decision" to decision,
        "inspectedAt" to "1900-01-01T00:00:00Z", "operatorId" to "forged-actor"))
    fun refundBody(amount: Int, key: String) = json.writeValueAsString(mapOf("amountCfa" to amount, "idempotencyKey" to key,
        "requestedAt" to "1900-01-01T00:00:00Z", "requestedByUserId" to "forged-actor"))
}
