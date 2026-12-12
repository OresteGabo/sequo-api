package dev.orestegabo.sequo_api.domain.auth

import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.time.Instant

enum class AdminAuthAuditEventType {
    LOGIN_REQUEST_CREATED,
    LOGIN_REQUEST_APPROVAL_CODE_REJECTED,
    LOGIN_REQUEST_APPROVED,
    LOGIN_REQUEST_REJECTED,
    LOGIN_REQUEST_EXPIRED,
    LOGIN_REQUEST_EXCHANGED,
    APPLE_OWNER_LINK_STARTED,
    APPLE_OWNER_LINK_COMPLETED,
    EMAIL_OTP_REQUESTED,
    EMAIL_OTP_DELIVERY_FAILED,
    EMAIL_OTP_VERIFIED,
    SOCIAL_LOGIN_SUCCEEDED,
    SOCIAL_LOGIN_FAILED,
    LOCAL_DEVELOPMENT_SESSION_CREATED,
}

data class AdminAuthAuditEvent(
    val type: AdminAuthAuditEventType,
    val occurredAt: Instant = Instant.now(),
    val userId: String? = null,
    val requestId: String? = null,
    val clientType: AppSource = AppSource.SEQUO_ADMIN,
    val provider: AuthProvider? = null,
)

interface AdminAuthAuditService {
    fun record(event: AdminAuthAuditEvent)
}

@Service
class PersistentAdminAuthAuditService(
    private val journal: dev.orestegabo.sequo_api.domain.admin.ActivityJournalWriter,
) : AdminAuthAuditService {
    private val logger = LoggerFactory.getLogger(PersistentAdminAuthAuditService::class.java)

    override fun record(event: AdminAuthAuditEvent) {
        journal.append(dev.orestegabo.sequo_api.domain.admin.ActivityJournalRecord(
            operationId = event.requestId ?: java.util.UUID.randomUUID().toString(),
            phase = "AUTH_EVENT", actorUserId = event.userId,
            action = "ADMIN_AUTH ${event.type}",
            targetReference = event.requestId?.let { "requestId=$it" } ?: "",
            createdAt = event.occurredAt,
        ))
        logger.info(
            "Admin auth audit event type={} occurredAt={} userId={} requestId={} clientType={} provider={}",
            event.type,
            event.occurredAt,
            event.userId,
            event.requestId,
            event.clientType,
            event.provider,
        )
    }
}

