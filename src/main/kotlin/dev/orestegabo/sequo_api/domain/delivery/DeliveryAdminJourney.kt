package dev.orestegabo.sequo_api.domain.delivery

import java.time.Instant

data class DeliveryJourneyPlace(val name: String?, val area: String?)

enum class DeliveryJourneyEventKind {
    CREATED,
    ASSIGNED,
    ACCEPTED,
    PICKED_UP,
    REROUTED_TO_RELAY,
    RECEIVED_AT_RELAY,
    COLLECTED_AT_RELAY,
    COLLECTED_FROM_RELAY,
    RETURNED_TO_MERCHANT,
    RECEIVED_BY_SEQUO,
    DELIVERED,
    PROBLEM_REPORTED,
    PROBLEM_RESOLVED,
    CANCELLED,
}

data class DeliveryJourneyEvent(val kind: DeliveryJourneyEventKind, val at: Instant, val place: DeliveryJourneyPlace?)

data class DeliveryAdminJourney(
    val pickup: DeliveryJourneyPlace?,
    val destination: DeliveryJourneyPlace?,
    val events: List<DeliveryJourneyEvent>,
)

internal fun deliveryJourneyPlace(name: String?, vararg areas: String?): DeliveryJourneyPlace? {
    val label = name?.trim()?.takeIf(String::isNotEmpty)
    val area = areas.filterNotNull().map(String::trim).filter(String::isNotEmpty).distinct()
        .joinToString(", ").takeIf(String::isNotEmpty)
    return if (label == null && area == null) null else DeliveryJourneyPlace(label, area)
}
