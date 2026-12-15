package dev.orestegabo.sequo_api.domain.notification

import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.auth.User
import dev.orestegabo.sequo_api.domain.delivery.CourierAvailabilityRecord
import dev.orestegabo.sequo_api.domain.delivery.CourierAvailabilityStatus
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMission
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionRecordDestination
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionRecordMode
import dev.orestegabo.sequo_api.domain.delivery.MerchantCancellationAction
import dev.orestegabo.sequo_api.domain.delivery.MerchantCancellationOutcome
import dev.orestegabo.sequo_api.domain.delivery.MerchantCancellationRecord
import dev.orestegabo.sequo_api.domain.delivery.MerchantCancellationReviewDecision
import dev.orestegabo.sequo_api.domain.delivery.MerchantCancellationReviewRecord
import dev.orestegabo.sequo_api.domain.delivery.MerchantSubOrder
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
    fun `several flushes publish one minimal event after the transaction commits`() {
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

        val event = events().single()
        assertEquals(1, event.version)
        assertEquals(AdminOperationsArea.entries.toSet(), event.areas.toSet())
        assertEquals(AdminOperationsArea.entries.size, event.areas.size)
        val json = ObjectMapper().valueToTree<com.fasterxml.jackson.databind.JsonNode>(event)
        assertEquals(setOf("version", "areas"), json.fieldNames().asSequence().toSet())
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
