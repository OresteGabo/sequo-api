package dev.orestegabo.sequo_api.domain.admin

import dev.orestegabo.sequo_api.domain.auth.AccountAccessPolicy
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.User
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import dev.orestegabo.sequo_api.domain.commission.MerchantCommissionMerchantRepository
import dev.orestegabo.sequo_api.domain.delivery.CourierDispatchEligibility
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionRepository
import dev.orestegabo.sequo_api.domain.relay.RelayPointRepository
import dev.orestegabo.sequo_api.domain.settlement.SettlementCourierRecordRepository
import org.springframework.stereotype.Component

/** Call while holding the global access-administration lock. */
@Component
class AccountAccessContinuity(
    private val users: UserRepository,
    private val memberships: AdminMembershipRepository,
    private val merchants: MerchantCommissionMerchantRepository,
    private val relayPoints: RelayPointRepository,
    private val access: AccountAccessPolicy,
    private val couriers: SettlementCourierRecordRepository,
    private val missions: DeliveryMissionRepository,
    private val dispatchEligibility: CourierDispatchEligibility,
) {
    fun blockingDeletion(user: User): AdminPartyConflict? {
        blockingAccessRemoval(user)?.let { return it }
        val courier = couriers.lockByUserId(requireNotNull(user.id)) ?: return null
        return if (missions.countByCourierIdAndStatusIn(courier.id, dispatchEligibility.reservedStatuses) != 0L)
            AdminPartyConflict("rider_handoff_required", "Resolve this rider's current delivery assignment before removing access.")
        else null
    }

    fun blockingAccessRemoval(user: User): AdminPartyConflict? {
        lastOwnerBlocker(user)?.let { return it }
        relayOperatorBlocker(user)?.let { return it }
        if (!access.canAuthenticate(user)) return null
        val userId = requireNotNull(user.id)
        return memberships.findByUserIdOrderByCreatedAtAsc(userId).asSequence()
            .filter { it.active && it.role == RoleCode.MERCHANT_OWNER }
            .firstNotNullOfOrNull { merchantOwnerBlocker(it.merchantId, userId) }
    }

    fun lastOwnerBlocker(user: User): AdminPartyConflict? =
        if (RoleCode.SUPER_ADMIN in user.roles && access.canAuthenticate(user) &&
            users.findAll().none { it.id != user.id && RoleCode.SUPER_ADMIN in it.roles && access.canAuthenticate(it) }
        ) AdminPartyConflict("last_super_admin_required", "Keep another active Owner before removing this account's access.") else null

    fun relayOperatorBlocker(user: User): AdminPartyConflict? =
        if (relayPoints.findByOperatorUserId(requireNotNull(user.id)).any { it.status == "ACTIVE" })
            AdminPartyConflict("relay_operator_unbind_required", "Remove or reassign this account's active hub operator assignment before removing access.")
        else null

    fun merchantOwnerBlocker(merchantId: String, removedUser: String): AdminPartyConflict? {
        if (merchants.findById(merchantId).orElse(null)?.status?.equals("ACTIVE", true) != true) return null
        val another = memberships.findByMerchantIdOrderByCreatedAtAsc(merchantId).any { membership ->
            membership.active && membership.role == RoleCode.MERCHANT_OWNER && membership.userId != removedUser &&
                users.findById(membership.userId).orElse(null)?.let { RoleCode.MERCHANT_OWNER in it.roles && access.canAuthenticate(it) } == true
        }
        return if (another) null else AdminPartyConflict("sole_owner_review_required", "Add another active, authorized merchant owner before removing this owner's access.")
    }
}
