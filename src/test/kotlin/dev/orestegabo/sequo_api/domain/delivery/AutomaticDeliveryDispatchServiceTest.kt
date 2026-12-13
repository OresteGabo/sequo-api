package dev.orestegabo.sequo_api.domain.delivery

import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.User
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import dev.orestegabo.sequo_api.domain.auth.toGrantedAuthority
import dev.orestegabo.sequo_api.domain.notification.NotificationEventType
import dev.orestegabo.sequo_api.domain.notification.NotificationOutboxRepository
import dev.orestegabo.sequo_api.domain.notification.NotificationOutboxStatus
import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecordRepository
import dev.orestegabo.sequo_api.domain.order.CustomerOrderStatus
import dev.orestegabo.sequo_api.domain.order.OrderRoute
import dev.orestegabo.sequo_api.domain.party.CourierRecord
import dev.orestegabo.sequo_api.domain.payment.PaymentValidationStatus
import dev.orestegabo.sequo_api.domain.settlement.SettlementCourierRecordRepository
import java.time.Instant
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.transaction.PlatformTransactionManager

@SpringBootTest(
    properties = [
        "spring.datasource.url=jdbc:h2:mem:automatic_delivery_dispatch;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "sequo.delivery.automatic-dispatch.enabled=false",
    ],
)
class AutomaticDeliveryDispatchServiceTest @Autowired constructor(
    private val dispatch: AutomaticDeliveryDispatchService,
    private val readiness: DeliveryReadinessDispatchService,
    private val assignment: PersistedDeliveryAssignmentService,
    private val offers: GuardedDeliveryAssignmentService,
    private val transactionManager: PlatformTransactionManager,
    private val adminMissions: DeliveryMissionController,
    private val merchantFulfillment: MerchantFulfillmentService,
    private val consolidation: ConsolidationPersistenceService,
    private val missionService: DeliveryMissionService,
    private val missions: DeliveryMissionRepository,
    private val orders: CustomerOrderRecordRepository,
    private val subOrders: MerchantSubOrderRepository,
    private val users: UserRepository,
    private val couriers: SettlementCourierRecordRepository,
    private val outbox: NotificationOutboxRepository,
) {
    @Test
    fun `ready order waits for rider capacity and is offered once while manual assignment is retained`() {
        val adminId = saveUser("dispatch-admin", RoleCode.ADMIN)
        val admin = UsernamePasswordAuthenticationToken(adminId, null, listOf(RoleCode.ADMIN.toGrantedAuthority()))
        val manuallyDispatched = subOrder("dispatch-manual")
        val laterHeld = subOrder("dispatch-later-held")
        val heldSubOrderId = requireNotNull(laterHeld.id)
        couriers.saveAndFlush(CourierRecord("dispatch-unlinked-courier", workforceType = "FREELANCER", vehicleType = "Moto"))
        val preparing = subOrder("dispatch-automatic", status = MerchantSubOrderStatus.PREPARING)
        val subOrderId = requireNotNull(preparing.id)
        dispatch.runOnce()
        assertNull(missions.findByMerchantSubOrderId(subOrderId))

        assertNotNull(missions.findByMerchantSubOrderId(heldSubOrderId))
        laterHeld.responseDisposition = MerchantResponseDeadlineService.OPERATIONS_REVIEW_REQUIRED
        subOrders.saveAndFlush(laterHeld)

        val manualMission = assertNotNull(missions.findByMerchantSubOrderId(requireNotNull(manuallyDispatched.id)))
        val manualMissionId = requireNotNull(manualMission.id)
        val manualCourier = "dispatch-manual-courier"
        saveCourier(manualCourier)
        val manualAssignment = adminMissions.assign(
            admin,
            manualMissionId,
            DeliveryMissionController.AssignCourierRequest(manualCourier),
        )
        assertEquals(200, manualAssignment.statusCode.value())

        assertIs<MerchantFulfillmentServiceResult.Success>(
            merchantFulfillment.markPacked(subOrderId, preparing.merchantId, packageCount = 1),
        )
        val noCapacity = dispatch.runOnce()
        assertEquals(1, noCapacity.waiting)
        assertEquals(0, noCapacity.failed)

        val waitingMission = assertNotNull(missions.findByMerchantSubOrderId(subOrderId))
        val waitingMissionId = requireNotNull(waitingMission.id)
        assertEquals(DeliveryMissionRecordStatus.CREATED, waitingMission.status)
        assertNull(waitingMission.courierId)
        assertTrue(offerEvents(waitingMissionId).isEmpty())

        val automaticCourier = "dispatch-automatic-courier"
        val riderId = saveCourier(automaticCourier)
        val dispatchRuns = Executors.newFixedThreadPool(2).use { executor ->
            val start = CyclicBarrier(2)
            val overlappingRuns = listOf(dispatch, newWorker()).map { worker ->
                executor.submit<AutomaticDeliveryDispatchRunResult> {
                    start.await(5, TimeUnit.SECONDS)
                    worker.runOnce()
                }
            }
            overlappingRuns.map { it.get(20, TimeUnit.SECONDS) }
        }
        assertEquals(1, dispatchRuns.sumOf { it.offered })
        assertEquals(0, dispatchRuns.sumOf { it.failed })
        assertEquals(0, dispatch.runOnce().offered)

        val offered = assertNotNull(missionService.get(waitingMissionId))
        assertEquals(DeliveryMissionRecordStatus.OFFERED_TO_COURIER, offered.status)
        assertEquals(automaticCourier, offered.courierId)
        assertEquals(1L, offered.offerAttempt)
        assertEquals(offered.id, missionService.listForRider(riderId).single().id)
        assertEquals(1, missions.findAll().count { it.merchantSubOrderId == subOrderId })
        val heldMission = assertNotNull(missions.findByMerchantSubOrderId(heldSubOrderId))
        assertEquals(DeliveryMissionRecordStatus.CREATED, heldMission.status)
        assertNull(heldMission.courierId)
        assertTrue(offerEvents(requireNotNull(heldMission.id)).isEmpty())

        val event = offerEvents(offered.id).single()
        assertEquals(NotificationOutboxStatus.PENDING, event.status)
        val payload = ObjectMapper().readTree(requireNotNull(event.payload))
        assertEquals(listOf(riderId), payload["riderUserIds"].map { it.asText() })
        assertEquals(offered.id, payload["messagePayload"]["missionId"].asText())
        val acceptance = assertIs<DeliveryMissionServiceResult.Success>(missionService.acceptForCourier(offered.id, riderId))
        assertEquals(DeliveryMissionRecordStatus.ACCEPTED_BY_COURIER, acceptance.mission.status)
        assertEquals(1L, acceptance.mission.assignmentAttempt)

        val retained = assertNotNull(missionService.get(manualMissionId))
        assertEquals(DeliveryMissionRecordStatus.CREATED, retained.status)
        assertEquals(manualCourier, retained.courierId)
        assertTrue(offerEvents(retained.id).isEmpty())
        assertEquals(200, adminMissions.offer(admin, retained.id).statusCode.value())
        assertEquals(1, offerEvents(retained.id).size)
    }

    @Test
    fun `unpaid orders and orders awaiting operations or consolidation do not enter dispatch`() {
        val blocked = listOf(
            subOrder("dispatch-unpaid", paymentStatus = PaymentValidationStatus.Pending),
            subOrder("dispatch-operations-review", operationsReviewRequired = true),
            subOrder("dispatch-consolidation-approval", route = OrderRoute.GroupedSequo),
            subOrder("dispatch-customer-pickup", route = OrderRoute.Pickup),
        )

        dispatch.runOnce()

        blocked.forEach { subOrder ->
            assertNull(missions.findByMerchantSubOrderId(requireNotNull(subOrder.id)), subOrder.subOrderCode)
        }
    }

    @Test
    fun `a small scan reaches an approved grouped order behind an older held order`() {
        val firstReady = Instant.parse("2026-11-08T10:00:00Z")
        val held = subOrder("dispatch-first-held", operationsReviewRequired = true, createdAt = firstReady)
        val next = subOrder("dispatch-next-ready", createdAt = firstReady.plusSeconds(1))
        val secondMerchantReady = firstReady.plusSeconds(2)
        subOrders.saveAndFlush(
            MerchantSubOrder(
                subOrderCode = "READY-dispatch-next-ready-second-merchant",
                orderId = next.orderId,
                merchantId = "dispatch-second-merchant",
                status = MerchantSubOrderStatus.PACKED_READY,
                packageCount = 1,
                packedReadyAt = secondMerchantReady,
                createdAt = secondMerchantReady,
            ),
        )
        val approver = saveUser("dispatch-group-approver", RoleCode.ADMIN)
        consolidation.createForOrder("dispatch-approved-manifest", next.orderId, approver, cooperativeId = null)
        val worker = newWorker()

        try {
            val first = worker.runOnce(limit = 1)
            assertEquals(1, first.scanned)
            assertEquals(1, first.skipped)
            assertNull(missions.findByMerchantSubOrderId(requireNotNull(held.id)))
            assertNull(missions.findByMerchantSubOrderId(requireNotNull(next.id)))

            val second = worker.runOnce(limit = 1)
            assertEquals(1, second.scanned)
            assertEquals(0, second.failed)
            val mission = assertNotNull(missions.findByMerchantSubOrderId(requireNotNull(next.id)))
            assertEquals(DeliveryMissionRecordDestination.SEQUO_CONSOLIDATION, mission.destinationType)
        } finally {
            val order = orders.findById(next.orderId).orElseThrow()
            order.orderStatus = CustomerOrderStatus.CANCELLED
            orders.saveAndFlush(order)
        }
    }

    private fun newWorker() = AutomaticDeliveryDispatchService(subOrders, readiness, assignment, offers, transactionManager)

    private fun subOrder(
        id: String,
        paymentStatus: PaymentValidationStatus = PaymentValidationStatus.Validated,
        route: OrderRoute = OrderRoute.FastDelivery,
        operationsReviewRequired: Boolean = false,
        status: MerchantSubOrderStatus = MerchantSubOrderStatus.PACKED_READY,
        createdAt: Instant = Instant.now(),
    ): MerchantSubOrder {
        orders.saveAndFlush(paidMerchantOrderFixture(id, paymentStatus).apply { this.route = route })
        val isPacked = status == MerchantSubOrderStatus.PACKED_READY
        return subOrders.saveAndFlush(
            MerchantSubOrder(
                subOrderCode = "READY-$id",
                orderId = id,
                merchantId = "dispatch-merchant",
                status = status,
                packageCount = if (isPacked) 1 else 0,
                packedReadyAt = if (isPacked) createdAt else null,
                responseDisposition = MerchantResponseDeadlineService.OPERATIONS_REVIEW_REQUIRED.takeIf { operationsReviewRequired },
                createdAt = createdAt,
            ),
        )
    }

    private fun saveUser(name: String, role: RoleCode): String = requireNotNull(
        users.saveAndFlush(User(email = "$name@fixture.invalid", roles = mutableSetOf(role))).id,
    )

    private fun saveCourier(id: String): String {
        val userId = saveUser(id, RoleCode.COURIER)
        couriers.saveAndFlush(CourierRecord(id, userId = userId, workforceType = "FREELANCER", vehicleType = "Moto"))
        return userId
    }

    private fun offerEvents(missionId: String) = outbox.findAll().filter {
        it.aggregateId == missionId && it.eventType == NotificationEventType.RIDER_MISSION_OFFERED
    }
}
