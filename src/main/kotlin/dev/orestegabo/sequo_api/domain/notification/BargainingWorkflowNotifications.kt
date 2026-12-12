package dev.orestegabo.sequo_api.domain.notification

import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.auth.AccountAccessPolicy
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import dev.orestegabo.sequo_api.domain.commerce.BargainingOfferRecord
import dev.orestegabo.sequo_api.domain.commerce.BargainingOfferRepository
import dev.orestegabo.sequo_api.domain.commerce.BargainingOfferType
import dev.orestegabo.sequo_api.domain.commerce.BargainingThreadRepository
import dev.orestegabo.sequo_api.domain.delivery.MerchantOrderNotificationRecipients
import java.time.Instant
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

@Service
class BargainingWorkflowNotifications(
    private val outbox: NotificationOutboxService,
    private val offers: BargainingOfferRepository,
    private val threads: BargainingThreadRepository,
    private val merchantMembers: MerchantOrderNotificationRecipients,
    private val users: UserRepository,
    private val accountAccess: AccountAccessPolicy,
    private val routing: NotificationRoutingService,
    private val dispatchService: NotificationDispatchService,
    private val presence: WebSocketPresenceService,
) {
    private val json = ObjectMapper()

    @Transactional(propagation = Propagation.MANDATORY)
    fun enqueue(offer: BargainingOfferRecord) {
        val eventType = offer.notificationType() ?: return
        outbox.enqueue(EnqueueNotificationEventCommand(eventId(offer.id), eventType, AggregateType, offer.id))
    }

    internal fun dispatch(event: NotificationOutboxSnapshot, at: Instant): Int {
        val offer = offers.findById(event.aggregateId).orElse(null) ?: return 0
        val type = offer.notificationType() ?: return 0
        require(event.eventType == type && event.eventId == eventId(offer.id))
        val thread = threads.findById(offer.threadId).orElse(null) ?: return 0
        val customer = users.findById(thread.customerId).orElse(null)
            ?.takeIf { RoleCode.CUSTOMER in it.roles && accountAccess.canAuthenticate(it) }
        val members = if (type == NotificationEventType.BARGAINING_COUNTERED) emptySet() else {
            merchantMembers.users(thread.merchantId).filterTo(mutableSetOf(), accountAccess::canAuthenticate)
        }
        val recipients = routing.route(type, NotificationRoutingContext(customer?.id, members))
        val notice = when (type) {
            NotificationEventType.BARGAINING_PROPOSAL_CREATED ->
                Notice("Nouvelle proposition de prix", "Un client a proposé un prix. Ouvrez la négociation pour répondre.")
            NotificationEventType.BARGAINING_COUNTERED ->
                Notice("Contre-proposition reçue", "Le vendeur a proposé un autre prix. Ouvrez la négociation pour répondre.")
            else -> Notice("Prix négocié accepté", "Ouvrez la négociation pour consulter l’accord.")
        }
        val context = mapOf("threadId" to thread.id, "productId" to thread.productId)
        recipients.forEach { recipient ->
            val merchant = recipient.appFamily == NotificationAppFamily.SEQUO_MERCHANT
            dispatchService.createMessageAndPlanDeliveries(
                command = CreateNotificationCommand(
                    eventId = event.eventId,
                    recipientUserId = recipient.userId,
                    appFamily = recipient.appFamily,
                    eventType = type,
                    severity = if (type == NotificationEventType.BARGAINING_ACCEPTED) NotificationSeverity.INFO else NotificationSeverity.ACTION_REQUIRED,
                    title = notice.title,
                    body = notice.body,
                    actionUrl = if (merchant) "sequo://merchant/bargaining/threads/${thread.id}" else "sequo://bargaining/threads/${thread.id}",
                    payload = json.writeValueAsString(if (merchant) context + ("merchantId" to thread.merchantId) else context),
                ),
                context = NotificationDeliveryContext(
                    activeWebSocketSessions = presence.activeSessionCount(recipient.userId, recipient.appFamily),
                ),
                occurredAt = at,
            )
        }
        return recipients.size
    }

    private fun BargainingOfferRecord.notificationType(): NotificationEventType? = when (offerType) {
        BargainingOfferType.OFFER -> NotificationEventType.BARGAINING_PROPOSAL_CREATED
        BargainingOfferType.COUNTER_OFFER -> NotificationEventType.BARGAINING_COUNTERED
        BargainingOfferType.ACCEPT -> NotificationEventType.BARGAINING_ACCEPTED
        else -> null
    }

    private fun eventId(offerId: String): String = "bargaining:$offerId"

    private data class Notice(val title: String, val body: String)

    internal companion object {
        const val AggregateType = "BARGAINING_OFFER"
    }
}
