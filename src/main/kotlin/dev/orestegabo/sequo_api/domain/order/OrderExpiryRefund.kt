package dev.orestegabo.sequo_api.domain.order

import dev.orestegabo.sequo_api.domain.operations.ScheduledJob
import dev.orestegabo.sequo_api.domain.payment.KkiapayConfiguration
import dev.orestegabo.sequo_api.domain.payment.KkiapayPaymentProviderAdapter
import dev.orestegabo.sequo_api.domain.payment.PaymentRefundRequest
import dev.orestegabo.sequo_api.domain.payment.PaymentRefundResult
import dev.orestegabo.sequo_api.domain.payment.PaymentValidationStatus
import dev.orestegabo.sequo_api.domain.payment.SequoPaymentProviders
import dev.orestegabo.sequo_api.domain.testaccess.isNoFundsTestOrder
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.core.task.TaskRejectedException
import org.springframework.data.domain.PageRequest
import org.springframework.scheduling.TaskScheduler
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.event.TransactionalEventListener
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.Instant

enum class OrderExpiryRefundState { QUEUED, SUBMITTING, SUBMITTED, REVIEW_REQUIRED }

internal data class OrderExpiryRefundQueued(val orderId: String)

/** Called under the parent lock in the transaction that cancels an unfulfilled order. */
internal fun CustomerOrderRecord.recordExpiryRefund(at: Instant): Boolean {
    if (expiryRefundState != null || isNoFundsTestOrder(paymentReference) || totalCfa <= 0) return false
    val canSubmit = hasLiveExpiryRefundPayment()
    expiryRefundState = if (canSubmit) OrderExpiryRefundState.QUEUED else OrderExpiryRefundState.REVIEW_REQUIRED
    expiryRefundUpdatedAt = at
    return canSubmit
}

private fun CustomerOrderRecord.hasLiveExpiryRefundPayment() =
    orderStatus == CustomerOrderStatus.CANCELLED && deliveredAt == null &&
        paymentStatus == PaymentValidationStatus.Validated && paymentProvider == SequoPaymentProviders.Kkiapay.value &&
        providerReference?.startsWith("live:") == true && !isNoFundsTestOrder(paymentReference) && totalCfa > 0

@Service
class OrderExpiryRefundService(
    private val orders: CustomerOrderRecordRepository,
    private val config: KkiapayConfiguration,
    private val provider: KkiapayPaymentProviderAdapter,
    transactions: PlatformTransactionManager,
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val transaction = TransactionTemplate(transactions).apply {
        propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
    }

    fun run(at: Instant = Instant.now()) {
        val batch = PageRequest.of(0, 20)
        val staleAt = at.minus(Duration.ofMinutes(5))
        // A crashed sender may have reached the provider. Preserve that ambiguity instead of sending again.
        orders.findExpiryRefundOrderIds(OrderExpiryRefundState.SUBMITTING, staleAt, batch).forEach { id ->
            transaction.executeWithoutResult {
                val order = orders.lockForCompletion(id) ?: return@executeWithoutResult
                if (order.expiryRefundState == OrderExpiryRefundState.SUBMITTING &&
                    order.expiryRefundUpdatedAt?.isAfter(staleAt) == false
                ) recordState(order, OrderExpiryRefundState.REVIEW_REQUIRED, at)
            }
        }
        orders.findExpiryRefundOrderIds(OrderExpiryRefundState.QUEUED, at, batch).forEach { id ->
            if (!Thread.currentThread().isInterrupted) submit(id, at)
        }
    }

    internal fun submit(orderId: String, at: Instant = Instant.now()) {
        val request = transaction.execute {
            val order = orders.lockForCompletion(orderId) ?: return@execute null
            if (order.expiryRefundState != OrderExpiryRefundState.QUEUED) return@execute null
            if (!order.hasLiveExpiryRefundPayment() || !config.refundsEnabled || config.sandbox || !config.ready()) {
                recordState(order, OrderExpiryRefundState.REVIEW_REQUIRED, at)
                return@execute null
            }
            recordState(order, OrderExpiryRefundState.SUBMITTING, at)
            PaymentRefundRequest(
                orderId = order.id,
                provider = SequoPaymentProviders.Kkiapay,
                amountCfa = order.totalCfa,
                providerReference = requireNotNull(order.providerReference),
                countryCode = "TG",
                reason = "Merchant confirmation expired before fulfillment.",
            )
        } ?: return

        // This is the only external money call. The claim is committed and no locks are held.
        val next = try {
            when (provider.issueRefundInstruction(request)) {
                is PaymentRefundResult.Triggered -> OrderExpiryRefundState.SUBMITTED
                is PaymentRefundResult.Pending, is PaymentRefundResult.Blocked, is PaymentRefundResult.Failed ->
                    OrderExpiryRefundState.REVIEW_REQUIRED
            }
        } catch (failure: RuntimeException) {
            logger.warn("Expiry refund provider outcome requires review for order {} ({})", orderId, failure.javaClass.simpleName)
            OrderExpiryRefundState.REVIEW_REQUIRED
        }
        transaction.executeWithoutResult {
            val order = orders.lockForCompletion(orderId) ?: return@executeWithoutResult
            // A late positive reply is useful even if recovery has already flagged the stale claim.
            if (order.expiryRefundState == OrderExpiryRefundState.SUBMITTING ||
                (order.expiryRefundState == OrderExpiryRefundState.REVIEW_REQUIRED && next == OrderExpiryRefundState.SUBMITTED)
            ) recordState(order, next, maxOf(Instant.now(), at))
        }
    }

    private fun recordState(order: CustomerOrderRecord, state: OrderExpiryRefundState, at: Instant) {
        order.expiryRefundState = state
        order.expiryRefundUpdatedAt = maxOf(order.expiryRefundUpdatedAt ?: at, at)
        order.updatedAt = maxOf(order.updatedAt, at)
        if (state == OrderExpiryRefundState.REVIEW_REQUIRED) {
            logger.warn("Shop confirmation refund requires payment review for order {}", order.id)
        }
    }
}

@Component
@ConditionalOnProperty(
    prefix = "sequo.merchant-fulfillment.expiry-refund.scheduler",
    name = ["enabled"],
    havingValue = "true",
    matchIfMissing = true,
)
class OrderExpiryRefundScheduler(
    private val refunds: OrderExpiryRefundService,
    private val scheduler: TaskScheduler,
) {
    private val scheduledJob = ScheduledJob("order-expiry-refund")

    @TransactionalEventListener
    internal fun onQueued(event: OrderExpiryRefundQueued) {
        try {
            scheduler.schedule({ refunds.submit(event.orderId) }, Instant.now())
        } catch (_: TaskRejectedException) {
            // The committed queue is recovered by the scheduled scan, including after a restart.
        }
    }

    @Scheduled(fixedDelayString = "\${sequo.merchant-fulfillment.expiry-refund.scheduler.fixed-delay-ms:15000}")
    fun recover() = scheduledJob.run { refunds.run() }
}
