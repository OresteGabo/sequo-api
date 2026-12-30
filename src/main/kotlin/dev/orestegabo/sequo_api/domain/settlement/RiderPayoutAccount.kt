package dev.orestegabo.sequo_api.domain.settlement

import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.api.ApiStatusException
import dev.orestegabo.sequo_api.api.requireApiInput
import dev.orestegabo.sequo_api.domain.party.CourierRecord
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

enum class RiderPayoutAccountProvider { YAS_TOGO, MOOV_AFRICA }

enum class RiderPayoutAccountStatus { PENDING, VERIFIED, REJECTED, SUPERSEDED }

enum class RiderPayoutAccountDecision { APPROVE, REJECT }

data class SubmitRiderPayoutAccountRequest(
    val provider: RiderPayoutAccountProvider,
    val phoneNumber: String,
    val accountHolderName: String,
    val idempotencyKey: String,
)

data class RiderPayoutAccountReviewRequest(
    val decision: RiderPayoutAccountDecision,
    val expectedUpdatedAt: Instant,
    val idempotencyKey: String,
    val reason: String? = null,
    val identityMatched: Boolean = false,
    val walletOwnershipChecked: Boolean = false,
)

data class RiderPayoutAccountRequestView(
    val id: String,
    val provider: RiderPayoutAccountProvider,
    val phoneNumber: String,
    val accountHolderName: String,
    val status: RiderPayoutAccountStatus,
    val submittedAt: Instant,
    val updatedAt: Instant,
    val reviewedAt: Instant?,
    val reason: String?,
)

data class RiderPayoutAccountView(
    val verifiedAccount: RiderPayoutAccountRequestView?,
    val latestRequest: RiderPayoutAccountRequestView?,
)

data class RiderPayoutAccountAdminOverview(
    val verifiedAccount: RiderPayoutAccountRequestView?,
    val requests: List<RiderPayoutAccountRequestView>,
)

@Entity
@Table(name = "rider_payout_account_requests")
internal class RiderPayoutAccountRecord(
    @Id @Column(nullable = false, length = 36) val id: String = UUID.randomUUID().toString(),
    @Column(name = "courier_id", nullable = false) val courierId: String,
    @Column(name = "request_order", nullable = false) val requestOrder: Long,
    @Column(name = "submission_key", nullable = false, length = 128) val submissionKey: String,
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32) val provider: RiderPayoutAccountProvider,
    @Column(name = "phone_number", nullable = false, length = 12) val phoneNumber: String,
    @Column(name = "account_holder_name", nullable = false, length = 160) val accountHolderName: String,
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16) var status: RiderPayoutAccountStatus = RiderPayoutAccountStatus.PENDING,
    @Column(name = "submitted_at", nullable = false) val submittedAt: Instant,
    @Column(name = "updated_at", nullable = false) var updatedAt: Instant = submittedAt,
    @Column(name = "reviewed_at") var reviewedAt: Instant? = null,
    @Column(name = "reviewed_by_user_id") var reviewedByUserId: String? = null,
    @Column(name = "review_key", length = 128) var reviewKey: String? = null,
    @Column(name = "identity_matched") var identityMatched: Boolean? = null,
    @Column(name = "wallet_ownership_checked") var walletOwnershipChecked: Boolean? = null,
    @Column(length = 500) var reason: String? = null,
) {
    fun view(maskPhone: Boolean = false) = RiderPayoutAccountRequestView(
        id, provider, if (maskPhone) "+228 •••• ${phoneNumber.takeLast(4)}" else phoneNumber,
        accountHolderName, status, submittedAt, updatedAt, reviewedAt, reason,
    )
}

internal interface RiderPayoutAccountRepository : JpaRepository<RiderPayoutAccountRecord, String> {
    fun findFirstByCourierIdOrderByRequestOrderDesc(courierId: String): RiderPayoutAccountRecord?
    fun findFirstByCourierIdAndStatusOrderByRequestOrderDesc(
        courierId: String,
        status: RiderPayoutAccountStatus,
    ): RiderPayoutAccountRecord?

    fun findByCourierIdAndSubmissionKey(courierId: String, submissionKey: String): RiderPayoutAccountRecord?
    fun findByCourierIdAndId(courierId: String, id: String): RiderPayoutAccountRecord?
    fun findTop20ByCourierIdOrderByRequestOrderDesc(courierId: String): List<RiderPayoutAccountRecord>

    @Query("""
        select new dev.orestegabo.sequo_api.domain.settlement.RiderPayoutAccountQueueRow(
            request.courierId, request.status, request.provider
        )
        from RiderPayoutAccountRecord request
        where request.courierId in :courierIds and request.requestOrder = (
            select max(other.requestOrder) from RiderPayoutAccountRecord other
            where other.courierId = request.courierId
        )
    """)
    fun findLatestQueueRows(courierIds: Collection<String>): List<RiderPayoutAccountQueueRow>

    @Query("""
        select distinct request.courierId from RiderPayoutAccountRecord request
        where request.courierId in :courierIds and request.status = :status
    """)
    fun findCourierIdsByRequestStatus(courierIds: Collection<String>, status: RiderPayoutAccountStatus): Set<String>
}

internal data class RiderPayoutAccountQueueRow(
    val courierId: String,
    val status: RiderPayoutAccountStatus,
    val provider: RiderPayoutAccountProvider,
)

data class RiderPayoutAccountQueueStatus(
    val latestStatus: RiderPayoutAccountStatus,
    val provider: RiderPayoutAccountProvider,
    val hasVerifiedAccount: Boolean,
)

@Service
class RiderPayoutAccountService internal constructor(
    private val couriers: SettlementCourierRecordRepository,
    private val requests: RiderPayoutAccountRepository,
) {
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun ownAccount(userId: String): RiderPayoutAccountView =
        riderView(requireLinkedCourier(couriers.findByUserId(userId)).id)

    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun submit(userId: String, request: SubmitRiderPayoutAccountRequest): RiderPayoutAccountView {
        val key = ApiInputPolicy.requiredIdempotencyKey(request.idempotencyKey)
        val phone = ApiInputPolicy.requiredShortText(request.phoneNumber, "phoneNumber", 40)
            .filterNot { it.isWhitespace() || it == '-' }
        requireApiInput(TogoPhone.matches(phone)) { "Enter a Togo phone number with +228 and eight digits." }
        val holder = ApiInputPolicy.requiredShortText(request.accountHolderName, "accountHolderName", 160)
        requireApiInput(holder.codePoints().anyMatch(Character::isLetter)) { "Enter the Mobile Money account holder’s name." }

        // A courier row serializes all submissions and decisions, including the first request.
        val courier = requireLinkedCourier(couriers.lockByUserId(userId))
        requests.findByCourierIdAndSubmissionKey(courier.id, key)?.let { existing ->
            if (existing.provider != request.provider || existing.phoneNumber != phone || existing.accountHolderName != holder) {
                conflict("This request key has already been used with different account details.")
            }
            return riderView(courier.id)
        }

        val previous = requests.findFirstByCourierIdOrderByRequestOrderDesc(courier.id)
        val at = changedAt(previous)
        if (previous?.status == RiderPayoutAccountStatus.PENDING) {
            previous.status = RiderPayoutAccountStatus.SUPERSEDED
            previous.updatedAt = at
        }
        requests.save(
            RiderPayoutAccountRecord(
                courierId = courier.id,
                requestOrder = (previous?.requestOrder ?: 0) + 1,
                submissionKey = key,
                provider = request.provider,
                phoneNumber = phone,
                accountHolderName = holder,
                submittedAt = at,
            ),
        )
        return riderView(courier.id)
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun adminOverview(courierId: String): RiderPayoutAccountAdminOverview? =
        if (couriers.existsById(courierId)) adminView(courierId) else null

    @Transactional(readOnly = true)
    fun adminPendingRequest(courierId: String, requestId: String): RiderPayoutAccountRequestView? =
        requests.findByCourierIdAndId(courierId, requestId)
            ?.takeIf { it.status == RiderPayoutAccountStatus.PENDING }
            ?.view()

    @Transactional(readOnly = true)
    internal fun adminQueueStatuses(courierIds: List<String>): Map<String, RiderPayoutAccountQueueStatus> =
        buildMap {
            for (batch in courierIds.chunked(200)) {
                val latest = requests.findLatestQueueRows(batch)
                if (latest.isEmpty()) continue
                val verified = requests.findCourierIdsByRequestStatus(
                    latest.map { it.courierId }, RiderPayoutAccountStatus.VERIFIED,
                )
                for (request in latest) {
                    put(request.courierId, RiderPayoutAccountQueueStatus(
                        request.status, request.provider, request.courierId in verified,
                    ))
                }
            }
        }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun decide(
        courierId: String,
        requestId: String,
        reviewerUserId: String,
        request: RiderPayoutAccountReviewRequest,
    ): RiderPayoutAccountAdminOverview {
        val approved = request.decision == RiderPayoutAccountDecision.APPROVE
        val key = ApiInputPolicy.requiredIdempotencyKey(request.idempotencyKey)
        val reason = ApiInputPolicy.optionalShortText(request.reason, "reason", 500)
        requireApiInput(!approved || request.identityMatched && request.walletOwnershipChecked) {
            "Confirm the rider’s identity and the ownership of the Mobile Money account before approval."
        }
        requireApiInput(if (approved) reason == null else reason != null) {
            "Provide a rider-facing reason when rejecting a request."
        }

        val courier = couriers.lockForAdministration(courierId) ?: requestNotFound()
        val record = requests.findByCourierIdAndId(courier.id, requestId) ?: requestNotFound()
        if (courier.userId == reviewerUserId) {
            throw ApiStatusException(HttpStatus.FORBIDDEN, "A rider cannot review their own receiving account.")
        }
        val status = if (approved) RiderPayoutAccountStatus.VERIFIED else RiderPayoutAccountStatus.REJECTED
        if (record.reviewKey == key && record.reviewedByUserId == reviewerUserId && record.status == status &&
            record.submittedAt == request.expectedUpdatedAt && record.reason == reason &&
            record.identityMatched == request.identityMatched && record.walletOwnershipChecked == request.walletOwnershipChecked
        ) {
            return adminView(courier.id)
        }
        if (record.status != RiderPayoutAccountStatus.PENDING || record.updatedAt != request.expectedUpdatedAt) {
            conflict("The payout account request has changed. Refresh before reviewing it.")
        }

        val at = changedAt(record)
        record.status = status
        record.updatedAt = at
        record.reviewedAt = at
        record.reviewedByUserId = reviewerUserId
        record.reviewKey = key
        record.identityMatched = request.identityMatched
        record.walletOwnershipChecked = request.walletOwnershipChecked
        record.reason = reason
        return adminView(courier.id)
    }

    private fun riderView(courierId: String) = RiderPayoutAccountView(
        verified(courierId)?.view(), requests.findFirstByCourierIdOrderByRequestOrderDesc(courierId)?.view(),
    )

    private fun adminView(courierId: String) = RiderPayoutAccountAdminOverview(
        verified(courierId)?.view(maskPhone = true),
        requests.findTop20ByCourierIdOrderByRequestOrderDesc(courierId).map { it.view(maskPhone = true) },
    )

    private fun verified(courierId: String) =
        requests.findFirstByCourierIdAndStatusOrderByRequestOrderDesc(courierId, RiderPayoutAccountStatus.VERIFIED)

    private fun requireLinkedCourier(courier: CourierRecord?): CourierRecord = courier
        ?: throw ApiStatusException(HttpStatus.NOT_FOUND, "A linked rider account is required for payout accounts.")

    private fun changedAt(previous: RiderPayoutAccountRecord?): Instant {
        val now = Instant.now().truncatedTo(ChronoUnit.MICROS)
        return maxOf(now, previous?.updatedAt ?: now)
    }

    private fun conflict(message: String): Nothing = throw ApiStatusException(HttpStatus.CONFLICT, message)

    private fun requestNotFound(): Nothing =
        throw ApiStatusException(HttpStatus.NOT_FOUND, "Payout account request not found.")

    private companion object {
        val TogoPhone = Regex("\\+228[0-9]{8}")
    }
}
