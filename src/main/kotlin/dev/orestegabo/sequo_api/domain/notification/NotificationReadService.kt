package dev.orestegabo.sequo_api.domain.notification

import dev.orestegabo.sequo_api.domain.auth.MerchantMembershipRepository
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException
import java.time.Instant

data class NotificationInboxQuery(
    val userId: String,
    val includeArchived: Boolean = false,
    val limit: Int = 50,
    val merchantId: String? = null,
    val appFamily: NotificationAppFamily? = null,
) {
    init {
        require(userId.isNotBlank()) { "userId cannot be blank." }
        require(limit in 1..100) { "limit must be between 1 and 100." }
    }
}

@Service
class NotificationReadService(
    private val messageRepository: NotificationMessageRepository,
    private val deliveryRepository: NotificationDeliveryRepository,
    private val memberships: MerchantMembershipRepository,
    private val merchantAudience: MerchantNotificationAudience,
) {
    @Transactional(readOnly = true)
    fun listInbox(query: NotificationInboxQuery): List<NotificationMessageSnapshot> {
        requireCurrentMembership(query.userId, query.merchantId)
        return messageRepository.findByRecipientUserIdOrderByCreatedAtDesc(query.userId)
            .asSequence()
            .filter { query.appFamily == null || it.appFamily == query.appFamily }
            .filter { (query.includeArchived || it.archivedAt == null) && visibleIn(it, query.merchantId) }
            .take(query.limit)
            .map { snapshot(it, query.merchantId) }
            .toList()
    }

    @Transactional(readOnly = true)
    fun get(userId: String, messageId: String, merchantId: String?, appFamily: NotificationAppFamily?): NotificationMessageSnapshot? =
        findOwned(userId, messageId, merchantId)
            ?.takeIf { it.archivedAt == null && (appFamily == null || it.appFamily == appFamily) }
            ?.let { snapshot(it, merchantId) }

    @Transactional
    fun markRead(userId: String, messageId: String, at: Instant = Instant.now(), merchantId: String? = null): NotificationMessageSnapshot? =
        findOwned(userId, messageId, merchantId, lockForWrite = true)?.also { message ->
            if (message.readAt == null) message.readAt = at
        }?.let { snapshot(it, merchantId) }

    @Transactional
    fun markAllRiderMessagesRead(userId: String, at: Instant = Instant.now()) {
        require(userId.isNotBlank()) { "userId cannot be blank." }
        messageRepository.markAllUnreadRiderMessagesRead(userId, at)
    }

    @Transactional
    fun archive(userId: String, messageId: String, at: Instant = Instant.now(), merchantId: String? = null): NotificationMessageSnapshot? =
        findOwned(userId, messageId, merchantId, lockForWrite = true)?.also { message ->
            if (message.readAt == null) message.readAt = at
            if (message.archivedAt == null) message.archivedAt = at
        }?.let { snapshot(it, merchantId) }

    @Transactional
    fun unarchive(userId: String, messageId: String, merchantId: String? = null): NotificationMessageSnapshot? =
        findOwned(userId, messageId, merchantId, lockForWrite = true)?.also { it.archivedAt = null }?.let { snapshot(it, merchantId) }

    private fun findOwned(userId: String, messageId: String, merchantId: String?, lockForWrite: Boolean = false): NotificationMessage? {
        require(userId.isNotBlank()) { "userId cannot be blank." }
        require(messageId.isNotBlank()) { "messageId cannot be blank." }
        requireCurrentMembership(userId, merchantId)
        // Per-message writes share the bulk update's row locks so neither can overwrite a committed read timestamp.
        val message = if (lockForWrite) messageRepository.lockOwnedMessage(messageId, userId)
            else messageRepository.findByIdAndRecipientUserId(messageId, userId)
        return message?.takeIf { visibleIn(it, merchantId) }
    }

    private fun requireCurrentMembership(userId: String, merchantId: String?) {
        if (merchantId != null && !memberships.existsByUserIdAndMerchantIdAndActiveTrue(userId, merchantId)) {
            throw ResponseStatusException(HttpStatus.FORBIDDEN)
        }
    }

    private fun visibleIn(message: NotificationMessage, merchantId: String?): Boolean {
        val isMerchant = message.appFamily == NotificationAppFamily.SEQUO_MERCHANT
        if (merchantId == null) return !isMerchant
        if (!isMerchant) return false

        return merchantAudience.scope(message.payload, message.actionUrl)?.merchantId == merchantId
    }

    private fun snapshot(message: NotificationMessage, merchantId: String?): NotificationMessageSnapshot =
        message.toInboxSnapshot(deliveryRepository.findByMessageId(requireNotNull(message.id))).copy(merchantId = merchantId)

}

private fun NotificationMessage.toInboxSnapshot(deliveries: List<NotificationDelivery>): NotificationMessageSnapshot =
    NotificationMessageSnapshot(
        id = requireNotNull(id),
        eventId = eventId,
        recipientUserId = recipientUserId,
        appFamily = appFamily,
        eventType = eventType,
        severity = severity,
        title = title,
        body = body,
        actionUrl = actionUrl,
        payload = NotificationPayloadPolicy.forRecipient(payload, appFamily, eventType),
        readAt = readAt,
        archivedAt = archivedAt,
        createdAt = createdAt,
        deliveries = deliveries.map {
            NotificationDeliverySnapshot(
                id = requireNotNull(it.id),
                messageId = it.messageId,
                channel = it.channel,
                targetRef = it.targetRef,
                status = it.status,
                attemptCount = it.attemptCount,
                sentAt = it.sentAt,
            )
        },
        smsSuppressedReason = null,
    )
