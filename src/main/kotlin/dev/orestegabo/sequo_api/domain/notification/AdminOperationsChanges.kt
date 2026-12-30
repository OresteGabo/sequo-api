package dev.orestegabo.sequo_api.domain.notification

import dev.orestegabo.sequo_api.domain.admin.ActivityJournalRecord
import dev.orestegabo.sequo_api.domain.admin.AdminAccessChangeRecord
import dev.orestegabo.sequo_api.domain.admin.AdminCatalogMediaChange
import dev.orestegabo.sequo_api.domain.admin.AdminEnrollmentChangeRecord
import dev.orestegabo.sequo_api.domain.admin.AdminPartyChangeRecord
import dev.orestegabo.sequo_api.domain.admin.PartnerApplicationRecord
import dev.orestegabo.sequo_api.domain.admin.PartnerKind
import dev.orestegabo.sequo_api.domain.admin.RelayAdministrationOperationRecord
import dev.orestegabo.sequo_api.domain.auth.MerchantMembership
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.User
import dev.orestegabo.sequo_api.domain.catalog.CatalogImageRecord
import dev.orestegabo.sequo_api.domain.catalog.ProductRecord
import dev.orestegabo.sequo_api.domain.catalog.ProductReferenceRecord
import dev.orestegabo.sequo_api.domain.commerce.BargainingOfferRecord
import dev.orestegabo.sequo_api.domain.commerce.BargainingThreadRecord
import dev.orestegabo.sequo_api.domain.commerce.CatalogCategoryRecord
import dev.orestegabo.sequo_api.domain.commerce.CatalogPromotionRecord
import dev.orestegabo.sequo_api.domain.commerce.MerchantStorefrontRecord
import dev.orestegabo.sequo_api.domain.commission.MerchantCommissionAuditRecord
import dev.orestegabo.sequo_api.domain.commission.MerchantCommissionOverrideRecord
import dev.orestegabo.sequo_api.domain.delivery.ConsolidationManifestRecord
import dev.orestegabo.sequo_api.domain.delivery.CourierAvailabilityRecord
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMission
import dev.orestegabo.sequo_api.domain.delivery.DeliveryProblemResolutionRecord
import dev.orestegabo.sequo_api.domain.delivery.MerchantCancellationRecord
import dev.orestegabo.sequo_api.domain.delivery.MerchantCancellationReviewRecord
import dev.orestegabo.sequo_api.domain.delivery.MerchantFulfillmentEscalationRecord
import dev.orestegabo.sequo_api.domain.delivery.MerchantSubOrder
import dev.orestegabo.sequo_api.domain.delivery.RiderZonePreferenceRecord
import dev.orestegabo.sequo_api.domain.hub.AccountDeletionRequestRecord
import dev.orestegabo.sequo_api.domain.hub.HubControlDecisionRecord
import dev.orestegabo.sequo_api.domain.hub.HubOpeningHourExceptionRecord
import dev.orestegabo.sequo_api.domain.hub.HubOpeningHourRecord
import dev.orestegabo.sequo_api.domain.hub.RelayLockerGridRecord
import dev.orestegabo.sequo_api.domain.hub.RelayLockerRecord
import dev.orestegabo.sequo_api.domain.notification.AdminOperationsArea.*
import dev.orestegabo.sequo_api.domain.order.CustomerOrderEventRecord
import dev.orestegabo.sequo_api.domain.order.CustomerOrderLineRecord
import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecord
import dev.orestegabo.sequo_api.domain.order.CustomerPickupConfirmationRecord
import dev.orestegabo.sequo_api.domain.order.OrderPricingSnapshotRecord
import dev.orestegabo.sequo_api.domain.order.PendingPaymentCheckoutRecord
import dev.orestegabo.sequo_api.domain.party.CourierRecord
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import dev.orestegabo.sequo_api.domain.party.RelayPointRecord
import dev.orestegabo.sequo_api.domain.payment.KkiapayCheckoutSession
import dev.orestegabo.sequo_api.domain.payment.PaymentTransactionClaimRecord
import dev.orestegabo.sequo_api.domain.payment.PaymentWebhookEventRecord
import dev.orestegabo.sequo_api.domain.platform.MerchantCooperativeMemberRecord
import dev.orestegabo.sequo_api.domain.platform.MerchantCooperativeRecord
import dev.orestegabo.sequo_api.domain.platform.PaymentProviderConfigurationRecord
import dev.orestegabo.sequo_api.domain.platform.ProductCustomizationGroupRecord
import dev.orestegabo.sequo_api.domain.platform.ProductCustomizationOptionRecord
import dev.orestegabo.sequo_api.domain.platform.SubscriptionPlanRecord
import dev.orestegabo.sequo_api.domain.pricing.DeliveryPricingSettingsRecord
import dev.orestegabo.sequo_api.domain.relay.RelayCustodyEventRecord
import dev.orestegabo.sequo_api.domain.relay.RelayParcelRecord
import dev.orestegabo.sequo_api.domain.relay.RelayPickupCodeRecord
import dev.orestegabo.sequo_api.domain.relay.RelayStorageFeeAssessmentRecord
import dev.orestegabo.sequo_api.domain.returns.ReturnRequestRecord
import dev.orestegabo.sequo_api.domain.settlement.DeliverySettlementRecord
import dev.orestegabo.sequo_api.domain.settlement.MerchantPayoutAccrualRecord
import dev.orestegabo.sequo_api.domain.settlement.RiderPayoutAccountRecord
import dev.orestegabo.sequo_api.domain.settlement.SettlementLedgerEntryRecord
import dev.orestegabo.sequo_api.domain.settlement.SettlementSourceType
import dev.orestegabo.sequo_api.domain.store.MerchantStoreChangeRecord
import dev.orestegabo.sequo_api.domain.store.MerchantStoreRecord
import dev.orestegabo.sequo_api.domain.store.MerchantStorefrontImageChange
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
import org.springframework.context.event.EventListener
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

enum class AdminOperationsArea {
    ORDERS, DELIVERIES, LOCKERS, DASHBOARD,
    RETURNS, MERCHANTS, CATALOG, USERS, PAYMENTS, COMMISSIONS, NEGOTIATIONS, COOPERATIVES,
    BENEFITS, AUDIT, SETTINGS, NOTIFICATION_OUTBOX,
}

data class AdminOperationsChanged(val areas: List<AdminOperationsArea>, val version: Int = 1)
internal data class AdminWorkspaceDataChanged(val area: AdminOperationsArea)
internal data class AdminPartnerApplicationStatusChanged(val kind: PartnerKind)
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

    override fun onPostInsert(event: PostInsertEvent) = recordChange(event.entity, countChanged = true)
    override fun onPostUpdate(event: PostUpdateEvent) {
        val linkedProfileChanged = event.entity is User &&
            event.dirtyProperties?.any { event.persister.propertyNames[it] in LinkedProfileFields } == true
        recordChange(event.entity, countChanged = false, linkedProfileChanged = linkedProfileChanged)
    }
    override fun onPostDelete(event: PostDeleteEvent) = recordChange(event.entity, countChanged = true)

    @EventListener
    internal fun recordExplicitWrite(event: AdminWorkspaceDataChanged) {
        pendingChanges()?.areas?.add(event.area)
    }

    @EventListener
    internal fun recordPartnerStatus(event: AdminPartnerApplicationStatusChanged) {
        pendingChanges()?.partnerKinds?.add(event.kind)
    }

    private fun recordChange(entity: Any, countChanged: Boolean, linkedProfileChanged: Boolean = false) {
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
            is CustomerOrderRecord -> EnumSet.of(ORDERS, DELIVERIES, DASHBOARD, PAYMENTS)
            is MerchantSubOrder -> EnumSet.of(ORDERS, DELIVERIES, DASHBOARD)
            is CustomerOrderEventRecord, is CustomerOrderLineRecord, is OrderPricingSnapshotRecord,
            is CustomerPickupConfirmationRecord -> EnumSet.of(ORDERS)
            is MerchantCancellationRecord, is MerchantCancellationReviewRecord,
            is MerchantFulfillmentEscalationRecord -> EnumSet.of(ORDERS)
            is DeliveryMission, is CourierAvailabilityRecord -> EnumSet.of(DELIVERIES, DASHBOARD)
            is ConsolidationManifestRecord -> EnumSet.of(DELIVERIES, COOPERATIVES)
            is CourierRecord -> EnumSet.of(DELIVERIES)
            is RiderZonePreferenceRecord -> EnumSet.of(DELIVERIES)
            is DeliveryProblemResolutionRecord -> EnumSet.of(DELIVERIES, AUDIT)
            is RelayLockerRecord, is RelayLockerGridRecord, is RelayPickupCodeRecord -> EnumSet.of(LOCKERS)
            is RelayPointRecord -> EnumSet.of(DELIVERIES, LOCKERS)
            is HubOpeningHourRecord, is HubOpeningHourExceptionRecord, is HubControlDecisionRecord,
            is RelayAdministrationOperationRecord -> EnumSet.of(LOCKERS)
            is RelayParcelRecord -> EnumSet.of(DELIVERIES, LOCKERS, DASHBOARD).apply {
                if (entity.returnId != null) add(RETURNS)
            }
            is RelayCustodyEventRecord -> EnumSet.of(LOCKERS, DELIVERIES, RETURNS)
            is RelayStorageFeeAssessmentRecord -> EnumSet.of(LOCKERS, SETTINGS)
            is ReturnRequestRecord -> EnumSet.of(RETURNS, DASHBOARD)
            is MerchantPayoutAccrualRecord -> EnumSet.of(PAYMENTS, DASHBOARD)
            is DeliverySettlementRecord -> EnumSet.of(PAYMENTS, DELIVERIES)
            is RiderPayoutAccountRecord -> EnumSet.of(PAYMENTS)
            is SettlementLedgerEntryRecord -> EnumSet.of(PAYMENTS).apply {
                if (entity.courierId != null || entity.sourceType == SettlementSourceType.DeliveryMission) add(DELIVERIES)
                if (entity.sourceType == SettlementSourceType.RelayParcel) add(LOCKERS)
                if (entity.sourceType in setOf(SettlementSourceType.ReturnRequest, SettlementSourceType.Refund)) add(RETURNS)
            }
            is PaymentWebhookEventRecord -> EnumSet.of(PAYMENTS, DASHBOARD)
            is PendingPaymentCheckoutRecord, is PaymentTransactionClaimRecord,
            is KkiapayCheckoutSession -> EnumSet.of(PAYMENTS)
            is PaymentProviderConfigurationRecord -> EnumSet.of(PAYMENTS, SETTINGS)
            is MerchantCommissionOverrideRecord -> EnumSet.of(COMMISSIONS, MERCHANTS, SETTINGS, DASHBOARD)
            is MerchantCommissionAuditRecord -> EnumSet.of(COMMISSIONS, AUDIT)
            is MerchantRecord -> EnumSet.of(MERCHANTS, CATALOG, COOPERATIVES).apply {
                if (countChanged) add(DASHBOARD)
            }
            is MerchantMembership -> EnumSet.of(MERCHANTS, USERS)
            is MerchantStorefrontRecord, is MerchantStoreChangeRecord, is MerchantStoreRecord,
            is MerchantStorefrontImageChange -> EnumSet.of(MERCHANTS, CATALOG)
            is ProductRecord -> EnumSet.of(CATALOG, NEGOTIATIONS)
            is CatalogCategoryRecord, is CatalogImageRecord, is CatalogPromotionRecord,
            is ProductReferenceRecord, is ProductCustomizationGroupRecord,
            is ProductCustomizationOptionRecord, is AdminCatalogMediaChange -> EnumSet.of(CATALOG)
            is BargainingThreadRecord, is BargainingOfferRecord -> EnumSet.of(NEGOTIATIONS)
            is MerchantCooperativeRecord, is MerchantCooperativeMemberRecord -> EnumSet.of(COOPERATIVES)
            is SubscriptionPlanRecord -> EnumSet.of(BENEFITS, SETTINGS)
            is DeliveryPricingSettingsRecord -> EnumSet.of(SETTINGS)
            is User -> EnumSet.of(USERS).apply {
                if (countChanged) add(DASHBOARD)
                if (linkedProfileChanged || countChanged) {
                    if (RoleCode.COURIER in entity.roles) add(DELIVERIES)
                    if (RoleCode.RELAY_PARTNER in entity.roles) add(LOCKERS)
                    if (RoleCode.MERCHANT_OWNER in entity.roles) add(MERCHANTS)
                }
            }
            is AccountDeletionRequestRecord -> EnumSet.of(USERS, AUDIT)
            is AdminAccessChangeRecord -> EnumSet.of(USERS, MERCHANTS, AUDIT).apply {
                if (entity.domain == "USER_ACCESS") add(DELIVERIES)
            }
            is AdminEnrollmentChangeRecord -> EnumSet.of(USERS, MERCHANTS, DELIVERIES, AUDIT)
            is AdminPartyChangeRecord -> when (entity.domain) {
                "COURIER_WORKFORCE" -> EnumSet.of(DELIVERIES, AUDIT)
                "RELAY_OPERATOR" -> EnumSet.of(LOCKERS, AUDIT)
                "DELIVERY_PRICING" -> EnumSet.of(SETTINGS, AUDIT)
                else -> EnumSet.of(AUDIT)
            }
            is NotificationOutbox -> EnumSet.of(NOTIFICATION_OUTBOX, DASHBOARD)
            is ActivityJournalRecord -> if (entity.action == "POST /api/references/resolve") return else EnumSet.of(AUDIT)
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
            // Older clients reject frames containing any unknown areas. Preserve their complete
            // legacy signal even when the same transaction also changes newly covered views.
            publishAreas(areas.filter { it in LegacyAreas })
            publishAreas(areas.filterNot { it in LegacyAreas })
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

    private fun publishAreas(areas: List<AdminOperationsArea>) {
        if (areas.isNotEmpty()) publish("operations") {
            messaging.convertAndSend(AdminOperationsChangesTopic, AdminOperationsChanged(areas))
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

    private companion object {
        val LegacyAreas = EnumSet.of(ORDERS, DELIVERIES, LOCKERS, DASHBOARD)
        val LinkedProfileFields = setOf("name", "active", "status", "roles")
    }
}
