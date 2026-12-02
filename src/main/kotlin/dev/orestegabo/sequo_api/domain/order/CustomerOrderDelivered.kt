package dev.orestegabo.sequo_api.domain.order

import java.time.Instant

internal data class CustomerOrderDelivered(
    val orderId: String,
    val checkoutId: String,
    val customerId: String,
    val itemSubtotalCfa: Int,
    val paymentReference: String,
    val deliveredAt: Instant,
    val returnWindowEndsAt: Instant,
)

internal fun CustomerOrderRecord.deliveryCompletedEvent(deliveredAt: Instant, returnWindowEndsAt: Instant) =
    CustomerOrderDelivered(id, checkoutId, customerId, itemSubtotalCfa, paymentReference, deliveredAt, returnWindowEndsAt)
