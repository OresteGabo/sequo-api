package dev.orestegabo.sequo_api.domain.delivery

import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.pricing.ScheduledDeliveryItemCharge
import dev.orestegabo.sequo_api.domain.pricing.ScheduledDeliveryPricingBreakdown
import java.time.Instant
import org.springframework.core.env.Environment
import org.springframework.stereotype.Service

enum class DeliveryModeChoice { EXPRESS, CLASSIC, DEFERRED }

internal fun requiresExpressDelivery(category: String?, subcategory: String?): Boolean = when (category?.lowercase()) {
    "food", "perishable" -> true
    "grocery" -> subcategory.equals("Produce", ignoreCase = true)
    else -> false
}

internal class DeliveryAddressOutsideZone : IllegalArgumentException("This address is outside the delivery area.")

internal class DeliveryOptionUnavailable :
    IllegalArgumentException("Delivery option is unavailable. Review a new quote.")

data class DeliveryModeOffer(val id: DeliveryModeChoice, val missionMode: DeliveryMissionRecordMode,
    val etaMinMinutes: Int, val etaMaxMinutes: Int, val zoneId: String, val deliveryFeeCfa: Int,
    val scheduledPricing: ScheduledDeliveryPricingBreakdown? = null)

fun readDeliveryModeOffer(payload: String): DeliveryModeOffer {
    val n = ObjectMapper().readTree(payload)
    val scheduled = n.path("scheduledPricing").takeIf { it.isObject }?.let { pricing ->
        ScheduledDeliveryPricingBreakdown(
            pricing["distanceBaseFeeCfa"].asInt(), pricing["distanceFeeCfa"].asInt(),
            pricing["standardWeightGrams"].asLong(), pricing["chargedWeightGrams"].asLong(), pricing["weightFeeCfa"].asInt(),
            pricing["specialItems"].map {
                ScheduledDeliveryItemCharge(it["cartItemId"].asText(), it["productId"].asText(), it["quantity"].asInt(), it["unitFeeCfa"].asInt())
            },
        )
    }
    return DeliveryModeOffer(DeliveryModeChoice.valueOf(n["id"].asText()), DeliveryMissionRecordMode.valueOf(n["missionMode"].asText()),
        n["etaMinMinutes"].asInt(), n["etaMaxMinutes"].asInt(), n["zoneId"].asText(), n["deliveryFeeCfa"].asInt(), scheduled)
}

@Service
class DeliveryOptionsService(private val environment: Environment, private val benefits: dev.orestegabo.sequo_api.domain.subscription.DeliveryBenefitsService) {
    internal fun testExpressPilotEnabled(): Boolean =
        environment.getProperty("$TestExpressPilot.enabled", Boolean::class.java, false) == true

    fun offers(
        distanceKm: Double,
        deliveryFeeCfa: Int,
        testExpressCart: Boolean = false,
        requireHomeCoverage: Boolean = false,
    ): List<DeliveryModeOffer> {
        val pilot = testExpressCart && testExpressPilotEnabled()
        val coverageKey = if (pilot) TestExpressPilot else "sequo.delivery"
        val zone = environment.getProperty("$coverageKey.zone-id").orEmpty().trim()
        val limit = environment.getProperty("$coverageKey.max-distance-km")?.toDoubleOrNull()
        if (zone.isBlank() || limit == null || !limit.isFinite() || limit <= 0) return emptyList()
        if (distanceKm > limit) {
            if (requireHomeCoverage && !pilot) throw DeliveryAddressOutsideZone()
            return emptyList()
        }
        val choices = if (pilot) listOf(DeliveryModeChoice.EXPRESS) else DeliveryModeChoice.entries
        return choices.mapNotNull { choice ->
            val key = if (pilot) TestExpressPilot else "sequo.delivery.modes.${choice.name.lowercase()}"
            val min = environment.getProperty("$key.eta-min-minutes")?.toIntOrNull()
            val max = environment.getProperty("$key.eta-max-minutes")?.toIntOrNull()
            if (environment.getProperty("$key.enabled", Boolean::class.java, false) != true || min == null || max == null || min <= 0 || max < min) return@mapNotNull null
            DeliveryModeOffer(choice, when (choice) {
                DeliveryModeChoice.EXPRESS -> DeliveryMissionRecordMode.EXPRESS
                DeliveryModeChoice.CLASSIC -> DeliveryMissionRecordMode.STANDARD
                DeliveryModeChoice.DEFERRED -> DeliveryMissionRecordMode.PROGRAMMED
            }, min, max, zone, deliveryFeeCfa)
        }
    }

    internal fun configured(choice: DeliveryModeChoice, testExpressCart: Boolean = false): Boolean =
        offers(0.0, 0, testExpressCart).any { it.id == choice }

    fun select(choice: String?, offers: List<DeliveryModeOffer>): DeliveryModeOffer? {
        if (choice == null) return offers.firstOrNull { it.id == DeliveryModeChoice.EXPRESS } ?: offers.firstOrNull()
        return offers.firstOrNull { it.id.name == choice } ?: throw DeliveryOptionUnavailable()
    }

    fun subscriberPriority(customerId: String, now: Instant = Instant.now()): Boolean = benefits.subscriberPriority(customerId)

    private companion object {
        const val TestExpressPilot = "sequo.testing.express-pilot"
    }
}
