package dev.orestegabo.sequo_api.domain.notification

import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.admin.ActivityJournalRecord
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.User
import dev.orestegabo.sequo_api.domain.commerce.CatalogCategoryRecord
import dev.orestegabo.sequo_api.domain.delivery.CourierAvailabilityRecord
import dev.orestegabo.sequo_api.domain.delivery.CourierAvailabilityStatus
import dev.orestegabo.sequo_api.domain.delivery.DeliveryDispatchRunRecord
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMission
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionRecordDestination
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionRecordMode
import dev.orestegabo.sequo_api.domain.delivery.MerchantCancellationAction
import dev.orestegabo.sequo_api.domain.delivery.MerchantCancellationOutcome
import dev.orestegabo.sequo_api.domain.delivery.MerchantCancellationRecord
import dev.orestegabo.sequo_api.domain.delivery.MerchantCancellationReviewDecision
import dev.orestegabo.sequo_api.domain.delivery.MerchantCancellationReviewRecord
import dev.orestegabo.sequo_api.domain.delivery.MerchantSubOrder
import dev.orestegabo.sequo_api.domain.delivery.RiderZonePreferenceRecord
import dev.orestegabo.sequo_api.domain.hub.HubLockerStatus
import dev.orestegabo.sequo_api.domain.hub.RelayLockerGridRecord
import dev.orestegabo.sequo_api.domain.hub.RelayLockerRecord
import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecord
import dev.orestegabo.sequo_api.domain.order.CustomerOrderStatus
import dev.orestegabo.sequo_api.domain.order.FulfillmentPriority
import dev.orestegabo.sequo_api.domain.order.OrderRoute
import dev.orestegabo.sequo_api.domain.order.OrderServiceLevel
import dev.orestegabo.sequo_api.domain.order.PendingPaymentCheckoutRecord
import dev.orestegabo.sequo_api.domain.order.PendingPaymentCheckoutStatus
import dev.orestegabo.sequo_api.domain.party.CourierRecord
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import dev.orestegabo.sequo_api.domain.party.RelayPointRecord
import dev.orestegabo.sequo_api.domain.payment.PaymentValidationStatus
import dev.orestegabo.sequo_api.domain.platform.CooperativeApprovalStatus
import dev.orestegabo.sequo_api.domain.platform.MerchantCooperativeRecord
import dev.orestegabo.sequo_api.domain.platform.SubscriptionPlanRecord
import dev.orestegabo.sequo_api.domain.settlement.RiderPayoutAccountProvider
import dev.orestegabo.sequo_api.domain.settlement.RiderPayoutAccountRecord
import dev.orestegabo.sequo_api.domain.settlement.SettlementLedgerAccount
import dev.orestegabo.sequo_api.domain.settlement.SettlementLedgerDirection
import dev.orestegabo.sequo_api.domain.settlement.SettlementLedgerEntryRecord
import dev.orestegabo.sequo_api.domain.settlement.SettlementSourceType
import jakarta.persistence.EntityManager
import jakarta.persistence.PersistenceContext
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import org.mockito.Mockito.clearInvocations
import org.mockito.Mockito.mockingDetails
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.messaging.simp.SimpMessagingTemplate
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate

@SpringBootTest(properties = [
    "spring.datasource.url=jdbc:h2:mem:admin_operations_changes;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
    "spring.jpa.hibernate.ddl-auto=validate",
    "spring.flyway.enabled=true",
])
class AdminOperationsPersistenceTest @Autowired constructor(transactionManager: PlatformTransactionManager) {
    @PersistenceContext private lateinit var entityManager: EntityManager
    @MockitoBean(name = "brokerMessagingTemplate") private lateinit var broker: SimpMessagingTemplate

    private val transaction = TransactionTemplate(transactionManager)
    private val requiresNew = TransactionTemplate(transactionManager).apply {
        propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
    }
    private val now = Instant.parse("2026-12-01T10:00:00Z")

    @Test
    fun `several flushes publish separate compatible legacy and extension events after commit`() {
        transaction.executeWithoutResult {
            insertOrder("combined")
            entityManager.flush()
            assertEquals(emptyList(), events())

            entityManager.persist(DeliveryMission(
                deliveryCode = "test-mission-combined",
                orderId = "test-order-combined",
                deliveryMode = DeliveryMissionRecordMode.STANDARD,
                destinationType = DeliveryMissionRecordDestination.CUSTOMER_ADDRESS,
            ))
            insertLocker("combined")
            entityManager.flush()
            assertEquals(emptyList(), events())
        }

        val (legacy, extension) = events().also { assertEquals(2, it.size) }
        assertEquals(listOf(AdminOperationsArea.ORDERS, AdminOperationsArea.DELIVERIES, AdminOperationsArea.LOCKERS,
            AdminOperationsArea.DASHBOARD), legacy.areas)
        assertEquals(listOf(AdminOperationsArea.USERS, AdminOperationsArea.PAYMENTS), extension.areas)
        for (event in listOf(legacy, extension)) {
            assertEquals(1, event.version)
            val json = ObjectMapper().valueToTree<com.fasterxml.jackson.databind.JsonNode>(event)
            assertEquals(setOf("version", "areas"), json.fieldNames().asSequence().toSet())
        }
    }

    @Test
    fun `an explicitly flushed rollback sends nothing and does not affect the next transaction`() {
        transaction.executeWithoutResult {
            insertOrder("rollback")
            insertLocker("rollback")
        }
        clearInvocations(broker)

        transaction.executeWithoutResult { status ->
            entityManager.find(CustomerOrderRecord::class.java, "test-order-rollback").orderStatus = CustomerOrderStatus.CANCELLED
            entityManager.find(RelayLockerRecord::class.java, "test-locker-rollback").status = HubLockerStatus.MAINTENANCE
            entityManager.flush()
            assertEquals(emptyList(), events())
            status.setRollbackOnly()
        }
        assertEquals(emptyList(), events())

        transaction.executeWithoutResult {
            val locker = entityManager.find(RelayLockerRecord::class.java, "test-locker-rollback")
            assertEquals(HubLockerStatus.AVAILABLE, locker.status)
            locker.status = HubLockerStatus.MAINTENANCE
        }
        val areas = events().single().areas
        assertEquals(true, AdminOperationsArea.LOCKERS in areas)
        assertFalse(AdminOperationsArea.ORDERS in areas)
    }

    @Test
    fun `an independent commit publishes its own areas even when the suspended transaction rolls back`() {
        transaction.executeWithoutResult {
            insertOrder("suspended")
            insertLocker("suspended")
        }
        clearInvocations(broker)

        transaction.executeWithoutResult { outer ->
            entityManager.find(CustomerOrderRecord::class.java, "test-order-suspended").orderStatus = CustomerOrderStatus.CANCELLED
            entityManager.flush()
            requiresNew.executeWithoutResult {
                entityManager.remove(entityManager.find(RelayLockerRecord::class.java, "test-locker-suspended"))
                entityManager.flush()
                assertEquals(emptyList(), events())
            }
            val areas = events().single().areas
            assertEquals(true, AdminOperationsArea.LOCKERS in areas)
            assertFalse(AdminOperationsArea.ORDERS in areas)
            outer.setRollbackOnly()
        }
        assertEquals(1, events().size)
    }

    @Test
    fun `rider profile and pause changes refresh roster even without a mission write`() {
        val courierId = "operations-rider"
        transaction.executeWithoutResult {
            entityManager.persist(CourierRecord(id = courierId, workforceType = "FREELANCER", vehicleType = "MOTO"))
        }
        assertEquals(listOf(AdminOperationsArea.DELIVERIES), events().single().areas)
        clearInvocations(broker)

        transaction.executeWithoutResult {
            entityManager.persist(CourierAvailabilityRecord(
                courierId = courierId, status = CourierAvailabilityStatus.PAUSED, pausedAt = now, updatedAt = now,
            ))
        }
        assertEquals(setOf(AdminOperationsArea.DELIVERIES, AdminOperationsArea.DASHBOARD), events().single().areas.toSet())
        clearInvocations(broker)

        transaction.executeWithoutResult {
            entityManager.persist(SettlementLedgerEntryRecord(
                id = "operations-rider-adjustment", account = SettlementLedgerAccount.CourierPayable,
                direction = SettlementLedgerDirection.Credit, amountCfa = 100, courierId = courierId,
                sourceType = SettlementSourceType.Adjustment, sourceId = "operations-rider-pay",
                description = "Fixture adjustment", createdAt = now,
            ))
        }
        assertEquals(listOf(listOf(AdminOperationsArea.DELIVERIES), listOf(AdminOperationsArea.PAYMENTS)), events().map { it.areas })
        clearInvocations(broker)

        transaction.executeWithoutResult {
            entityManager.persist(RiderPayoutAccountRecord(
                courierId = courierId, requestOrder = 1, submissionKey = "fixture-wallet",
                provider = RiderPayoutAccountProvider.YAS_TOGO, phoneNumber = "+22899000001",
                accountHolderName = "Fixture receiving account", submittedAt = now,
            ))
            entityManager.flush()
            assertEquals(emptyList(), events())
        }
        val change = events().single()
        assertEquals(listOf(AdminOperationsArea.PAYMENTS), change.areas)
        val payload = ObjectMapper().valueToTree<com.fasterxml.jackson.databind.JsonNode>(change)
        assertEquals(setOf("version", "areas"), payload.fieldNames().asSequence().toSet())
    }

    @Test
    fun `zone preference changes refresh the roster only after commit`() {
        val courierId = "operations-rider-zones"
        transaction.executeWithoutResult {
            entityManager.persist(CourierRecord(id = courierId, workforceType = "FREELANCER", vehicleType = "MOTO"))
            entityManager.persist(RiderZonePreferenceRecord(courierId, revision = 1))
        }
        clearInvocations(broker)

        transaction.executeWithoutResult {
            val preference = entityManager.find(RiderZonePreferenceRecord::class.java, courierId)
            preference.optOuts.add("tokoin-universite")
            preference.revision++
            entityManager.flush()
            assertEquals(emptyList(), events())
        }
        assertEquals(listOf(AdminOperationsArea.DELIVERIES), events().single().areas)
    }

    @Test
    fun `catalog cooperative settings and outbox worker writes each reach their dependent views`() {
        transaction.executeWithoutResult {
            entityManager.persist(CatalogCategoryRecord("live-catalog", "Fixture category", "Fixture", "#000000", 1))
            entityManager.persist(MerchantCooperativeRecord(
                id = "live-cooperative", code = "COOP-FIXTURE", name = "Fixture cooperative", city = "Lomé",
                status = CooperativeApprovalStatus.PENDING_REVIEW,
            ))
            entityManager.persist(SubscriptionPlanRecord(
                id = "live-plan", name = "Fixture plan", monthlyPriceCfa = 1500, deliveryDiscountPercent = 10,
            ))
        }
        assertEquals(setOf(AdminOperationsArea.CATALOG, AdminOperationsArea.COOPERATIVES, AdminOperationsArea.BENEFITS,
            AdminOperationsArea.SETTINGS), events().single().areas.toSet())
        val outboxId = transaction.execute {
            val outbox = NotificationOutbox(eventId = "live-outbox", eventType = NotificationEventType.ORDER_CREATED,
                aggregateType = "ORDER", aggregateId = "opaque-fixture")
            entityManager.persist(outbox)
            requireNotNull(outbox.id)
        }
        clearInvocations(broker)

        transaction.executeWithoutResult {
            val record = entityManager.find(NotificationOutbox::class.java, requireNotNull(outboxId))
            record.status = NotificationOutboxStatus.FAILED_RETRYABLE
            entityManager.flush()
            assertEquals(emptyList(), events())
        }
        assertEquals(listOf(listOf(AdminOperationsArea.DASHBOARD), listOf(AdminOperationsArea.NOTIFICATION_OUTBOX)),
            events().map { it.areas })
    }

    @Test
    fun `rider identity updates and failed operations signal their visible views`() {
        val rider = transaction.execute {
            val user = User(email = "operations-linked-rider@example.test", roles = mutableSetOf(RoleCode.COURIER))
            entityManager.persist(user)
            requireNotNull(user.id)
        }
        clearInvocations(broker)
        transaction.executeWithoutResult {
            entityManager.find(User::class.java, requireNotNull(rider)).name = "Updated fixture rider"
            entityManager.persist(ActivityJournalRecord(operationId = "fixture-failed", phase = "HTTP_FAILED",
                actorUserId = rider, action = "POST /api/admin/web/fixture", httpStatus = 409))
        }
        assertEquals(listOf(listOf(AdminOperationsArea.DELIVERIES), listOf(AdminOperationsArea.USERS, AdminOperationsArea.AUDIT)),
            events().map { it.areas })
        clearInvocations(broker)
        transaction.executeWithoutResult {
            entityManager.find(User::class.java, requireNotNull(rider)).updatedAt = now
            entityManager.persist(ActivityJournalRecord(operationId = "fixture-reference", phase = "HTTP_SUCCEEDED",
                actorUserId = rider, action = "POST /api/references/resolve", httpStatus = 200))
            entityManager.persist(DeliveryDispatchRunRecord(scannedReadySubOrders = 0, createdMissionIds = "",
                existingMissionIds = "", skippedSubOrderIds = "", skippedReasons = "", createdAt = now))
        }
        assertEquals(listOf(AdminOperationsArea.USERS), events().single().areas)
    }

    @Test
    fun `cancellation reviews refresh the Orders queue even when the order row stays unchanged`() {
        val orderId = "test-order-cancellation-review"
        val merchantId = "test-shop-cancellation-review"
        val cancellationId = "test-cancellation-review"
        val (partId, actorId) = requireNotNull(transaction.execute {
            insertOrder("cancellation-review")
            entityManager.persist(MerchantRecord(id = merchantId, name = "Fixture shop"))
            val part = MerchantSubOrder(subOrderCode = cancellationId, orderId = orderId, merchantId = merchantId)
            entityManager.persist(part)
            requireNotNull(part.id) to entityManager.find(CustomerOrderRecord::class.java, orderId).customerId
        })
        clearInvocations(broker)

        transaction.executeWithoutResult {
            entityManager.persist(MerchantCancellationRecord(
                cancellationId, orderId, partId, merchantId,
                MerchantCancellationAction.REQUEST_REVIEW, MerchantCancellationOutcome.REVIEW_REQUESTED,
                actorId, "Fixture cancellation request", "fixture-cancel", now,
            ))
            entityManager.flush()
            assertEquals(emptyList(), events())
        }
        assertEquals(listOf(AdminOperationsArea.ORDERS), events().single().areas)
        clearInvocations(broker)

        fun resolveReview() = entityManager.persist(MerchantCancellationReviewRecord(
            cancellationId, MerchantCancellationReviewDecision.CONTINUE_FULFILLMENT,
            "Fixture resolution", actorId, "fixture-resolve", now,
        ))
        transaction.executeWithoutResult { status ->
            resolveReview()
            entityManager.flush()
            assertEquals(emptyList(), events())
            status.setRollbackOnly()
        }
        assertEquals(emptyList(), events())

        transaction.executeWithoutResult {
            resolveReview()
            entityManager.flush()
            assertEquals(emptyList(), events())
        }
        assertEquals(listOf(AdminOperationsArea.ORDERS), events().single().areas)
    }

    private fun events(): List<AdminOperationsChanged> = mockingDetails(broker).invocations
        .filter { it.method.name == "convertAndSend" && it.arguments.firstOrNull() == AdminOperationsChangesTopic }
        .map { it.arguments[1] as AdminOperationsChanged }

    private fun insertOrder(suffix: String) {
        val customer = User(email = "operations-$suffix@example.test")
        entityManager.persist(customer)
        val customerId = requireNotNull(customer.id)
        val checkout = PendingPaymentCheckoutRecord(
            checkoutId = "test-checkout-$suffix", customerId = customerId,
            paymentProvider = "fixture-provider", paymentReference = "private-payment-$suffix", amountCfa = 1500,
            requestPayload = "{}", pricingPayload = "{}", status = PendingPaymentCheckoutStatus.COMPLETED,
            createdAt = now, updatedAt = now,
        )
        entityManager.persist(checkout)
        entityManager.persist(CustomerOrderRecord(
            id = "test-order-$suffix", checkoutId = checkout.checkoutId, customerId = customerId,
            serviceLevel = OrderServiceLevel.Regular, route = OrderRoute.FastDelivery,
            fulfillmentPriority = FulfillmentPriority.Standard, requiresConsolidation = false,
            customerFacingStatus = "Accepted", itemSubtotalCfa = 1000, deliveryFeeCfa = 500, totalCfa = 1500,
            paymentProvider = checkout.paymentProvider, paymentReference = checkout.paymentReference, providerReference = null,
            paymentStatus = PaymentValidationStatus.Validated, orderStatus = CustomerOrderStatus.ACCEPTED_FOR_FULFILLMENT,
            createdAt = now, updatedAt = now,
        ))
    }

    private fun insertLocker(suffix: String) {
        val site = RelayPointRecord(id = "test-relay-$suffix", name = "Fixture relay")
        entityManager.persist(site)
        val grid = RelayLockerGridRecord(id = "test-grid-$suffix", relayPointId = site.id, gridCode = "A", label = "Grid A")
        entityManager.persist(grid)
        entityManager.persist(RelayLockerRecord(
            id = "test-locker-$suffix", relayPointId = site.id, relayLockerGridId = grid.id, lockerCode = "A01",
        ))
    }
}
