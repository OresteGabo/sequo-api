package dev.orestegabo.sequo_api.domain.notification

import jakarta.persistence.LockModeType
import java.time.Instant
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param

data class DeviceRegistrationActivity(
    val platform: NotificationPlatform,
    val appVersion: String?,
    val lastRegisteredAt: Instant?,
)

interface DeviceFcmTokenRepository : JpaRepository<DeviceFcmToken, String> {
    fun findByFcmTokenHash(fcmTokenHash: String): DeviceFcmToken?

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select token from DeviceFcmToken token where token.fcmTokenHash = :hash")
    fun lockByTokenHash(hash: String): DeviceFcmToken?

    @Modifying
    @Query("""
        update DeviceFcmToken token
        set token.status = :revoked, token.revokedAt = :at, token.updatedAt = :at, token.version = token.version + 1
        where token.userId = :userId and token.status = :active
    """)
    fun revokeAllForUser(userId: String, at: Instant, active: DeviceFcmTokenStatus, revoked: DeviceFcmTokenStatus): Int

    @Modifying
    @Query("""
        update DeviceFcmToken token
        set token.status = :revoked, token.revokedAt = :at, token.updatedAt = :at, token.version = token.version + 1
        where token.userId = :userId and token.appFamily = :family and token.status = :active
    """)
    fun revokeActiveForFamily(userId: String, family: NotificationAppFamily, at: Instant, active: DeviceFcmTokenStatus, revoked: DeviceFcmTokenStatus): Int

    @Modifying
    @Query("""
        update DeviceFcmToken token
        set token.status = :revoked, token.revokedAt = :at, token.updatedAt = :at, token.version = token.version + 1
        where token.userId = :userId and token.deviceId = :deviceId
          and token.appFamily in :families and token.status = :active
    """)
    fun revokeActiveForInstallation(
        userId: String,
        deviceId: String,
        families: Set<NotificationAppFamily>,
        at: Instant,
        active: DeviceFcmTokenStatus,
        revoked: DeviceFcmTokenStatus,
    ): Int

    fun findFirstByUserIdAndDeviceIdAndAppFamilyAndStatus(
        userId: String,
        deviceId: String,
        appFamily: NotificationAppFamily,
        status: DeviceFcmTokenStatus,
    ): DeviceFcmToken?

    fun findByUserIdAndAppFamilyAndStatus(
        userId: String,
        appFamily: NotificationAppFamily,
        status: DeviceFcmTokenStatus,
    ): List<DeviceFcmToken>

    @Query("""
        select new dev.orestegabo.sequo_api.domain.notification.DeviceRegistrationActivity(
            token.platform, token.appVersion, token.lastSeenAt
        )
        from DeviceFcmToken token
        where token.userId = :userId and token.appFamily = :appFamily and token.status = :status
        order by token.lastSeenAt desc nulls last, token.createdAt desc, token.id asc
    """)
    fun findRegistrationActivity(
        userId: String,
        appFamily: NotificationAppFamily,
        status: DeviceFcmTokenStatus,
        pageable: Pageable,
    ): List<DeviceRegistrationActivity>

    fun deleteByStatusInAndUpdatedAtBefore(statuses: Collection<DeviceFcmTokenStatus>, updatedAt: Instant): Int
}

interface NotificationPreferenceRepository : JpaRepository<NotificationPreference, String> {
    fun findByUserIdAndAppFamilyAndEventType(
        userId: String,
        appFamily: NotificationAppFamily,
        eventType: NotificationPreferenceEventType,
    ): NotificationPreference?
}

interface NotificationMessageRepository : JpaRepository<NotificationMessage, String> {
    fun findByEventIdAndRecipientUserIdAndAppFamilyAndEventType(
        eventId: String,
        recipientUserId: String,
        appFamily: NotificationAppFamily,
        eventType: NotificationEventType,
    ): NotificationMessage?

    fun findByRecipientUserIdOrderByCreatedAtDesc(recipientUserId: String): List<NotificationMessage>

    fun findByIdAndRecipientUserId(id: String, recipientUserId: String): NotificationMessage?

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select message from NotificationMessage message where message.id = :id and message.recipientUserId = :recipientUserId")
    fun lockOwnedMessage(id: String, recipientUserId: String): NotificationMessage?

    @Modifying
    @Query("""
        update NotificationMessage message
        set message.readAt = :at
        where message.recipientUserId = :recipientUserId
          and message.appFamily = dev.orestegabo.sequo_api.domain.notification.NotificationAppFamily.SEQUO_RIDER
          and message.readAt is null and message.archivedAt is null
    """)
    fun markAllUnreadRiderMessagesRead(recipientUserId: String, at: Instant): Int

    fun countByRecipientUserIdAndAppFamilyAndReadAtIsNullAndArchivedAtIsNull(
        recipientUserId: String,
        appFamily: NotificationAppFamily,
    ): Long
}

interface NotificationDeliveryRepository : JpaRepository<NotificationDelivery, String> {
    fun findByMessageId(messageId: String): List<NotificationDelivery>

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select delivery from NotificationDelivery delivery where delivery.id = :id")
    fun lockForProviderSend(id: String): NotificationDelivery?

    @Query(
        """
        select d
        from NotificationDelivery d
        where d.channel in :channels
          and d.status in :statuses
          and (d.nextAttemptAt is null or d.nextAttemptAt <= :now)
        order by d.updatedAt asc
        """
    )
    fun findReadyProviderDeliveries(
        @Param("channels") channels: Collection<NotificationChannel>,
        @Param("statuses") statuses: Collection<NotificationDeliveryStatus>,
        @Param("now") now: Instant,
        pageable: Pageable,
    ): List<NotificationDelivery>
}

interface NotificationOutboxRepository : JpaRepository<NotificationOutbox, String> {
    fun findByEventId(eventId: String): NotificationOutbox?

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select event from NotificationOutbox event where event.eventId = :eventId")
    fun lockByEventId(eventId: String): NotificationOutbox?
    fun countByStatusIn(statuses: Collection<NotificationOutboxStatus>): Long
    fun findTop20ByStatusInOrderByUpdatedAtAsc(statuses: Collection<NotificationOutboxStatus>): List<NotificationOutbox>

    @Query(
        """
        select event
        from NotificationOutbox event
        where event.status in :statuses
          and (event.nextAttemptAt is null or event.nextAttemptAt <= :now)
          and (event.lockedUntil is null or event.lockedUntil <= :now)
        order by event.updatedAt asc, event.eventId asc
        """
    )
    fun findReady(
        @Param("statuses") statuses: Collection<NotificationOutboxStatus>,
        @Param("now") now: Instant,
        pageable: Pageable,
    ): List<NotificationOutbox>
}
