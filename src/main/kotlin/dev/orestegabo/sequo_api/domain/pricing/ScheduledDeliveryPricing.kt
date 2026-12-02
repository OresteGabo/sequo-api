package dev.orestegabo.sequo_api.domain.pricing

import dev.orestegabo.sequo_api.domain.commerce.CommerceCartDto
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service

data class ScheduledDeliveryItemCharge(
    val cartItemId: String,
    val productId: String,
    val quantity: Int,
    val unitFeeCfa: Int,
)

data class ScheduledDeliveryPricingBreakdown(
    val distanceBaseFeeCfa: Int,
    val distanceFeeCfa: Int,
    val standardWeightGrams: Long,
    val chargedWeightGrams: Long,
    val weightFeeCfa: Int,
    val specialItems: List<ScheduledDeliveryItemCharge>,
)

internal data class ScheduledDeliveryQuote(
    val delivery: DeliveryPricingBreakdown,
    val breakdown: ScheduledDeliveryPricingBreakdown,
    val specialFeeCfa: Int,
)

@Service
class ScheduledDeliveryPricingService(
    @Value("\${sequo.customer-benefits.enabled:false}") val enabled: Boolean,
    @Value("\${sequo.delivery.modes.deferred.weight-fee-cfa-per-kg:}") configuredWeightRate: String,
    @Value("\${sequo.delivery.modes.deferred.special-item-fee-cfa:}") configuredSpecialItemRate: String,
) {
    private val weightRate = configuredWeightRate.trim().toIntOrNull()?.takeIf { it > 0 }
    private val specialItemRate = configuredSpecialItemRate.trim().toIntOrNull()?.takeIf { it > 0 }

    /** A null quote leaves the scheduled option unavailable when the required weight or tariff is missing. */
    internal fun quote(distance: DeliveryPricingBreakdown, cart: CommerceCartDto): ScheduledDeliveryQuote? {
        var standardWeightGrams = 0L
        val specialItems = mutableListOf<ScheduledDeliveryItemCharge>()
        for (item in cart.items.sortedBy { it.id }) {
            val unitWeightGrams = item.unitDeliveryWeightGrams
            if (item.product.bulky || (unitWeightGrams != null && unitWeightGrams > HEAVY_ITEM_GRAMS)) {
                specialItems += ScheduledDeliveryItemCharge(
                    item.id, item.product.id, item.quantity, specialItemRate ?: return null,
                )
            } else {
                standardWeightGrams += (unitWeightGrams ?: return null).toLong() * item.quantity
            }
        }

        val qualifies = cart.subtotalCfa > FREE_DELIVERY_THRESHOLD_CFA
        val billDistance = !qualifies && standardWeightGrams > 0
        val distanceFeeCfa = if (billDistance) distance.baseFeeCfa else 0
        val chargedWeightGrams = if (qualifies) (standardWeightGrams - INCLUDED_WEIGHT_GRAMS).coerceAtLeast(0) else standardWeightGrams
        val weightFeeCfa = if (chargedWeightGrams == 0L) 0 else {
            val rate = weightRate ?: return null
            if (chargedWeightGrams > Int.MAX_VALUE.toLong() * GRAMS_PER_KG / rate) return null
            ((chargedWeightGrams * rate + GRAMS_PER_KG - 1) / GRAMS_PER_KG).toInt()
        }
        val specialFeeCfa = specialItems.sumOf { it.unitFeeCfa.toLong() * it.quantity }
        val baseFeeCfa = distanceFeeCfa.toLong() + weightFeeCfa + specialFeeCfa
        if (baseFeeCfa > Int.MAX_VALUE) return null

        return ScheduledDeliveryQuote(
            distance.copy(
                billableKm = if (billDistance) distance.billableKm else 0,
                baseFeeCfa = baseFeeCfa.toInt(),
                finalDeliveryFeeCfa = baseFeeCfa.toInt(),
            ),
            ScheduledDeliveryPricingBreakdown(
                distance.baseFeeCfa, distanceFeeCfa, standardWeightGrams, chargedWeightGrams, weightFeeCfa, specialItems,
            ),
            specialFeeCfa.toInt(),
        )
    }

    private companion object {
        const val FREE_DELIVERY_THRESHOLD_CFA = 50_000
        const val INCLUDED_WEIGHT_GRAMS = 15_000L
        const val HEAVY_ITEM_GRAMS = 25_000
        const val GRAMS_PER_KG = 1_000L
    }
}
