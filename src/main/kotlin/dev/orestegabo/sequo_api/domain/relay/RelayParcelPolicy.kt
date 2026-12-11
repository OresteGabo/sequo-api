package dev.orestegabo.sequo_api.domain.relay

import java.time.Duration
import java.time.Instant

enum class RelayParcelCategory {
    Food,
    Perishable,
    Sensitive,
    GeneralGoods,
}

enum class RelayParcelCustodyAction {
    Active,
    StorageFeeEligible,
    ReturnToSellerReviewDue,
    AlreadyResolved,
}

data class RelayParcelPolicyConfig(
    val storageFeeAfter: Duration = Duration.ofDays(8),
    val returnToSellerReviewAfter: Duration = Duration.ofDays(30),
) {
    init {
        require(!storageFeeAfter.isNegative && !storageFeeAfter.isZero) {
            "storageFeeAfter must be positive."
        }
        require(!returnToSellerReviewAfter.isNegative && !returnToSellerReviewAfter.isZero) {
            "returnToSellerReviewAfter must be positive."
        }
        require(returnToSellerReviewAfter >= storageFeeAfter) {
            "returnToSellerReviewAfter must not be before storageFeeAfter."
        }
    }
}

data class RelayParcelCustodyInput(
    val category: RelayParcelCategory,
    val depositedAt: Instant,
    val evaluatedAt: Instant,
    val pickedUpAt: Instant? = null,
    val collectedAt: Instant? = null,
    val feeStartsAt: Instant? = null,
) {
    init {
        require(!evaluatedAt.isBefore(depositedAt)) {
            "evaluatedAt cannot be before depositedAt."
        }
    }
}

data class RelayParcelCustodyDecision(
    val relayPickupAllowed: Boolean,
    val action: RelayParcelCustodyAction,
    val storageFeeEligible: Boolean,
    val returnToSellerReviewDue: Boolean,
    val reason: String,
)

class RelayParcelPolicy(
    private val config: RelayParcelPolicyConfig = RelayParcelPolicyConfig(),
) {
    fun storageFeeStartsAt(depositedAt: Instant): Instant = depositedAt.plus(config.storageFeeAfter)

    fun reviewDue(depositedAt: Instant, evaluatedAt: Instant): Boolean =
        !evaluatedAt.isBefore(depositedAt.plus(config.returnToSellerReviewAfter))

    fun relayPickupAllowed(category: RelayParcelCategory): Boolean = relayPickupRestriction(category) == null

    internal fun relayPickupRestriction(category: RelayParcelCategory): String? = when (category) {
        RelayParcelCategory.Food -> "FOOD_OR_GROCERY"
        RelayParcelCategory.Perishable -> "PERISHABLE"
        RelayParcelCategory.Sensitive -> "SENSITIVE"
        RelayParcelCategory.GeneralGoods -> null
    }

    fun evaluateCustody(input: RelayParcelCustodyInput): RelayParcelCustodyDecision {
        val pickupAllowed = relayPickupAllowed(input.category)
        if (input.pickedUpAt != null || input.collectedAt != null) {
            return RelayParcelCustodyDecision(
                relayPickupAllowed = pickupAllowed,
                action = RelayParcelCustodyAction.AlreadyResolved,
                storageFeeEligible = false,
                returnToSellerReviewDue = false,
                reason = "Parcel custody is already resolved.",
            )
        }

        val feeEligible = input.evaluatedAt.isAfter(input.feeStartsAt ?: storageFeeStartsAt(input.depositedAt))
        return when {
            reviewDue(input.depositedAt, input.evaluatedAt) ->
                RelayParcelCustodyDecision(
                    relayPickupAllowed = pickupAllowed,
                    action = RelayParcelCustodyAction.ReturnToSellerReviewDue,
                    storageFeeEligible = feeEligible,
                    returnToSellerReviewDue = true,
                    reason = "Parcel reached the return-to-seller review threshold.",
                )
            feeEligible ->
                RelayParcelCustodyDecision(
                    relayPickupAllowed = pickupAllowed,
                    action = RelayParcelCustodyAction.StorageFeeEligible,
                    storageFeeEligible = true,
                    returnToSellerReviewDue = false,
                    reason = "Parcel exceeded the storage-fee threshold.",
                )
            else ->
                RelayParcelCustodyDecision(
                    relayPickupAllowed = pickupAllowed,
                    action = RelayParcelCustodyAction.Active,
                    storageFeeEligible = false,
                    returnToSellerReviewDue = false,
                    reason = "Parcel is still inside the normal relay custody window.",
                )
        }
    }
}
