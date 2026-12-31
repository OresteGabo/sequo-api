package dev.orestegabo.sequo_api.domain.hub

import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.domain.admin.AccountAccessContinuity
import dev.orestegabo.sequo_api.domain.admin.AdminAccessScopeRepository
import dev.orestegabo.sequo_api.domain.admin.AdminPartyConflict
import dev.orestegabo.sequo_api.domain.auth.AccountAccessPolicy
import dev.orestegabo.sequo_api.domain.auth.AccountAccessRevocation
import dev.orestegabo.sequo_api.domain.auth.AppleAccountAuthorizations
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.User
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import dev.orestegabo.sequo_api.domain.auth.UserStatus
import dev.orestegabo.sequo_api.domain.hub.AccountDeletionRequestStatus.*
import dev.orestegabo.sequo_api.domain.notification.DeviceTokenService
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EntityManager
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException

@Entity
@Table(name = "account_deletion_reviews")
class AccountDeletionReview(
    @Id val id: String = UUID.randomUUID().toString(),
    @Column(name = "request_id", nullable = false) val requestId: String,
    @Column(name = "actor_user_id", nullable = false) val actorUserId: String,
    @Enumerated(EnumType.STRING)
    @Column(name = "previous_status", nullable = false, length = 64) val previousStatus: AccountDeletionRequestStatus,
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 64) val status: AccountDeletionRequestStatus,
    @Column(nullable = false, length = 1000) val reason: String,
    @Column(name = "completion_evidence") val completionEvidence: String?,
    @Column(name = "idempotency_key", nullable = false, unique = true, length = 128) val idempotencyKey: String,
    @Column(name = "occurred_at", nullable = false) val occurredAt: Instant,
)

interface AccountDeletionReviewRepository : JpaRepository<AccountDeletionReview, String> {
    fun findByIdempotencyKey(idempotencyKey: String): AccountDeletionReview?
    fun findByRequestIdOrderByOccurredAtAscIdAsc(requestId: String): List<AccountDeletionReview>
}

data class AccountDeletionReviewRequest(
    val status: AccountDeletionRequestStatus?,
    val expectedStatus: AccountDeletionRequestStatus?,
    val reason: String?,
    val idempotencyKey: String?,
    val completionEvidence: String? = null,
)

data class AccountDeletionReviewResult(
    val request: AccountDeletionRequestRecord,
    val history: List<AccountDeletionReview>,
)

@Service
class AccountDeletionService(
    private val requests: AccountDeletionRequestRepository,
    private val reviews: AccountDeletionReviewRepository,
    private val scopes: AdminAccessScopeRepository,
    private val continuity: AccountAccessContinuity,
    private val access: AccountAccessPolicy,
    private val users: UserRepository,
    private val accessRevocation: AccountAccessRevocation,
    private val deviceTokens: DeviceTokenService,
    private val entityManager: EntityManager,
    private val appleAuthorizations: AppleAccountAuthorizations,
) {
    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun request(command: AccountDeletionRequestCommand, occurredAt: Instant): AccountDeletionRequestSnapshot {
        require(command.confirmation == "DELETE_MY_ACCOUNT") { "confirmation must be DELETE_MY_ACCOUNT." }
        lockAdministration()
        val user = users.lockCheckoutOwner(command.userId) ?: throw ResponseStatusException(HttpStatus.UNAUTHORIZED)
        entityManager.refresh(user)
        val existing = requests.findFirstByUserIdAndStatusInOrderByRequestedAtDesc(command.userId, activeAccountDeletionStatuses)
        val record = existing ?: requests.save(
            AccountDeletionRequestRecord(
                userId = command.userId,
                reason = command.reason,
                confirmation = command.confirmation,
                requestedAt = occurredAt,
                accessRevocationDeferred = continuity.blockingDeletion(user) != null,
            ),
        )
        if (!record.accessRevocationDeferred && (existing == null || user.active || user.status.canAuthenticate() || user.authorizationVersion == null)) {
            revokeAccess(user, occurredAt)
        }
        return AccountDeletionRequestSnapshot(
            requireNotNull(record.id), record.userId, record.status, record.requestedAt, record.accessRevocationDeferred,
        )
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun detail(requestId: String, includeHistory: Boolean): AccountDeletionReviewResult? =
        requests.findById(requestId).orElse(null)?.let {
            if (includeHistory) reviewedRequest(it) else AccountDeletionReviewResult(it, emptyList())
        }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun review(requestId: String, actorId: String, input: AccountDeletionReviewRequest): AccountDeletionReviewResult {
        lockAdministration()
        val actor = users.lockCheckoutOwner(actorId) ?: throw ResponseStatusException(HttpStatus.FORBIDDEN)
        entityManager.refresh(actor)
        if (RoleCode.SUPER_ADMIN !in actor.roles || !access.canAuthenticate(actor)) throw ResponseStatusException(HttpStatus.FORBIDDEN)

        val record = requests.findById(requestId).orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND) }
        if (record.userId == actorId) {
            throw AdminPartyConflict("deletion_self_review_denied", "A different Owner must review this request.")
        }
        val status = requireNotNull(input.status) { "status is required." }
        val expected = requireNotNull(input.expectedStatus) { "expectedStatus is required." }
        val reason = ApiInputPolicy.requiredLongText(input.reason.orEmpty(), "reason", 1000)
        val key = ApiInputPolicy.requiredIdempotencyKey(input.idempotencyKey.orEmpty())
        val evidence = if (status == COMPLETED) {
            ApiInputPolicy.requiredShortText(input.completionEvidence.orEmpty(), "completionEvidence", 255)
        } else {
            require(input.completionEvidence.isNullOrBlank()) { "Completion evidence belongs only on a completed request." }
            null
        }
        reviews.findByIdempotencyKey(key)?.let { previous ->
            if (previous.requestId != requestId || previous.actorUserId != actorId || previous.previousStatus != expected ||
                previous.status != status || previous.reason != reason || previous.completionEvidence != evidence
            ) throw AdminPartyConflict("deletion_review_retry_conflict", "This retry key belongs to a different deletion review.")
            return reviewedRequest(record)
        }
        if (record.status != expected) {
            throw AdminPartyConflict("deletion_review_stale", "The deletion request changed. Refresh and review the current status.")
        }
        if (status !in transitions[expected].orEmpty()) {
            throw AdminPartyConflict("deletion_review_transition_denied", "This deletion review transition is unavailable.")
        }
        if (status == COMPLETED && appleAuthorizations.hasPendingRevocation(record.userId)) {
            throw AdminPartyConflict("apple_revocation_pending", "Sign in with Apple revocation is still pending.")
        }

        val at = maxOf(Instant.now().truncatedTo(ChronoUnit.MICROS), (record.reviewedAt ?: record.requestedAt).plusNanos(1000))
        if (status == APPROVED) {
            val user = users.lockCheckoutOwner(record.userId) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
            entityManager.refresh(user)
            continuity.blockingDeletion(user)?.let { throw it }
            if (record.accessRevocationDeferred || user.active || user.status.canAuthenticate()) revokeAccess(user, at)
        }
        if (status == APPROVED || status == REJECTED || status == CANCELLED) record.accessRevocationDeferred = false
        record.status = status
        record.reviewedAt = at
        reviews.save(AccountDeletionReview(requestId = requestId, actorUserId = actorId, previousStatus = expected,
            status = status, reason = reason, completionEvidence = evidence, idempotencyKey = key, occurredAt = at))
        return reviewedRequest(record)
    }

    private fun reviewedRequest(request: AccountDeletionRequestRecord) =
        AccountDeletionReviewResult(request, reviews.findByRequestIdOrderByOccurredAtAscIdAsc(requireNotNull(request.id)))

    private fun lockAdministration() {
        if (scopes.lockScope("GLOBAL") == null)
            throw AdminPartyConflict("access_guard_unavailable", "Access administration is temporarily unavailable.")
    }

    private fun revokeAccess(user: User, occurredAt: Instant) {
        user.active = false
        if (user.status.canAuthenticate()) user.status = UserStatus.LOCKED
        accessRevocation.invalidate(user, occurredAt)
        deviceTokens.revokeAllForUser(requireNotNull(user.id), occurredAt)
        appleAuthorizations.queueRevocation(requireNotNull(user.id), occurredAt)
    }

    private val transitions = mapOf(
        REQUESTED to setOf(UNDER_REVIEW, APPROVED, REJECTED, CANCELLED),
        UNDER_REVIEW to setOf(APPROVED, REJECTED, CANCELLED),
        APPROVED to setOf(COMPLETED, CANCELLED),
    )
}
