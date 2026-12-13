package dev.orestegabo.sequo_api.domain.notification

import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationEventPublisher
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate

@SpringBootTest(
    properties = [
        "spring.datasource.url=jdbc:h2:mem:notification_outbox_listener;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
    ]
)
class NotificationOutboxEventListenerTest @Autowired constructor(
    private val publisher: ApplicationEventPublisher,
    private val outboxRepository: NotificationOutboxRepository,
    private val outboxService: NotificationOutboxService,
    transactionManager: PlatformTransactionManager,
) {
    private val transactionTemplate = TransactionTemplate(transactionManager)

    @BeforeTest
    fun cleanDatabase() {
        outboxRepository.deleteAll()
    }

    @Test
    fun workflowEventCommitsWithItsOriginatingTransaction() {
        transactionTemplate.executeWithoutResult {
            publisher.publishEvent(
                NotificationWorkflowEvent(
                    eventId = "listener-event-1",
                    eventType = NotificationEventType.ORDER_READY_FOR_PICKUP,
                    aggregateType = "MERCHANT_SUB_ORDER",
                    aggregateId = "sub-order-listener-1",
                    payload = """{"riderUserIds":["rider-1"],"adminUserIds":["admin-1"]}""",
                )
            )
            assertNotNull(outboxRepository.findByEventId("listener-event-1"))
        }

        val outbox = outboxRepository.findByEventId("listener-event-1")
        assertNotNull(outbox)
        assertEquals(NotificationOutboxStatus.PENDING, outbox.status)
        assertEquals(NotificationEventType.ORDER_READY_FOR_PICKUP, outbox.eventType)
    }

    @Test
    fun rolledBackWorkflowDoesNotLeaveAnOutboxRecord() {
        transactionTemplate.executeWithoutResult { transaction ->
            publisher.publishEvent(NotificationWorkflowEvent("listener-rollback", NotificationEventType.ORDER_CREATED, "ORDER", "fixture-order"))
            assertNotNull(outboxRepository.findByEventId("listener-rollback"))
            transaction.setRollbackOnly()
        }
        assertNull(outboxRepository.findByEventId("listener-rollback"))
    }

    @Test
    fun duplicateWorkflowEventKeepsOneOutboxRecord() {
        val event = NotificationWorkflowEvent(
            eventId = "listener-event-duplicate",
            eventType = NotificationEventType.RELAY_PARCEL_DEPOSITED,
            aggregateType = "RELAY_PARCEL",
            aggregateId = "relay-parcel-1",
            payload = """{"customerUserId":"customer-1"}""",
        )

        publisher.publishEvent(event)
        publisher.publishEvent(event)

        assertEquals(1, outboxRepository.count())
        assertEquals(NotificationOutboxStatus.PENDING, outboxRepository.findByEventId("listener-event-duplicate")?.status)
    }

    @Test
    fun competingWorkersGetOneCommittedClaim() {
        val now = Instant.now()
        val eventId = "listener-event-competing-claims"
        publisher.publishEvent(NotificationWorkflowEvent(eventId, NotificationEventType.ORDER_CREATED, "ORDER", "fixture-order"))
        val start = CountDownLatch(1)
        Executors.newFixedThreadPool(2).use { pool ->
            val attempts = (1..2).map { worker ->
                pool.submit<NotificationOutboxSnapshot?> {
                    check(start.await(5, TimeUnit.SECONDS))
                    outboxService.claim(eventId, "worker-$worker", now)
                }
            }
            start.countDown()
            assertEquals(1, attempts.mapNotNull { it.get(10, TimeUnit.SECONDS) }.size)
        }
        val stored = assertNotNull(outboxRepository.findByEventId(eventId))
        assertEquals(1, stored.attemptCount)
        assertEquals(NotificationOutboxStatus.PROCESSING, stored.status)
    }
}
