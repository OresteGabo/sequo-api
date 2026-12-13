package dev.orestegabo.sequo_api.domain.notification

import org.springframework.stereotype.Component
import org.springframework.context.event.EventListener

data class NotificationWorkflowEvent(
    val eventId: String,
    val eventType: NotificationEventType,
    val aggregateType: String,
    val aggregateId: String,
    val payload: String? = null,
) {
    init {
        require(eventId.isNotBlank()) { "eventId cannot be blank." }
        require(aggregateType.isNotBlank()) { "aggregateType cannot be blank." }
        require(aggregateId.isNotBlank()) { "aggregateId cannot be blank." }
        require(payload == null || payload.length <= 4000) { "payload cannot exceed 4000 characters." }
    }
}

@Component
class NotificationOutboxEventListener(
    private val outboxService: NotificationOutboxService,
) {
    @EventListener
    fun enqueue(event: NotificationWorkflowEvent) {
        // Join the producer's transaction so its state and the outbox row commit together.
        outboxService.enqueue(
            EnqueueNotificationEventCommand(
                eventId = event.eventId,
                eventType = event.eventType,
                aggregateType = event.aggregateType,
                aggregateId = event.aggregateId,
                payload = event.payload,
            )
        )
    }
}
