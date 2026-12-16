package dev.orestegabo.sequo_api.domain.order

import dev.orestegabo.sequo_api.domain.operations.ScheduledJob

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.api.ApiStatusException
import dev.orestegabo.sequo_api.config.ApiRequestContext
import dev.orestegabo.sequo_api.domain.payment.PaymentProviderId
import dev.orestegabo.sequo_api.domain.payment.PaymentValidationResult
import dev.orestegabo.sequo_api.domain.payment.PaymentWebhookAcceptedEvent
import dev.orestegabo.sequo_api.domain.payment.PaymentWebhookProviderStatus
import dev.orestegabo.sequo_api.domain.payment.PaymentWebhookEventRepository
import dev.orestegabo.sequo_api.domain.payment.PaymentWebhookReconciliationStatus
import dev.orestegabo.sequo_api.domain.payment.PaymentTransactionClaimRepository
import dev.orestegabo.sequo_api.domain.payment.PaymentTransactionClaimRecord
import dev.orestegabo.sequo_api.domain.payment.PaymentReconciliationFailureRecorder
import dev.orestegabo.sequo_api.domain.payment.paymentTransactionClaimId
import dev.orestegabo.sequo_api.domain.payment.toAcceptedEvent
import dev.orestegabo.sequo_api.domain.pricing.DeliveryPricingBreakdown
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.FetchType
import jakarta.persistence.ForeignKey
import jakarta.persistence.Id
import jakarta.persistence.JoinColumn
import jakarta.persistence.LockModeType
import jakarta.persistence.ManyToOne
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import dev.orestegabo.sequo_api.domain.catalog.FoodCustomizationSelection
import jakarta.persistence.Table
import dev.orestegabo.sequo_api.domain.auth.User
import java.time.Instant
import org.springframework.data.domain.PageRequest
import org.springframework.data.jpa.repository.JpaRepository
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.event.TransactionPhase
import org.springframework.transaction.event.TransactionalEventListener

enum class PendingPaymentCheckoutStatus {
    AWAITING_WEBHOOK,
    COMPLETED,
    FAILED,
    CANCELLED,
}

@Entity
@Table(name = "pending_payment_checkouts")
class PendingPaymentCheckoutRecord(
    @Id @Column(name = "checkout_id") val checkoutId: String,
    @Column(name = "customer_id", nullable = false) val customerId: String,
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "customer_id", insertable = false, updatable = false, foreignKey = ForeignKey(name = "fk_pending_payment_checkouts_customer"))
    val customer: User? = null,
    @Column(name = "payment_provider", nullable = false, length = 64) val paymentProvider: String,
    @Column(name = "payment_reference", nullable = false) val paymentReference: String,
    @Column(name = "amount_cfa", nullable = false) val amountCfa: Int,
    @Column(name = "request_payload", nullable = false, columnDefinition = "text") val requestPayload: String,
    @Column(name = "pricing_payload", nullable = false, columnDefinition = "text") val pricingPayload: String,
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 32) var status: PendingPaymentCheckoutStatus,
    @Column(name = "created_at", nullable = false) val createdAt: Instant,
    @Column(name = "updated_at", nullable = false) var updatedAt: Instant,
    @Column(name = "completed_at") var completedAt: Instant? = null,
    @Column(name = "provider_reference") var providerReference: String? = null,
    @Column(name = "welcome_credit_applied_cfa", nullable = false) val welcomeCreditAppliedCfa: Int = 0,
)

interface PendingPaymentCheckoutRepository : JpaRepository<PendingPaymentCheckoutRecord, String> {
    fun findByStatus(status: PendingPaymentCheckoutStatus): List<PendingPaymentCheckoutRecord>
    fun findByCheckoutIdAndCustomerId(checkoutId: String, customerId: String): PendingPaymentCheckoutRecord?
    fun findByCustomerIdOrderByCreatedAtDesc(customerId: String): List<PendingPaymentCheckoutRecord>
    fun findFirstByCustomerIdAndWelcomeCreditAppliedCfaGreaterThanAndStatusOrderByCreatedAtDesc(
        customerId: String,
        welcomeCreditAppliedCfa: Int,
        status: PendingPaymentCheckoutStatus,
    ): PendingPaymentCheckoutRecord?
    fun findFirstByCustomerIdAndWelcomeCreditAppliedCfaGreaterThanAndStatusInOrderByCreatedAtDesc(
        customerId: String,
        welcomeCreditAppliedCfa: Int,
        statuses: Collection<PendingPaymentCheckoutStatus>,
    ): PendingPaymentCheckoutRecord?
    @Query("""
        select count(p) > 0 from PendingPaymentCheckoutRecord p
        where p.customerId = :customerId and p.status = :status
          and substring(p.paymentReference, 1, length(:testPaymentPrefix)) <> :testPaymentPrefix
          and substring(p.paymentReference, 1, length(:sandboxPaymentPrefix)) <> :sandboxPaymentPrefix
    """)
    fun hasPendingRealPayment(
        customerId: String,
        status: PendingPaymentCheckoutStatus,
        testPaymentPrefix: String,
        sandboxPaymentPrefix: String,
    ): Boolean

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from PendingPaymentCheckoutRecord p where p.checkoutId = :checkoutId")
    fun lockForReconciliation(checkoutId: String): PendingPaymentCheckoutRecord?
}

sealed class PaymentReconciliationResult {
    data class Fulfilled(val fulfillment: PersistedOrderFulfillment, val reason: String = "fulfilled") : PaymentReconciliationResult()
    data class Ignored(val reason: String) : PaymentReconciliationResult()
    data class ReviewRequired(val reason: String) : PaymentReconciliationResult()
}

@Service
class PendingPaymentCheckoutService(
    private val pendingCheckouts: PendingPaymentCheckoutRepository,
    private val fulfillmentPersistence: OrderFulfillmentPersistenceService,
    private val benefits: dev.orestegabo.sequo_api.domain.subscription.DeliveryBenefitsService,
    private val events: PaymentWebhookEventRepository,
    private val claims: PaymentTransactionClaimRepository,
    private val orders: CustomerOrderRecordRepository,
    private val entityManager: jakarta.persistence.EntityManager,
    private val merchantStores: dev.orestegabo.sequo_api.domain.store.MerchantStoreService,
) {
    private val objectMapper = ObjectMapper()
    private val logger = LoggerFactory.getLogger(javaClass)

    @Transactional(rollbackFor = [Exception::class])
    fun recordAwaitingWebhook(
        request: OrderProcessingRequest,
        result: OrderProcessingResult.AwaitingPaymentValidation,
        createdAt: Instant = Instant.now(),
    ) {
        recordLegacySubmission(request, result, createdAt)
    }

    @Transactional(readOnly = true)
    fun replayLegacySubmission(request: OrderProcessingRequest): OrderProcessingResult? {
        val existing = pendingCheckouts.findById(request.checkoutId).orElse(null)
        if (existing == null) {
            // Older paid orders may predate the durable checkout snapshot.
            if (orders.findByCheckoutId(request.checkoutId) != null) throw checkoutConflict("missing_checkout_snapshot")
            return null
        }
        if (existing.customerId != request.customerId || objectMapper.readPendingRequest(existing.requestPayload) != request) {
            throw checkoutConflict("checkout_intent_mismatch")
        }
        val pricing = objectMapper.readPricingSnapshot(existing.pricingPayload)
        return when (existing.status) {
            PendingPaymentCheckoutStatus.AWAITING_WEBHOOK -> OrderProcessingResult.AwaitingPaymentValidation(
                pricing, PaymentValidationResult.pending("Payment is still awaiting confirmation."), emptyList(),
            )
            PendingPaymentCheckoutStatus.COMPLETED -> request.toAcceptedForFulfillment(
                pricing, existing.providerReference ?: existing.paymentReference,
            )
            PendingPaymentCheckoutStatus.FAILED, PendingPaymentCheckoutStatus.CANCELLED -> OrderProcessingResult.Rejected(
                OrderRejectionReason("payment_not_validated", "Payment was not validated for this checkout."), emptyList(),
            )
        }
    }

    internal fun requireLegacyPickupOpen(request: OrderProcessingRequest) {
        if (request.route == OrderRoute.Pickup) {
            merchantStores.requireOpenForLegacyPickup(request.lines.map { it.sellerId })
        }
    }

    @Transactional(rollbackFor = [Exception::class])
    fun recordLegacySubmission(
        request: OrderProcessingRequest,
        result: OrderProcessingResult,
        now: Instant = Instant.now(),
    ): OrderProcessingResult {
        replayLegacySubmission(request)?.let { return it }
        if (request.route == OrderRoute.Pickup && result !is OrderProcessingResult.Rejected) {
            merchantStores.lockKnownMerchantsForPickup(request.lines.map { it.sellerId })
            replayLegacySubmission(request)?.let { return it }
            requireLegacyPickupOpen(request)
        }
        when (result) {
            is OrderProcessingResult.AwaitingPaymentValidation ->
                recordCartCheckout(request, result.pricing, PendingPaymentCheckoutStatus.AWAITING_WEBHOOK, now)
            is OrderProcessingResult.AcceptedForFulfillment -> {
                val reference = result.order.payment.providerReference?.takeIf { it.isNotBlank() }
                    ?: throw checkoutConflict("missing_provider_reference")
                val checkout = recordCartCheckout(request, result.order.pricing, PendingPaymentCheckoutStatus.COMPLETED, now)
                if (!claimProviderTransaction(request.paymentProvider.value, reference, checkout.checkoutId, "legacy:${checkout.checkoutId}")) {
                    throw checkoutConflict("provider_transaction_already_used")
                }
                checkout.providerReference = reference
                fulfillmentPersistence.persistAcceptedOrder(request, result, now)
            }
            is OrderProcessingResult.Rejected -> Unit
        }
        return result
    }

    private fun checkoutConflict(reason: String): ApiStatusException {
        logger.atWarn().addKeyValue("reason", reason).addKeyValue("requestId", ApiRequestContext.currentId())
            .log("Legacy checkout could not be recorded")
        return ApiStatusException(HttpStatus.CONFLICT, "This checkout is already in use or the payment could not be confirmed.")
    }

    @Transactional(rollbackFor = [Exception::class])
    internal fun recordCartCheckout(
        request: OrderProcessingRequest,
        pricing: OrderPricingSnapshot,
        status: PendingPaymentCheckoutStatus,
        now: Instant = Instant.now(),
    ): PendingPaymentCheckoutRecord =
        PendingPaymentCheckoutRecord(
            checkoutId = request.checkoutId,
            customerId = request.customerId,
            paymentProvider = request.paymentProvider.value,
            paymentReference = request.paymentReference,
            amountCfa = pricing.totalCfa,
            requestPayload = objectMapper.writeValueAsString(request.toPendingPayload()),
            pricingPayload = objectMapper.writeValueAsString(pricing),
            status = status,
            createdAt = now,
            updatedAt = now,
            completedAt = now.takeUnless { status == PendingPaymentCheckoutStatus.AWAITING_WEBHOOK },
            welcomeCreditAppliedCfa = pricing.welcomeCreditAppliedCfa,
        ).also(entityManager::persist)

    @Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = [Exception::class])
    fun reconcile(event: PaymentWebhookAcceptedEvent, readyBefore: Instant? = null): PaymentReconciliationResult {
        val receipt = events.lockForReconciliation("${event.provider.value}:${event.eventId}")
            ?: return PaymentReconciliationResult.Ignored("verified_receipt_not_found")
        if (readyBefore != null && (receipt.reconciledAt ?: receipt.receivedAt).isAfter(readyBefore))
            return PaymentReconciliationResult.Ignored("verified_receipt_not_due")
        if (receipt.reconciliationStatus == PaymentWebhookReconciliationStatus.LEGACY_REVIEW_REQUIRED)
            return PaymentReconciliationResult.Ignored("legacy_event_review_required")
        val canonical = receipt.toAcceptedEvent()
        if (receipt.reconciliationStatus == PaymentWebhookReconciliationStatus.FULFILLED) {
            return existingFulfillment(canonical.checkoutId)?.let { PaymentReconciliationResult.Fulfilled(it, "already_fulfilled") }
                ?: PaymentReconciliationResult.ReviewRequired("completed_checkout_without_order")
        }
        if (receipt.reconciliationStatus !in setOf(PaymentWebhookReconciliationStatus.PENDING, PaymentWebhookReconciliationStatus.ERROR))
            return PaymentReconciliationResult.Ignored(receipt.reconciliationReason ?: "receipt_already_processed")

        // Reconstruct every financial field from immutable accepted evidence, never the listener argument.
        val result = reconcileVerified(canonical)
        receipt.reconciliationStatus = when (result) {
            is PaymentReconciliationResult.Fulfilled -> PaymentWebhookReconciliationStatus.FULFILLED
            is PaymentReconciliationResult.Ignored -> PaymentWebhookReconciliationStatus.IGNORED
            is PaymentReconciliationResult.ReviewRequired -> PaymentWebhookReconciliationStatus.REVIEW_REQUIRED
        }
        receipt.reconciliationReason = when (result) {
            is PaymentReconciliationResult.Fulfilled -> result.reason
            is PaymentReconciliationResult.Ignored -> result.reason
            is PaymentReconciliationResult.ReviewRequired -> result.reason
        }
        receipt.reconciledAt = Instant.now()
        events.save(receipt)
        return result
    }

    private fun existingFulfillment(checkoutId: String): PersistedOrderFulfillment? {
        val stored = orders.findByCheckoutId(checkoutId) ?: return null
        return fulfillmentPersistence.loadPersisted(stored)
    }

    private fun reconcileVerified(event: PaymentWebhookAcceptedEvent): PaymentReconciliationResult {
        val pending = pendingCheckouts.lockForReconciliation(event.checkoutId)
            ?: return PaymentReconciliationResult.ReviewRequired("pending_checkout_not_found")

        if (pending.paymentReference.startsWith(dev.orestegabo.sequo_api.domain.testaccess.TEST_ORDER_REFERENCE)) return PaymentReconciliationResult.ReviewRequired("test_checkout_is_not_provider_payment")
        if (event.currency != "XOF") return PaymentReconciliationResult.ReviewRequired("currency_mismatch")
        if (event.provider.value != pending.paymentProvider) return PaymentReconciliationResult.ReviewRequired("provider_mismatch")
        if (event.paymentReference != pending.paymentReference) return PaymentReconciliationResult.ReviewRequired("payment_reference_mismatch")
        if (event.amountCfa != pending.amountCfa) return PaymentReconciliationResult.ReviewRequired("amount_mismatch")

        if (pending.status == PendingPaymentCheckoutStatus.COMPLETED) {
            if (event.status == PaymentWebhookProviderStatus.PENDING) return PaymentReconciliationResult.Ignored("pending_after_completion")
            if (event.status != PaymentWebhookProviderStatus.VALIDATED) return PaymentReconciliationResult.ReviewRequired("terminal_event_after_completion")
            if (!event.providerReference.isNullOrBlank()) {
                val knownReferences = listOfNotNull(pending.providerReference,
                    orders.findByCheckoutId(pending.checkoutId)?.providerReference).filter { it.isNotBlank() }
                // Preserve historical values. A null pending reference does not erase known paid
                // evidence, and contradictory stored references require operator review.
                if (knownReferences.any { it != event.providerReference })
                    return PaymentReconciliationResult.ReviewRequired("completed_checkout_provider_reference_mismatch")
            }
            return existingFulfillment(pending.checkoutId)?.let { PaymentReconciliationResult.Fulfilled(it, "already_fulfilled") }
                ?: PaymentReconciliationResult.ReviewRequired("completed_checkout_without_order")
        }
        if (pending.status != PendingPaymentCheckoutStatus.AWAITING_WEBHOOK) {
            if (event.status == PaymentWebhookProviderStatus.VALIDATED)
                return PaymentReconciliationResult.ReviewRequired("validated_payment_after_${pending.status.name.lowercase()}_checkout")
            return PaymentReconciliationResult.Ignored("checkout_not_awaiting_webhook")
        }

        when (event.status) {
            PaymentWebhookProviderStatus.PENDING -> return PaymentReconciliationResult.Ignored("webhook_still_pending")
            PaymentWebhookProviderStatus.FAILED,
            PaymentWebhookProviderStatus.CANCELLED -> {
                val now = event.receivedAt
                pending.status = if (event.status == PaymentWebhookProviderStatus.FAILED) PendingPaymentCheckoutStatus.FAILED else PendingPaymentCheckoutStatus.CANCELLED
                pending.updatedAt = now
                pending.completedAt = now
                pending.providerReference = event.providerReference
                benefits.release(pending.checkoutId, pending.customerId)
                pendingCheckouts.save(pending)
                return PaymentReconciliationResult.Ignored("payment_${event.status.name.lowercase()}")
            }
            PaymentWebhookProviderStatus.VALIDATED -> Unit
        }

        event.providerReference?.takeIf { it.isNotBlank() }?.let { reference ->
            if (!claimProviderTransaction(event.provider.value, reference, pending.checkoutId, event.eventId)) {
                return PaymentReconciliationResult.ReviewRequired("provider_transaction_reference_already_used")
            }
        }

        val request = objectMapper.readPendingRequest(pending.requestPayload)
        val pricing = objectMapper.readPricingSnapshot(pending.pricingPayload)
        val accepted = request.toAcceptedForFulfillment(pricing, event.providerReference ?: event.paymentReference)
        if (!dev.orestegabo.sequo_api.domain.testaccess.isNoFundsTestOrder(pending.paymentReference)) benefits.complete(pending.checkoutId, pending.customerId)
        val fulfilled = fulfillmentPersistence.persistAcceptedOrder(request, accepted, event.receivedAt)

        pending.status = PendingPaymentCheckoutStatus.COMPLETED
        pending.updatedAt = event.receivedAt
        pending.completedAt = event.receivedAt
        pending.providerReference = event.providerReference ?: event.paymentReference
        pendingCheckouts.save(pending)

        return PaymentReconciliationResult.Fulfilled(fulfilled)
    }

    private fun claimProviderTransaction(provider: String, reference: String, checkoutId: String, sourceId: String): Boolean {
        val claimId = paymentTransactionClaimId(provider, reference)
        val existing = claims.findById(claimId).orElse(null)
        if ((existing != null && existing.checkoutId != checkoutId) || claims.paidReferenceExistsElsewhere(provider, reference, checkoutId)) {
            return false
        }
        if (existing == null) {
            // The provider/reference uniqueness constraint also covers two transactions that both found no earlier claim.
            entityManager.persist(PaymentTransactionClaimRecord(claimId, provider, reference, checkoutId,
                firstEventId = sourceId, claimedAt = Instant.now()))
        }
        return true
    }
}

@Component
class PaymentWebhookReconciliationListener(
    private val pendingPaymentCheckouts: PendingPaymentCheckoutService,
    private val failureRecorder: PaymentReconciliationFailureRecorder,
    private val receipts: PaymentWebhookEventRepository,
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val scheduledJob = ScheduledJob("payment-reconciliation")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    fun onPaymentWebhookAccepted(event: PaymentWebhookAcceptedEvent) = reconcileSafely(event)

    @Scheduled(
        initialDelayString = "\${sequo.payments.reconciliation.fixed-delay-ms:30000}",
        fixedDelayString = "\${sequo.payments.reconciliation.fixed-delay-ms:30000}",
    )
    fun recoverVerifiedReceipts() = scheduledJob.run { recoverVerifiedReceipts(Instant.now()) }

    internal fun recoverVerifiedReceipts(at: Instant) {
        // Give the after-commit listener time to run. The locked recheck also skips a receipt
        // another worker recently attempted, even if both workers selected it.
        val readyBefore = at.minusSeconds(30)
        for (receipt in receipts.findReadyForReconciliation(readyBefore, PageRequest.of(0, 32))) {
            if (Thread.currentThread().isInterrupted) break
            reconcileSafely(receipt.toAcceptedEvent(), readyBefore)
        }
    }

    private fun reconcileSafely(event: PaymentWebhookAcceptedEvent, readyBefore: Instant? = null) {
        val receiptRef = paymentTransactionClaimId(event.provider.value, event.eventId)
        try {
            val result = pendingPaymentCheckouts.reconcile(event, readyBefore)
            if (result is PaymentReconciliationResult.ReviewRequired) {
                logger.atWarn().addKeyValue("provider", event.provider.value).addKeyValue("reason", result.reason)
                    .addKeyValue("receiptRef", receiptRef).addKeyValue("requestId", ApiRequestContext.currentId())
                    .log("Payment reconciliation requires review")
            }
        } catch (failure: Exception) {
            // Keep the durable verified receipt available for retry without exposing payment evidence.
            logger.atWarn().addKeyValue("provider", event.provider.value).addKeyValue("errorType", failure.javaClass.simpleName)
                .addKeyValue("receiptRef", receiptRef).addKeyValue("requestId", ApiRequestContext.currentId())
                .log("Payment reconciliation failed")
            try {
                failureRecorder.record(event)
            } catch (recordingFailure: Exception) {
                logger.atError().addKeyValue("provider", event.provider.value)
                    .addKeyValue("receiptRef", receiptRef)
                    .addKeyValue("errorType", recordingFailure.javaClass.simpleName)
                    .log("Could not record payment reconciliation failure")
            }
        }
    }
}

data class PendingOrderProcessingRequestPayload(
    val checkoutId: String,
    val customerId: String,
    val serviceLevel: OrderServiceLevel,
    val route: OrderRoute,
    val lines: List<PendingOrderLineRequestPayload>,
    val deliveryDistanceKm: Double,
    val referralCreditCfa: Int,
    val paymentProvider: String,
    val paymentReference: String,
    val countryCode: String,
    val homeDestination: HomeDeliveryDestination? = null,
    val relayDestination: dev.orestegabo.sequo_api.domain.relay.RelayDestination? = null,
    val deliveryOption: dev.orestegabo.sequo_api.domain.delivery.DeliveryModeOffer? = null,
    val subscriberPriority: Boolean = false,
)

data class PendingOrderLineRequestPayload(
    val productId: String,
    val sellerId: String,
    val sellerName: String,
    val productName: String,
    val category: OrderProductCategory,
    val quantity: Int,
    val unitPriceCfa: Int,
    val negotiatedUnitPriceCfa: Int?,
    val photoEvidenceType: String,
    val capturedAtEpochMillis: Long?,
    val selections: List<FoodCustomizationSelection> = emptyList(),
    val optionLabel: String? = null,
    val relayCategory: dev.orestegabo.sequo_api.domain.relay.RelayParcelCategory? = null,
    val bargainingLockId: String? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val preparationNote: String? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val packingSnapshot: PaidOrderLinePacking? = null,
)

private fun OrderProcessingRequest.toPendingPayload() = PendingOrderProcessingRequestPayload(
    checkoutId = checkoutId,
    customerId = customerId,
    serviceLevel = serviceLevel,
    route = route,
    lines = lines.map { it.toPendingPayload() },
    deliveryDistanceKm = deliveryDistanceKm,
    referralCreditCfa = referralCreditCfa,
    paymentProvider = paymentProvider.value,
    paymentReference = paymentReference,
    countryCode = countryCode,
    homeDestination = homeDestination,
    relayDestination = relayDestination,
    deliveryOption = deliveryOption,
    subscriberPriority = subscriberPriority,
)

private fun OrderLineRequest.toPendingPayload() = PendingOrderLineRequestPayload(
    productId = productId,
    sellerId = sellerId,
    sellerName = sellerName,
    productName = productName,
    category = category,
    quantity = quantity,
    unitPriceCfa = unitPriceCfa,
    negotiatedUnitPriceCfa = negotiatedUnitPriceCfa,
    bargainingLockId = bargainingLockId,
    photoEvidenceType = when (val evidence = photoEvidence) {
        is ProductPhotoEvidence.LiveCameraCapture -> "LIVE_CAMERA_CAPTURE"
        ProductPhotoEvidence.GenericCatalogImage -> "GENERIC_CATALOG_IMAGE"
        ProductPhotoEvidence.DemoIllustration -> "DEMO_ILLUSTRATION"
        ProductPhotoEvidence.Missing -> "MISSING"
        ProductPhotoEvidence.GalleryUpload -> "GALLERY_UPLOAD"
    },
    capturedAtEpochMillis = (photoEvidence as? ProductPhotoEvidence.LiveCameraCapture)?.capturedAtEpochMillis,
    selections = selections,
    optionLabel = optionLabel,
    relayCategory = relayCategory,
    preparationNote = preparationNote,
    packingSnapshot = packingSnapshot,
)

private fun PendingOrderProcessingRequestPayload.toRequest() = OrderProcessingRequest(
    checkoutId = checkoutId,
    customerId = customerId,
    serviceLevel = serviceLevel,
    route = route,
    lines = lines.map { it.toRequest() },
    deliveryDistanceKm = deliveryDistanceKm,
    referralCreditCfa = referralCreditCfa,
    paymentProvider = PaymentProviderId(paymentProvider),
    paymentReference = paymentReference,
    countryCode = countryCode,
    homeDestination = homeDestination,
    relayDestination = relayDestination,
    deliveryOption = deliveryOption,
    subscriberPriority = subscriberPriority,
)

private fun PendingOrderLineRequestPayload.toRequest() = OrderLineRequest(
    productId = productId,
    sellerId = sellerId,
    sellerName = sellerName,
    productName = productName,
    category = category,
    quantity = quantity,
    unitPriceCfa = unitPriceCfa,
    negotiatedUnitPriceCfa = negotiatedUnitPriceCfa,
    bargainingLockId = bargainingLockId,
    selections = selections,
    optionLabel = optionLabel,
    relayCategory = relayCategory,
    preparationNote = preparationNote,
    packingSnapshot = packingSnapshot,
    photoEvidence = when (photoEvidenceType) {
        "LIVE_CAMERA_CAPTURE" -> ProductPhotoEvidence.LiveCameraCapture(capturedAtEpochMillis ?: 0)
        "GENERIC_CATALOG_IMAGE" -> ProductPhotoEvidence.GenericCatalogImage
        "DEMO_ILLUSTRATION" -> ProductPhotoEvidence.DemoIllustration
        "MISSING" -> ProductPhotoEvidence.Missing
        "GALLERY_UPLOAD" -> ProductPhotoEvidence.GalleryUpload
        else -> throw IllegalArgumentException("Unsupported pending checkout photo evidence type.")
    },
)

internal fun ObjectMapper.readPendingRequest(payload: String): OrderProcessingRequest {
    val root = readTree(payload)
    return OrderProcessingRequest(
        checkoutId = root.requiredText("checkoutId"),
        customerId = root.requiredText("customerId"),
        serviceLevel = OrderServiceLevel.valueOf(root.requiredText("serviceLevel")),
        route = OrderRoute.valueOf(root.requiredText("route")),
        lines = root.requiredArray("lines").map { line ->
            PendingOrderLineRequestPayload(
                productId = line.requiredText("productId"),
                sellerId = line.requiredText("sellerId"),
                sellerName = line.requiredText("sellerName"),
                productName = line.requiredText("productName"),
                category = OrderProductCategory.valueOf(line.requiredText("category")),
                quantity = line.requiredInt("quantity"),
                unitPriceCfa = line.requiredInt("unitPriceCfa"),
                negotiatedUnitPriceCfa = line.optionalInt("negotiatedUnitPriceCfa"),
                bargainingLockId = line.path("bargainingLockId").takeIf { it.isTextual }?.asText(),
                photoEvidenceType = line.requiredText("photoEvidenceType"),
                capturedAtEpochMillis = line.optionalLong("capturedAtEpochMillis"),
                relayCategory = line.path("relayCategory").takeIf { it.isTextual }?.asText()?.let { dev.orestegabo.sequo_api.domain.relay.RelayParcelCategory.valueOf(it) },
                optionLabel = line.path("optionLabel").takeIf { it.isTextual }?.asText(),
                preparationNote = line.path("preparationNote").takeIf { it.isTextual }?.asText(),
                packingSnapshot = line.get("packingSnapshot")?.readPaidLinePacking(),
                selections = line.path("selections").map { selection ->
                    FoodCustomizationSelection(selection.requiredText("groupId"), selection.path("optionIds").map { it.asText() }.toSet())
                },
            ).toRequest()
        },
        deliveryDistanceKm = root.requiredDouble("deliveryDistanceKm"),
        referralCreditCfa = root.requiredInt("referralCreditCfa"),
        paymentProvider = PaymentProviderId(root.requiredText("paymentProvider")),
        paymentReference = root.requiredText("paymentReference"),
        countryCode = root.requiredText("countryCode"),
        deliveryOption = root.get("deliveryOption")?.takeUnless { it.isNull }?.let { dev.orestegabo.sequo_api.domain.delivery.readDeliveryModeOffer(it.toString()) },
        subscriberPriority = root.path("subscriberPriority").asBoolean(false),
        relayDestination = root.get("relayDestination")?.takeUnless { it.isNull }?.let { dev.orestegabo.sequo_api.domain.relay.readRelayDestination(it.toString()) },
        homeDestination = root.get("homeDestination")?.takeUnless { it.isNull }?.let {
            HomeDeliveryDestination(
                it.requiredText("addressId"), it.requiredText("label"), it.requiredText("recipientName"),
                it.requiredText("phoneNumber"), it.requiredText("city"), it.path("area").takeIf { node -> node.isTextual }?.asText(),
                it.path("streetHint").takeIf { node -> node.isTextual }?.asText(), it.requiredDouble("latitude"), it.requiredDouble("longitude"),
            )
        },
    )
}

internal fun ObjectMapper.readPricingSnapshot(payload: String): OrderPricingSnapshot {
    val root = readTree(payload)
    val delivery = root.requiredObject("delivery")
    return OrderPricingSnapshot(
        itemSubtotalCfa = root.requiredInt("itemSubtotalCfa"),
        delivery = DeliveryPricingBreakdown(
            billableKm = delivery.requiredInt("billableKm"),
            baseFeeCfa = delivery.requiredInt("baseFeeCfa"),
            subscriptionDiscountCfa = delivery.requiredInt("subscriptionDiscountCfa"),
            referralCreditAppliedCfa = delivery.requiredInt("referralCreditAppliedCfa"),
            finalDeliveryFeeCfa = delivery.requiredInt("finalDeliveryFeeCfa"),
            loyaltyDiscountCfa = delivery.path("loyaltyDiscountCfa").asInt(0),
        ),
        totalCfa = root.requiredInt("totalCfa"),
        welcomeCreditAppliedCfa = root.optionalInt("welcomeCreditAppliedCfa") ?: 0,
    )
}

private fun com.fasterxml.jackson.databind.JsonNode.requiredText(name: String): String =
    get(name)?.takeIf { it.isTextual && it.textValue().isNotBlank() }?.textValue()
        ?: throw IllegalArgumentException("Pending checkout field $name is required.")

private fun com.fasterxml.jackson.databind.JsonNode.requiredInt(name: String): Int =
    get(name)?.takeIf { it.isInt }?.intValue()
        ?: throw IllegalArgumentException("Pending checkout field $name must be an integer.")

private fun com.fasterxml.jackson.databind.JsonNode.optionalInt(name: String): Int? =
    get(name)?.takeIf { it.isInt }?.intValue()

private fun com.fasterxml.jackson.databind.JsonNode.optionalLong(name: String): Long? =
    get(name)?.takeIf { it.isNumber }?.longValue()

private fun com.fasterxml.jackson.databind.JsonNode.requiredDouble(name: String): Double =
    get(name)?.takeIf { it.isNumber }?.doubleValue()
        ?: throw IllegalArgumentException("Pending checkout field $name must be numeric.")

private fun com.fasterxml.jackson.databind.JsonNode.requiredObject(name: String): com.fasterxml.jackson.databind.JsonNode =
    get(name)?.takeIf { it.isObject }
        ?: throw IllegalArgumentException("Pending checkout field $name must be an object.")

private fun com.fasterxml.jackson.databind.JsonNode.requiredArray(name: String): List<com.fasterxml.jackson.databind.JsonNode> {
    val node = get(name)?.takeIf { it.isArray }
        ?: throw IllegalArgumentException("Pending checkout field $name must be an array.")
    return node.toList()
}

internal fun OrderProcessingRequest.toAcceptedForFulfillment(
    pricing: OrderPricingSnapshot,
    providerReference: String,
): OrderProcessingResult.AcceptedForFulfillment {
    val provisionalOrder = ProcessedOrder(
        orderId = checkoutId.toOrderId(),
        checkoutId = checkoutId,
        serviceLevel = serviceLevel,
        pricing = pricing,
        payment = PaymentValidationResult.validated(providerReference),
        fulfillmentPlan = planFulfillment(),
        confirmation = OrderConfirmation(title = "", message = ""),
    )
    val order = provisionalOrder.copy(
        confirmation = OrderConfirmation(
            title = "Order paid",
            message = "Sequo confirmed ${pricing.totalCfa} CFA and sent the order for seller acceptance.",
        )
    )
    return OrderProcessingResult.AcceptedForFulfillment(
        order = order,
        events = listOf(
            OrderFlowEvent(OrderFlowStage.ValidateOrder, OrderFlowStepStatus.Passed, "Pending checkout was restored for provider reconciliation."),
            OrderFlowEvent(OrderFlowStage.CalculateTotal, OrderFlowStepStatus.Passed, "Stored checkout total was reused for reconciliation."),
            OrderFlowEvent(OrderFlowStage.ProcessPayment, OrderFlowStepStatus.Passed, "Payment was validated by provider webhook."),
            OrderFlowEvent(OrderFlowStage.SendConfirmation, OrderFlowStepStatus.Passed, "Customer confirmation was prepared."),
            OrderFlowEvent(OrderFlowStage.SendToMerchant, OrderFlowStepStatus.Passed, "Paid order is ready for seller acceptance."),
        ),
    )
}

private fun OrderProcessingRequest.planFulfillment(): FulfillmentPlan {
    val requiresConsolidation = route == OrderRoute.GroupedSequo || lines.map { it.sellerId }.distinct().size > 1
    val status = when (route) {
        OrderRoute.FastDelivery -> "Paid, waiting for seller preparation"
        OrderRoute.GroupedSequo -> "Paid, waiting for Sequo consolidation"
        OrderRoute.Pickup -> "Paid, waiting for pickup readiness"
        OrderRoute.PointDeRelai -> "Paid, waiting for Point de Relai routing"
    }
    val priority = if (serviceLevel.isPrime) FulfillmentPriority.Prime else FulfillmentPriority.Standard

    return FulfillmentPlan(
        route = route,
        serviceLevel = serviceLevel,
        priority = priority,
        requiresConsolidation = requiresConsolidation,
        customerFacingStatus = status,
    )
}
