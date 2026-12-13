package dev.orestegabo.sequo_api.domain.delivery

import java.time.Instant
import org.slf4j.LoggerFactory
import org.springframework.data.domain.PageRequest
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate

data class AutomaticDeliveryDispatchRunResult(
    val scanned: Int,
    val offered: Int,
    val waiting: Int,
    val skipped: Int,
    val failed: Int,
)

@Service
class AutomaticDeliveryDispatchService(
    private val subOrders: MerchantSubOrderRepository,
    private val readiness: DeliveryReadinessDispatchService,
    private val assignment: PersistedDeliveryAssignmentService,
    private val offers: GuardedDeliveryAssignmentService,
    transactionManager: PlatformTransactionManager,
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val transaction = TransactionTemplate(transactionManager).apply {
        propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
        isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED
    }

    private var cursor: AutomaticDispatchCandidate? = null

    @Synchronized
    fun runOnce(limit: Int = 50, at: Instant = Instant.now()): AutomaticDeliveryDispatchRunResult {
        require(limit in 1..200) { "limit must be between 1 and 200." }
        val page = PageRequest.of(0, limit)
        val previous = cursor
        var candidates = subOrders.findAutomaticDispatchCandidates(
            previous?.updatedAt ?: Instant.EPOCH,
            previous?.id.orEmpty(),
            page,
        )
        if (candidates.isEmpty() && previous != null) {
            candidates = subOrders.findAutomaticDispatchCandidates(Instant.EPOCH, "", page)
        }
        // Continue through ready work when older orders are held or no riders are available.
        cursor = candidates.lastOrNull()?.takeIf { candidates.size == limit }
        val counts = candidates.groupingBy { dispatch(it, at) }.eachCount()
        return AutomaticDeliveryDispatchRunResult(
            scanned = candidates.size,
            offered = counts[Outcome.OFFERED] ?: 0,
            waiting = counts[Outcome.WAITING] ?: 0,
            skipped = counts[Outcome.SKIPPED] ?: 0,
            failed = counts[Outcome.FAILED] ?: 0,
        )
    }

    private fun dispatch(candidate: AutomaticDispatchCandidate, at: Instant): Outcome =
        try {
            requireNotNull(transaction.execute { status ->
                val missionId = readiness.prepareAutomaticMission(candidate.id, candidate.orderId, at)
                    ?: return@execute Outcome.SKIPPED

                val assigned = assignment.assign(missionId, at)
                if (assigned is DeliveryMissionServiceResult.Rejected && assigned.code == "no_courier_capacity") {
                    // Keep the new mission available to Admin and to the next dispatch scan.
                    return@execute Outcome.WAITING
                }
                check(assigned is DeliveryMissionServiceResult.Success)

                val offered = offers.offerAutomaticallyAssignedMission(missionId, at)
                if (offered is DeliveryMissionServiceResult.Rejected) {
                    status.setRollbackOnly()
                    logger.warn("Automatic delivery offer for mission {} was rejected ({})", missionId, offered.code)
                    return@execute Outcome.FAILED
                }
                check(offered is DeliveryMissionServiceResult.Success &&
                    offered.mission.status == DeliveryMissionRecordStatus.OFFERED_TO_COURIER)
                Outcome.OFFERED
            })
        } catch (failure: RuntimeException) {
            logger.warn("Automatic delivery dispatch failed for sub-order {} ({})", candidate.id, failure.javaClass.simpleName)
            Outcome.FAILED
        }

    private enum class Outcome { OFFERED, WAITING, SKIPPED, FAILED }
}
