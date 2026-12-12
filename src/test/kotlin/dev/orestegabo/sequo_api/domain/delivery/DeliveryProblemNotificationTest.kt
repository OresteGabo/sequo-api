package dev.orestegabo.sequo_api.domain.delivery

import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.User
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import dev.orestegabo.sequo_api.domain.notification.NotificationEventType
import dev.orestegabo.sequo_api.domain.notification.NotificationOutboxRepository
import dev.orestegabo.sequo_api.domain.notification.NotificationOutboxStatus
import dev.orestegabo.sequo_api.domain.party.CourierRecord
import dev.orestegabo.sequo_api.domain.settlement.SettlementCourierRecordRepository
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest

@SpringBootTest(
    properties = [
        "spring.datasource.url=jdbc:h2:mem:delivery_problem_notifications;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
    ]
)
class DeliveryProblemNotificationTest @Autowired constructor(
    private val deliveryMissions: DeliveryMissionService,
    private val outbox: NotificationOutboxRepository,
    private val users: UserRepository,
    private val couriers: SettlementCourierRecordRepository,
) {
    private val objectMapper = ObjectMapper()

    @Test
    fun courierProblemReportPublishesOutboxEventAfterCommit() {
        val riderId = linkRiderUser("courier-problem-notif-1")
        val mission = assignedAndAcceptedMission(
            deliveryCode = "DELIVERY-PROBLEM-NOTIF-1",
            courierId = "courier-problem-notif-1",
            riderId = riderId,
        )
        val problemReason = "Customer unavailable at address."

        assertIs<DeliveryMissionServiceResult.Success>(deliveryMissions.transition(
            mission.id,
            riderId,
            DeliveryMissionEvent.ReportProblem,
            problemReason = problemReason,
        ))

        val event = problemEvents(mission.id).single()
        assertEquals(NotificationOutboxStatus.PENDING, event.status)
        assertEquals("DELIVERY_MISSION", event.aggregateType)
        val rawPayload = requireNotNull(event.payload)
        val payload = objectMapper.readTree(rawPayload)
        assertEquals(listOf(riderId), payload["riderUserIds"].map { it.asText() })
        assertEquals("sequo://rider/missions/${mission.id}", payload["actionUrl"].asText())
        assertEquals(mission.id, payload["messagePayload"]["missionId"].asText())
        assertFalse(rawPayload.contains(problemReason))
    }

    @Test
    fun automaticNoShowExpiryPublishesOnlyOneProblemOutboxEvent() {
        val evaluatedAt = Instant.parse("2026-09-09T10:00:00Z")
        linkRiderUser("courier-problem-notif-2")
        val mission = assignedAndOfferedMission(
            deliveryCode = "DELIVERY-PROBLEM-NOTIF-2",
            courierId = "courier-problem-notif-2",
            at = evaluatedAt.minus(Duration.ofHours(1)),
        )

        deliveryMissions.expireStaleMissions(
            evaluatedAt = evaluatedAt,
            offerTimeout = Duration.ofMinutes(20),
            pickupTimeout = Duration.ofMinutes(45),
        )
        deliveryMissions.expireStaleMissions(
            evaluatedAt = evaluatedAt.plusSeconds(60),
            offerTimeout = Duration.ofMinutes(20),
            pickupTimeout = Duration.ofMinutes(45),
        )

        val event = problemEvents(mission.id).single()
        assertEquals(NotificationOutboxStatus.PENDING, event.status)
    }

    @Test
    fun unassignedProblemDoesNotPublishRecipientlessOutboxEvent() {
        val mission = deliveryMissions.create(
            CreateDeliveryMissionCommand(
                deliveryCode = "DELIVERY-PROBLEM-NOTIF-3",
                orderId = "order-delivery-problem-notif-3",
                deliveryMode = DeliveryMissionRecordMode.STANDARD,
                destinationType = DeliveryMissionRecordDestination.CUSTOMER_ADDRESS,
            )
        )

        deliveryMissions.forceProblem(mission.id, "admin-problem-notif", "Support-created problem before assignment.")

        assertTrue(problemEvents(mission.id).isEmpty())
    }

    private fun problemEvents(missionId: String) = outbox.findAll().filter {
        it.aggregateId == missionId && it.eventType == NotificationEventType.DELIVERY_PROBLEM_REPORTED
    }

    private fun linkRiderUser(courierId: String): String {
        val user = users.saveAndFlush(User(email = "$courierId@fixture.invalid", roles = mutableSetOf(RoleCode.COURIER)))
        val userId = requireNotNull(user.id)
        couriers.saveAndFlush(CourierRecord(courierId, userId = userId, workforceType = "FREELANCER", vehicleType = "Moto"))
        return userId
    }

    private fun assignedAndAcceptedMission(
        deliveryCode: String,
        courierId: String,
        riderId: String,
    ): DeliveryMissionSnapshot {
        val mission = assignedAndOfferedMission(deliveryCode, courierId)
        assertIs<DeliveryMissionServiceResult.Success>(
            deliveryMissions.transition(mission.id, riderId, DeliveryMissionEvent.CourierAccepts),
        )
        return assertIs<DeliveryMissionServiceResult.Success>(deliveryMissions.transition(
            mission.id,
            riderId,
            DeliveryMissionEvent.CourierPicksUpFromSeller,
            proof = "pickup-proof",
        )).mission
    }

    private fun assignedAndOfferedMission(
        deliveryCode: String,
        courierId: String,
        at: Instant = Instant.parse("2026-09-09T09:00:00Z"),
    ): DeliveryMissionSnapshot {
        val mission = deliveryMissions.create(
            CreateDeliveryMissionCommand(
                deliveryCode = deliveryCode,
                orderId = "order-$deliveryCode",
                deliveryMode = DeliveryMissionRecordMode.STANDARD,
                destinationType = DeliveryMissionRecordDestination.CUSTOMER_ADDRESS,
            ),
            at = at,
        )
        deliveryMissions.assignCourier(mission.id, courierId, at)
        deliveryMissions.transition(mission.id, "admin-problem-notif", DeliveryMissionEvent.OfferToCourier, at = at)
        return requireNotNull(deliveryMissions.get(mission.id))
    }
}
