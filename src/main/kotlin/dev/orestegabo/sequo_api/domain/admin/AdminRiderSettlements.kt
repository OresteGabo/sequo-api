package dev.orestegabo.sequo_api.domain.admin

import dev.orestegabo.sequo_api.domain.auth.RoleGroups
import dev.orestegabo.sequo_api.domain.auth.hasAnyRole
import dev.orestegabo.sequo_api.domain.delivery.DeliveryWorkforceType
import dev.orestegabo.sequo_api.domain.settlement.RiderPayoutAccountQueueStatus
import dev.orestegabo.sequo_api.domain.settlement.RiderPayoutAccountService
import dev.orestegabo.sequo_api.domain.settlement.RiderPayoutAccountStatus
import dev.orestegabo.sequo_api.domain.settlement.SettlementCourierRecordRepository
import dev.orestegabo.sequo_api.domain.settlement.SettlementPersistenceService
import dev.orestegabo.sequo_api.domain.settlement.courierWorkforce
import java.time.Instant
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

data class AdminRiderSettlementTotals(
    val riderCount: Int,
    val earnedTotalCfa: Long,
    val availableBalanceCfa: Long,
    val onHoldCfa: Long,
    val reviewRequiredCfa: Long,
    val unverifiedTransferCfa: Long,
    val pendingAccountReviews: Int?,
)

data class AdminRiderSettlementRow(
    val id: String,
    val displayName: String?,
    val workforceType: DeliveryWorkforceType?,
    val earnedTotalCfa: Long,
    val availableBalanceCfa: Long,
    val onHoldCfa: Long,
    val reviewRequiredCfa: Long,
    val unverifiedTransferCfa: Long,
    val historyCount: Int,
    val settledMissionCount: Int,
    val correctedEntryCount: Int,
    val payoutAccount: RiderPayoutAccountQueueStatus?,
)

data class AdminRiderSettlements(
    val updatedAt: Instant,
    val totals: AdminRiderSettlementTotals,
    val riders: List<AdminRiderSettlementRow>,
)

@Service
class AdminRiderSettlementService(
    private val couriers: SettlementCourierRecordRepository,
    private val settlement: SettlementPersistenceService,
    private val payoutAccounts: RiderPayoutAccountService,
) {
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun snapshot(includeAccountReviews: Boolean): AdminRiderSettlements {
        val directory = couriers.findAllForRoster()
        val pay = settlement.recordedRiderPay(directory)
        val accounts = if (includeAccountReviews) payoutAccounts.adminQueueStatuses(directory.map { it.id }) else emptyMap()
        val riders = directory.map { courier ->
            val riderPay = pay.getValue(courier.id)
            AdminRiderSettlementRow(
                id = courier.id,
                displayName = courier.user?.displayName,
                workforceType = courierWorkforce(courier.workforceType),
                earnedTotalCfa = riderPay.earnedTotalCfa,
                availableBalanceCfa = riderPay.availableBalanceCfa,
                onHoldCfa = riderPay.onHoldCfa,
                reviewRequiredCfa = riderPay.reviewRequiredCfa,
                unverifiedTransferCfa = riderPay.unverifiedTransferCfa,
                historyCount = riderPay.historyCount,
                settledMissionCount = riderPay.settledMissionCount,
                correctedEntryCount = riderPay.correctedEntryCount,
                payoutAccount = accounts[courier.id],
            )
        }
        return AdminRiderSettlements(
            updatedAt = Instant.now(),
            totals = AdminRiderSettlementTotals(
                riderCount = riders.size,
                earnedTotalCfa = riders.sumOf { it.earnedTotalCfa },
                availableBalanceCfa = riders.sumOf { it.availableBalanceCfa },
                onHoldCfa = riders.sumOf { it.onHoldCfa },
                reviewRequiredCfa = riders.sumOf { it.reviewRequiredCfa },
                unverifiedTransferCfa = riders.sumOf { it.unverifiedTransferCfa },
                pendingAccountReviews = if (includeAccountReviews) {
                    accounts.values.count { it.latestStatus == RiderPayoutAccountStatus.PENDING }
                } else null,
            ),
            riders = riders,
        )
    }
}

@RestController
class AdminRiderSettlementsController(
    private val settlements: AdminRiderSettlementService,
    private val onboarding: PartnerOnboardingService,
) {
    @GetMapping("/api/admin/web/rider-settlements")
    fun snapshot(authentication: Authentication?): ResponseEntity<Any> = adminControlRead(authentication) {
        val actor = requireNotNull(authentication)
        val includeAccountReviews = actor.hasAnyRole(RoleGroups.StaffManagers) && onboarding.canReview(actor.name)
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(settlements.snapshot(includeAccountReviews))
    }
}
