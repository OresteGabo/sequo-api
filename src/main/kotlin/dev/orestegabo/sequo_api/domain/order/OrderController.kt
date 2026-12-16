package dev.orestegabo.sequo_api.domain.order

import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.api.requireApiInput
import dev.orestegabo.sequo_api.api.safeRequestMessage
import dev.orestegabo.sequo_api.domain.catalog.validatedCustomizationSelections
import dev.orestegabo.sequo_api.domain.payment.PaymentProviderId
import dev.orestegabo.sequo_api.domain.payment.PaymentProcessor
import dev.orestegabo.sequo_api.domain.pricing.DeliveryPricingService
import dev.orestegabo.sequo_api.domain.testaccess.isNoFundsTestOrder
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.*

private const val MaxLegacyOrderLines = 100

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

        val checkoutId = ApiInputPolicy.requiredIdentifier(request.checkoutId, "checkoutId")
        requireApiInput(!checkoutId.removePrefix("SQ-").matches(Regex("${CART_CHECKOUT_PREFIX}[a-f0-9]{64}"))) {
            "Use the basket checkout endpoint for this checkout ID."
        }
        requireApiInput(request.lines.size in 1..MaxLegacyOrderLines) { "An order requires 1 to $MaxLegacyOrderLines items." }
        requireApiInput(request.route != OrderRoute.PointDeRelai && request.relayDestination == null) { "Use the basket checkout endpoint for relay delivery." }
        requireApiInput(request.deliveryOption == null) { "Use the basket quote and checkout endpoints to select a delivery mode." }
        requireApiInput(request.lines.none { it.negotiatedUnitPriceCfa != null || it.bargainingLockId != null }) {
            "Use the basket quote and checkout endpoints for an accepted negotiated price."
        }
        requireApiInput(request.lines.none { it.preparationNote != null }) {
            "Use the basket checkout endpoint for food preparation notes."
        }
        requireApiInput(request.lines.none { it.packingSnapshot != null }) {
            "Use the basket checkout endpoint for packing selections."
        }
        requireApiInput(request.referralCreditCfa == 0 && !request.serviceLevel.isPrime) {
            "Use the authenticated basket quote and checkout endpoints for delivery benefits."
        }
        requireApiInput(request.deliveryDistanceKm in 0.0..Int.MAX_VALUE.toDouble()) { "Invalid delivery distance." }
        val paymentReference = ApiInputPolicy.requiredShortText(request.paymentReference, "paymentReference")
        requireApiInput(!isNoFundsTestOrder(paymentReference)) { "Use the approved test checkout workflow to place a test order." }
        val countryCode = ApiInputPolicy.requiredShortText(request.countryCode, "countryCode", 2)
        requireApiInput(countryCode.matches(Regex("[A-Za-z]{2}"))) { "Use a two-letter country code." }
        val lines = request.lines.map { line ->
            line.copy(
                productId = ApiInputPolicy.requiredIdentifier(line.productId, "productId"),
                sellerId = ApiInputPolicy.requiredIdentifier(line.sellerId, "sellerId"),
                productName = ApiInputPolicy.requiredShortText(line.productName, "productName"),
                sellerName = ApiInputPolicy.requiredShortText(line.sellerName, "sellerName"),
                optionLabel = ApiInputPolicy.optionalShortText(line.optionLabel, "optionLabel"),
                selections = line.selections.validatedCustomizationSelections(),
            )
        }
        requireApiInput(catalogProducts.findAllById(lines.map { it.productId }.toSet()).isEmpty()) {
            "Use the basket quote and checkout endpoints for catalog products."
        }
        val secureRequest = request.copy(
            checkoutId = checkoutId,
            customerId = userId,
            lines = lines,
            countryCode = countryCode.uppercase(),
            paymentProvider = PaymentProviderId(ApiInputPolicy.requiredIdentifier(request.paymentProvider.value, "paymentProvider")),
            paymentReference = paymentReference,
            homeDestination = request.homeDestination?.validatedLegacyDestination(),
            subscriberPriority = false,
        )
        
        val result = pendingPaymentCheckouts.replayLegacySubmission(secureRequest) ?: run {
            pendingPaymentCheckouts.requireLegacyPickupOpen(secureRequest)
            val computed = factory.processorFor(secureRequest.serviceLevel).process(secureRequest)
            try {
                pendingPaymentCheckouts.recordLegacySubmission(secureRequest, computed)
            } catch (failure: DataIntegrityViolationException) {
                // A concurrent first submission may commit while this transaction inserts the checkout.
                pendingPaymentCheckouts.replayLegacySubmission(secureRequest) ?: throw failure
            }
        }

        return when (result) {
            is OrderProcessingResult.AcceptedForFulfillment -> {
                val customerDetails = checkNotNull(fulfillmentPersistence.getForCustomer(result.order.orderId, userId))
                ResponseEntity.ok(OrderFulfillmentResponse(result, customerDetails))
            }
            is OrderProcessingResult.AwaitingPaymentValidation -> ResponseEntity.accepted().body(result)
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
            ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).body(
                CustomerPickupErrorResponse(
                    code = "invalid_customer_pickup_request",
                    message = safeRequestMessage(e, "Could not read pickup confirmations. Check the order and try again."),
                )
            )
        }
    }
}

private fun HomeDeliveryDestination.validatedLegacyDestination(): HomeDeliveryDestination {
    requireApiInput(latitude in -90.0..90.0 && longitude in -180.0..180.0) { "Invalid delivery coordinates." }
    return copy(
        addressId = ApiInputPolicy.requiredIdentifier(addressId, "addressId"),
        label = ApiInputPolicy.requiredShortText(label, "label", 180),
        recipientName = ApiInputPolicy.requiredShortText(recipientName, "recipientName", 180),
        phoneNumber = ApiInputPolicy.requiredShortText(phoneNumber, "phoneNumber", 64),
        city = ApiInputPolicy.requiredShortText(city, "city", 120),
        area = ApiInputPolicy.optionalShortText(area, "area", 160),
        streetHint = ApiInputPolicy.optionalShortText(streetHint, "streetHint", 240),
    )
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
