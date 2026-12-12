package dev.orestegabo.sequo_api.domain.order

import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.domain.payment.PaymentProcessor
import dev.orestegabo.sequo_api.domain.pricing.DeliveryPricingService
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/api/orders")
class OrderController(
    private val paymentProcessor: PaymentProcessor,
    private val pricingService: DeliveryPricingService,
    private val fulfillmentPersistence: OrderFulfillmentPersistenceService,
    private val pendingPaymentCheckouts: PendingPaymentCheckoutService,
    private val customerPickupConfirmationService: CustomerPickupConfirmationService,
    private val catalogProducts: dev.orestegabo.sequo_api.domain.commerce.CommerceProductRepository,
) {
    private val factory = OrderProcessorFactory(
        RegularOrderProcessor(paymentProcessor, pricingService),
        PrimeOrderProcessor(paymentProcessor, pricingService)
    )

    @PostMapping("/process")
    fun processOrder(
        @AuthenticationPrincipal userId: String?,
        @RequestBody request: OrderProcessingRequest
    ): ResponseEntity<Any> {
        if (userId == null) return ResponseEntity.status(401).build()

        require(!request.checkoutId.removePrefix("SQ-").matches(Regex("${CART_CHECKOUT_PREFIX}[a-f0-9]{64}"))) {
            "Use the basket checkout endpoint for this checkout ID."
        }
        require(request.route != OrderRoute.PointDeRelai && request.relayDestination == null) { "Use the basket checkout endpoint for relay delivery." }
        require(request.deliveryOption == null) { "Use the basket quote and checkout endpoints to select a delivery mode." }
        require(request.lines.none { it.negotiatedUnitPriceCfa != null || it.bargainingLockId != null }) {
            "Use the basket quote and checkout endpoints for an accepted negotiated price."
        }
        require(request.lines.none { catalogProducts.existsById(it.productId) }) {
            "Use the basket quote and checkout endpoints for catalog products."
        }
        require(request.lines.none { it.preparationNote != null }) {
            "Use the basket checkout endpoint for food preparation notes."
        }
        require(request.lines.none { it.packingSnapshot != null }) {
            "Use the basket checkout endpoint for packing selections."
        }
        require(request.referralCreditCfa == 0 && !request.serviceLevel.isPrime) {
            "Use the authenticated basket quote and checkout endpoints for delivery benefits."
        }
        val secureRequest = request.copy(customerId = userId, subscriberPriority = false)
        
        val processor = factory.processorFor(secureRequest.serviceLevel)
        val result = processor.process(secureRequest)
        
        return when (result) {
            is OrderProcessingResult.AcceptedForFulfillment -> {
                val stored = fulfillmentPersistence.persistAcceptedOrder(secureRequest, result)
                val customerDetails = checkNotNull(fulfillmentPersistence.getForCustomer(stored.order.id, userId))
                ResponseEntity.ok(OrderFulfillmentResponse(result, customerDetails))
            }
            is OrderProcessingResult.AwaitingPaymentValidation -> {
                pendingPaymentCheckouts.recordAwaitingWebhook(secureRequest, result)
                ResponseEntity.accepted().body(result)
            }
            is OrderProcessingResult.Rejected -> ResponseEntity.badRequest().body(result)
        }
    }

    @GetMapping
    fun listOrders(
        @AuthenticationPrincipal userId: String?,
    ): ResponseEntity<Any> {
        if (userId == null) return ResponseEntity.status(401).build()
        return ResponseEntity.ok(fulfillmentPersistence.listForCustomer(userId))
    }

    @GetMapping("/{orderId}")
    fun getOrder(
        @AuthenticationPrincipal userId: String?,
        @PathVariable orderId: String,
    ): ResponseEntity<Any> {
        if (userId == null) return ResponseEntity.status(401).build()
        val safeOrderId = ApiInputPolicy.requiredIdentifier(orderId, "orderId")
        return fulfillmentPersistence.getForCustomer(safeOrderId, userId)?.let { ResponseEntity.ok(it) }
            ?: ResponseEntity.notFound().build()
    }

    @PostMapping("/{orderId}/pickup-confirmations")
    fun confirmCustomerPickup(
        @AuthenticationPrincipal userId: String?,
        @PathVariable orderId: String,
        @RequestBody request: ConfirmCustomerPickupRequest,
    ): ResponseEntity<Any> {
        if (userId == null) return ResponseEntity.status(401).build()

        val safeOrderId = ApiInputPolicy.requiredIdentifier(orderId, "orderId")
        return customerPickupConfirmationService.confirm(
            ConfirmCustomerPickupCommand(
                orderId = safeOrderId,
                customerId = userId,
                actorUserId = userId,
                idempotencyKey = ApiInputPolicy.requiredIdempotencyKey(request.idempotencyKey),
                proofMetadata = ApiInputPolicy.optionalLongText(request.proofMetadata, "proofMetadata"),
                )
        ).toResponse()
    }

    @GetMapping("/{orderId}/pickup-confirmations")
    fun pickupConfirmations(
        @AuthenticationPrincipal userId: String?,
        @PathVariable orderId: String,
    ): ResponseEntity<Any> {
        if (userId == null) return ResponseEntity.status(401).build()

        return try {
            val safeOrderId = ApiInputPolicy.requiredIdentifier(orderId, "orderId")
            ResponseEntity.ok(customerPickupConfirmationService.listForOrder(safeOrderId, userId))
        } catch (e: IllegalArgumentException) {
            ResponseEntity.badRequest().body(
                CustomerPickupErrorResponse(
                    code = "invalid_customer_pickup_request",
                    message = e.message ?: "Invalid customer pickup request.",
                )
            )
        }
    }
}

data class ConfirmCustomerPickupRequest(
    val idempotencyKey: String,
    val proofMetadata: String? = null,
)

data class CustomerPickupErrorResponse(val code: String, val message: String)

private fun CustomerPickupConfirmationResult.toResponse(): ResponseEntity<Any> =
    when (this) {
        is CustomerPickupConfirmationResult.Success -> ResponseEntity.ok(confirmation)
        is CustomerPickupConfirmationResult.Rejected -> ResponseEntity.badRequest().body(
            CustomerPickupErrorResponse(code, message)
        )
    }
