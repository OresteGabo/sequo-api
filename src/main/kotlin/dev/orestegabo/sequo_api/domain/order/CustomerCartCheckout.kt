package dev.orestegabo.sequo_api.domain.order

import dev.orestegabo.sequo.reference.PublicReferenceKind
import dev.orestegabo.sequo_api.domain.reference.PublicReferenceRegistry
import dev.orestegabo.sequo_api.domain.reference.referenceOrNull

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.platform.optionLabel
import dev.orestegabo.sequo_api.api.ApiErrorResponse
import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.api.ApiStatusException
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import dev.orestegabo.sequo_api.domain.catalog.CatalogProductKind
import dev.orestegabo.sequo_api.domain.commerce.CartDeliveryQuoteService
import dev.orestegabo.sequo_api.domain.commerce.CommerceMerchantRepository
import dev.orestegabo.sequo_api.domain.commerce.CommerceService
import dev.orestegabo.sequo_api.domain.deliveryrequest.CustomerDeliveryRequestService
import dev.orestegabo.sequo_api.domain.deliveryrequest.deliveryRequestAddressId
import dev.orestegabo.sequo_api.domain.payment.PaymentProcessor
import dev.orestegabo.sequo_api.domain.payment.SequoPaymentProviders
import dev.orestegabo.sequo_api.domain.pricing.DeliveryPricingService
import java.security.MessageDigest
import java.time.Instant
import org.springframework.http.HttpStatus
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

internal const val CART_CHECKOUT_PREFIX = "cart-"

data class SubmitCartCheckoutRequest(
    val addressId: String? = null,
    val quoteRevision: String,
    val paymentProvider: String,
    val relayPointId: String? = null,
    val deliveryMode: String? = null,
    val testOrder: Boolean? = null,
    val redeemLoyaltyPoints: Boolean? = null,
    val deliveryRequestId: String? = null,
)

data class CustomerCheckoutSummary(
    val checkoutId: String,
    val orderId: String?,
    val status: PendingPaymentCheckoutStatus,
    val totalCfa: Int,
    val paymentProvider: String,
    val destinationLabel: String?,
    val createdAt: Instant,
    val lines: List<CheckoutLineSummary>,
    val publicReference: String? = null,
    val orderReference: String? = null,
    val testOrder: Boolean = false,
    val paymentSandbox: Boolean = false,
    val welcomeCreditAppliedCfa: Int = 0,
)

data class CheckoutLineSummary(
    val productId: String,
    val productName: String,
    val quantity: Int,
    val optionLabel: String? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val preparationNote: String? = null,
)

internal class CheckoutQuoteChanged : RuntimeException()

@Service
class CustomerCartCheckoutService(
    private val quotes: CartDeliveryQuoteService,
    private val options: dev.orestegabo.sequo_api.domain.delivery.DeliveryOptionsService,
    private val users: UserRepository,
    private val checkouts: PendingPaymentCheckoutRepository,
    private val pending: PendingPaymentCheckoutService,
    private val fulfillment: OrderFulfillmentPersistenceService,
    private val merchants: CommerceMerchantRepository,
    private val commerce: CommerceService,
    private val benefits: dev.orestegabo.sequo_api.domain.subscription.DeliveryBenefitsService,
    paymentProcessor: PaymentProcessor,
    private val pricing: DeliveryPricingService,
    private val references: PublicReferenceRegistry? = null,
    private val demo: dev.orestegabo.sequo_api.domain.demo.DemoEnvironment? = null,
    private val testOrders: dev.orestegabo.sequo_api.domain.testaccess.TestOrderPolicy? = null,
    private val paymentProviders: dev.orestegabo.sequo_api.domain.platform.PaymentProviderConfigurationRepository? = null,
    private val kkiapay: dev.orestegabo.sequo_api.domain.payment.KkiapayConfiguration? = null,
    private val deliveryRequests: CustomerDeliveryRequestService,
) {
    private val processor = RegularOrderProcessor(paymentProcessor, pricing, allowDemoIllustrations = demo != null)
    private val sandboxProcessor = RegularOrderProcessor(paymentProcessor, pricing, allowDemoIllustrations = true)
    private val mapper = ObjectMapper()

    @Transactional(rollbackFor = [Exception::class])
    fun submit(customerId: String, request: SubmitCartCheckoutRequest): CustomerCheckoutSummary {
        val isTestOrder = request.testOrder == true
        require(request.quoteRevision.matches(Regex("[a-f0-9]{64}"))) { "A reviewed quote is required." }
        val addressId = request.addressId?.let { ApiInputPolicy.requiredIdentifier(it, "addressId") }
        val relayPointId = request.relayPointId?.let { ApiInputPolicy.requiredIdentifier(it, "relayPointId") }
        val deliveryRequestId = request.deliveryRequestId?.let { ApiInputPolicy.requiredIdentifier(it, "deliveryRequestId") }
        require(deliveryRequestId == null || (addressId == null && relayPointId == null)) { "Choose one delivery destination." }
        require(addressId != null || relayPointId != null || deliveryRequestId != null) { "A delivery destination is required." }
        val provider = when (request.paymentProvider) {
            SequoPaymentProviders.Kkiapay.value -> SequoPaymentProviders.Kkiapay
            SequoPaymentProviders.YasTogo.value -> SequoPaymentProviders.YasTogo
            SequoPaymentProviders.MoovAfrica.value -> SequoPaymentProviders.MoovAfrica
            else -> throw IllegalArgumentException("Payment provider is not supported.")
        }
        val providerSandbox = provider == SequoPaymentProviders.Kkiapay && kkiapay?.sandbox == true
        if (provider == SequoPaymentProviders.Kkiapay) {
            require(kkiapay?.ready() == true && paymentProviders?.findById("kkiapay")?.orElse(null)?.readiness?.let { it != dev.orestegabo.sequo_api.domain.platform.PaymentProviderReadiness.DISABLED } == true) { "KKiaPay is not ready for payment." }
            require(isTestOrder == providerSandbox) { "Sandbox payments require a test basket; live payments cannot use test goods." }
        }
        require(users.lockCheckoutOwner(customerId)?.active == true) { "Customer account is unavailable." }

        val digest = MessageDigest.getInstance("SHA-256")
            .digest(mapper.writeValueAsBytes(if (provider == SequoPaymentProviders.Kkiapay) listOf(customerId, request.quoteRevision, if (providerSandbox) "KKIAPAY_SANDBOX" else "KKIAPAY_LIVE") else if(isTestOrder) listOf(customerId,request.quoteRevision,"TEST_NO_FUNDS") else listOf(customerId, request.quoteRevision))).toHexString()
        val checkoutId = "$CART_CHECKOUT_PREFIX$digest"
        checkouts.findByCheckoutIdAndCustomerId(checkoutId, customerId)?.let {
            val existing = mapper.readPendingRequest(it.requestPayload)
            val expectedAddress = deliveryRequestId?.let(::deliveryRequestAddressId) ?: addressId
            require(existing.homeDestination?.addressId == expectedAddress && existing.relayDestination?.id == relayPointId &&
                (request.deliveryMode == null || existing.deliveryOption?.id?.name == request.deliveryMode) && it.paymentProvider == provider.value) {
                "Checkout retry must use the original destination and payment provider."
            }
            return it.summary(existing)
        }

        val reviewed = try {
            commerce.lockCheckoutCatalog(customerId)
            quotes.review(customerId, addressId, relayPointId, request.deliveryMode, request.redeemLoyaltyPoints == true,
                deliveryRequestId = deliveryRequestId, lockForCheckout = true)
        } catch (_: IllegalArgumentException) {
            throw CheckoutQuoteChanged()
        }
        if (reviewed.quote.revision != request.quoteRevision) throw CheckoutQuoteChanged()
        require(reviewed.welcomeCredit.pendingCheckoutId == null) { "Resolve the pending welcome credit checkout before placing this order." }
        val testCart = testOrders?.enabled == true && reviewed.cart.items.all { testOrders.testProduct(it.product.id,it.product.merchantId) }
        require(!isTestOrder || testCart) { "Test confirmation requires only seeded test products." }
        if(testOrders?.enabled==true && reviewed.cart.items.any { testOrders.testProduct(it.product.id,it.product.merchantId) }) {
            require(isTestOrder && testCart) { "Keep test products in a separate basket and use test checkout." }
        }
        if (relayPointId?.startsWith("live-test-v1-hub-") == true) require(isTestOrder) { "Test hubs require test checkout." }
        if (isTestOrder) require(relayPointId == null || relayPointId.startsWith("live-test-v1-hub-")) { "Choose a test hub." }
        val sellers = merchants.findAllById(reviewed.cart.items.mapNotNull { it.product.merchantId }.distinct()).associateBy { it.id }
        val lines = reviewed.cart.items.map { item ->
            val product = item.product
            val seller = requireNotNull(sellers[product.merchantId]?.takeIf { it.status == "ACTIVE" }) {
                "A basket item has no active seller."
            }
            val category = dev.orestegabo.sequo_api.domain.relay.orderCategory(product.category, product.kind)
            val capturedAt = product.capturedAtLabel?.let { runCatching { Instant.parse(it) }.getOrNull() }
            val photo = when {
                isTestOrder -> ProductPhotoEvidence.DemoIllustration
                demo != null && product.id.startsWith("demo-v1-") -> ProductPhotoEvidence.DemoIllustration
                product.cameraVerified && capturedAt != null -> ProductPhotoEvidence.LiveCameraCapture(capturedAt.toEpochMilli())
                product.kind == CatalogProductKind.GenericSealedItem && !product.photoRequired && !product.imageUrl.isNullOrBlank() ->
                    ProductPhotoEvidence.GenericCatalogImage
                else -> ProductPhotoEvidence.Missing
            }
            val measurement = dev.orestegabo.sequo_api.domain.platform.selectedProductMeasurement(product.customizations, item.selections)
            val chosen = item.selections.flatMap { selection ->
                val group = product.customizations.firstOrNull { it.id == selection.groupId } ?: return@flatMap emptyList()
                group.options.filter { it.id in selection.optionIds }.map { group to it }
            }
            val packingChoices = chosen.map { (group, option) ->
                PaidOrderOption(group.type, group.name, option.name)
            }
            val packing = if (measurement != null || packingChoices.isNotEmpty()) {
                PaidOrderLinePacking(measurement?.first, measurement?.second, packingChoices)
            } else null
            OrderLineRequest(
                product.id, seller.id, seller.name, product.name, category, item.quantity,
                dev.orestegabo.sequo_api.domain.platform.priceForProductMeasure(requireNotNull(product.priceCfa), measurement?.first) +
                    requireNotNull(item.optionTotalCfa) / item.quantity,
                negotiatedUnitPriceCfa = item.negotiatedUnitPriceCfa,
                bargainingLockId = item.bargainingThreadId, photoEvidence = photo, selections = item.selections,
                relayCategory = dev.orestegabo.sequo_api.domain.relay.catalogRelayCategory(product.category),
                optionLabel = chosen.takeIf { it.isNotEmpty() }?.joinToString(", ") { (group, option) -> group.optionLabel(option) },
                preparationNote = item.preparationNote,
                packingSnapshot = packing,
            )
        }
        val order = OrderProcessingRequest(
            checkoutId, customerId, OrderServiceLevel.Regular, if (reviewed.relayDestination == null) OrderRoute.FastDelivery else OrderRoute.PointDeRelai,
            lines, reviewed.distanceMeters / 1000.0,
            paymentProvider = provider, paymentReference = if (providerSandbox) dev.orestegabo.sequo_api.domain.payment.KKIAPAY_SANDBOX_REFERENCE + checkoutId else if(isTestOrder) dev.orestegabo.sequo_api.domain.testaccess.TEST_ORDER_REFERENCE+checkoutId else checkoutId, homeDestination = reviewed.destination, relayDestination = reviewed.relayDestination,
            deliveryOption = reviewed.quote.deliveryOption, subscriberPriority = if(isTestOrder) false else benefits.subscriberPriority(customerId),
        )
        val result = (if (providerSandbox) sandboxProcessor else if(isTestOrder) requireNotNull(testOrders).processor(pricing) else processor).process(order, reviewed.pricing)
        val status = when (result) {
            is OrderProcessingResult.AwaitingPaymentValidation -> PendingPaymentCheckoutStatus.AWAITING_WEBHOOK
            is OrderProcessingResult.AcceptedForFulfillment -> PendingPaymentCheckoutStatus.COMPLETED
            is OrderProcessingResult.Rejected -> PendingPaymentCheckoutStatus.FAILED
        }
        val saved = pending.recordCartCheckout(order, reviewed.pricing, status)
        if (status != PendingPaymentCheckoutStatus.FAILED && !isTestOrder) benefits.reserve(checkoutId, customerId, reviewed.benefits)
        if (result is OrderProcessingResult.AcceptedForFulfillment) {
            if(!isTestOrder) benefits.complete(checkoutId, customerId)
            fulfillment.persistAcceptedOrder(order, result)
        }
        if (status != PendingPaymentCheckoutStatus.FAILED) {
            deliveryRequestId?.let { deliveryRequests.consume(customerId, it) }
            commerce.removeCheckedOutItems(customerId, reviewed.cart.items.map { it.id })
        }
        return saved.summary(order)
    }

    @Transactional(readOnly = true)
    fun list(customerId: String): List<CustomerCheckoutSummary> =
        checkouts.findByCustomerIdOrderByCreatedAtDesc(customerId).map { it.summary(mapper.readPendingRequest(it.requestPayload)) }

    @Transactional(readOnly = true)
    fun get(customerId: String, checkoutId: String): CustomerCheckoutSummary? =
        checkouts.findByCheckoutIdAndCustomerId(ApiInputPolicy.requiredIdentifier(checkoutId, "checkoutId"), customerId)
            ?.let { it.summary(mapper.readPendingRequest(it.requestPayload)) }

    private fun PendingPaymentCheckoutRecord.summary(request: OrderProcessingRequest) = CustomerCheckoutSummary(
        checkoutId,
        if (status == PendingPaymentCheckoutStatus.COMPLETED) checkoutId.toOrderId() else null,
        status, amountCfa, paymentProvider, request.relayDestination?.name ?: request.homeDestination?.label, createdAt,
        request.lines.map { line ->
            CheckoutLineSummary(line.productId, line.productName, line.quantity, line.optionLabel, line.preparationNote)
        },
        publicReference = references.referenceOrNull(PublicReferenceKind.CHECKOUT, checkoutId),
        testOrder = dev.orestegabo.sequo_api.domain.testaccess.isNoFundsTestOrder(paymentReference),
        paymentSandbox = paymentReference.startsWith(dev.orestegabo.sequo_api.domain.payment.KKIAPAY_SANDBOX_REFERENCE),
        welcomeCreditAppliedCfa = welcomeCreditAppliedCfa,
        orderReference = if (status == PendingPaymentCheckoutStatus.COMPLETED) references.referenceOrNull(PublicReferenceKind.ORDER, checkoutId.toOrderId()) else null,
    )
}

@RestController
@RequestMapping("/api/orders/checkouts")
class CustomerCartCheckoutController(private val checkouts: CustomerCartCheckoutService) {
    @ExceptionHandler(ApiStatusException::class)
    internal fun deliveryRequestUnavailable(error: ApiStatusException): ResponseEntity<ApiErrorResponse> =
        ResponseEntity.status(error.statusCode).cacheControl(CacheControl.noStore())
            .body(ApiErrorResponse("delivery_request_unavailable", error.publicMessage))

    @PostMapping
    fun submit(@AuthenticationPrincipal customerId: String?, @RequestBody request: SubmitCartCheckoutRequest): ResponseEntity<Any> {
        if (customerId == null) return ResponseEntity.status(401).build()
        return try {
            val checkout = checkouts.submit(customerId, request)
            val status = when (checkout.status) {
                PendingPaymentCheckoutStatus.AWAITING_WEBHOOK -> HttpStatus.ACCEPTED
                PendingPaymentCheckoutStatus.FAILED, PendingPaymentCheckoutStatus.CANCELLED -> HttpStatus.UNPROCESSABLE_ENTITY
                PendingPaymentCheckoutStatus.COMPLETED -> HttpStatus.OK
            }
            ResponseEntity.status(status).body(checkout)
        } catch (_: CheckoutQuoteChanged) {
            ResponseEntity.status(HttpStatus.CONFLICT)
                .body(ApiErrorResponse("quote_changed", "The basket or delivery quote changed. Review it before submitting again."))
        }
    }

    @GetMapping
    fun list(@AuthenticationPrincipal customerId: String?): ResponseEntity<Any> =
        if (customerId == null) ResponseEntity.status(401).build() else ResponseEntity.ok(checkouts.list(customerId))

    @GetMapping("/{checkoutId}")
    fun get(@AuthenticationPrincipal customerId: String?, @PathVariable checkoutId: String): ResponseEntity<Any> {
        if (customerId == null) return ResponseEntity.status(401).build()
        return checkouts.get(customerId, checkoutId)?.let { ResponseEntity.ok(it) } ?: ResponseEntity.notFound().build()
    }
}
