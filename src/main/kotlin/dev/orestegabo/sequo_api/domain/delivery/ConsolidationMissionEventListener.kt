package dev.orestegabo.sequo_api.domain.delivery

import dev.orestegabo.sequo_api.config.ApiRequestContext
import java.time.Instant
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.event.TransactionPhase
import org.springframework.transaction.event.TransactionalEventListener

data class ConsolidationPackageCollectedEvent(
    val orderId: String,
    val subOrderId: String,
    val collectedAt: Instant,
    val actorUserId: String? = null,
)

@Component
class ConsolidationMissionEventListener(
    private val consolidation: ConsolidationPersistenceService,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    fun onPackageCollected(event: ConsolidationPackageCollectedEvent) {
        runCatching {
            consolidation.recordCourierPickupForOrder(
                orderId = event.orderId,
                subOrderId = event.subOrderId,
                at = event.collectedAt,
                actor = event.actorUserId,
            )
        }.onFailure { error ->
            logger.atWarn().addKeyValue("orderId", event.orderId).addKeyValue("subOrderId", event.subOrderId)
                .addKeyValue("errorType", error.javaClass.simpleName).addKeyValue("requestId", ApiRequestContext.currentId())
                .log("Consolidation pickup history update failed")
        }
    }
}
