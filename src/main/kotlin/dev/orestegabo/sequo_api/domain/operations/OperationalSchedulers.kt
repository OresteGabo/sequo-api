package dev.orestegabo.sequo_api.domain.operations

import dev.orestegabo.sequo_api.domain.delivery.AutomaticDeliveryDispatchService
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionService
import dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionSnapshot
import dev.orestegabo.sequo_api.domain.delivery.DeliveryDispatchRunResult
import dev.orestegabo.sequo_api.domain.delivery.DeliveryReadinessDispatchService
import dev.orestegabo.sequo_api.domain.delivery.MerchantFulfillmentService
import dev.orestegabo.sequo_api.domain.delivery.MerchantFulfillmentSlaWarning
import dev.orestegabo.sequo_api.domain.notification.DeviceTokenService
import dev.orestegabo.sequo_api.domain.notification.NotificationOutboxWorker
import dev.orestegabo.sequo_api.domain.notification.NotificationOutboxWorkerRunResult
import dev.orestegabo.sequo_api.domain.notification.NotificationProviderDeliveryWorker
import dev.orestegabo.sequo_api.domain.notification.NotificationProviderDeliveryWorkerResult
import dev.orestegabo.sequo_api.domain.auth.RefreshSessionService
import dev.orestegabo.sequo_api.domain.relay.RelayParcel
import dev.orestegabo.sequo_api.domain.relay.RelayParcelApplicationService
import dev.orestegabo.sequo_api.domain.settlement.MerchantPayoutAccrual
import dev.orestegabo.sequo_api.domain.settlement.SettlementPersistenceService
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/** Fixed-delay jobs skip a few scheduled ticks after a batch-level failure. */
internal class ScheduledJob(private val name: String, private val now: () -> Instant = Instant::now) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private var nextRunAt = Instant.MIN
    private var consecutiveFailures = 0

    fun run(action: () -> Unit) {
        if (Thread.currentThread().isInterrupted || now().isBefore(nextRunAt)) return
        try {
            action()
            consecutiveFailures = 0
            nextRunAt = Instant.MIN
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (failure: Exception) {
            if (Thread.currentThread().isInterrupted) return
            consecutiveFailures = (consecutiveFailures + 1).coerceAtMost(5)
            val retrySeconds = (60L shl (consecutiveFailures - 1)).coerceAtMost(900L)
            nextRunAt = now().plusSeconds(retrySeconds)
            logger.atWarn().addKeyValue("job", name).addKeyValue("retryAfterSeconds", retrySeconds)
                .addKeyValue("errorType", failure.javaClass.simpleName)
                .log("Scheduled job failed; delaying its next attempt")
        }
    }
}

@Component
@ConditionalOnProperty(
    prefix = "sequo.notifications.outbox-worker",
    name = ["enabled"],
    havingValue = "true",
)
class NotificationOutboxScheduler(
    private val worker: NotificationOutboxWorker,
    @Value("\${sequo.notifications.outbox-worker.limit:20}") private val limit: Int,
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val workerId = "notification-outbox-${UUID.randomUUID()}"
    private val scheduledJob = ScheduledJob("notification-outbox")

    @Scheduled(fixedDelayString = "\${sequo.notifications.outbox-worker.fixed-delay-ms:30000}")
    fun run() = scheduledJob.run { runOnce() }

    fun runOnce(): NotificationOutboxWorkerRunResult {
        val result = worker.dispatchReady(workerId = workerId, limit = limit.coerceIn(1, 100))
        if (result.claimedEvents > 0 || result.failedEventIds.isNotEmpty()) {
            logger.info(
                "Notification outbox run scanned={}, claimed={}, dispatched={}, failed={}",
                result.scannedEvents,
                result.claimedEvents,
                result.dispatchedMessages,
                result.failedEventIds.size,
            )
        }
        return result
    }
}

@Component
@ConditionalOnProperty(
    prefix = "sequo.notifications.device-token-pruning",
    name = ["enabled"],
    havingValue = "true",
)
class DeviceTokenPruningScheduler(
    private val deviceTokens: DeviceTokenService,
    @Value("\${sequo.notifications.device-token-pruning.retention-days:90}") private val retentionDays: Long,
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val scheduledJob = ScheduledJob("device-token-pruning")

    @Scheduled(fixedDelayString = "\${sequo.notifications.device-token-pruning.fixed-delay-ms:86400000}")
    fun run() = scheduledJob.run { runOnce() }

    fun runOnce(): Int {
        val deleted = deviceTokens.pruneInactiveTokens(
            updatedBefore = Instant.now().minus(Duration.ofDays(retentionDays.coerceAtLeast(1))),
        )
        if (deleted > 0) logger.info("Device-token pruning removed {} inactive tokens.", deleted)
        return deleted
    }
}

@Component
@ConditionalOnProperty(
    prefix = "sequo.notifications.provider-delivery-worker",
    name = ["enabled"],
    havingValue = "true",
)
class NotificationProviderDeliveryScheduler(
    private val worker: NotificationProviderDeliveryWorker,
    @Value("\${sequo.notifications.provider-delivery-worker.limit:50}") private val limit: Int,
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val scheduledJob = ScheduledJob("notification-provider-delivery")

    @Scheduled(fixedDelayString = "\${sequo.notifications.provider-delivery-worker.fixed-delay-ms:30000}")
    fun run() = scheduledJob.run { runOnce() }

    fun runOnce(): NotificationProviderDeliveryWorkerResult {
        val result = worker.dispatchReady(limit = limit.coerceIn(1, 200))
        if (result.scannedDeliveries > 0) {
            logger.info(
                "Notification provider delivery run scanned={}, sent={}, retryable={}, final={}",
                result.scannedDeliveries,
                result.sentDeliveries,
                result.retryableFailures,
                result.finalFailures,
            )
        }
        return result
    }
}

@Component
@ConditionalOnProperty(
    prefix = "sequo.auth.refresh-session-cleanup",
    name = ["enabled"],
    havingValue = "true",
)
class RefreshSessionCleanupScheduler(
    private val refreshSessions: RefreshSessionService,
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val scheduledJob = ScheduledJob("refresh-session-cleanup")

    @Scheduled(fixedDelayString = "\${sequo.auth.refresh-session-cleanup.fixed-delay-ms:86400000}")
    fun run() = scheduledJob.run {
        val deleted = refreshSessions.deleteExpired()
        if (deleted > 0) logger.info("Refresh-session cleanup removed {} expired sessions.", deleted)
    }
}

@Component
@ConditionalOnProperty(
    prefix = "sequo.relay.delayed-parcel-scheduler",
    name = ["enabled"],
    havingValue = "true",
)
class RelayDelayedParcelScheduler(
    private val relayParcels: RelayParcelApplicationService,
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val scheduledJob = ScheduledJob("relay-delayed-parcels")

    @Scheduled(fixedDelayString = "\${sequo.relay.delayed-parcel-scheduler.fixed-delay-ms:3600000}")
    fun run() = scheduledJob.run { runOnce() }

    fun runOnce(): List<RelayParcel> {
        val updated = relayParcels.evaluateDelayedForAllRelayPoints(Instant.now())
        if (updated.isNotEmpty()) {
            logger.info("Relay delayed parcel scheduler updated {} parcels.", updated.size)
        }
        return updated
    }
}

@Component
@ConditionalOnProperty(
    prefix = "sequo.delivery.mission-expiry-scheduler",
    name = ["enabled"],
    havingValue = "true",
)
class DeliveryMissionExpiryScheduler(
    private val deliveryMissions: DeliveryMissionService,
    @Value("\${sequo.delivery.mission-expiry-scheduler.pickup-timeout-minutes:45}") private val pickupTimeoutMinutes: Long,
    @Value("\${sequo.delivery.mission-expiry-scheduler.pickup-expiry-enabled:true}") private val pickupExpiryEnabled: Boolean,
    @Value("\${sequo.delivery.mission-expiry-scheduler.limit:100}") private val limit: Int,
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val scheduledJob = ScheduledJob("delivery-mission-expiry")

    @Scheduled(fixedDelayString = "\${sequo.delivery.mission-expiry-scheduler.fixed-delay-ms:60000}")
    fun run() = scheduledJob.run { runOnce() }

    fun runOnce(): List<DeliveryMissionSnapshot> {
        val expired = deliveryMissions.expireStaleMissions(
            evaluatedAt = Instant.now(),
            pickupTimeout = Duration.ofMinutes(pickupTimeoutMinutes),
            limit = limit.coerceIn(1, 200),
            includePickups = pickupExpiryEnabled,
            releaseExpiredOfferAssignment = true,
        )
        if (expired.isNotEmpty()) {
            logger.info("Delivery mission expiry scheduler moved {} missions to support problem state.", expired.size)
        }
        return expired
    }
}

@Component
@ConditionalOnProperty(
    prefix = "sequo.delivery.readiness-dispatch-scheduler",
    name = ["enabled"],
    havingValue = "true",
)
class DeliveryReadinessDispatchScheduler(
    private val dispatch: DeliveryReadinessDispatchService,
    @Value("\${sequo.delivery.readiness-dispatch-scheduler.limit:50}") private val limit: Int,
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val scheduledJob = ScheduledJob("delivery-readiness-dispatch")

    @Scheduled(fixedDelayString = "\${sequo.delivery.readiness-dispatch-scheduler.fixed-delay-ms:60000}")
    fun run() = scheduledJob.run { runOnce() }

    fun runOnce(): DeliveryDispatchRunResult {
        val result = dispatch.dispatchReadySubOrders(limit = limit.coerceIn(1, 200), at = Instant.now())
        if (result.createdMissions.isNotEmpty() || result.skippedSubOrders.isNotEmpty()) {
            logger.info(
                "Delivery readiness dispatch run id={} scanned={}, created={}, existing={}, skipped={}",
                result.dispatchRunId,
                result.scannedReadySubOrders,
                result.createdMissions.size,
                result.existingMissions.size,
                result.skippedSubOrders.size,
            )
        }
        return result
    }
}

@Component
@ConditionalOnProperty(
    prefix = "sequo.delivery.automatic-dispatch",
    name = ["enabled"],
    havingValue = "true",
)
class AutomaticDeliveryDispatchScheduler(
    private val dispatch: AutomaticDeliveryDispatchService,
    @Value("\${sequo.delivery.automatic-dispatch.limit:50}") private val limit: Int,
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val scheduledJob = ScheduledJob("automatic-delivery-dispatch")

    @Scheduled(fixedDelayString = "\${sequo.delivery.automatic-dispatch.fixed-delay-ms:60000}")
    fun run() = scheduledJob.run {
        val result = dispatch.runOnce(limit = limit.coerceIn(1, 200))
        if (result.scanned > 0) {
            logger.info(
                "Automatic delivery dispatch run scanned={}, offered={}, waiting={}, skipped={}, failed={}",
                result.scanned,
                result.offered,
                result.waiting,
                result.skipped,
                result.failed,
            )
        }
    }
}

@Component
@ConditionalOnProperty(
    prefix = "sequo.merchant-fulfillment.sla-warning-scheduler",
    name = ["enabled"],
    havingValue = "true",
)
class MerchantFulfillmentSlaWarningScheduler(
    private val merchantFulfillment: MerchantFulfillmentService,
    @Value("\${sequo.merchant-fulfillment.sla-warning-scheduler.limit:100}") private val limit: Int,
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val scheduledJob = ScheduledJob("merchant-fulfillment-sla-warnings")

    @Scheduled(fixedDelayString = "\${sequo.merchant-fulfillment.sla-warning-scheduler.fixed-delay-ms:3600000}")
    fun run() = scheduledJob.run { runOnce() }

    fun runOnce(): List<MerchantFulfillmentSlaWarning> {
        val warnings = merchantFulfillment.publishOverdueSlaWarnings(Instant.now(), limit.coerceIn(1, 200))
        if (warnings.isNotEmpty()) {
            logger.info("Merchant fulfillment SLA warning scheduler published {} warnings.", warnings.size)
        }
        return warnings
    }
}

@Component
@ConditionalOnProperty(
    prefix = "sequo.settlements.eligibility-scheduler",
    name = ["enabled"],
    havingValue = "true",
)
class SettlementEligibilityScheduler(
    private val settlements: SettlementPersistenceService,
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val scheduledJob = ScheduledJob("settlement-eligibility")

    @Scheduled(fixedDelayString = "\${sequo.settlements.eligibility-scheduler.fixed-delay-ms:3600000}")
    fun run() = scheduledJob.run { runOnce() }

    fun runOnce(): List<MerchantPayoutAccrual> {
        val promoted = settlements.evaluateEligible(Instant.now())
        if (promoted.isNotEmpty()) {
            logger.info("Settlement eligibility scheduler promoted {} merchant payouts.", promoted.size)
        }
        return promoted
    }
}
