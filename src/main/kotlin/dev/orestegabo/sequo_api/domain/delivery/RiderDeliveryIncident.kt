package dev.orestegabo.sequo_api.domain.delivery

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant

enum class DeliveryParcelHolder { MERCHANT, RIDER, SEQUO, RELAY, UNKNOWN }

enum class DeliveryIncidentNextAction {
    WAIT_FOR_OPERATIONS, KEEP_PARCEL_AND_CONTACT_OPERATIONS, CONTACT_OPERATIONS,
}

enum class DeliveryIncidentReason(val operationsLabel: String) {
    PACKAGE_MISSING("Package missing or incomplete"),
    PACKAGE_DAMAGED("Package damaged"),
    PICKUP_UNAVAILABLE("Pickup site unavailable"),
    RECIPIENT_UNREACHABLE("Recipient unreachable"),
    ADDRESS_UNCLEAR("Delivery address unclear"),
    RELAY_UNAVAILABLE("Relay or slot unavailable"),
    SEQUO_UNAVAILABLE("SEQUO receiving point unavailable"),
    OTHER("Other field problem"),
}

data class RiderDeliveryIncidentRequest(
    val reason: String? = null,
    val reasonCode: String? = null,
    val note: String? = null,
    val expectedUpdatedAt: Instant? = null,
    val idempotencyKey: String? = null,
)

data class DeliveryIncidentSnapshot(
    val holder: DeliveryParcelHolder,
    val nextAction: DeliveryIncidentNextAction,
    val awaitingOperations: Boolean = true,
    val canResolveBeforePickup: Boolean = false,
    val reasonCode: DeliveryIncidentReason? = null,
    val note: String? = null,
    val reportedAt: Instant? = null,
)

data class RiderIncidentReceipt(
    val assignmentReleased: Boolean,
    val incident: DeliveryIncidentSnapshot? = null,
)

internal fun RiderDeliveryIncidentRequest.problemFingerprint(reason: String): String {
    val fields = listOf(expectedUpdatedAt?.toString().orEmpty(), reasonCode.orEmpty(), reason)
    return MessageDigest.getInstance("SHA-256")
        .digest(fields.joinToString("\u0000").toByteArray(StandardCharsets.UTF_8))
        .toHexString()
}
