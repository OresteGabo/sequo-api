package dev.orestegabo.sequo_api.domain.delivery

import dev.orestegabo.sequo_api.api.ApiErrorResponse
import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecordRepository
import dev.orestegabo.sequo_api.domain.order.CustomerOrderStatus
import dev.orestegabo.sequo_api.domain.payment.PaymentValidationStatus
import java.time.Instant
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController

class RecipientDeliveryPin(val pin: String, val expiresAt: Instant)

internal class RecipientDeliveryPinException(val status: HttpStatus, val code: String, message: String) : RuntimeException(message)

internal fun recipientPinConflict(code: String, message: String): Nothing =
    throw RecipientDeliveryPinException(HttpStatus.CONFLICT, code, message)

@Service
class CustomerDeliveryPinService(
    private val orders: CustomerOrderRecordRepository,
    private val missions: DeliveryMissionRepository,
    private val pins: DeliveryPinService,
) {
    @Transactional
    fun open(customerId: String, orderId: String, deliveryCode: String): RecipientDeliveryPin {
        val order = orders.lockForCompletion(orderId)?.takeIf { it.customerId == customerId } ?: notFound()
        val mission = missions.lockForRecipientPin(order.id, deliveryCode) ?: notFound()
        if (order.paymentStatus != PaymentValidationStatus.Validated ||
            order.orderStatus != CustomerOrderStatus.ACCEPTED_FOR_FULFILLMENT ||
            mission.destinationType != DeliveryMissionRecordDestination.CUSTOMER_ADDRESS ||
            mission.status != DeliveryMissionRecordStatus.PICKED_UP_FROM_SELLER ||
            mission.courierId == null || mission.pickupAt == null
        ) recipientPinConflict("delivery_pin_unavailable", "A delivery PIN is available while an assigned rider is delivering your order.")
        return pins.issueForRecipient(requireNotNull(mission.id))
    }

    private fun notFound(): Nothing =
        throw RecipientDeliveryPinException(HttpStatus.NOT_FOUND, "delivery_not_found", "Delivery was not found.")
}

@RestController
class CustomerDeliveryPinController(private val service: CustomerDeliveryPinService) {
    @PostMapping("/api/orders/{orderId}/deliveries/{deliveryCode}/delivery-pin")
    fun open(
        @AuthenticationPrincipal customerId: String?,
        @PathVariable orderId: String,
        @PathVariable deliveryCode: String,
    ): ResponseEntity<Any> {
        if (customerId == null) return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build()
        return try {
            val issued = service.open(
                customerId,
                ApiInputPolicy.requiredIdentifier(orderId, "orderId"),
                ApiInputPolicy.requiredIdentifier(deliveryCode, "deliveryCode"),
            )
            ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(issued)
        } catch (failure: RecipientDeliveryPinException) {
            ResponseEntity.status(failure.status).cacheControl(CacheControl.noStore())
                .body(ApiErrorResponse(failure.code, requireNotNull(failure.message)))
        }
    }
}
