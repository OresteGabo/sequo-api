package dev.orestegabo.sequo_api.domain.commerce

import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.domain.order.HomeDeliveryDestination
import dev.orestegabo.sequo_api.domain.order.OrderPricingSnapshot
import java.security.MessageDigest
import dev.orestegabo.sequo_api.domain.platform.CustomerAddressKind
import dev.orestegabo.sequo_api.domain.platform.CustomerAddressRepository
import dev.orestegabo.sequo_api.domain.pricing.DeliveryPricingInput
import dev.orestegabo.sequo_api.domain.pricing.DeliveryPricingService
import dev.orestegabo.sequo_api.domain.routing.GeoPoint
import dev.orestegabo.sequo_api.domain.routing.RoutingDistanceRequest
import dev.orestegabo.sequo_api.domain.routing.StraightLineRoutingDistanceProvider
import org.springframework.beans.factory.annotation.Value
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

data class CartDeliveryQuote(
    val addressId: String?,
    val revision: String,
    val distanceMeters: Int,
    val distanceSource: String,
    val billableKm: Int,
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
)

internal data class ReviewedCart(
    val cart: CommerceCartDto,
    val quote: CartDeliveryQuote,
    val destination: HomeDeliveryDestination?,
    val pricing: OrderPricingSnapshot,
    val relayDestination: dev.orestegabo.sequo_api.domain.relay.RelayDestination? = null,
    val benefits: dev.orestegabo.sequo_api.domain.subscription.DeliveryBenefitReview,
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
    @Value("\${sequo.cart.straight-line-dispatch-origin:}") configuredOrigin: String,
    private val testOrders: dev.orestegabo.sequo_api.domain.testaccess.TestOrderPolicy? = null,
) {
    private val origin = configuredOrigin.takeIf { it.isNotBlank() }?.let {
        val coordinates = it.split(",")
        require(coordinates.size == 2) { "Cart dispatch origin must be latitude,longitude." }
        GeoPoint(coordinates[0].trim().toDouble(), coordinates[1].trim().toDouble())
    }
    private val distanceProvider = StraightLineRoutingDistanceProvider()

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun quote(userId: String, addressId: String? = null, relayPointId: String? = null, deliveryMode: String? = null): CartDeliveryQuote =
        review(userId, addressId, relayPointId, deliveryMode).quote

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    internal fun review(userId: String, addressId: String?, relayPointId: String? = null, deliveryMode: String? = null): ReviewedCart {
        require(addressId != null || relayPointId != null) { "addressId is required for home delivery." }
        val destination = addressId?.let {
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
        val dispatchOrigin = requireNotNull(testOrders?.quoteOrigin(origin,testCart) ?: origin) { "Delivery estimates are unavailable." }
        require(cart.items.isNotEmpty()) { "Cart is empty." }
        require(cart.items.all { it.available }) { "Remove or replace unavailable cart items." }
        val storeRevisions = merchantStores.quoteRevisions(cart.items.mapNotNull { it.product.merchantId })
        val relay = relayPointId?.let {
            require(dev.orestegabo.sequo_api.domain.relay.relayCategoriesAllowed(cart.items.map { item ->
                dev.orestegabo.sequo_api.domain.relay.catalogRelayCategory(item.product.category)
            })) { "This basket is not eligible for relay delivery." }
            relays.requireAvailable(ApiInputPolicy.requiredIdentifier(it, "relayPointId"))
        }
        val deliveryPoint = if (relay != null) {
            GeoPoint(relay.latitude, relay.longitude)
        } else {
            val home = requireNotNull(destination)
            GeoPoint(home.latitude, home.longitude)
        }
        val meters = distanceProvider.estimate(RoutingDistanceRequest(dispatchOrigin, deliveryPoint))
        val baseDelivery = pricing.calculate(DeliveryPricingInput(distanceKm = meters / 1000.0))
        val benefitReview = if(testCart) dev.orestegabo.sequo_api.domain.subscription.DeliveryBenefitReview(baseDelivery,null,null,null,listOf("TEST_NO_FUNDS"))
            else benefits.review(userId, baseDelivery,
            if (relay == null) dev.orestegabo.sequo_api.domain.subscription.SubscriptionDeliveryMode.FastDelivery
            else dev.orestegabo.sequo_api.domain.subscription.SubscriptionDeliveryMode.PointDeRelai)
        val delivery = benefitReview.delivery
        val offers = options.offers(meters / 1000.0, delivery.finalDeliveryFeeCfa)
        val selectedOption = options.select(deliveryMode, offers)
        val total = cart.subtotalCfa.toLong() + delivery.finalDeliveryFeeCfa
        require(total <= Int.MAX_VALUE) { "Cart quote is too large." }
        val orderPricing = OrderPricingSnapshot(cart.subtotalCfa, delivery, total.toInt())
        val snapshot = listOf(
            destination, relay, selectedOption, orderPricing, meters, benefitReview.revisionContext, storeRevisions,
            cart.items.sortedBy { it.id }.map {
                listOf(it.id, it.product, it.quantity, it.productTotalCfa, it.optionTotalCfa, it.selections,
                    it.bargainingThreadId, it.negotiatedPriceExpiresAt?.toString())
            },
        )
        val revision = MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(snapshot)).toHexString()
        val quote = CartDeliveryQuote(
            addressId = destination?.addressId,
            revision = revision,
            distanceMeters = meters,
            distanceSource = distanceProvider.name,
            billableKm = delivery.billableKm,
            productTotalCfa = cart.items.sumOf { requireNotNull(it.productTotalCfa) },
            optionTotalCfa = cart.items.sumOf { requireNotNull(it.optionTotalCfa) },
            serviceFeeCfa = 0,
            deliveryFeeCfa = delivery.finalDeliveryFeeCfa,
            totalCfa = total.toInt(),
            relayPointId = relay?.id,
            fulfillmentMode = if (relay == null) "HOME" else "RELAY",
            deliveryOption = selectedOption,
            availableDeliveryModes = offers,
            deliveryBaseFeeCfa = delivery.baseFeeCfa,
            subscriptionDiscountCfa = delivery.subscriptionDiscountCfa,
            loyaltyDiscountCfa = delivery.loyaltyDiscountCfa,
            referralCreditAppliedCfa = delivery.referralCreditAppliedCfa,
            testOrderAvailable = testCart,
        )
        return ReviewedCart(cart, quote, destination, orderPricing, relay, benefitReview)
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
    ) = authenticated(userId) { quotes.quote(it, addressId, relayPointId, deliveryMode) }
}
