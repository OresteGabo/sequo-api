package dev.orestegabo.sequo_api.domain.notification

import dev.orestegabo.sequo_api.domain.auth.AccountAccessPolicy
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import org.springframework.data.domain.PageRequest
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

data class NotificationProviderSendCommand(
    val deliveryId: String,
    val channel: NotificationChannel,
    val targetRef: String,
    val title: String,
    val body: String,
    val actionUrl: String?,
    val payload: String?,
    val notificationId: String? = null,
    val installation: DeviceFcmToken? = null,
    val expiresAt: Instant? = null,
)

sealed class NotificationProviderSendResult {
    data class Sent(val providerReference: String) : NotificationProviderSendResult()
    data class RetryableFailure(
        val failureCode: String,
        val failureMessage: String,
        val retryAfter: Duration = Duration.ofMinutes(5),
    ) : NotificationProviderSendResult()
    data class FinalFailure(
        val failureCode: String,
        val failureMessage: String,
    ) : NotificationProviderSendResult()
}

interface FcmNotificationSender {
    fun send(command: NotificationProviderSendCommand): NotificationProviderSendResult
}

interface SmsNotificationSender {
    fun send(command: NotificationProviderSendCommand): NotificationProviderSendResult
}

data class NotificationProviderDeliveryResult(
    val deliveryId: String,
    val status: NotificationDeliveryStatus,
    val providerReference: String?,
    val failureCode: String?,
    val nextAttemptAt: Instant?,
)

interface NotificationProviderDeliveryServiceContract {
    fun listReady(limit: Int = 50, now: Instant = Instant.now()): List<NotificationProviderDeliveryResult>
    fun send(deliveryId: String, now: Instant = Instant.now()): NotificationProviderDeliveryResult?
}

@Service
class NotificationProviderDeliveryService(
    private val deliveryRepository: NotificationDeliveryRepository,
    private val messageRepository: NotificationMessageRepository,
    private val fcmSender: FcmNotificationSender,
    private val smsSender: SmsNotificationSender,
    private val accountAccess: AccountAccessPolicy,
    private val merchantAudience: MerchantNotificationAudience,
    private val deviceTokens: DeviceTokenService,
    private val preferences: NotificationPreferenceService,
    private val channelPolicy: NotificationChannelPolicy,
) : NotificationProviderDeliveryServiceContract {
    @Transactional(readOnly = true)
    override fun listReady(limit: Int, now: Instant): List<NotificationProviderDeliveryResult> {
        require(limit in 1..200) { "limit must be between 1 and 200." }
        return deliveryRepository.findReadyProviderDeliveries(
            channels = listOf(NotificationChannel.FCM, NotificationChannel.SMS),
            statuses = listOf(NotificationDeliveryStatus.PENDING, NotificationDeliveryStatus.FAILED_RETRYABLE),
            now = now,
            pageable = PageRequest.of(0, limit),
        ).map { it.toProviderResult() }
    }

    @Transactional
    override fun send(deliveryId: String, now: Instant): NotificationProviderDeliveryResult? {
        require(deliveryId.isNotBlank()) { "deliveryId cannot be blank." }
        val delivery = deliveryRepository.lockForProviderSend(deliveryId) ?: return null
        if (delivery.status !in setOf(NotificationDeliveryStatus.PENDING, NotificationDeliveryStatus.FAILED_RETRYABLE) ||
            delivery.nextAttemptAt?.isAfter(now) == true) {
            return delivery.toProviderResult()
        }
        val message = messageRepository.findById(delivery.messageId).orElse(null) ?: return null
        if (!accountAccess.canAuthenticate(message.recipientUserId)) {
            delivery.applyProviderResult(
                NotificationProviderSendResult.FinalFailure(
                    failureCode = "recipient_account_unavailable",
                    failureMessage = "The recipient account is unavailable.",
                ),
                now,
            )
            return deliveryRepository.save(delivery).toProviderResult()
        }
        val command = if (delivery.channel == NotificationChannel.FCM && message.appFamily == NotificationAppFamily.SEQUO_MERCHANT) {
            if (message.archivedAt != null) return skip(delivery, "merchant_notice_unavailable", now)
            val scope = merchantAudience.scope(message.payload, message.actionUrl)
                ?: return skip(delivery, "merchant_notice_unavailable", now)
            val token = deviceTokens.merchantDeliveryToken(message.recipientUserId, scope.merchantId, delivery.targetRef, now)
                ?: return skip(delivery, "merchant_push_target_unavailable", now)
            val expiry = if (message.eventType == NotificationEventType.ORDER_CREATED) {
                merchantAudience.incomingDeadline(scope, now) ?: return skip(delivery, "merchant_notice_expired", now)
            } else null
            val preference = preferences.resolve(message.recipientUserId, message.appFamily, message.eventType)
            val quiet = token.timezone?.let { timezone ->
                runCatching { preference.isQuietAt(now.atZone(ZoneId.of(timezone)).toLocalTime()) }.getOrDefault(false)
            } ?: false
            val plan = channelPolicy.plan(NotificationChannelRequest(message.eventType, message.severity,
                activeWebSocketSessions = 0, activeFcmTokenCount = 1, pushEnabled = preference.pushEnabled, quietHoursActive = quiet))
            if (NotificationChannel.FCM !in plan.channels) return skip(delivery, "merchant_push_disabled", now)
            NotificationProviderSendCommand(
                deliveryId = deliveryId, channel = delivery.channel, targetRef = delivery.targetRef,
                title = "Sequo Vendor",
                body = merchantPushBody(token.locale),
                actionUrl = null, payload = null, notificationId = message.id, installation = token, expiresAt = expiry,
            )
        } else NotificationProviderSendCommand(
            deliveryId = deliveryId, channel = delivery.channel, targetRef = delivery.targetRef,
            title = message.title, body = message.body, actionUrl = message.actionUrl,
            payload = NotificationPayloadPolicy.forRecipient(message.payload, message.appFamily, message.eventType),
        )

        delivery.status = NotificationDeliveryStatus.PROCESSING
        delivery.attemptCount += 1
        delivery.updatedAt = now
        val result = senderFor(delivery.channel).send(command)
        delivery.applyProviderResult(result, now)
        return deliveryRepository.save(delivery).toProviderResult()
    }

    private fun skip(delivery: NotificationDelivery, code: String, now: Instant): NotificationProviderDeliveryResult {
        delivery.applyProviderResult(NotificationProviderSendResult.FinalFailure(code, "The merchant update is unavailable for this installation."), now)
        return deliveryRepository.save(delivery).toProviderResult()
    }

    private fun senderFor(channel: NotificationChannel): NotificationProviderSender =
        when (channel) {
            NotificationChannel.FCM -> NotificationProviderSender { fcmSender.send(it) }
            NotificationChannel.SMS -> NotificationProviderSender { smsSender.send(it) }
            else -> NotificationProviderSender {
                NotificationProviderSendResult.FinalFailure(
                    failureCode = "unsupported_provider_channel",
                    failureMessage = "Provider delivery is not supported for $channel.",
                )
            }
        }
}

@Component
class PendingSmsNotificationSender : SmsNotificationSender {
    override fun send(command: NotificationProviderSendCommand): NotificationProviderSendResult =
        NotificationProviderSendResult.RetryableFailure(
            failureCode = "sms_provider_not_configured",
            failureMessage = "SMS provider is not configured yet.",
        )
}

private fun interface NotificationProviderSender {
    fun send(command: NotificationProviderSendCommand): NotificationProviderSendResult
}

private fun NotificationDelivery.applyProviderResult(
    result: NotificationProviderSendResult,
    now: Instant,
) {
    when (result) {
        is NotificationProviderSendResult.Sent -> {
            status = NotificationDeliveryStatus.SENT
            providerReference = result.providerReference
            failureCode = null
            failureMessage = null
            nextAttemptAt = null
            sentAt = now
        }
        is NotificationProviderSendResult.RetryableFailure -> {
            status = NotificationDeliveryStatus.FAILED_RETRYABLE
            failureCode = result.failureCode
            failureMessage = result.failureMessage.take(500)
            val maximumDelay = Duration.ofHours(1)
            val initialDelay = result.retryAfter.coerceIn(Duration.ofSeconds(1), maximumDelay)
            val multiplier = 1L shl (attemptCount.coerceIn(1, 13) - 1)
            nextAttemptAt = now.plus(initialDelay.multipliedBy(multiplier).coerceAtMost(maximumDelay))
        }
        is NotificationProviderSendResult.FinalFailure -> {
            status = NotificationDeliveryStatus.FAILED_FINAL
            failureCode = result.failureCode
            failureMessage = result.failureMessage.take(500)
            nextAttemptAt = null
        }
    }
    updatedAt = now
}

private fun NotificationDelivery.toProviderResult(): NotificationProviderDeliveryResult =
    NotificationProviderDeliveryResult(
        deliveryId = requireNotNull(id),
        status = status,
        providerReference = providerReference,
        failureCode = failureCode,
        nextAttemptAt = nextAttemptAt,
    )
