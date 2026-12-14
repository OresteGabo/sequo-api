package dev.orestegabo.sequo_api.domain.hub

import dev.orestegabo.sequo_api.domain.notification.NotificationAppFamily
import dev.orestegabo.sequo_api.domain.relay.RelayParcelStatus
import jakarta.persistence.LockModeType
import java.time.DayOfWeek
import java.time.LocalDate
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query

interface RelayLockerRepository : JpaRepository<RelayLockerRecord, String> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select l from RelayLockerRecord l where l.id = :id")
    fun lockForDeposit(id: String): RelayLockerRecord?

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select l from RelayLockerRecord l where l.relayPointId = :relayPointId and l.lockerCode = :lockerCode")
    fun lockForSiteDeposit(relayPointId: String, lockerCode: String): RelayLockerRecord?

    fun findByRelayPointId(relayPointId: String): List<RelayLockerRecord>

    @Query("""
        select count(l) from RelayLockerRecord l
        where l.relayPointId = :relayPointId and l.status = :status and l.adminBlocked = false
        and exists (
            select g.id from RelayLockerGridRecord g
            where g.id = l.relayLockerGridId and g.relayPointId = l.relayPointId and g.active = true
        )
        and not exists (
            select p.id from RelayParcelRecord p
            where p.lockerId = l.id and p.status in :custodyStatuses
        )
    """)
    fun countDepositReady(
        relayPointId: String,
        status: HubLockerStatus,
        custodyStatuses: Collection<RelayParcelStatus>,
    ): Long
}

interface RelayLockerGridRepository : JpaRepository<RelayLockerGridRecord, String> {
    fun findByRelayPointId(relayPointId: String): List<RelayLockerGridRecord>

    fun existsByIdAndRelayPointIdAndActiveTrue(id: String, relayPointId: String): Boolean
}

interface HubOpeningHourRepository : JpaRepository<HubOpeningHourRecord, String> {
    fun findByRelayPointIdAndDayOfWeek(relayPointId: String, dayOfWeek: DayOfWeek): HubOpeningHourRecord?

    fun findByRelayPointIdOrderByDayOfWeekAsc(relayPointId: String): List<HubOpeningHourRecord>

    fun deleteByRelayPointId(relayPointId: String)
}

interface HubOpeningHourExceptionRepository : JpaRepository<HubOpeningHourExceptionRecord, String> {
    fun findByRelayPointIdAndExceptionDate(relayPointId: String, exceptionDate: LocalDate): HubOpeningHourExceptionRecord?

    fun findByRelayPointIdOrderByExceptionDateAsc(relayPointId: String): List<HubOpeningHourExceptionRecord>

    fun deleteByRelayPointId(relayPointId: String)
}

interface AccountDeletionRequestRepository : JpaRepository<AccountDeletionRequestRecord, String> {
    fun findByStatus(status: AccountDeletionRequestStatus, page: Pageable): List<AccountDeletionRequestRecord>

    fun existsByUserIdAndStatusInAndAccessRevocationDeferredFalse(
        userId: String,
        statuses: Collection<AccountDeletionRequestStatus>,
    ): Boolean

    fun findFirstByUserIdAndStatusInOrderByRequestedAtDesc(
        userId: String,
        statuses: Collection<AccountDeletionRequestStatus>,
    ): AccountDeletionRequestRecord?
}

internal val activeAccountDeletionStatuses = setOf(
    AccountDeletionRequestStatus.REQUESTED,
    AccountDeletionRequestStatus.UNDER_REVIEW,
    AccountDeletionRequestStatus.APPROVED,
)

private val accessBlockingDeletionStatuses = activeAccountDeletionStatuses + AccountDeletionRequestStatus.COMPLETED

internal fun AccountDeletionRequestRepository.blocksAccountAccess(userId: String): Boolean =
    existsByUserIdAndStatusInAndAccessRevocationDeferredFalse(userId, accessBlockingDeletionStatuses)

interface HubControlDecisionRepository : JpaRepository<HubControlDecisionRecord, String> {
    fun findByRelayPointIdAndIdempotencyKey(
        relayPointId: String,
        idempotencyKey: String,
    ): HubControlDecisionRecord?

    fun findByRelayPointIdOrderByCreatedAtDesc(
        relayPointId: String,
        pageable: Pageable,
    ): List<HubControlDecisionRecord>

    fun findByRelayPointIdAndTargetOrderByCreatedAtDesc(
        relayPointId: String,
        target: HubControlTarget,
        pageable: Pageable,
    ): List<HubControlDecisionRecord>
}

interface UserAppPreferenceRepository : JpaRepository<UserAppPreferenceRecord, String> {
    fun findByUserIdAndAppFamily(userId: String, appFamily: NotificationAppFamily): UserAppPreferenceRecord?
}
