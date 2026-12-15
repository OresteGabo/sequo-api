package dev.orestegabo.sequo_api.domain.notification

import dev.orestegabo.sequo_api.domain.auth.AccountAccessPolicy
import dev.orestegabo.sequo_api.domain.auth.InMemoryRateLimiter
import dev.orestegabo.sequo_api.domain.auth.RateLimitExceededException
import dev.orestegabo.sequo_api.domain.auth.RateLimitRule
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.RoleGroups
import dev.orestegabo.sequo_api.domain.auth.hasAnyRole
import dev.orestegabo.sequo_api.domain.auth.hasRole
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException

internal const val AdminNotificationTestTitle = "Live updates test"
internal const val AdminNotificationTestBody = "This test notification was sent to your Admin inbox."

data class AdminUnreadNotifications(val unreadCount: Long, val testEnabled: Boolean)

@RestController
@RequestMapping("/api/admin/web/notifications")
class AdminNotificationsController(
    private val notifications: AdminNotificationService,
    private val accountAccess: AccountAccessPolicy,
    private val limiter: InMemoryRateLimiter,
    @Value("\${sequo.notifications.admin-test-enabled:false}") private val testEnabled: Boolean,
) {
    @GetMapping("/unread-count")
    fun unreadCount(authentication: Authentication?): ResponseEntity<AdminUnreadNotifications> {
        val operator = requireOperator(authentication)
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).varyBy(HttpHeaders.AUTHORIZATION).body(
            AdminUnreadNotifications(notifications.unreadCount(operator.name), testEnabled && operator.hasRole(RoleCode.SUPER_ADMIN)),
        )
    }

    @PostMapping("/test")
    fun sendTest(authentication: Authentication?): ResponseEntity<Void> {
        val operator = requireOperator(authentication)
        if (!testEnabled) throw ResponseStatusException(HttpStatus.NOT_FOUND)
        if (!operator.hasRole(RoleCode.SUPER_ADMIN)) throw ResponseStatusException(HttpStatus.FORBIDDEN)
        val decision = limiter.consume("admin-notification-test", operator.name, RateLimitRule(1, Duration.ofSeconds(30)))
        if (!decision.allowed) throw RateLimitExceededException(decision.retryAfterSeconds)
        notifications.sendTest(operator.name)
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build()
    }

    private fun requireOperator(authentication: Authentication?): Authentication {
        authentication ?: throw ResponseStatusException(HttpStatus.UNAUTHORIZED)
        if (!authentication.hasAnyRole(RoleGroups.AdminOnly) || !accountAccess.isAdminWebSession(authentication)) {
            throw ResponseStatusException(HttpStatus.FORBIDDEN)
        }
        return authentication
    }
}

@Service
class AdminNotificationService(
    private val messages: NotificationMessageRepository,
    private val deliveries: NotificationDeliveryRepository,
) {
    @Transactional(readOnly = true)
    fun unreadCount(userId: String): Long =
        messages.countByRecipientUserIdAndAppFamilyAndReadAtIsNullAndArchivedAtIsNull(userId, NotificationAppFamily.SEQUO_ADMIN)

    @Transactional
    fun sendTest(userId: String) {
        val now = Instant.now()
        // This self-test is completed in-app here. It never enters the provider delivery workers.
        val message = messages.save(
            NotificationMessage(
                eventId = "admin-live-update-test-${UUID.randomUUID()}",
                recipientUserId = userId,
                appFamily = NotificationAppFamily.SEQUO_ADMIN,
                eventType = NotificationEventType.ADMIN_LIVE_UPDATE_TEST,
                severity = NotificationSeverity.INFO,
                title = AdminNotificationTestTitle,
                body = AdminNotificationTestBody,
                createdAt = now,
            ),
        )
        deliveries.save(
            NotificationDelivery(
                messageId = requireNotNull(message.id),
                channel = NotificationChannel.IN_APP,
                targetRef = "user:$userId",
                status = NotificationDeliveryStatus.SENT,
                sentAt = now,
                createdAt = now,
            ),
        )
    }
}
