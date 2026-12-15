package dev.orestegabo.sequo_api.domain.notification

import dev.orestegabo.sequo_api.domain.admin.PartnerApplicationRecord
import dev.orestegabo.sequo_api.domain.admin.PartnerKind
import dev.orestegabo.sequo_api.domain.delivery.ConsolidationManifestRecord
import dev.orestegabo.sequo_api.domain.delivery.CourierAvailabilityRecord
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMission
import dev.orestegabo.sequo_api.domain.delivery.MerchantCancellationRecord
import dev.orestegabo.sequo_api.domain.delivery.MerchantCancellationReviewRecord
import dev.orestegabo.sequo_api.domain.delivery.MerchantSubOrder
import dev.orestegabo.sequo_api.domain.hub.RelayLockerGridRecord
import dev.orestegabo.sequo_api.domain.hub.RelayLockerRecord
import dev.orestegabo.sequo_api.domain.notification.AdminOperationsArea.DASHBOARD
import dev.orestegabo.sequo_api.domain.notification.AdminOperationsArea.DELIVERIES
import dev.orestegabo.sequo_api.domain.notification.AdminOperationsArea.LOCKERS
import dev.orestegabo.sequo_api.domain.notification.AdminOperationsArea.ORDERS
import dev.orestegabo.sequo_api.domain.order.CustomerOrderEventRecord
import dev.orestegabo.sequo_api.domain.order.CustomerOrderLineRecord
import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecord
import dev.orestegabo.sequo_api.domain.party.CourierRecord
import dev.orestegabo.sequo_api.domain.party.RelayPointRecord
import dev.orestegabo.sequo_api.domain.payment.PaymentWebhookEventRecord
import dev.orestegabo.sequo_api.domain.relay.RelayParcelRecord
import dev.orestegabo.sequo_api.domain.returns.ReturnRequestRecord
import dev.orestegabo.sequo_api.domain.settlement.MerchantPayoutAccrualRecord
import jakarta.persistence.EntityManagerFactory
import java.util.EnumSet
import org.hibernate.engine.spi.SessionFactoryImplementor
import org.hibernate.event.spi.EventType
import org.hibernate.event.spi.PostDeleteEvent
import org.hibernate.event.spi.PostDeleteEventListener
import org.hibernate.event.spi.PostInsertEvent
import org.hibernate.event.spi.PostInsertEventListener
import org.hibernate.event.spi.PostUpdateEvent
import org.hibernate.event.spi.PostUpdateEventListener
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.messaging.simp.SimpMessageHeaderAccessor
import org.springframework.messaging.simp.SimpMessageType
import org.springframework.messaging.simp.SimpMessagingTemplate
import org.springframework.messaging.simp.user.SimpUserRegistry
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager

internal const val AdminOperationsChangesTopic = "/topic/admin/operations/changes"
internal const val AdminPartnerApplicationChangesTopic = "/topic/admin/partner-applications/changes"
private const val AdminNotificationChangesQueue = "/queue/admin-notification-changes"
internal const val AdminNotificationChangesDestination = "/user$AdminNotificationChangesQueue"

enum class AdminOperationsArea { ORDERS, DELIVERIES, LOCKERS, DASHBOARD }

data class AdminOperationsChanged(val areas: List<AdminOperationsArea>, val version: Int = 1)
private data class AdminNotificationsChanged(val version: Int = 1)
private data class AdminPartnerApplicationsChanged(val kinds: List<PartnerKind>, val version: Int = 1)

@Component
internal class AdminOperationsChanges(
    entityManagerFactory: EntityManagerFactory,
    @Qualifier("brokerMessagingTemplate") private val messaging: SimpMessagingTemplate,
    private val users: SimpUserRegistry,
) : PostInsertEventListener, PostUpdateEventListener, PostDeleteEventListener {
    private val logger = LoggerFactory.getLogger(javaClass)

    init {
        val listeners = entityManagerFactory.unwrap(SessionFactoryImplementor::class.java).eventEngine.listenerRegistry
        listeners.appendListeners(EventType.POST_INSERT, this)
        listeners.appendListeners(EventType.POST_UPDATE, this)
        listeners.appendListeners(EventType.POST_DELETE, this)
    }

    override fun onPostInsert(event: PostInsertEvent) = recordChange(event.entity)
    override fun onPostUpdate(event: PostUpdateEvent) = recordChange(event.entity)
    override fun onPostDelete(event: PostDeleteEvent) = recordChange(event.entity)

    private fun recordChange(entity: Any) {
        if (entity is NotificationMessage) {
            if (entity.appFamily == NotificationAppFamily.SEQUO_ADMIN) {
                pendingChanges()?.inboxes?.add(entity.recipientUserId)
            }
            return
        }
        if (entity is PartnerApplicationRecord) {
            pendingChanges()?.partnerKinds?.add(entity.kind)
            return
        }
        val changedAreas = when (entity) {
            is CustomerOrderRecord, is MerchantSubOrder -> EnumSet.of(ORDERS, DELIVERIES, DASHBOARD)
            is CustomerOrderEventRecord, is CustomerOrderLineRecord,
            is MerchantCancellationRecord, is MerchantCancellationReviewRecord -> EnumSet.of(ORDERS)
            is DeliveryMission, is CourierAvailabilityRecord -> EnumSet.of(DELIVERIES, DASHBOARD)
            is ConsolidationManifestRecord, is CourierRecord -> EnumSet.of(DELIVERIES)
            is RelayLockerRecord, is RelayLockerGridRecord -> EnumSet.of(LOCKERS)
            is RelayPointRecord -> EnumSet.of(DELIVERIES, LOCKERS)
            is RelayParcelRecord -> EnumSet.of(DELIVERIES, LOCKERS, DASHBOARD)
            is ReturnRequestRecord, is MerchantPayoutAccrualRecord,
            is PaymentWebhookEventRecord -> EnumSet.of(DASHBOARD)
            else -> return
        }
        pendingChanges()?.areas?.addAll(changedAreas)
    }

    private fun pendingChanges(): PendingChanges? {
        if (!TransactionSynchronizationManager.isSynchronizationActive() ||
            !TransactionSynchronizationManager.isActualTransactionActive()
        ) return null

        // Observe actual writes at flush, including dirty checking and writes by mobile clients or workers.
        // Spring suspends these synchronizations for REQUIRES_NEW and discards them on rollback.
        return TransactionSynchronizationManager.getSynchronizations().filterIsInstance<PendingChanges>().firstOrNull()
            ?: PendingChanges().also(TransactionSynchronizationManager::registerSynchronization)
    }

    private inner class PendingChanges : TransactionSynchronization {
        val areas: EnumSet<AdminOperationsArea> = EnumSet.noneOf(AdminOperationsArea::class.java)
        val inboxes = mutableSetOf<String>()
        val partnerKinds: EnumSet<PartnerKind> = EnumSet.noneOf(PartnerKind::class.java)

        override fun afterCommit() {
            if (areas.isNotEmpty()) {
                publish("operations") {
                    messaging.convertAndSend(AdminOperationsChangesTopic, AdminOperationsChanged(areas.toList()))
                }
            }
            if (partnerKinds.isNotEmpty()) {
                publish("partner application") {
                    messaging.convertAndSend(AdminPartnerApplicationChangesTopic, AdminPartnerApplicationsChanged(partnerKinds.toList()))
                }
            }
            for (recipient in inboxes) {
                publishInboxChange(recipient)
            }
        }
    }

    private fun publishInboxChange(recipient: String) {
        val sessions = users.getUser(recipient)?.sessions.orEmpty()
        for (session in sessions) {
            if (session.subscriptions.none { it.destination == AdminNotificationChangesDestination }) continue
            // Ordered STOMP delivery needs a fresh message per session. A shared multi-session send
            // freezes its headers after the first delivery, interrupting delivery to the other tabs.
            val headers = SimpMessageHeaderAccessor.create(SimpMessageType.MESSAGE).apply {
                sessionId = session.id
                setLeaveMutable(true)
            }
            publish("inbox") {
                messaging.convertAndSendToUser(session.id, AdminNotificationChangesQueue, AdminNotificationsChanged(), headers.messageHeaders)
            }
        }
    }

    private fun publish(scope: String, send: () -> Unit) {
        try {
            send()
        } catch (failure: RuntimeException) {
            // These hints are advisory. A broker error must not turn a committed write into an HTTP failure.
            logger.warn("Could not publish Admin {} changes", scope, failure)
        }
    }
}
