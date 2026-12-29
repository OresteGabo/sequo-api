package dev.orestegabo.sequo_api.domain.commerce

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.catalog.CatalogPurchaseUnavailable
import dev.orestegabo.sequo_api.api.ApiErrorResponse
import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.api.ApiStatusException
import dev.orestegabo.sequo_api.domain.delivery.DeliveryAddressOutsideZone
import dev.orestegabo.sequo_api.domain.delivery.DeliveryModeChoice
import dev.orestegabo.sequo_api.domain.delivery.DeliveryOptionUnavailable
import dev.orestegabo.sequo_api.domain.delivery.requiresExpressDelivery
import dev.orestegabo.sequo_api.domain.deliveryrequest.CustomerDeliveryRequestService
import dev.orestegabo.sequo_api.domain.order.HomeDeliveryDestination
import dev.orestegabo.sequo_api.domain.order.OrderPricingSnapshot
import java.security.MessageDigest
import dev.orestegabo.sequo_api.domain.platform.CustomerAddressKind
import dev.orestegabo.sequo_api.domain.platform.CustomerAddressRepository
import dev.orestegabo.sequo_api.domain.pricing.DeliveryPricingInput
import dev.orestegabo.sequo_api.domain.pricing.DeliveryPricingBreakdown
import dev.orestegabo.sequo_api.domain.pricing.DeliveryPricingService
import dev.orestegabo.sequo_api.domain.pricing.ScheduledDeliveryPricingService
import dev.orestegabo.sequo_api.domain.pricing.ScheduledDeliveryResult
import dev.orestegabo.sequo_api.domain.routing.GeoPoint
import dev.orestegabo.sequo_api.domain.routing.RoutingDistanceRequest
import dev.orestegabo.sequo_api.domain.routing.StraightLineRoutingDistanceProvider
import dev.orestegabo.sequo_api.domain.store.MerchantNotAcceptingOrders
import dev.orestegabo.sequo_api.domain.store.StoreOrderingAvailability
import dev.orestegabo.sequo_api.domain.subscription.DeliveryBenefitReview
import dev.orestegabo.sequo_api.domain.subscription.SubscriptionDeliveryMode
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

data class CartDeliveryQuote(
    val addressId: String?,
    val revision: String,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val distanceMeters: Int?,
    val distanceSource: String,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val billableKm: Int?,
    val productTotalCfa: Int,
    val optionTotalCfa: Int,
    val serviceFeeCfa: Int,
    val deliveryFeeCfa: Int,
    val totalCfa: Int,
    val currency: String = "XOF",
    val relayPointId: String? = null,
    val fulfillmentMode: String = "HOME",
    val deliveryOption: dev.orestegabo.sequo_api.domain.delivery.DeliveryModeOffer? = null,
    val availableDeliveryModes: List<dev.orestegabo.sequo_api.domain.delivery.DeliveryModeOffer> = emptyList(),
    val deliveryBaseFeeCfa: Int = deliveryFeeCfa,
    val subscriptionDiscountCfa: Int = 0,
    val loyaltyDiscountCfa: Int = 0,
    val referralCreditAppliedCfa: Int = 0,
    val testOrderAvailable: Boolean = false,
    val loyaltyPointsApplied: Int = 0,
    val welcomeCreditAppliedCfa: Int = 0,
    val welcomeCreditPending: Boolean = false,
    @get:JsonInclude(JsonInclude.Include.NON_EMPTY)
    val unavailableDeliveryModes: List<UnavailableDeliveryMode> = emptyList(),
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val deliveryRequestId: String? = null,
)

enum class DeliveryModeUnavailableReason { STORE_CLOSED, ITEMS_NOT_SUPPORTED, MISSING_ITEM_WEIGHT, UNAVAILABLE }

data class UnavailableDeliveryMode(
    val id: DeliveryModeChoice,
    val reason: DeliveryModeUnavailableReason,
    val cartItemIds: List<String> = emptyList(),
)

internal class DeliveryModeRequired(
    val unavailableModes: List<UnavailableDeliveryMode>,
) : IllegalArgumentException("No delivery option is available for this basket right now.")

internal data class RelayBlockedCartItem(
    val cartItemId: String,
    val productName: String,
    val reason: String,
)

internal class RelayItemsNotSupported(
    val items: List<RelayBlockedCartItem>,
) : IllegalArgumentException("Some items in this basket cannot be delivered to a pickup point.")

internal class DeliveryEstimateUnavailable : IllegalArgumentException("Delivery estimates are temporarily unavailable.")

internal data class ReviewedCart(
    val cart: CommerceCartDto,
    val quote: CartDeliveryQuote,
    val destination: HomeDeliveryDestination?,
    val pricing: OrderPricingSnapshot,
    val distanceMeters: Int,
    val relayDestination: dev.orestegabo.sequo_api.domain.relay.RelayDestination? = null,
    val benefits: dev.orestegabo.sequo_api.domain.subscription.DeliveryBenefitReview,
    val welcomeCredit: dev.orestegabo.sequo_api.domain.referral.WelcomeCreditReview,
)

@Service
class CartDeliveryQuoteService(
    private val commerce: CommerceService,
    private val addresses: CustomerAddressRepository,
    private val pricing: DeliveryPricingService,
    private val options: dev.orestegabo.sequo_api.domain.delivery.DeliveryOptionsService,
    private val relays: dev.orestegabo.sequo_api.domain.relay.RelayAvailabilityService,
    private val benefits: dev.orestegabo.sequo_api.domain.subscription.DeliveryBenefitsService,
    private val merchantStores: dev.orestegabo.sequo_api.domain.store.MerchantStoreService,
    private val scheduledPricing: ScheduledDeliveryPricingService,
    @Value("\${sequo.cart.straight-line-dispatch-origin:}") configuredOrigin: String,
    private val testOrders: dev.orestegabo.sequo_api.domain.testaccess.TestOrderPolicy? = null,
    private val customerCredits: dev.orestegabo.sequo_api.domain.referral.CustomerCreditService,
    private val deliveryRequests: CustomerDeliveryRequestService,
) {
    private val origin = configuredOrigin.takeIf { it.isNotBlank() }?.let {
        val coordinates = it.split(",")
        require(coordinates.size == 2) { "Cart dispatch origin must be latitude,longitude." }
        GeoPoint(coordinates[0].trim().toDouble(), coordinates[1].trim().toDouble())
    }
    private val distanceProvider = StraightLineRoutingDistanceProvider()

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun quote(
        userId: String, addressId: String? = null, relayPointId: String? = null, deliveryMode: String? = null, redeemLoyaltyPoints: Boolean = false,
        deliveryRequestId: String? = null,
    ): CartDeliveryQuote = review(userId, addressId, relayPointId, deliveryMode, redeemLoyaltyPoints, deliveryRequestId).quote

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    internal fun review(
        userId: String, addressId: String?, relayPointId: String? = null, deliveryMode: String? = null, redeemLoyaltyPoints: Boolean = false,
        deliveryRequestId: String? = null, lockForCheckout: Boolean = false,
    ): ReviewedCart {
        require(deliveryRequestId == null || (addressId == null && relayPointId == null)) { "Choose one delivery destination." }
        require(addressId != null || relayPointId != null || deliveryRequestId != null) { "A delivery destination is required." }
        val destination = deliveryRequestId?.let { deliveryRequests.destination(userId, it, lockForCheckout) } ?: addressId?.let {
            val address = requireNotNull(
                addresses.findByIdAndUserId(ApiInputPolicy.requiredIdentifier(it, "addressId"), userId)
                    ?.takeIf { it.active && it.kind != CustomerAddressKind.RELAY },
            ) { "Delivery address is unavailable." }
            HomeDeliveryDestination(
                address.id, address.label, address.recipientName, address.phoneNumber,
                address.city, address.area, address.streetHint,
                requireNotNull(address.latitude) { "Delivery address requires coordinates." },
                requireNotNull(address.longitude) { "Delivery address requires coordinates." },
            )
        }
        val cart = commerce.cart(userId, includeSaved = false)
        val testCart = testOrders?.enabled == true && cart.items.isNotEmpty() && cart.items.all { testOrders.testProduct(it.product.id,it.product.merchantId) }
        val expressItemIds = cart.items.filter {
            requiresExpressDelivery(it.product.category, it.product.subcategory)
        }.map { it.id }
        val testExpressCart = testCart && expressItemIds.isNotEmpty()
        val configuredOrigin = origin.takeUnless { testExpressCart && options.testExpressPilotEnabled() }
        val dispatchOrigin = testOrders?.quoteOrigin(configuredOrigin, testCart) ?: configuredOrigin ?: throw DeliveryEstimateUnavailable()
        require(cart.items.isNotEmpty()) { "Cart is empty." }
        cart.items.firstOrNull { !it.available }?.let { item ->
            item.unavailabilityCode?.let { throw CatalogPurchaseUnavailable(it, item.product.id, item.unavailableOptionIds) }
            throw IllegalArgumentException("Remove or replace unavailable cart items.")
        }
        val storeStates = merchantStores.checkoutStates(cart.items.mapNotNull { it.product.merchantId })
        val availabilityByStore = storeStates.associate { it.revision.merchantId to it.availability }
        val blockedItems = cart.items.filter { availabilityByStore[it.product.merchantId] == StoreOrderingAvailability.CLOSED }
        if (blockedItems.isNotEmpty()) throw MerchantNotAcceptingOrders(blockedItems.map { it.id })
        val outsideHoursItemIds = cart.items.filter {
            availabilityByStore[it.product.merchantId] == StoreOrderingAvailability.OUTSIDE_HOURS
        }.map { it.id }
        val relay = relayPointId?.let {
            val blocked = cart.items.mapNotNull { item ->
                item.relayRestriction?.let { reason -> RelayBlockedCartItem(item.id, item.product.name, reason) }
            }
            if (blocked.isNotEmpty()) throw RelayItemsNotSupported(blocked)
            relays.requireAvailable(ApiInputPolicy.requiredIdentifier(it, "relayPointId"))
        }
        val deliveryPoint = if (relay != null) {
            GeoPoint(relay.latitude, relay.longitude)
        } else {
            val home = requireNotNull(destination)
            GeoPoint(home.latitude, home.longitude)
        }
        val meters = distanceProvider.estimate(RoutingDistanceRequest(dispatchOrigin, deliveryPoint))
        val distanceKm = meters / 1000.0
        val baseDelivery = pricing.calculate(DeliveryPricingInput(distanceKm = distanceKm))
        val benefitMode = if (relay == null) SubscriptionDeliveryMode.FastDelivery else SubscriptionDeliveryMode.PointDeRelai
        fun reviewBenefits(base: DeliveryPricingBreakdown, withPoints: Boolean = false, specialFeeCfa: Int = 0) = if (testCart) {
            DeliveryBenefitReview(base, null, null, null, listOf("TEST_NO_FUNDS"))
        } else benefits.review(userId, base, benefitMode, withPoints, specialFeeCfa)

        val regularBenefits = reviewBenefits(baseDelivery)
        val restrictedModes = DeliveryModeChoice.entries.mapNotNull { mode ->
            when {
                mode != DeliveryModeChoice.DEFERRED && outsideHoursItemIds.isNotEmpty() ->
                    UnavailableDeliveryMode(mode, DeliveryModeUnavailableReason.STORE_CLOSED, outsideHoursItemIds)
                mode != DeliveryModeChoice.EXPRESS && expressItemIds.isNotEmpty() ->
                    UnavailableDeliveryMode(mode, DeliveryModeUnavailableReason.ITEMS_NOT_SUPPORTED, expressItemIds)
                else -> null
            }
        }
        val regularOffers = options.offers(distanceKm, regularBenefits.delivery.finalDeliveryFeeCfa, testExpressCart, requireHomeCoverage = relay == null)
            .filterNot { offer -> restrictedModes.any { it.id == offer.id } }
        val scheduledOffer = regularOffers.firstOrNull { it.id == DeliveryModeChoice.DEFERRED }?.takeIf { scheduledPricing.enabled }
        val scheduledResult = scheduledOffer?.let { scheduledPricing.quote(baseDelivery, cart) }
        val scheduledQuote = scheduledResult as? ScheduledDeliveryResult.Available
        val scheduledBenefits = scheduledQuote?.let { reviewBenefits(it.delivery, specialFeeCfa = it.specialFeeCfa) }
        val offers = if (scheduledOffer == null) regularOffers else regularOffers.mapNotNull { offer ->
            if (offer.id != DeliveryModeChoice.DEFERRED) offer else scheduledQuote?.let {
                offer.copy(deliveryFeeCfa = requireNotNull(scheduledBenefits).delivery.finalDeliveryFeeCfa, scheduledPricing = it.breakdown)
            }
        }
        val unavailableModes = buildList {
            addAll(restrictedModes)
            if (offers.none { it.id == DeliveryModeChoice.DEFERRED } &&
                restrictedModes.none { it.id == DeliveryModeChoice.DEFERRED }
            ) {
                val missingWeight = (scheduledResult as? ScheduledDeliveryResult.Unavailable)?.missingWeightCartItemIds.orEmpty()
                val reason = if (missingWeight.isEmpty()) DeliveryModeUnavailableReason.UNAVAILABLE
                    else DeliveryModeUnavailableReason.MISSING_ITEM_WEIGHT
                add(UnavailableDeliveryMode(DeliveryModeChoice.DEFERRED, reason, missingWeight))
            }
            if (expressItemIds.isNotEmpty() && offers.none { it.id == DeliveryModeChoice.EXPRESS } &&
                restrictedModes.none { it.id == DeliveryModeChoice.EXPRESS }
            ) {
                add(UnavailableDeliveryMode(DeliveryModeChoice.EXPRESS, DeliveryModeUnavailableReason.UNAVAILABLE))
            }
        }
        val selectedOffer = options.select(deliveryMode, offers)
        if (selectedOffer == null && (outsideHoursItemIds.isNotEmpty() || expressItemIds.isNotEmpty())) {
            throw DeliveryModeRequired(unavailableModes)
        }
        if (selectedOffer == null && deliveryRequestId != null) throw DeliveryEstimateUnavailable()
        val selectedScheduled = scheduledQuote.takeIf { selectedOffer?.scheduledPricing != null }
        val benefitReview = when {
            redeemLoyaltyPoints -> reviewBenefits(selectedScheduled?.delivery ?: baseDelivery, withPoints = true,
                specialFeeCfa = selectedScheduled?.specialFeeCfa ?: 0)
            selectedScheduled != null -> requireNotNull(scheduledBenefits)
            else -> regularBenefits
        }
        val delivery = benefitReview.delivery
        val selectedOption = selectedOffer?.copy(deliveryFeeCfa = delivery.finalDeliveryFeeCfa)
        val welcomeCredit = if (testCart) dev.orestegabo.sequo_api.domain.referral.WelcomeCreditReview()
            else customerCredits.reviewWelcomeCredit(userId, cart.subtotalCfa)
        val total = cart.subtotalCfa.toLong() + delivery.finalDeliveryFeeCfa - welcomeCredit.amountCfa
        require(total <= Int.MAX_VALUE) { "Cart quote is too large." }
        val orderPricing = OrderPricingSnapshot(cart.subtotalCfa, delivery, total.toInt(), welcomeCredit.amountCfa)
        val snapshot = listOf(
            destination, relay, selectedOption, orderPricing, meters, benefitReview.revisionContext, benefitReview.points.points, storeStates.map { it.revision },
            cart.items.sortedBy { it.id }.map {
                val line = listOf(it.id, it.product, it.quantity, it.productTotalCfa, it.optionTotalCfa, it.selections,
                    it.bargainingThreadId, it.negotiatedPriceExpiresAt?.toString())
                it.preparationNote?.let { note -> line + note } ?: line
            },
            welcomeCredit.pendingCheckoutId ?: welcomeCredit.lastFailedCheckoutId,
        )
        val revision = MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(snapshot)).toHexString()
        val quote = CartDeliveryQuote(
            addressId = destination?.addressId.takeIf { deliveryRequestId == null },
            revision = revision,
            distanceMeters = meters.takeIf { deliveryRequestId == null },
            distanceSource = distanceProvider.name,
            billableKm = delivery.billableKm.takeIf { deliveryRequestId == null },
            productTotalCfa = cart.items.sumOf { requireNotNull(it.productTotalCfa) },
            optionTotalCfa = cart.items.sumOf { requireNotNull(it.optionTotalCfa) },
            serviceFeeCfa = 0,
            deliveryFeeCfa = delivery.finalDeliveryFeeCfa,
            totalCfa = total.toInt(),
            relayPointId = relay?.id,
            fulfillmentMode = if (relay == null) "HOME" else "RELAY",
            deliveryOption = selectedOption,
            availableDeliveryModes = offers.map { offer -> selectedOption?.takeIf { it.id == offer.id } ?: offer },
            deliveryBaseFeeCfa = delivery.baseFeeCfa,
            subscriptionDiscountCfa = delivery.subscriptionDiscountCfa,
            loyaltyDiscountCfa = delivery.loyaltyDiscountCfa,
            referralCreditAppliedCfa = delivery.referralCreditAppliedCfa,
            testOrderAvailable = testCart,
            loyaltyPointsApplied = benefitReview.points.points,
            welcomeCreditAppliedCfa = welcomeCredit.amountCfa,
            welcomeCreditPending = welcomeCredit.pendingCheckoutId != null,
            unavailableDeliveryModes = unavailableModes,
            deliveryRequestId = deliveryRequestId,
        )
        return ReviewedCart(cart, quote, destination, orderPricing, meters, relay, benefitReview, welcomeCredit)
    }

    private val mapper = ObjectMapper()
}

@RestController
class CartDeliveryQuoteController(private val quotes: CartDeliveryQuoteService) {
    @GetMapping("/api/cart/quote")
    fun quote(
        @AuthenticationPrincipal userId: String?,
        @RequestParam(required = false) addressId: String?,
        @RequestParam(required = false) relayPointId: String?,
        @RequestParam(required = false) deliveryMode: String?,
        @RequestParam(defaultValue = "false") redeemLoyaltyPoints: Boolean,
        @RequestParam(required = false) deliveryRequestId: String?,
    ) = authenticated(userId) { quotes.quote(it, addressId, relayPointId, deliveryMode, redeemLoyaltyPoints, deliveryRequestId) }

    @ExceptionHandler(ApiStatusException::class)
    internal fun deliveryRequestUnavailable(error: ApiStatusException): ResponseEntity<ApiErrorResponse> =
        ResponseEntity.status(error.statusCode).cacheControl(CacheControl.noStore())
            .body(ApiErrorResponse("delivery_request_unavailable", error.publicMessage))

    @ExceptionHandler(DeliveryEstimateUnavailable::class)
    internal fun estimateUnavailable(error: DeliveryEstimateUnavailable): ResponseEntity<ApiErrorResponse> =
        ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).cacheControl(CacheControl.noStore())
            .body(ApiErrorResponse("delivery_estimate_unavailable", requireNotNull(error.message)))

    @ExceptionHandler(DeliveryAddressOutsideZone::class)
    internal fun outsideDeliveryArea(error: DeliveryAddressOutsideZone): ResponseEntity<ApiErrorResponse> =
        ResponseEntity.badRequest().cacheControl(CacheControl.noStore())
            .body(ApiErrorResponse("delivery_address_outside_zone", requireNotNull(error.message)))

    @ExceptionHandler(DeliveryOptionUnavailable::class)
    internal fun deliveryOptionUnavailable(error: DeliveryOptionUnavailable): ResponseEntity<ApiErrorResponse> =
        ResponseEntity.badRequest().cacheControl(CacheControl.noStore())
            .body(ApiErrorResponse("delivery_option_unavailable", requireNotNull(error.message)))

    @ExceptionHandler(DeliveryModeRequired::class)
    internal fun deliveryModeRequired(error: DeliveryModeRequired): ResponseEntity<ApiErrorResponse> =
        ResponseEntity.badRequest().cacheControl(CacheControl.noStore())
            .body(ApiErrorResponse("delivery_mode_required", requireNotNull(error.message),
                mapOf("unavailableDeliveryModes" to error.unavailableModes)))

    @ExceptionHandler(RelayItemsNotSupported::class)
    internal fun relayItemsNotSupported(error: RelayItemsNotSupported): ResponseEntity<ApiErrorResponse> =
        ResponseEntity.badRequest().cacheControl(CacheControl.noStore())
            .body(ApiErrorResponse("relay_items_not_supported", requireNotNull(error.message), mapOf("items" to error.items)))

    @ExceptionHandler(MerchantNotAcceptingOrders::class)
    internal fun storePaused(error: MerchantNotAcceptingOrders): ResponseEntity<ApiErrorResponse> =
        ResponseEntity.badRequest().cacheControl(CacheControl.noStore())
            .body(ApiErrorResponse("merchant_not_accepting_orders", requireNotNull(error.message),
                mapOf("cartItemIds" to error.cartItemIds)))
}
