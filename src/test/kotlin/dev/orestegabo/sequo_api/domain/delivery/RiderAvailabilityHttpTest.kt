package dev.orestegabo.sequo_api.domain.delivery

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import dev.orestegabo.sequo_api.domain.auth.AppSource
import dev.orestegabo.sequo_api.domain.auth.AuthService
import dev.orestegabo.sequo_api.domain.auth.DeviceBinding
import dev.orestegabo.sequo_api.domain.auth.InMemoryRateLimiter
import dev.orestegabo.sequo_api.domain.auth.JwtService
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.User
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import dev.orestegabo.sequo_api.domain.auth.UserSession
import dev.orestegabo.sequo_api.domain.commerce.CommerceMerchantRepository
import dev.orestegabo.sequo_api.domain.commerce.MerchantStorefrontRecord
import dev.orestegabo.sequo_api.domain.commerce.MerchantStorefrontRepository
import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecord
import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecordRepository
import dev.orestegabo.sequo_api.domain.order.CustomerOrderStatus
import dev.orestegabo.sequo_api.domain.order.FulfillmentPriority
import dev.orestegabo.sequo_api.domain.order.HomeDeliveryDestination
import dev.orestegabo.sequo_api.domain.order.OrderRoute
import dev.orestegabo.sequo_api.domain.order.OrderServiceLevel
import dev.orestegabo.sequo_api.domain.order.PendingOrderProcessingRequestPayload
import dev.orestegabo.sequo_api.domain.order.PendingPaymentCheckoutRecord
import dev.orestegabo.sequo_api.domain.order.PendingPaymentCheckoutRepository
import dev.orestegabo.sequo_api.domain.order.PendingPaymentCheckoutStatus
import dev.orestegabo.sequo_api.domain.party.CourierRecord
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import dev.orestegabo.sequo_api.domain.payment.PaymentValidationStatus
import dev.orestegabo.sequo_api.domain.settlement.SettlementCourierRecordRepository
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.InetSocketAddress
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.imageio.ImageIO
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "server.address=127.0.0.1",
    "spring.datasource.url=jdbc:h2:mem:rider_availability_http;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=15000",
    "spring.servlet.multipart.max-file-size=8MB",
    "sequo.rider.operations-support-phone=+10000000000",
])
class RiderAvailabilityHttpTest @Autowired constructor(
    private val users: UserRepository,
    private val auth: AuthService,
    private val jwt: JwtService,
    private val couriers: SettlementCourierRecordRepository,
    private val orders: CustomerOrderRecordRepository,
    private val merchants: CommerceMerchantRepository,
    private val storefronts: MerchantStorefrontRepository,
    private val subOrders: MerchantSubOrderRepository,
    private val missions: DeliveryMissionRepository,
    private val delivery: DeliveryMissionService,
    private val availability: CourierAvailabilityService,
    private val jdbc: JdbcTemplate,
    private val transactions: PlatformTransactionManager,
    private val pendingCheckouts: PendingPaymentCheckoutRepository,
    private val rateLimiter: InMemoryRateLimiter,
    @Value("\${sequo.auth.jwt.secret}") signingSecret: String,
    @Value("\${sequo.auth.jwt.issuer:sequo-api}") issuer: String,
    @Value("\${sequo.auth.jwt.audience:sequo-mobile}") audience: String,
) {
    @LocalServerPort private var port = 0
    private val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
    private val json = ObjectMapper()
    private val expiredJwt = JwtService(signingSecret, -120_000, 60_000, issuer, audience)

    @BeforeTest
    fun clearSharedLoopbackRateBudget() = rateLimiter.resetForTests()

    @Test
    fun pickupZoneOptOutRequeuesUnacceptedTargetedWorkAndBlocksNewAllocations() {
        val account = user(RoleCode.COURIER)
        val courier = profile(account)
        val rider = token(account)
        val eligibleAccount = user(RoleCode.COURIER)
        val eligibleCourier = profile(eligibleAccount)
        val eligibleRider = token(eligibleAccount)
        val admin = token(user(RoleCode.ADMIN))
        val mission = newPaidMission(packed = true, pickupArea = "Lomé · Tokoin")
        val adminPath = "$operationsPath/${mission.id}"
        val riderPath = "$missionsPath/${mission.id}"
        read(call("POST", "$adminPath/assign", admin, mapOf("courierId" to courier.id)))
        read(call("POST", "$adminPath/offer", admin))
        val attempt = offerAttempt(mission.id, rider)

        disableTokoin(rider)
        val stored = missions.findById(mission.id).orElseThrow()
        assertEquals(DeliveryMissionRecordStatus.CREATED, stored.status)
        assertNull(stored.courierId)
        assertNull(stored.acceptedAt)
        assertNull(stored.pickupAt)
        assertEquals(attempt, stored.offerAttempt)
        assertEquals(403, call("GET", riderPath, rider).statusCode())
        val stale = call("POST", "$riderPath/accept", rider, mapOf("offerAttempt" to attempt))
        assertEquals(409, stale.statusCode(), stale.body())
        assertEquals("offer_unavailable", json.readTree(stale.body())["code"].asText())
        assertStatus(rider)
        assertRejected("courier_pickup_zone_disabled", call("POST", "$adminPath/assign", admin, mapOf("courierId" to courier.id)))

        read(call("POST", "$adminPath/assign", admin, mapOf("courierId" to eligibleCourier.id)))
        read(call("POST", "$adminPath/offer", admin))
        assertTrue(offerAttempt(mission.id, eligibleRider) > attempt)
        profile(user(RoleCode.COURIER))
        val policyMission = newPaidMission(packed = true, pickupArea = "Tokoin")
        val policy = read(call("POST", "$operationsPath/${policyMission.id}/assign-policy", admin))
        assertTrue(policy["courierId"].asText().isNotBlank())
        assertFalse(policy["courierId"].asText() == courier.id)
    }

    @Test
    fun pickupOptOutFiltersSharedOffersByOriginAndLeavesAcceptedMissionsAlone() {
        val account = user(RoleCode.COURIER)
        val rider = token(account)
        profile(account)
        val workingAccount = user(RoleCode.COURIER)
        val workingCourier = profile(workingAccount)
        val workingRider = token(workingAccount)
        val admin = token(user(RoleCode.ADMIN))
        fun shared(area: String?): DeliveryMissionSnapshot {
            val mission = newPaidMission(packed = true, pickupArea = area)
            return (delivery.transition(mission.id, "fixture-dispatch", DeliveryMissionEvent.OfferToCourier)
                as DeliveryMissionServiceResult.Success).mission
        }

        val blocked = shared("Wuiti")
        val otherZone = shared("Bè-Plage")
        val unknownPickup = shared("Unclassified pickup area")
        saveHomeDestination(unknownPickup, HomeDeliveryDestination(
            "fixture-home", "Fixture destination", "Fixture recipient", "+22890000000", "Lomé", "Tokoin", null, 6.1774, 1.2294,
        ))
        assertTrue(blocked.id in missionIds(rider))
        val attempt = offerAttempt(blocked.id, rider)
        disableTokoin(rider)
        val visible = missionIds(rider)
        assertFalse(blocked.id in visible)
        assertTrue(otherZone.id in visible)
        assertTrue(unknownPickup.id in visible)
        assertEquals(403, call("GET", "$missionsPath/${blocked.id}", rider).statusCode())
        val rejected = call("POST", "$missionsPath/${blocked.id}/accept", rider, mapOf("offerAttempt" to attempt))
        assertEquals(409, rejected.statusCode(), rejected.body())
        assertEquals("courier_pickup_zone_disabled", json.readTree(rejected.body())["code"].asText())
        assertTrue(blocked.id in missionIds(workingRider))

        val active = newPaidMission(packed = true, pickupArea = "Tokoin")
        val accepted = dispatchAndAccept(active.id, admin, workingCourier.id, workingRider)
        val acceptedAttempt = missions.findById(active.id).orElseThrow().offerAttempt
        disableTokoin(workingRider)
        assertTrue(active.id in missionIds(workingRider))
        val replay = read(call("POST", "$missionsPath/${active.id}/accept", workingRider,
            mapOf("offerAttempt" to acceptedAttempt)))
        assertEquals(accepted["acceptedAt"].asText(), replay["acceptedAt"].asText())
        assertEquals(workingCourier.id, replay["courierId"].asText())
    }

    @Test
    fun newlyEnrolledIndependentAndSalariedRidersReadOnlyTheirOwnStatus() {
        val staff = token(user(RoleCode.STAFF_MANAGER))
        val customer = token(user(RoleCode.CUSTOMER))
        val first = user(RoleCode.COURIER)
        val second = user(RoleCode.COURIER)
        val firstToken = token(first)
        val secondToken = token(second)

        val expired = token(first, expiredJwt)
        for (path in listOf(statusPath, missionsPath)) {
            assertEquals(401, call("GET", path).statusCode())
            assertEquals(401, call("GET", path, expired).statusCode())
            assertEquals(403, call("GET", path, customer).statusCode())
        }
        assertEquals(403, call("GET", statusPath, staff).statusCode())
        assertStatus(firstToken, "ACCOUNT_UNAVAILABLE")
        val firstProfile = enroll(staff, first, DeliveryWorkforceType.Freelancer)
        val secondProfile = enroll(staff, second, DeliveryWorkforceType.SequoSalaried)
        assertStatus(firstToken)
        assertStatus(secondToken)

        val adminStatusPath = "$operationsPath/couriers/$firstProfile/availability"
        assertEquals(403, call("GET", adminStatusPath, firstToken).statusCode())
        assertEquals(200, call("GET", adminStatusPath, staff).statusCode())
        assertEquals(403, call("POST", "$operationsPath/couriers/pause", firstToken,
            mapOf("courierId" to secondProfile, "reason" to "Unauthorized fixture attempt")).statusCode())
        pause(staff, firstProfile)
        assertStatus(firstToken, "PAUSED")
        val own = read(call("GET", "$statusPath?courierId=$firstProfile", secondToken))
        assertTrue(own["canTakeNewWork"].asBoolean())
        assertTrue(own["reason"].isNull)
    }

    @Test
    fun riderOfferPreferenceIsSelfScopedAndIdempotent() {
        val account = user(RoleCode.COURIER)
        val rider = token(account)
        val courier = profile(account)
        val other = user(RoleCode.COURIER)
        profile(other)
        val change = mapOf("availableForOffers" to false)

        assertEquals(401, call("PUT", statusPath, body = change).statusCode())
        assertEquals(403, call("PUT", statusPath, token(user(RoleCode.CUSTOMER)), change).statusCode())
        val unlinked = token(user(RoleCode.COURIER))
        assertFalse(read(call("GET", statusPath, unlinked))["canChangeAvailability"].asBoolean())
        assertEquals(404, call("PUT", statusPath, unlinked, change).statusCode())
        for (invalid in listOf(null, "false", 0)) {
            assertEquals(400, call("PUT", statusPath, rider, mapOf("availableForOffers" to invalid)).statusCode())
        }
        assertTrue(read(call("GET", statusPath, rider))["availableForOffers"].asBoolean())

        val response = call("PUT", statusPath, rider, change)
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElse(""))
        val paused = read(response)
        assertEquals("SELF_PAUSED", paused["reason"].asText())
        assertFalse(paused["availableForOffers"].asBoolean())
        assertFalse(paused["canTakeNewWork"].asBoolean())
        assertTrue(paused["canChangeAvailability"].asBoolean())
        val stored = couriers.findById(courier.id).orElseThrow()
        assertFalse(stored.availableForOffers)
        assertEquals(paused, read(call("PUT", statusPath, rider, change)))
        assertEquals(stored.version, couriers.findById(courier.id).orElseThrow().version)
        assertTrue(read(call("GET", statusPath, token(other)))["availableForOffers"].asBoolean())
    }

    @Test
    fun selfPausingBlocksNewWorkAndDoesNotInterruptActiveWorkOrClearOperationsPause() {
        val admin = token(user(RoleCode.ADMIN))
        val account = user(RoleCode.COURIER)
        val rider = token(account)
        val courier = profile(account)
        val offer = newSharedOffer()
        val path = "$missionsPath/${offer.id}"
        assertTrue(offer.id in missionIds(rider))
        read(call("PUT", statusPath, rider, mapOf("availableForOffers" to false)))

        assertEquals(403, call("GET", path, rider).statusCode())
        assertRejected("courier_self_paused", call("POST", "$path/accept", rider))
        assertRejected("courier_self_paused", call("POST", "$operationsPath/${newPaidMission().id}/assign", admin,
            mapOf("courierId" to courier.id)))
        assertTrue(missionIds(rider).isEmpty())

        val resumed = read(call("PUT", statusPath, rider, mapOf("availableForOffers" to true)))
        assertTrue(resumed["canTakeNewWork"].asBoolean())
        read(call("POST", "$path/accept", rider))
        val anotherOffer = newSharedOffer()
        read(call("PUT", statusPath, rider, mapOf("availableForOffers" to false)))
        assertEquals(setOf(offer.id), missionIds(rider))
        assertEquals(403, call("GET", "$missionsPath/${anotherOffer.id}", rider).statusCode())

        pause(admin, courier.id)
        val operationsPause = read(call("PUT", statusPath, rider, mapOf("availableForOffers" to true)))
        assertTrue(operationsPause["availableForOffers"].asBoolean())
        assertFalse(operationsPause["canTakeNewWork"].asBoolean())
        assertEquals("PAUSED", operationsPause["reason"].asText())
        assertTrue(availability.isPaused(courier.id))
        assertEquals("ACCEPTED_BY_COURIER", read(call("GET", path, rider))["status"].asText())
        val pickup = read(call("POST", "$path/pickup/complete", rider,
            mapOf("proofMetadata" to "Fixture pickup", "idempotencyKey" to "pickup-${offer.id}")))
        assertEquals("PICKED_UP_FROM_SELLER", pickup["status"].asText())
    }

    @Test
    fun pauseHidesNewOffersAndKeepsAcceptedWorkAndProof() {
        val admin = token(user(RoleCode.ADMIN))
        val account = user(RoleCode.COURIER)
        val rider = token(account)
        val courier = profile(account)
        val personal = newPaidMission()
        assertEquals(200, call("POST", "$operationsPath/${personal.id}/assign", admin,
            mapOf("courierId" to courier.id)).statusCode())
        assertEquals(200, call("POST", "$operationsPath/${personal.id}/offer", admin).statusCode())
        val shared = newSharedOffer()
        assertStatus(rider)
        assertEquals(setOf(personal.id), missionIds(rider))

        pause(admin, courier.id)
        assertStatus(rider, "PAUSED")
        assertTrue(missionIds(rider).isEmpty())
        assertEquals(403, call("GET", "$missionsPath/${personal.id}", rider).statusCode())
        assertEquals(403, call("GET", "$missionsPath/${shared.id}", rider).statusCode())
        assertRejected("courier_paused", call("POST", "$missionsPath/${personal.id}/accept", rider))
        assertRejected("courier_paused", call("POST", "$operationsPath/${personal.id}/accept", rider))
        assertRejected("courier_paused", call("POST", "$missionsPath/${shared.id}/accept", rider))
        assertNull(delivery.get(personal.id)?.acceptedAt)
        assertNull(delivery.get(shared.id)?.courierId)

        assertEquals(200, call("POST", "$operationsPath/couriers/unpause", admin, mapOf("courierId" to courier.id)).statusCode())
        val accepted = read(call("POST", "$operationsPath/${personal.id}/accept", rider))
        assertEquals("ACCEPTED_BY_COURIER", accepted["status"].asText())
        assertStatus(rider, "AT_CAPACITY")
        pause(admin, courier.id)

        assertEquals(setOf(personal.id), missionIds(rider))
        assertEquals("ACCEPTED_BY_COURIER", read(call("GET", "$missionsPath/${personal.id}", rider))["status"].asText())
        val replay = read(call("POST", "$missionsPath/${personal.id}/accept", rider))
        assertEquals(accepted["acceptedAt"], replay["acceptedAt"])
        val pickup = read(call("POST", "$missionsPath/${personal.id}/pickup/complete", rider,
            mapOf("proofMetadata" to "Fixture pickup receipt", "idempotencyKey" to "pickup-${personal.id}")))
        assertEquals("PICKED_UP_FROM_SELLER", pickup["status"].asText())
        val delivered = read(call("POST", "$missionsPath/${personal.id}/delivery/complete", rider,
            mapOf("proofMetadata" to "Fixture delivery receipt", "idempotencyKey" to "delivery-${personal.id}",
                "deliveryPin" to recipientPin(personal.id))))
        assertEquals("DELIVERED_TO_CUSTOMER", delivered["status"].asText())
        assertEquals(setOf(personal.id), missionIds(rider))
        assertStatus(rider, "PAUSED")
    }

    @Test
    fun statusUsesEffectivePauseAndCurrentAccountWorkforceAndVehicle() {
        val operator = user(RoleCode.STAFF_MANAGER)
        val account = user(RoleCode.COURIER)
        val rider = token(account)
        val courier = profile(account, workforce = null, vehicle = "Moto")
        val offer = newSharedOffer().id
        assertStatus(rider, "WORKFORCE_UNSET")
        assertTrue(offer !in missionIds(rider))
        assertRejected("courier_workforce_unknown", call("POST", "$missionsPath/$offer/accept", rider))
        courier.workforceType = "FREELANCER"
        courier.vehicleType = "unknown"
        val configured = couriers.saveAndFlush(courier)
        assertStatus(rider, "VEHICLE_UNSUPPORTED")
        assertTrue(offer !in missionIds(rider))
        assertRejected("courier_vehicle_unknown", call("POST", "$missionsPath/$offer/accept", rider))
        configured.vehicleType = "Moto"
        couriers.saveAndFlush(configured)
        val now = Instant.now()
        availability.pause(courier.id, requireNotNull(operator.id), "Expired fixture pause",
            pausedUntil = now.minusSeconds(1), at = now.minusSeconds(60))
        assertStatus(rider)
        assertTrue(offer in missionIds(rider))
        val suspension = call("PUT", "/api/admin/web/users/${account.id}/access", token(operator), mapOf(
            "expectedUpdatedAt" to account.updatedAt.toString(), "reason" to "Approved local suspension fixture",
            "idempotencyKey" to "suspend-${account.id}", "active" to false, "status" to "SUSPENDED",
        ))
        assertEquals(200, suspension.statusCode())
        assertEquals(401, call("GET", statusPath, rider).statusCode())
        assertEquals(401, call("GET", missionsPath, rider).statusCode())
    }

    @Test
    fun concurrentOpenOffersCannotConsumeTheSameCapacity() {
        val account = user(RoleCode.COURIER)
        val rider = token(account)
        val salaried = user(RoleCode.COURIER)
        profile(account)
        profile(salaried, workforce = "SEQUO_SALARIED")
        val salariedToken = token(salaried)
        val offers = listOf(newSharedOffer().id, newSharedOffer().id)
        assertStatus(salariedToken)
        assertTrue(missionIds(salariedToken).intersect(offers.toSet()).isEmpty())
        assertEquals(403, call("GET", "$missionsPath/${offers.first()}", salariedToken).statusCode())
        assertRejected("courier_fleet_mismatch", call("POST", "$missionsPath/${offers.first()}/accept", salariedToken))
        assertTrue(missionIds(rider).containsAll(offers))

        val responses = offers.associateWith { missionId ->
            client.sendAsync(request("POST", "$missionsPath/$missionId/accept", rider), HttpResponse.BodyHandlers.ofString())
        }.mapValues { (_, response) -> response.get(20, TimeUnit.SECONDS) }
        assertEquals(listOf(200, 400), responses.values.map { it.statusCode() }.sorted())
        val winner = responses.entries.single { it.value.statusCode() == 200 }.key
        val loser = responses.entries.single { it.value.statusCode() == 400 }
        assertEquals(DeliveryWorkforceType.Freelancer, delivery.get(winner)?.assignmentWorkforceType)
        assertRejected("courier_capacity_exhausted", loser.value)
        assertNull(delivery.get(loser.key)?.courierId)
        assertEquals(setOf(winner), missionIds(rider))
        assertStatus(rider, "AT_CAPACITY")
        assertEquals(200, call("POST", "$missionsPath/$winner/accept", rider).statusCode())
    }

    @Test
    fun duplicateClaimLeavesOneRecordedAssignment() {
        val account = user(RoleCode.COURIER)
        val rider = token(account)
        val admin = token(user(RoleCode.ADMIN))
        val courier = profile(account)
        val offer = newSharedOffer()
        val path = "$missionsPath/${offer.id}"
        val before = missions.findById(offer.id).orElseThrow().version

        val first = client.sendAsync(request("POST", "$path/accept", rider), HttpResponse.BodyHandlers.ofString())
        val duplicate = client.sendAsync(request("POST", "$path/accept", rider), HttpResponse.BodyHandlers.ofString())

        val accepted = read(first.get(20, TimeUnit.SECONDS))
        val replay = read(duplicate.get(20, TimeUnit.SECONDS))
        assertEquals(accepted["acceptedAt"], replay["acceptedAt"])
        assertStoredAcceptance(offer.id, courier.id, before + 1, rider, admin, replay)
    }

    @Test
    fun riderReadRecoversAnAcceptanceWhoseResponseTimesOutAfterCommit() {
        val account = user(RoleCode.COURIER)
        val rider = token(account)
        val admin = token(user(RoleCode.ADMIN))
        val courier = profile(account)
        val offer = newSharedOffer()
        val path = "$missionsPath/${offer.id}"
        val before = missions.findById(offer.id).orElseThrow().version
        val committed = CompletableFuture<Int>()
        val finish = CountDownLatch(1)
        val delayedResponse = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        delayedResponse.createContext("/accept") { exchange ->
            try {
                committed.complete(call("POST", "$path/accept", rider).statusCode())
                finish.await(20, TimeUnit.SECONDS)
            } catch (failure: Exception) {
                committed.completeExceptionally(failure)
            } finally {
                exchange.close()
            }
        }
        delayedResponse.start()

        try {
            val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${delayedResponse.address.port}/accept"))
                .POST(HttpRequest.BodyPublishers.noBody()).build()
            val pending = client.sendAsync(request, HttpResponse.BodyHandlers.discarding())
            assertEquals(200, committed.get(20, TimeUnit.SECONDS))
            assertFailsWith<TimeoutException> { pending.get(50, TimeUnit.MILLISECONDS) }
            val recovered = read(call("GET", path, rider))
            assertStoredAcceptance(offer.id, courier.id, before + 1, rider, admin, recovered)
        } finally {
            finish.countDown()
            delayedResponse.stop(0)
        }
    }

    @Test
    fun simultaneousClaimsProduceOneOwnerAndHideTheOfferFromTheOtherRider() {
        val firstAccount = user(RoleCode.COURIER)
        val secondAccount = user(RoleCode.COURIER)
        val profileBySession = mapOf(token(firstAccount) to profile(firstAccount), token(secondAccount) to profile(secondAccount))
        val admin = token(user(RoleCode.ADMIN))
        val missionId = newSharedOffer().id
        val before = missions.findById(missionId).orElseThrow().version
        val path = "$missionsPath/$missionId"
        for (rider in profileBySession.keys) {
            assertTrue(missionId in missionIds(rider))
            val preview = read(call("GET", path, rider))
            assertEquals("OFFERED_TO_COURIER", preview["status"].asText())
            assertTrue(preview["homeDestination"].isNull)
        }

        val replies = profileBySession.keys.associateWith { rider ->
            client.sendAsync(request("POST", "$path/accept", rider), HttpResponse.BodyHandlers.ofString())
        }.mapValues { (_, reply) -> reply.get(20, TimeUnit.SECONDS) }
        assertEquals(listOf(200, 400), replies.values.map { it.statusCode() }.sorted())
        val claimingRider = replies.entries.single { it.value.statusCode() == 200 }.key
        val otherRider = replies.entries.single { it.value.statusCode() == 400 }.key
        val accepted = read(replies.getValue(claimingRider))
        assertStoredAcceptance(missionId, profileBySession.getValue(claimingRider).id, before + 1, claimingRider, admin, accepted)
        assertTrue(missionId in missionIds(claimingRider))
        assertTrue(missionId !in missionIds(otherRider))
        assertEquals(403, call("GET", path, otherRider).statusCode())
        assertRejected("invalid_mission_transition", call("POST", "$path/accept", otherRider))
    }

    @Test
    fun eligibleOfferDetailShowsOnlyCoarseTogoPinsBeforeAcceptance() {
        val account = user(RoleCode.COURIER)
        val eligible = token(account)
        profile(account)
        val ineligible = token(user(RoleCode.COURIER))
        val mission = newSharedOffer()
        val privateDestination = HomeDeliveryDestination(
            "fixture-address", "Fixture home", "Fixture recipient", "+22890000000", "Lomé",
            "Fixture area", "Fixture private landmark", 6.1774, 1.2294,
        )
        saveHomeDestination(mission, privateDestination)
        val path = "$missionsPath/${mission.id}"

        assertEquals(403, call("GET", path, ineligible).statusCode())
        val response = call("GET", path, eligible)
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElse(""))
        val preview = read(response)
        val map = preview.path("offerMap")
        val dropoff = map.path("dropoff")
        assertEquals(setOf("dropoff"), map.fieldNames().asSequence().toSet())
        assertEquals(setOf("latitude", "longitude"), dropoff.fieldNames().asSequence().toSet())
        assertEquals(6.17, dropoff.path("latitude").asDouble())
        assertEquals(1.23, dropoff.path("longitude").asDouble())
        assertTrue(preview.path("homeDestination").isNull)
        for (privateValue in listOf(
            privateDestination.latitude.toString(), privateDestination.longitude.toString(),
            privateDestination.recipientName, privateDestination.phoneNumber, requireNotNull(privateDestination.streetHint),
        )) {
            assertFalse(response.body().contains(privateValue))
        }
        for (listPath in listOf(missionsPath, "$missionsPath?summary=true")) {
            val row = read(call("GET", listPath, eligible)).single { it.path("id").asText() == mission.id }
            assertFalse(row.has("offerMap"))
        }

        val outsideTogo = newSharedOffer()
        saveHomeDestination(outsideTogo, privateDestination.copy(latitude = 48.8566, longitude = 2.3522))
        assertFalse(read(call("GET", "$missionsPath/${outsideTogo.id}", eligible)).has("offerMap"))

        read(call("POST", "$path/accept", eligible))
        val active = read(call("GET", path, eligible))
        assertFalse(active.has("offerMap"))
        assertTrue(active.path("homeDestination").isNull)
        read(call("POST", "$path/pickup/complete", eligible,
            mapOf("proofMetadata" to "Fixture pickup", "idempotencyKey" to "pickup-${mission.id}")))
        val delivering = read(call("GET", path, eligible))
        assertFalse(delivering.has("offerMap"))
        assertEquals(privateDestination.latitude, delivering.path("homeDestination").path("latitude").asDouble())
        assertEquals(privateDestination.longitude, delivering.path("homeDestination").path("longitude").asDouble())
    }

    @Test
    fun sharedDeclineIsPersistedForOneRiderAndAllowsAnotherToAccept() {
        val firstAccount = user(RoleCode.COURIER)
        val firstCourier = profile(firstAccount)
        val secondAccount = user(RoleCode.COURIER)
        val secondCourier = profile(secondAccount)
        val firstRider = token(firstAccount)
        val secondRider = token(secondAccount)
        val admin = token(user(RoleCode.ADMIN))
        val mission = newSharedOffer()
        val path = "$missionsPath/${mission.id}"
        val offerAttempt = offerAttempt(mission.id, firstRider)
        val before = missions.findById(mission.id).orElseThrow()
        assertEquals(offerAttempt, offerAttempt(mission.id, secondRider))
        assertTrue(mission.id in missionIds(firstRider))

        val body = mapOf("offerAttempt" to offerAttempt)
        assertEquals(401, call("POST", "$path/decline", body = body).statusCode())
        assertEquals(403, decline(mission.id, token(user(RoleCode.CUSTOMER)), offerAttempt))
        assertEquals(403, decline(mission.id, admin, offerAttempt))
        val requests = List(2) {
            client.sendAsync(request("POST", "$path/decline", firstRider, body), HttpResponse.BodyHandlers.ofString())
        }
        assertEquals(listOf(204, 204), requests.map { it.get(20, TimeUnit.SECONDS).statusCode() })
        assertEquals(1, declineCount(mission.id, offerAttempt, firstCourier.id))
        val stillOffered = missions.findById(mission.id).orElseThrow()
        assertEquals(before.version, stillOffered.version)
        assertEquals(DeliveryMissionRecordStatus.OFFERED_TO_COURIER, stillOffered.status)
        assertNull(stillOffered.courierId)

        val reopenedSession = token(users.findById(requireNotNull(firstAccount.id)).orElseThrow())
        assertTrue(mission.id !in missionIds(reopenedSession))
        assertEquals(403, call("GET", path, reopenedSession).statusCode())
        assertRejected("offer_declined", call("POST", "$path/accept", reopenedSession))
        assertTrue(mission.id in missionIds(secondRider))
        val accepted = read(call("POST", "$path/accept", secondRider))
        assertStoredAcceptance(mission.id, secondCourier.id, before.version + 1, secondRider, admin, accepted)
        assertEquals(409, decline(mission.id, secondRider, offerAttempt))
        assertEquals(0, declineCount(mission.id, offerAttempt, secondCourier.id))
        assertEquals(204, decline(mission.id, reopenedSession, offerAttempt))
        assertStoredAcceptance(mission.id, secondCourier.id, before.version + 1, secondRider, admin, accepted)
    }

    @Test
    fun targetedDeclineRequeuesPackedPaidWorkForDispatchWithoutMovingTheParcel() {
        val firstAccount = user(RoleCode.COURIER)
        val firstCourier = profile(firstAccount)
        val nextAccount = user(RoleCode.COURIER)
        val nextCourier = profile(nextAccount)
        val firstRider = token(firstAccount)
        val nextRider = token(nextAccount)
        val admin = token(user(RoleCode.ADMIN))
        val mission = newPaidMission(packed = true)
        val dispatchPath = "$operationsPath/${mission.id}"
        val orderBefore = orders.findById(mission.orderId).orElseThrow()
        val parcelId = requireNotNull(mission.merchantSubOrderId)
        val parcelBefore = subOrders.findById(parcelId).orElseThrow()
        read(call("POST", "$dispatchPath/assign", admin, mapOf("courierId" to firstCourier.id)))
        read(call("POST", "$dispatchPath/offer", admin))
        val offerAttempt = offerAttempt(mission.id, firstRider)
        assertEquals(409, decline(mission.id, nextRider, offerAttempt))
        assertEquals(0, declineCount(mission.id, offerAttempt, nextCourier.id))
        assertEquals(offerAttempt, offerAttempt(mission.id, firstRider))

        assertEquals(204, decline(mission.id, firstRider, offerAttempt))
        assertEquals(204, decline(mission.id, firstRider, offerAttempt))
        assertEquals(1, declineCount(mission.id, offerAttempt, firstCourier.id))
        assertTrue(mission.id !in missionIds(firstRider))
        val requeued = read(call("GET", dispatchPath, admin))
        assertEquals("CREATED", requeued["status"].asText())
        assertTrue(requeued["courierId"].isNull)
        assertTrue(requeued["assignedAt"].isNull)
        assertTrue(requeued["acceptedAt"].isNull)
        assertTrue(requeued["offerAttempt"].isNull)
        assertTrue(requeued["pickupAt"].isNull)
        assertTrue(requeued["pickupProofMetadata"].isNull)
        assertTrue(requeued["relayDepositedAt"].isNull)
        assertTrue(requeued["deliveredAt"].isNull)
        assertEquals(parcelId, requeued["merchantSubOrderId"].asText())

        val orderAfter = orders.findById(mission.orderId).orElseThrow()
        assertEquals(orderBefore.version, orderAfter.version)
        assertEquals(orderBefore.paymentReference, orderAfter.paymentReference)
        assertEquals(PaymentValidationStatus.Validated, orderAfter.paymentStatus)
        assertEquals(CustomerOrderStatus.ACCEPTED_FOR_FULFILLMENT, orderAfter.orderStatus)
        assertEquals(orderBefore.totalCfa, orderAfter.totalCfa)
        val parcelAfter = subOrders.findById(parcelId).orElseThrow()
        assertEquals(parcelBefore.version, parcelAfter.version)
        assertEquals(MerchantSubOrderStatus.PACKED_READY, parcelAfter.status)
        assertEquals(parcelBefore.packageCount, parcelAfter.packageCount)
        assertNull(parcelAfter.handedToCourierAt)

        read(call("POST", "$dispatchPath/assign", admin, mapOf("courierId" to nextCourier.id)))
        read(call("POST", "$dispatchPath/offer", admin))
        val nextAttempt = offerAttempt(mission.id, nextRider)
        assertTrue(nextAttempt > offerAttempt)
        assertEquals(409, decline(mission.id, nextRider, offerAttempt))
        assertEquals(204, decline(mission.id, firstRider, offerAttempt))
        assertEquals(nextAttempt, offerAttempt(mission.id, nextRider))
        val accepted = read(call("POST", "$missionsPath/${mission.id}/accept", nextRider))
        assertEquals(nextCourier.id, accepted["courierId"].asText())
    }

    @Test
    fun expiredOfferRejectsNewDeclinesAndAReofferIsVisibleToTheOriginalDecliner() {
        val originalAccount = user(RoleCode.COURIER)
        val originalCourier = profile(originalAccount)
        val otherAccount = user(RoleCode.COURIER)
        val otherCourier = profile(otherAccount)
        val originalRider = token(originalAccount)
        val otherRider = token(otherAccount)
        val admin = token(user(RoleCode.ADMIN))
        val mission = newSharedOffer()
        val dispatchPath = "$operationsPath/${mission.id}"
        val firstAttempt = offerAttempt(mission.id, originalRider)
        assertEquals(204, decline(mission.id, originalRider, firstAttempt))

        val stale = missions.findById(mission.id).orElseThrow()
        stale.updatedAt = Instant.now().minus(Duration.ofMinutes(21))
        missions.saveAndFlush(stale)
        val expired = read(call("POST", "$operationsPath/expire-stale", admin, mapOf(
            "evaluatedAt" to Instant.now().toString(), "offerTimeoutMinutes" to 20,
            "pickupTimeoutMinutes" to 1440, "limit" to 200,
        )))
        assertTrue(expired.any { it["id"].asText() == mission.id && it["status"].asText() == "PROBLEM_REPORTED" })
        assertEquals(409, decline(mission.id, otherRider, firstAttempt))
        assertEquals(0, declineCount(mission.id, firstAttempt, otherCourier.id))
        val requeued = read(call("POST", "$dispatchPath/resolve-problem", admin, mapOf(
            "action" to "REQUEUE_FOR_DISPATCH", "reason" to "Reoffer expired fixture",
            "replacementCourierId" to originalCourier.id,
        )))
        assertEquals("CREATED", requeued["status"].asText())
        read(call("POST", "$dispatchPath/offer", admin))
        val laterAttempt = offerAttempt(mission.id, originalRider)
        assertTrue(laterAttempt > firstAttempt)
        assertEquals(204, decline(mission.id, originalRider, firstAttempt))
        assertEquals(0, declineCount(mission.id, laterAttempt, originalCourier.id))
        assertTrue(mission.id in missionIds(originalRider))
        val accepted = read(call("POST", "$missionsPath/${mission.id}/accept", originalRider))
        assertEquals(originalCourier.id, accepted["courierId"].asText())
    }

    @Test
    fun riderDispatchTermsMatchTheCurrentAttemptAndTheAcceptedFare() {
        val account = user(RoleCode.COURIER)
        val courier = profile(account)
        val rider = token(account)
        val admin = token(user(RoleCode.ADMIN))
        val mission = newPaidMission(packed = true, courierFeeCfa = 2_400)
        val dispatchPath = "$operationsPath/${mission.id}"
        val riderPath = "$missionsPath/${mission.id}"
        fun offer() {
            read(call("POST", "$dispatchPath/assign", admin, mapOf("courierId" to courier.id)))
            val result = read(call("POST", "$dispatchPath/offer", admin))
            assertFalse(result.hasNonNull("offerExpiresAt"))
            assertFalse(result.hasNonNull("offerFareCfa"))
        }

        offer()
        val first = read(call("GET", riderPath, rider))
        val summary = read(call("GET", "$missionsPath?summary=true", rider)).single { it["id"].asText() == mission.id }
        val firstAttempt = first["offerAttempt"].asLong()
        val opened = Instant.parse(first["offerOpenedAt"].asText())
        val expires = Instant.parse(first["offerExpiresAt"].asText())
        val serverTime = Instant.parse(first["offerServerTime"].asText())
        assertEquals(first["updatedAt"].asText(), opened.toString())
        assertEquals(Duration.ofMinutes(20), Duration.between(opened, expires))
        assertTrue(serverTime >= opened && serverTime < expires)
        assertEquals(first["offerExpiresAt"], summary["offerExpiresAt"])
        assertEquals(2_400, first["offerFareCfa"].asInt())
        assertEquals(first["offerFareCfa"], summary["offerFareCfa"])

        assertEquals(204, decline(mission.id, rider, firstAttempt))
        offer()
        val currentAttempt = offerAttempt(mission.id, rider)
        assertTrue(currentAttempt > firstAttempt)
        val stale = call("POST", "$riderPath/accept", rider, mapOf("offerAttempt" to firstAttempt))
        assertEquals(409, stale.statusCode())
        assertEquals("offer_unavailable", json.readTree(stale.body())["code"].asText())
        assertNull(delivery.get(mission.id)?.acceptedAt)

        val courierBeforeChange = couriers.findById(courier.id).orElseThrow()
        val staffingManager = token(user(RoleCode.STAFF_MANAGER))
        val updatedWorkforce = call("PUT", "/api/admin/web/couriers/${courier.id}/workforce", staffingManager, mapOf(
            "workforceType" to DeliveryWorkforceType.SequoSalaried.name,
            "expectedUpdatedAt" to courierBeforeChange.updatedAt.toString(),
            "reason" to "Fixture change to salary during an open offer",
            "idempotencyKey" to "dispatch-workforce-${mission.id}",
        ))
        assertEquals(200, updatedWorkforce.statusCode(), updatedWorkforce.body())
        val afterWorkforceChange = read(call("GET", riderPath, rider))
        assertEquals(currentAttempt, afterWorkforceChange["offerAttempt"].asLong())
        assertEquals(2_400, afterWorkforceChange["offerFareCfa"].asInt())

        val currentBody = mapOf("offerAttempt" to currentAttempt)
        val accepted = read(call("POST", "$riderPath/accept", rider, currentBody))
        assertEquals(currentAttempt, accepted["assignmentAttempt"].asLong())
        assertEquals(2_400, accepted["courierFeeCfa"].asInt())
        assertEquals(DeliveryWorkforceType.Freelancer.name, accepted["assignmentWorkforceType"].asText())
        assertFalse(accepted.hasNonNull("offerExpiresAt"))
        assertFalse(accepted.hasNonNull("offerFareCfa"))
        assertEquals(accepted, read(call("POST", "$riderPath/accept", rider, currentBody)))
        assertEquals(409, call("POST", "$riderPath/accept", rider, mapOf("offerAttempt" to firstAttempt)).statusCode())
    }

    @Test
    fun riderCannotAcceptAtDeadlineAndOfferSweepReleasesTheUnacceptedRiderOnly() {
        val account = user(RoleCode.COURIER)
        val courier = profile(account, workforce = "SEQUO_SALARIED")
        val rider = token(account)
        val otherAccount = user(RoleCode.COURIER)
        val otherCourier = profile(otherAccount)
        val otherRider = token(otherAccount)
        val admin = token(user(RoleCode.ADMIN))
        val acceptedMission = newPaidMission()
        dispatchAndAccept(acceptedMission.id, admin, otherCourier.id, otherRider)
        val accepted = missions.findById(acceptedMission.id).orElseThrow()
        accepted.acceptedAt = Instant.now().minus(Duration.ofHours(1))
        missions.saveAndFlush(accepted)

        val mission = newPaidMission(packed = true, courierFeeCfa = 2_400)
        val dispatchPath = "$operationsPath/${mission.id}"
        val riderPath = "$missionsPath/${mission.id}"
        read(call("POST", "$dispatchPath/assign", admin, mapOf("courierId" to courier.id)))
        read(call("POST", "$dispatchPath/offer", admin))
        val offer = read(call("GET", riderPath, rider))
        val attempt = offer["offerAttempt"].asLong()
        val deadline = Instant.parse(offer["offerExpiresAt"].asText())
        assertFalse(offer.hasNonNull("offerFareCfa"))
        val atDeadline = delivery.acceptForCourier(mission.id, requireNotNull(account.id), at = deadline,
            expectedOfferAttempt = attempt) as DeliveryMissionServiceResult.Rejected
        assertEquals("offer_expired", atDeadline.code)
        assertNull(delivery.get(mission.id)?.acceptedAt)

        val stale = missions.findById(mission.id).orElseThrow()
        stale.updatedAt = Instant.now().minus(Duration.ofMinutes(21))
        missions.saveAndFlush(stale)
        assertTrue(mission.id !in missionIds(rider))
        for (body in listOf(null, mapOf("offerAttempt" to attempt))) {
            val late = call("POST", "$riderPath/accept", rider, body)
            assertEquals(409, late.statusCode())
            assertEquals("offer_expired", json.readTree(late.body())["code"].asText())
        }
        assertEquals(409, decline(mission.id, rider, attempt))
        val expired = delivery.expireStaleMissions(includePickups = false, releaseExpiredOfferAssignment = true)
            .single { it.id == mission.id }
        assertEquals(DeliveryMissionRecordStatus.PROBLEM_REPORTED, expired.status)
        assertNull(expired.courierId)
        assertStatus(rider)
        assertEquals(DeliveryMissionRecordStatus.ACCEPTED_BY_COURIER, delivery.get(acceptedMission.id)?.status)
        val requeued = read(call("POST", "$dispatchPath/resolve-problem", admin, mapOf(
            "action" to "REQUEUE_FOR_DISPATCH", "reason" to "Reoffer expired fixture",
        )))
        assertEquals("CREATED", requeued["status"].asText())
    }

    @Test
    fun riderCancellationReturnsPackedPaidWorkToDispatchAndPreservesTheOrder() {
        val account = user(RoleCode.COURIER)
        val courier = profile(account)
        val rider = token(account)
        val nextAccount = user(RoleCode.COURIER)
        val nextCourier = profile(nextAccount)
        val nextRider = token(nextAccount)
        val admin = token(user(RoleCode.ADMIN))
        val mission = newPaidMission(packed = true)
        val orderBefore = orders.findById(mission.orderId).orElseThrow()
        val customer = token(users.findById(orderBefore.customerId).orElseThrow())
        val parcelId = requireNotNull(mission.merchantSubOrderId)
        val parcelBefore = subOrders.findById(parcelId).orElseThrow()
        val dispatchPath = "$operationsPath/${mission.id}"
        val detailPath = "$missionsPath/${mission.id}"
        val handoffPath = "/api/merchant/sub-orders/$parcelId/handoff"
        val handoffBody = mapOf("merchantId" to parcelBefore.merchantId)
        val trackingPath = "/api/delivery/tracking/${mission.deliveryCode}?orderId=${mission.orderId}"
        val accepted = dispatchAndAccept(mission.id, admin, courier.id, rider)
        val assignmentAttempt = accepted.path("assignmentAttempt").asLong(-1)
        assertTrue(assignmentAttempt > 0)
        assertEquals(assignmentAttempt, read(call("GET", detailPath, rider))["assignmentAttempt"].asLong())
        assertEquals("ACCEPTED_BY_COURIER", read(call("GET", trackingPath, customer))["status"].asText())

        val reason = "Vehicle unavailable before pickup"
        val body = mapOf("assignmentAttempt" to assignmentAttempt, "reason" to " $reason ")
        val receiptPath = "$detailPath/cancel?assignmentAttempt=$assignmentAttempt"
        assertEquals(404, call("GET", receiptPath, rider).statusCode())
        assertEquals(401, call("POST", "$detailPath/cancel", body = body).statusCode())
        assertEquals(403, call("POST", "$detailPath/cancel", admin, body).statusCode())
        assertEquals(403, call("POST", "$detailPath/cancel", customer, body).statusCode())
        assertEquals(403, call("POST", "$dispatchPath/cancel", rider, mapOf("reason" to reason)).statusCode())
        assertEquals(400, call("POST", "$detailPath/cancel", rider, body + ("reason" to " ")).statusCode())
        assertEquals(400, call("POST", "$detailPath/cancel", rider, body + ("assignmentAttempt" to -1)).statusCode())
        assertEquals(400, call("POST", "$detailPath/cancel", rider, mapOf("reason" to reason)).statusCode())
        assertReleaseUnavailable(call("POST", "$detailPath/cancel", nextRider, body))
        assertTrue(mission.id in missionIds(rider))

        val requests = List(2) {
            client.sendAsync(request("POST", "$detailPath/cancel", rider, body), HttpResponse.BodyHandlers.ofString())
        }
        assertEquals(listOf(204, 204), requests.map { it.get(20, TimeUnit.SECONDS).statusCode() })
        assertEquals(204, call("GET", receiptPath, rider).statusCode())
        assertEquals(404, call("GET", receiptPath, nextRider).statusCode())
        assertEquals(403, call("GET", "$dispatchPath/admin-actions", rider).statusCode())
        val release = releaseAudit(mission.id, admin).single()
        assertEquals(account.id, release["actorUserId"].asText())
        assertEquals(reason, release["reason"].asText())
        assertEquals("ACCEPTED_BY_COURIER", release["beforeValue"].asText())
        assertEquals("CREATED", release["afterValue"].asText())
        assertTrue(mission.id !in missionIds(rider))
        assertEquals(403, call("GET", detailPath, rider).statusCode())
        assertRejected("courier_scope_mismatch", call("POST", "$detailPath/pickup/complete", rider,
            mapOf("proofMetadata" to "Late pickup fixture")))
        val prematureHandoff = call("POST", handoffPath, admin, handoffBody)
        assertEquals(409, prematureHandoff.statusCode())
        assertEquals("merchant_handoff_custody_required", json.readTree(prematureHandoff.body())["code"].asText())
        val requeued = read(call("GET", dispatchPath, admin))
        assertEquals("CREATED", requeued["status"].asText())
        for (field in listOf("courierId", "assignedAt", "acceptedAt", "pickupAt", "pickupProofMetadata", "relayDepositedAt", "deliveredAt")) {
            assertTrue(requeued.path(field).isNull, field)
        }
        assertFalse(requeued.hasNonNull("assignmentAttempt"))
        assertEquals(parcelId, requeued["merchantSubOrderId"].asText())
        val tracking = read(call("GET", trackingPath, customer))
        assertEquals("CREATED", tracking["status"].asText())
        assertFalse(tracking["courierAssigned"].asBoolean())
        assertFalse(tracking["terminal"].asBoolean())

        val orderAfter = orders.findById(mission.orderId).orElseThrow()
        assertEquals(orderBefore.version, orderAfter.version)
        assertEquals(CustomerOrderStatus.ACCEPTED_FOR_FULFILLMENT, orderAfter.orderStatus)
        assertEquals(PaymentValidationStatus.Validated, orderAfter.paymentStatus)
        assertEquals(orderBefore.totalCfa, orderAfter.totalCfa)
        val parcelAfter = subOrders.findById(parcelId).orElseThrow()
        assertEquals(parcelBefore.version, parcelAfter.version)
        assertEquals(MerchantSubOrderStatus.PACKED_READY, parcelAfter.status)
        assertEquals(parcelBefore.packageCount, parcelAfter.packageCount)
        assertNull(parcelAfter.handedToCourierAt)

        val nextAssignment = dispatchAndAccept(mission.id, admin, nextCourier.id, nextRider)
        assertTrue(nextAssignment["assignmentAttempt"].asLong() > assignmentAttempt)
        assertEquals(nextCourier.id, nextAssignment["courierId"].asText())
        assertEquals("ACCEPTED_BY_COURIER", read(call("GET", trackingPath, customer))["status"].asText())
        val pickedUp = read(call("POST", "$detailPath/pickup/complete", nextRider,
            mapOf("proofMetadata" to "Replacement rider collected the fixture parcel")))
        assertEquals("PICKED_UP_FROM_SELLER", pickedUp["status"].asText())
        assertEquals(nextCourier.id, pickedUp["courierId"].asText())
        val handoff = read(call("POST", handoffPath, admin, handoffBody))
        assertEquals("HANDED_TO_COURIER", handoff["status"].asText())
        assertEquals(pickedUp["pickupAt"], handoff["handedToCourierAt"])
    }

    @Test
    fun pickupWinningTheMissionLockKeepsTheRecordedCourierAndProof() {
        val account = user(RoleCode.COURIER)
        val courier = profile(account)
        val rider = token(account)
        val admin = token(user(RoleCode.ADMIN))
        val mission = newPaidMission(packed = true)
        val detailPath = "$missionsPath/${mission.id}"
        val dispatchPath = "$operationsPath/${mission.id}"
        val accepted = dispatchAndAccept(mission.id, admin, courier.id, rider)
        val attempt = accepted["assignmentAttempt"].asLong()
        val pickupKey = "fixture-pickup-${mission.id}"
        val proof = "Fixture parcel received from merchant"
        lateinit var cancellation: CompletableFuture<HttpResponse<String>>

        TransactionTemplate(transactions).executeWithoutResult {
            val pickup = delivery.transitionIdempotent(
                missionId = mission.id, actorId = requireNotNull(account.id),
                event = DeliveryMissionEvent.CourierPicksUpFromSeller, idempotencyKey = pickupKey, proof = proof,
            )
            assertTrue(pickup is DeliveryMissionServiceResult.Success)
            cancellation = client.sendAsync(
                request("POST", "$detailPath/cancel", rider, mapOf("assignmentAttempt" to attempt, "reason" to "Late release")),
                HttpResponse.BodyHandlers.ofString(),
            )
            awaitRowLockWait("delivery_missions")
        }

        assertReleaseUnavailable(cancellation.get(20, TimeUnit.SECONDS))
        assertTrue(releaseAudit(mission.id, admin).isEmpty())
        val replay = read(call("POST", "$detailPath/pickup/complete", rider,
            mapOf("proofMetadata" to proof, "idempotencyKey" to pickupKey)))
        assertEquals("PICKED_UP_FROM_SELLER", replay["status"].asText())
        assertEquals(proof, replay["pickupProofMetadata"].asText())
        assertEquals(account.id, replay["pickupProofActorId"].asText())
        assertEquals(courier.id, replay["courierId"].asText())
        val problem = read(call("POST", "$detailPath/problem", rider, mapOf("reason" to "Fixture vehicle issue after pickup")))
        assertEquals("PROBLEM_REPORTED", problem["status"].asText())
        assertRejected("mission_already_in_custody", call("POST", "$dispatchPath/resolve-problem", admin, mapOf(
            "action" to "REQUEUE_FOR_DISPATCH", "reason" to "Fixture attempt to redispatch during custody",
        )))
        val stored = read(call("GET", dispatchPath, admin))
        assertEquals(courier.id, stored["courierId"].asText())
        assertEquals(replay["pickupAt"], stored["pickupAt"])
        assertEquals(replay["pickupProofActorId"], stored["pickupProofActorId"])
        assertEquals(replay["pickupProofMetadata"], stored["pickupProofMetadata"])
    }

    @Test
    fun roadsideLocationIsValidatedScopedAndPartOfTheExactIncidentReceipt() {
        val account = user(RoleCode.COURIER)
        val courier = profile(account)
        val rider = token(account)
        val otherAccount = user(RoleCode.COURIER)
        profile(otherAccount)
        val otherRider = token(otherAccount)
        val admin = token(user(RoleCode.ADMIN))
        val support = token(user(RoleCode.SUPPORT_AGENT))
        val mission = newPaidMission(packed = true)
        val accepted = dispatchAndAccept(mission.id, admin, courier.id, rider)
        val riderPath = "$missionsPath/${mission.id}"
        val problemPath = "$riderPath/problem"
        val adminPath = "$operationsPath/${mission.id}"
        val key = "roadside-location-${mission.id}"
        val location = mapOf("latitude" to 6.1518, "longitude" to 1.2196, "accuracyMeters" to 8.5)
        val report = mapOf(
            "reasonCode" to "FLAT_TIRE",
            "expectedUpdatedAt" to accepted["updatedAt"].asText(),
            "idempotencyKey" to key,
            "location" to location,
        )

        assertRejected("invalid_incident_location", call("POST", problemPath, rider,
            report + ("location" to mapOf("latitude" to 6.1518))))
        assertRejected("invalid_incident_location", call("POST", problemPath, rider,
            report + ("location" to (location + ("longitude" to 181)))))
        assertRejected("invalid_incident_location", call("POST", problemPath, rider,
            report + ("location" to (location + ("accuracyMeters" to -1)))))
        assertRejected("incident_context_required", call("POST", problemPath, rider, report - "expectedUpdatedAt"))
        assertRejected("courier_scope_mismatch", call("POST", problemPath, otherRider, report))

        val saved = read(call("POST", problemPath, rider, report))
        assertEquals("PROBLEM_REPORTED", saved["status"].asText())
        assertEquals("FLAT_TIRE", saved["incident"]["reasonCode"].asText())
        assertEquals("MERCHANT", saved["incident"]["holder"].asText())
        assertFalse(saved["incident"].has("location"))
        assertEquals(saved["updatedAt"], read(call("POST", problemPath, rider,
            report + ("requestParcelTransfer" to false)))["updatedAt"])
        assertRejected("idempotency_key_conflict", call("POST", problemPath, rider,
            report + ("location" to (location + ("latitude" to 6.152)))))
        assertRejected("idempotency_key_conflict", call("POST", problemPath, rider, report - "location"))

        val receiptPath = "$problemPath?idempotencyKey=$key"
        val savedLocation = read(call("GET", receiptPath, rider))["incident"]["location"]
        for ((field, value) in location) assertEquals(value, savedLocation[field].asDouble())
        assertEquals(savedLocation, read(call("GET", adminPath, admin))["incident"]["location"])
        assertFalse(read(call("GET", adminPath, support))["incident"].has("location"))
        assertFalse(read(call("GET", riderPath, rider))["incident"].has("location"))
        assertFalse(read(call("GET", problemPath, rider))["incident"].has("location"))
        assertEquals(404, call("GET", receiptPath, otherRider).statusCode())
        for ((path, session) in listOf(operationsPath to admin, "$missionsPath?summary=true" to rider)) {
            val item = read(call("GET", path, session)).single { it["id"].asText() == mission.id }
            assertFalse(item["incident"].has("location"))
        }
        val outbound = jdbc.queryForList("select payload from notification_outbox where aggregate_id = ? and event_type = ?",
            String::class.java, mission.id, "DELIVERY_PROBLEM_REPORTED")
        assertTrue(outbound.isNotEmpty())
        assertTrue(outbound.none { it.orEmpty().contains("6.1518") || it.orEmpty().contains("1.2196") })
    }

    @Test
    fun roadsideTransferRequiresConfirmedPickupAndLeavesAssignmentAndCustodyInPlace() {
        val account = user(RoleCode.COURIER)
        val courier = profile(account)
        val rider = token(account)
        val admin = token(user(RoleCode.ADMIN))
        val mission = newPaidMission(packed = true)
        val riderPath = "$missionsPath/${mission.id}"
        val adminPath = "$operationsPath/${mission.id}"
        val accepted = dispatchAndAccept(mission.id, admin, courier.id, rider)
        val key = "roadside-transfer-${mission.id}"
        val report = mapOf(
            "reasonCode" to "MECHANICAL_BREAKDOWN",
            "expectedUpdatedAt" to accepted["updatedAt"].asText(),
            "idempotencyKey" to key,
            "requestParcelTransfer" to true,
        )
        assertRejected("incident_transfer_unavailable", call("POST", "$riderPath/problem", rider, report))
        val pickedUp = read(call("POST", "$riderPath/pickup/complete", rider, mapOf(
            "proofMetadata" to "Confirmed fixture handoff", "expectedAssignmentAt" to accepted["acceptedAt"].asText(),
            "idempotencyKey" to "roadside-pickup-${mission.id}",
        )))
        val current = report + ("expectedUpdatedAt" to pickedUp["updatedAt"].asText())
        assertRejected("incident_route_changed", call("POST", "$riderPath/problem", rider, report))
        val saved = read(call("POST", "$riderPath/problem", rider, current))
        assertEquals("PROBLEM_REPORTED", saved["status"].asText())
        assertEquals(courier.id, saved["courierId"].asText())
        assertEquals(pickedUp["pickupAt"], saved["pickupAt"])
        assertEquals("RIDER", saved["incident"]["holder"].asText())
        assertTrue(saved["incident"]["requestParcelTransfer"].asBoolean())
        assertFalse(saved["incident"]["canResolveBeforePickup"].asBoolean())
        assertRejected("idempotency_key_conflict", call("POST", "$riderPath/problem", rider,
            current + ("requestParcelTransfer" to false)))
        val receipt = read(call("GET", "$riderPath/problem?idempotencyKey=$key", rider))
        assertTrue(receipt["requestParcelTransfer"].asBoolean())
        assertFalse(receipt["assignmentReleased"].asBoolean())
        assertTrue(read(call("GET", adminPath, admin))["incident"]["requestParcelTransfer"].asBoolean())
        assertRejected("mission_already_in_custody", call("POST", "$adminPath/resolve-problem", admin, mapOf(
            "action" to "REQUEUE_FOR_DISPATCH", "reason" to "Cannot requeue a parcel held by a rider",
        )))
    }

    @Test
    fun reportedLostParcelKeepsTheLastRecordedCustodyAndCannotBeRerouted() {
        val account = user(RoleCode.COURIER)
        val courier = profile(account)
        val rider = token(account)
        val admin = token(user(RoleCode.ADMIN))
        val mission = newPaidMission(packed = true)
        val riderPath = "$missionsPath/${mission.id}"
        val adminPath = "$operationsPath/${mission.id}"
        val accepted = dispatchAndAccept(mission.id, admin, courier.id, rider)
        val report = mapOf(
            "reasonCode" to "PACKAGE_LOST", "expectedUpdatedAt" to accepted["updatedAt"].asText(),
            "idempotencyKey" to "roadside-lost-${mission.id}",
        )
        assertRejected("incident_pickup_required", call("POST", "$riderPath/problem", rider, report))
        val pickedUp = read(call("POST", "$riderPath/pickup/complete", rider, mapOf(
            "proofMetadata" to "Confirmed fixture transfer", "idempotencyKey" to "lost-pickup-${mission.id}",
        )))
        val current = report + ("expectedUpdatedAt" to pickedUp["updatedAt"].asText())
        assertRejected("incident_transfer_unavailable", call("POST", "$riderPath/problem", rider,
            current + ("requestParcelTransfer" to true)))
        val saved = read(call("POST", "$riderPath/problem", rider, current))
        assertEquals("CONTACT_OPERATIONS", saved["incident"]["nextAction"].asText())
        assertEquals("RIDER", saved["incident"]["holder"].asText())
        assertRejected("parcel_loss_under_review", call("POST", "$adminPath/force-problem", admin, mapOf(
            "reason" to "A general note must not replace the lost parcel incident",
        )))
        assertRejected("invalid_request", call("POST", "$adminPath/relay-reroute", admin, mapOf(
            "relayPointId" to "unused-fixture-relay", "customerApproved" to true,
            "reason" to "Lost parcel must not leave the issue queue", "idempotencyKey" to "lost-reroute-${mission.id}",
        )))
        val retained = read(call("GET", adminPath, admin))
        assertEquals("PROBLEM_REPORTED", retained["status"].asText())
        assertEquals("PACKAGE_LOST", retained["incident"]["reasonCode"].asText())
        assertEquals(pickedUp["pickupAt"], retained["pickupAt"])
        assertEquals(courier.id, retained["courierId"].asText())
    }

    @Test
    fun riderIncidentPhotoIsScopedRecordedWithTheReportAndPrivatelyReadableByOperations() {
        val account = user(RoleCode.COURIER)
        val courier = profile(account)
        val rider = token(account)
        val otherRider = token(user(RoleCode.COURIER).also { profile(it) })
        val admin = token(user(RoleCode.ADMIN))
        val support = token(user(RoleCode.SUPPORT_AGENT))
        val mission = newPaidMission(packed = true)
        val unrelatedMission = newPaidMission(packed = true)
        val riderDetailPath = "$missionsPath/${mission.id}"
        val adminDetailPath = "$operationsPath/${mission.id}"
        val accepted = dispatchAndAccept(mission.id, admin, courier.id, rider)
        val key = "rider-incident-photo-${mission.id}"
        val report = mapOf(
            "reasonCode" to "PICKUP_UNAVAILABLE",
            "note" to "The fixture pickup entrance is locked.",
            "expectedUpdatedAt" to accepted["updatedAt"].asText(),
            "idempotencyKey" to key,
        )
        val jpeg = ByteArrayOutputStream().use {
            assertTrue(ImageIO.write(BufferedImage(5, 5, BufferedImage.TYPE_INT_RGB), "jpeg", it))
            it.toByteArray()
        }
        val metadata = "private-fixture-metadata".encodeToByteArray()
        val jpegWithMetadata = jpeg.copyOfRange(0, 2) +
            byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0, (metadata.size + 2).toByte()) + metadata +
            jpeg.copyOfRange(2, jpeg.size)

        assertEquals("+10000000000", read(call("GET", riderDetailPath, rider))["operationsSupportPhone"].asText())
        assertFalse(read(call("GET", missionsPath, rider)).single { it["id"].asText() == mission.id }
            .has("operationsSupportPhone"))
        assertFalse(read(call("GET", adminDetailPath, admin)).has("operationsSupportPhone"))
        assertRejected("courier_scope_mismatch", photoReport("$riderDetailPath/problem", otherRider, report, jpeg))
        assertRejected("incident_route_changed", photoReport("$riderDetailPath/problem", rider,
            report + ("expectedUpdatedAt" to "2026-01-01T00:00:00Z"), jpeg))
        assertEquals(400, photoReport("$riderDetailPath/problem", rider, report, jpeg, evidenceSource = "GALLERY").statusCode())
        assertEquals(400, photoReport("$riderDetailPath/problem", rider, report, "not a JPEG".encodeToByteArray()).statusCode())
        assertEquals(400, photoReport("$riderDetailPath/problem", rider, report, ByteArray(1024 * 1024 + 1)).statusCode())
        assertEquals(400, photoReport("$riderDetailPath/problem", rider, report, jpeg, copies = 2).statusCode())
        assertEquals("ACCEPTED_BY_COURIER", read(call("GET", riderDetailPath, rider))["status"].asText())
        assertEquals(404, call("GET", "$riderDetailPath/problem?idempotencyKey=$key", rider).statusCode())

        val submitted = read(photoReport("$riderDetailPath/problem", rider, report, jpegWithMetadata))
        assertEquals("PROBLEM_REPORTED", submitted["status"].asText())
        assertTrue(submitted["incident"]["photoAttached"].asBoolean())
        assertFalse(submitted["incident"].has("photoEvidence"))
        val same = read(photoReport("$riderDetailPath/problem", rider, report, jpegWithMetadata))
        assertEquals(submitted["updatedAt"], same["updatedAt"])
        assertRejected("idempotency_key_conflict", photoReport("$riderDetailPath/problem", rider, report, jpeg))
        assertRejected("idempotency_key_conflict", call("POST", "$riderDetailPath/problem", rider, report))

        val receiptPath = "$riderDetailPath/problem?idempotencyKey=$key"
        val receipt = read(call("GET", receiptPath, rider))
        assertTrue(receipt["photoAttached"].asBoolean())
        assertTrue(receipt["incident"]["photoAttached"].asBoolean())
        assertFalse(receipt["incident"].has("photoEvidence"))
        assertEquals(404, call("GET", receiptPath, otherRider).statusCode())
        val evidence = read(call("GET", adminDetailPath, admin))["incident"]["photoEvidence"]
        assertEquals("image/jpeg", evidence["contentType"].asText())
        assertFalse(read(call("GET", adminDetailPath, support))["incident"].has("photoEvidence"))
        val photoId = evidence["id"].asText()
        val downloadPath = "$adminDetailPath/incident-photo/$photoId"
        assertEquals(403, call("GET", downloadPath, rider).statusCode())
        assertEquals(403, call("GET", downloadPath, support).statusCode())
        assertEquals(404, call("GET", "$operationsPath/${unrelatedMission.id}/incident-photo/$photoId", admin).statusCode())
        val download = client.send(request("GET", downloadPath, admin), HttpResponse.BodyHandlers.ofByteArray())
        assertEquals(200, download.statusCode())
        assertEquals("no-store", download.headers().firstValue("Cache-Control").orElse(""))
        assertEquals("image/jpeg", download.headers().firstValue("Content-Type").orElse(""))
        assertEquals(evidence["byteSize"].asInt(), download.body().size)
        assertEquals(5, ImageIO.read(download.body().inputStream()).width)
        assertFalse(download.body().decodeToString().contains(metadata.decodeToString()))

        read(call("POST", "$adminDetailPath/resolve-problem", admin, mapOf(
            "action" to "REQUEUE_FOR_DISPATCH",
            "reason" to "Fixture pickup reviewed by operations.",
        )))
        assertEquals(404, call("GET", downloadPath, admin).statusCode())
        val released = read(call("GET", receiptPath, rider))
        assertTrue(released["assignmentReleased"].asBoolean())
        assertTrue(released["photoAttached"].asBoolean())
    }

    @Test
    fun legacyReportedMerchantCustodyStillBlocksRiderReleaseBeforeProof() {
        val account = user(RoleCode.COURIER)
        val courier = profile(account)
        val rider = token(account)
        val admin = token(user(RoleCode.ADMIN))
        val mission = newPaidMission(packed = true)
        val parcelId = requireNotNull(mission.merchantSubOrderId)
        val merchantId = subOrders.findById(parcelId).orElseThrow().merchantId
        val accepted = dispatchAndAccept(mission.id, admin, courier.id, rider)
        val handoffPath = "/api/merchant/sub-orders/$parcelId/handoff"
        assertEquals(409, call("POST", handoffPath, admin, mapOf("merchantId" to merchantId)).statusCode())
        val legacy = subOrders.findById(parcelId).orElseThrow()
        val reportedAt = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS)
        legacy.status = MerchantSubOrderStatus.HANDED_TO_COURIER
        legacy.handedToCourierAt = reportedAt
        subOrders.saveAndFlush(legacy)
        val handoff = read(call("GET", "$handoffPath?merchantId=$merchantId", admin))
        assertEquals("UNAVAILABLE", handoff["state"].asText())
        assertEquals("CUSTODY_UNVERIFIED", handoff["reasonCode"].asText())
        val riderDetail = read(call("GET", "$missionsPath/${mission.id}", rider))
        assertFalse(riderDetail.hasNonNull("assignmentAttempt"))
        assertReleaseUnavailable(call("POST", "$missionsPath/${mission.id}/cancel", rider, mapOf(
            "assignmentAttempt" to accepted["assignmentAttempt"].asLong(), "reason" to "Vehicle issue after handoff",
        )))
        val stored = read(call("GET", "$operationsPath/${mission.id}", admin))
        assertEquals("ACCEPTED_BY_COURIER", stored["status"].asText())
        assertEquals(courier.id, stored["courierId"].asText())
        assertTrue(stored["pickupAt"].isNull)
        val parcel = subOrders.findById(parcelId).orElseThrow()
        assertEquals(MerchantSubOrderStatus.HANDED_TO_COURIER, parcel.status)
        assertEquals(reportedAt, parcel.handedToCourierAt)
        assertTrue(releaseAudit(mission.id, admin).isEmpty())
        val replacement = profile(user(RoleCode.COURIER))
        assertRejected("mission_not_reassignable", call("POST", "$operationsPath/${mission.id}/reassign", admin,
            mapOf("courierId" to replacement.id)))
        val problem = read(call("POST", "$missionsPath/${mission.id}/problem", rider,
            mapOf("reason" to "Fixture problem after the vendor handoff")))
        assertEquals("PROBLEM_REPORTED", problem["status"].asText())
        assertRejected("mission_already_in_custody", call("POST", "$operationsPath/${mission.id}/resolve-problem", admin,
            mapOf("action" to "REQUEUE_FOR_DISPATCH", "reason" to "Fixture handoff under review")))
        assertEquals(courier.id, read(call("GET", "$operationsPath/${mission.id}", admin))["courierId"].asText())
    }

    @Test
    fun releaseAfterLostResponseCanReplayWithoutChangingANewAcceptanceForTheSameRider() {
        val account = user(RoleCode.COURIER)
        val courier = profile(account)
        val rider = token(account)
        val admin = token(user(RoleCode.ADMIN))
        val mission = newPaidMission()
        val path = "$missionsPath/${mission.id}/cancel"
        val firstAssignment = dispatchAndAccept(mission.id, admin, courier.id, rider)
        val firstAttempt = firstAssignment["assignmentAttempt"].asLong()
        val body = mapOf("assignmentAttempt" to firstAttempt, "reason" to "Fixture interrupted cancellation")
        val committed = CompletableFuture<Int>()
        val finish = CountDownLatch(1)
        val delayedResponse = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        delayedResponse.createContext("/cancel") { exchange ->
            try {
                committed.complete(call("POST", path, rider, body).statusCode())
                finish.await(20, TimeUnit.SECONDS)
            } catch (failure: Exception) {
                committed.completeExceptionally(failure)
            } finally {
                exchange.close()
            }
        }
        delayedResponse.start()

        try {
            val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${delayedResponse.address.port}/cancel"))
                .POST(HttpRequest.BodyPublishers.noBody()).build()
            val pending = client.sendAsync(request, HttpResponse.BodyHandlers.discarding())
            assertEquals(204, committed.get(20, TimeUnit.SECONDS))
            assertFailsWith<TimeoutException> { pending.get(50, TimeUnit.MILLISECONDS) }
            pending.cancel(true)
        } finally {
            finish.countDown()
            delayedResponse.stop(0)
        }

        assertTrue(mission.id !in missionIds(rider))
        val requeued = missions.findById(mission.id).orElseThrow()
        assertEquals(DeliveryMissionRecordStatus.CREATED, requeued.status)
        assertEquals(204, call("GET", "$path?assignmentAttempt=$firstAttempt", rider).statusCode())
        assertEquals(204, call("POST", path, rider, body).statusCode())
        assertEquals(requeued.version, missions.findById(mission.id).orElseThrow().version)
        val newAssignment = dispatchAndAccept(mission.id, admin, courier.id, rider)
        assertTrue(newAssignment["assignmentAttempt"].asLong() > firstAttempt)
        val newVersion = missions.findById(mission.id).orElseThrow().version
        assertEquals(204, call("POST", path, rider, body).statusCode())
        assertEquals(404, call("GET", "$path?assignmentAttempt=${newAssignment["assignmentAttempt"].asLong()}", rider).statusCode())
        assertStoredAcceptance(mission.id, courier.id, newVersion, rider, admin, newAssignment)
        assertEquals(1, releaseAudit(mission.id, admin).size)
    }

    @Test
    fun droppedPickupAndExpiredSessionCanRecoverWithoutCrossingAReopenedAssignment() {
        val account = user(RoleCode.COURIER)
        val courier = profile(account)
        val admin = token(user(RoleCode.ADMIN))
        val mission = newPaidMission(packed = true)
        val routePath = "$missionsPath/${mission.id}"
        val pickupPath = "$routePath/pickup/complete"
        val legacyPickupPath = "$operationsPath/${mission.id}/pickup"
        val firstDeviceId = "first-${mission.id}"
        fun signIn(deviceId: String) = requireNotNull(auth.issueTokensForExistingUser(
            requireNotNull(account.id), account.provider, DeviceBinding(deviceId, AppSource.SEQUO_RIDER, null),
        ))
        val firstDevice = signIn(firstDeviceId)
        val secondDevice = signIn("second-${mission.id}")
        assertTrue(firstDevice.accessToken != secondDevice.accessToken)
        dispatchAndAccept(mission.id, admin, courier.id, firstDevice.accessToken)
        fun route(token: String) = read(call("GET", routePath, token))
        fun proof(snapshot: JsonNode, key: String) = mapOf(
            "expectedAssignmentAt" to snapshot["acceptedAt"].asText(),
            "proofMetadata" to "Fixture physical pickup",
            "receivedPackageCount" to 2,
            "idempotencyKey" to key,
        )
        val firstAssignment = route(firstDevice.accessToken)
        val staleProof = proof(firstAssignment, "first-pickup-${mission.id}")

        fun interruptPickup(forward: Boolean, rider: String, request: Map<String, Any>): Int? {
            val upstream = CompletableFuture<Int?>()
            val finish = CountDownLatch(1)
            val proxy = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            proxy.createContext("/pickup") { exchange ->
                try {
                    upstream.complete(if (forward) call("POST", pickupPath, rider, request).statusCode() else null)
                    finish.await(20, TimeUnit.SECONDS)
                } catch (failure: Exception) {
                    upstream.completeExceptionally(failure)
                } finally {
                    exchange.close()
                }
            }
            proxy.start()
            try {
                val requestToProxy = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${proxy.address.port}/pickup"))
                    .POST(HttpRequest.BodyPublishers.noBody()).build()
                val pending = client.sendAsync(requestToProxy, HttpResponse.BodyHandlers.discarding())
                val upstreamStatus = upstream.get(20, TimeUnit.SECONDS)
                assertFailsWith<TimeoutException> { pending.get(50, TimeUnit.MILLISECONDS) }
                pending.cancel(true)
                return upstreamStatus
            } finally {
                finish.countDown()
                proxy.stop(0)
            }
        }

        assertNull(interruptPickup(false, firstDevice.accessToken, staleProof))
        val expired = expiredJwt.generateAccessToken(requireNotNull(jwt.parseAccessToken(firstDevice.accessToken)))
        assertEquals(401, call("GET", routePath, expired).statusCode())
        assertEquals(401, call("POST", pickupPath, expired, staleProof).statusCode())
        val renewed = read(call("POST", "/api/auth/refresh", body = mapOf(
            "refreshToken" to firstDevice.refreshToken, "deviceId" to firstDeviceId,
        )))["accessToken"].asText()
        val afterFailedRequests = route(renewed)
        assertEquals(firstAssignment["acceptedAt"], afterFailedRequests["acceptedAt"])
        assertEquals("ACCEPTED_BY_COURIER", afterFailedRequests["status"].asText())
        assertTrue(afterFailedRequests["pickupAt"].isNull)

        assertEquals(204, call("POST", "$routePath/cancel", secondDevice.accessToken, mapOf(
            "assignmentAttempt" to firstAssignment["assignmentAttempt"].asLong(), "reason" to "Fixture changed assignment",
        )).statusCode())
        dispatchAndAccept(mission.id, admin, courier.id, secondDevice.accessToken)
        val current = route(secondDevice.accessToken)
        assertTrue(current["acceptedAt"] != firstAssignment["acceptedAt"])
        assertRejected("pickup_assignment_changed", call("POST", pickupPath, renewed, staleProof))
        assertRejected("pickup_assignment_changed", call("POST", legacyPickupPath, renewed, staleProof - "receivedPackageCount"))
        assertTrue(route(renewed)["pickupAt"].isNull)

        val currentProof = proof(current, "current-pickup-${mission.id}")
        assertEquals(200, interruptPickup(true, secondDevice.accessToken, currentProof))
        val collected = route(renewed)
        assertEquals("PICKED_UP_FROM_SELLER", collected["status"].asText())
        assertTrue(collected["pickupAt"].isTextual)
        assertEquals(collected["pickupAt"], read(call("POST", pickupPath, renewed, currentProof))["pickupAt"])
        val legacyProof = currentProof - "expectedAssignmentAt" - "receivedPackageCount"
        assertEquals(collected["pickupAt"], read(call("POST", legacyPickupPath, renewed, legacyProof))["pickupAt"])
        assertRejected("idempotency_key_conflict", call("POST", pickupPath, renewed, currentProof + ("receivedPackageCount" to 3)))
        assertRejected("idempotency_key_conflict", call("POST", legacyPickupPath, renewed,
            legacyProof + ("expectedAssignmentAt" to firstAssignment["acceptedAt"].asText())))
        assertEquals(1, jdbc.queryForObject("select count(*) from delivery_mission_idempotency_keys where mission_id=?",
            Int::class.java, mission.id))
    }

    @Test
    fun legacyAcceptedMissionCanBeReleasedWithoutAnEarlierOfferAttempt() {
        val account = user(RoleCode.COURIER)
        val legacyCourierId = requireNotNull(account.id)
        couriers.saveAndFlush(CourierRecord(legacyCourierId, workforceType = "FREELANCER", vehicleType = "Moto"))
        val rider = token(account)
        val mission = newPaidMission()
        val legacy = missions.findById(mission.id).orElseThrow()
        val at = Instant.now()
        legacy.courierId = legacyCourierId
        legacy.assignedAt = at
        legacy.acceptedAt = at
        legacy.status = DeliveryMissionRecordStatus.ACCEPTED_BY_COURIER
        missions.saveAndFlush(legacy)

        val path = "$missionsPath/${mission.id}"
        val accepted = read(call("GET", path, rider))
        assertEquals(0L, accepted.path("assignmentAttempt").asLong(-1))
        val body = mapOf("assignmentAttempt" to 0, "reason" to "Legacy fixture release before pickup")
        assertEquals(204, call("POST", "$path/cancel", rider, body).statusCode())
        assertEquals(204, call("POST", "$path/cancel", rider, body).statusCode())
        assertEquals(DeliveryMissionRecordStatus.CREATED, missions.findById(mission.id).orElseThrow().status)
        assertTrue(mission.id !in missionIds(rider))
        val admin = token(user(RoleCode.ADMIN))
        val cancelled = read(call("POST", "$operationsPath/${mission.id}/cancel", admin,
            mapOf("reason" to "Fixture operations cancellation")))
        assertEquals("CANCELLED", cancelled["status"].asText())
    }

    @Test
    fun reassignedOfferRejectsTheOldRiderBeforeAndAfterInPlaceReoffer() {
        val firstAccount = user(RoleCode.COURIER)
        val nextAccount = user(RoleCode.COURIER)
        val firstProfile = profile(firstAccount)
        val nextProfile = profile(nextAccount)
        val originalRider = token(firstAccount)
        val nextRider = token(nextAccount)
        val admin = token(user(RoleCode.ADMIN))
        val missionId = newPaidMission().id
        val path = "$missionsPath/$missionId"
        val dispatchPath = "$operationsPath/$missionId"
        read(call("POST", "$dispatchPath/assign", admin, mapOf("courierId" to firstProfile.id)))
        read(call("POST", "$dispatchPath/offer", admin))
        assertTrue(missionId in missionIds(originalRider))

        val reassigned = read(call("POST", "$dispatchPath/reassign", admin, mapOf("courierId" to nextProfile.id)))
        assertEquals("CREATED", reassigned["status"].asText())
        assertRejected("invalid_mission_transition", call("POST", "$path/accept", originalRider))
        read(call("POST", "$dispatchPath/offer", admin))
        val before = missions.findById(missionId).orElseThrow()

        assertRejected("courier_scope_mismatch", call("POST", "$path/accept", originalRider))
        assertEquals(403, call("GET", path, originalRider).statusCode())
        assertTrue(missionId !in missionIds(originalRider))
        assertNull(missions.findById(missionId).orElseThrow().acceptedAt)
        val accepted = read(call("POST", "$path/accept", nextRider))
        assertStoredAcceptance(missionId, nextProfile.id, before.version + 1, nextRider, admin, accepted)
    }

    @Test
    fun legacyRiderReadsUseTheSameClosedMissionPrivacyAsRiderDetail() {
        val account = user(RoleCode.COURIER)
        val rider = token(account)
        val other = user(RoleCode.COURIER).also { profile(it) }
        val dispatcher = token(user(RoleCode.ADMIN))
        val courier = profile(account)
        val id = newPaidMission().id
        val proof = "Fixture custody notes"
        missions.findById(id).orElseThrow().let {
            it.courierId = courier.id
            it.status = DeliveryMissionRecordStatus.DELIVERED_TO_CUSTOMER
            it.deliveredAt = Instant.now()
            it.dropoffProofMetadata = proof
            it.dropoffProofActorId = account.id
            it.assignmentReason = "Fixture dispatch notes"
            missions.saveAndFlush(it)
        }

        assertEquals(403, call("GET", "$operationsPath/$id", token(other)).statusCode())
        val adminView = read(call("GET", "$operationsPath/$id", dispatcher))
        assertEquals(proof, adminView["dropoffProofMetadata"].asText())
        val listEntry = read(call("GET", "$operationsPath?status=DELIVERED_TO_CUSTOMER", rider))
            .single { it["id"].asText() == id }
        for (response in listOf(listEntry, read(call("GET", "$operationsPath/$id", rider)), read(call("GET", "$missionsPath/$id", rider)))) {
            assertEquals("DELIVERED_TO_CUSTOMER", response["status"].asText())
            for (field in listOf("dropoffProofMetadata", "dropoffProofActorId", "assignmentReason")) {
                assertFalse(response.hasNonNull(field), "$field must be hidden on a closed rider mission")
            }
        }
    }

    @Test
    fun pendingClaimUsesWorkforceCommittedByOperationsBeforeItObtainsTheCourierLock() {
        val account = user(RoleCode.COURIER)
        val rider = token(account)
        val courier = profile(account)
        val mission = newSharedOffer()
        val path = "$missionsPath/${mission.id}"
        assertTrue(mission.id in missionIds(rider))
        lateinit var accepting: CompletableFuture<HttpResponse<String>>

        TransactionTemplate(transactions).executeWithoutResult {
            val edited = requireNotNull(couriers.lockForAdministration(courier.id))
            edited.workforceType = "SEQUO_SALARIED"
            couriers.saveAndFlush(edited)
            accepting = client.sendAsync(request("POST", "$path/accept", rider), HttpResponse.BodyHandlers.ofString())
            awaitRowLockWait("couriers")
        }

        assertRejected("courier_fleet_mismatch", accepting.get(20, TimeUnit.SECONDS))
        val after = missions.findById(mission.id).orElseThrow()
        assertNull(after.courierId)
        assertNull(after.acceptedAt)
        assertEquals(DeliveryMissionRecordStatus.OFFERED_TO_COURIER, after.status)
        assertTrue(mission.id !in missionIds(rider))
    }

    private fun awaitRowLockWait(table: String) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(7)
        while (System.nanoTime() < deadline) {
            val waiting = jdbc.queryForObject(
                """SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS
                    WHERE BLOCKER_ID IS NOT NULL AND LOWER(EXECUTING_STATEMENT) LIKE ?""",
                Int::class.java, "%$table%",
            ) ?: 0
            if (waiting > 0) return
            Thread.sleep(20)
        }
        error("The request did not reach the held $table row lock.")
    }

    private fun assertStoredAcceptance(
        missionId: String,
        courierId: String,
        version: Long,
        rider: String,
        admin: String,
        accepted: JsonNode,
    ) {
        val persisted = missions.findById(missionId).orElseThrow()
        assertEquals(courierId, persisted.courierId)
        assertEquals(DeliveryMissionRecordStatus.ACCEPTED_BY_COURIER, persisted.status)
        assertEquals(version, persisted.version)
        val acceptedAt = requireNotNull(persisted.acceptedAt)
        val assignedAt = requireNotNull(persisted.assignedAt)
        val riderDetail = read(call("GET", "$missionsPath/$missionId", rider))
        val dispatcherDetail = read(call("GET", "$operationsPath/$missionId", admin))
        for (snapshot in listOf(accepted, riderDetail, dispatcherDetail)) {
            assertEquals(courierId, snapshot["courierId"].asText())
            assertEquals("ACCEPTED_BY_COURIER", snapshot["status"].asText())
            assertEquals(acceptedAt, Instant.parse(snapshot["acceptedAt"].asText()))
            assertEquals(assignedAt, Instant.parse(snapshot["assignedAt"].asText()))
        }
    }

    @Test
    fun unlinkedLegacyCourierRetainsAlreadyRecordedCustody() {
        val account = user(RoleCode.COURIER)
        val rider = token(account)
        val legacyId = requireNotNull(account.id)
        couriers.saveAndFlush(CourierRecord(legacyId, workforceType = "FREELANCER", vehicleType = "Moto"))
        val legacy = missions.findById(newPaidMission().id).orElseThrow()
        val at = Instant.now()
        legacy.courierId = legacyId
        legacy.assignedAt = at
        legacy.acceptedAt = at
        legacy.pickupAt = at
        legacy.status = DeliveryMissionRecordStatus.PICKED_UP_FROM_SELLER
        missions.saveAndFlush(legacy)

        val missionId = requireNotNull(legacy.id)
        assertStatus(rider, "ACCOUNT_UNAVAILABLE")
        assertEquals(setOf(missionId), missionIds(rider))
        assertEquals("PICKED_UP_FROM_SELLER", read(call("GET", "$missionsPath/$missionId", rider))["status"].asText())
        val delivered = read(call("POST", "$missionsPath/$missionId/delivery/complete", rider,
            mapOf("proofMetadata" to "Fixture legacy delivery receipt", "idempotencyKey" to "delivery-$missionId",
                "deliveryPin" to recipientPin(missionId))))
        assertEquals("DELIVERED_TO_CUSTOMER", delivered["status"].asText())
    }

    private fun user(role: RoleCode): User = users.saveAndFlush(
        User(email = "rider-eligibility-${UUID.randomUUID()}@fixture.invalid", roles = mutableSetOf(role)),
    )

    private fun token(user: User, signer: JwtService = jwt): String = signer.generateAccessToken(
        UserSession(requireNotNull(user.id), user.email, user.provider, user.roles, authorizationVersion = user.authorizationVersion),
    )

    private fun profile(account: User, workforce: String? = "FREELANCER", vehicle: String = "Moto"): CourierRecord =
        couriers.saveAndFlush(CourierRecord("courier-${account.id}", userId = account.id, workforceType = workforce, vehicleType = vehicle))

    private fun enroll(staff: String, account: User, workforce: DeliveryWorkforceType): String =
        read(call("POST", "/api/admin/web/enrollment/couriers", staff, mapOf(
            "userId" to account.id, "expectedUserUpdatedAt" to account.updatedAt.toString(),
            "workforceType" to workforce.name, "vehicleType" to "Moto",
            "reason" to "Approved local rider fixture", "idempotencyKey" to "enroll-${account.id}",
        )))["operation"]["entityId"].asText()

    private fun pause(admin: String, courierId: String) {
        assertEquals(200, call("POST", "$operationsPath/couriers/pause", admin, mapOf(
            "courierId" to courierId, "reason" to "Private fixture operations note",
            "pausedUntil" to Instant.now().plusSeconds(1200).toString(),
        )).statusCode())
    }

    private fun newPaidMission(packed: Boolean = false, courierFeeCfa: Int = 0, pickupArea: String? = null): DeliveryMissionSnapshot {
        val customer = user(RoleCode.CUSTOMER)
        val orderId = "availability-${UUID.randomUUID()}"
        val at = Instant.now()
        orders.saveAndFlush(CustomerOrderRecord(
            id = orderId, checkoutId = "$orderId-checkout", customerId = requireNotNull(customer.id),
            serviceLevel = OrderServiceLevel.Regular, route = OrderRoute.FastDelivery,
            fulfillmentPriority = FulfillmentPriority.Standard, requiresConsolidation = false,
            customerFacingStatus = "Courier pickup pending.", itemSubtotalCfa = 2_000, deliveryFeeCfa = 400, totalCfa = 2_400,
            paymentProvider = "fixture", paymentReference = "$orderId-payment", providerReference = null,
            paymentStatus = PaymentValidationStatus.Validated, orderStatus = CustomerOrderStatus.ACCEPTED_FOR_FULFILLMENT,
            createdAt = at, updatedAt = at,
        ))
        val parcelId = if (packed) {
            val merchant = merchants.saveAndFlush(MerchantRecord("$orderId-merchant", name = "Fixture merchant"))
            pickupArea?.let { storefronts.saveAndFlush(MerchantStorefrontRecord(merchant.id, area = it)) }
            subOrders.saveAndFlush(MerchantSubOrder(
                subOrderCode = "$orderId-packed", orderId = orderId, merchantId = merchant.id,
                status = MerchantSubOrderStatus.PACKED_READY, packageCount = 2, packedReadyAt = at,
            )).id
        } else null
        return delivery.create(CreateDeliveryMissionCommand(
            deliveryCode = orderId, orderId = orderId, merchantSubOrderId = parcelId,
            deliveryMode = DeliveryMissionRecordMode.STANDARD,
            destinationType = DeliveryMissionRecordDestination.CUSTOMER_ADDRESS,
            courierFeeCfa = courierFeeCfa,
        ))
    }

    private fun recipientPin(missionId: String): String {
        val mission = requireNotNull(delivery.get(missionId))
        val buyerId = orders.findById(mission.orderId).orElseThrow().customerId
        val buyer = users.findById(buyerId).orElseThrow()
        val path = "/api/orders/${mission.orderId}/deliveries/${mission.deliveryCode}/delivery-pin"
        return read(call("POST", path, token(buyer)))["pin"].asText()
    }

    private fun newSharedOffer(): DeliveryMissionSnapshot {
        val mission = newPaidMission()
        val result = delivery.transition(mission.id, "fixture-dispatch", DeliveryMissionEvent.OfferToCourier)
        return (result as DeliveryMissionServiceResult.Success).mission
    }

    private fun saveHomeDestination(mission: DeliveryMissionSnapshot, destination: HomeDeliveryDestination) {
        val order = orders.findById(mission.orderId).orElseThrow()
        val request = PendingOrderProcessingRequestPayload(
            checkoutId = order.checkoutId, customerId = order.customerId, serviceLevel = order.serviceLevel,
            route = order.route, lines = emptyList(), deliveryDistanceKm = 3.0, referralCreditCfa = 0,
            paymentProvider = order.paymentProvider, paymentReference = order.paymentReference,
            countryCode = "TG", homeDestination = destination,
        )
        pendingCheckouts.saveAndFlush(PendingPaymentCheckoutRecord(
            checkoutId = order.checkoutId, customerId = order.customerId, paymentProvider = order.paymentProvider,
            paymentReference = order.paymentReference, amountCfa = order.totalCfa, requestPayload = json.writeValueAsString(request),
            pricingPayload = "{}", status = PendingPaymentCheckoutStatus.COMPLETED, createdAt = order.createdAt, updatedAt = order.updatedAt,
        ))
    }

    private fun assertStatus(rider: String, reason: String? = null) {
        val response = call("GET", statusPath, rider)
        val state = read(response)
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElse(""))
        assertTrue(state.fieldNames().asSequence().all {
            it in setOf("canTakeNewWork", "reason", "availableForOffers", "canChangeAvailability")
        })
        assertEquals(reason == null, state["canTakeNewWork"].asBoolean())
        assertEquals(reason, state["reason"]?.takeUnless(JsonNode::isNull)?.asText())
    }

    private fun missionIds(rider: String): Set<String> =
        read(call("GET", missionsPath, rider)).map { it["id"].asText() }.toSet()

    private fun offerAttempt(missionId: String, rider: String): Long =
        read(call("GET", "$missionsPath/$missionId", rider)).path("offerAttempt").asLong().also { assertTrue(it > 0) }

    private fun disableTokoin(rider: String) {
        val path = "/api/rider/zones/preferences"
        val previous = read(call("GET", path, rider))
        val changed = read(call("PUT", path, rider, mapOf(
            "expectedVersion" to previous["version"].asLong(), "disabledZoneIds" to listOf("tokoin-universite"),
        )))
        assertEquals(listOf("tokoin-universite"), changed["disabledZoneIds"].map { it.asText() })
    }

    private fun dispatchAndAccept(missionId: String, admin: String, courierId: String, rider: String): JsonNode {
        val dispatchPath = "$operationsPath/$missionId"
        read(call("POST", "$dispatchPath/assign", admin, mapOf("courierId" to courierId)))
        read(call("POST", "$dispatchPath/offer", admin))
        return read(call("POST", "$missionsPath/$missionId/accept", rider))
    }

    private fun assertReleaseUnavailable(response: HttpResponse<String>) {
        assertEquals(409, response.statusCode())
        assertEquals("release_unavailable", json.readTree(response.body())["code"].asText())
    }

    private fun releaseAudit(missionId: String, admin: String): List<JsonNode> =
        read(call("GET", "$operationsPath/$missionId/admin-actions", admin))
            .filter { it["action"].asText() == "RIDER_RELEASE_ASSIGNMENT" }

    private fun decline(missionId: String, rider: String, offerAttempt: Long): Int =
        call("POST", "$missionsPath/$missionId/decline", rider, mapOf("offerAttempt" to offerAttempt)).statusCode()

    private fun declineCount(missionId: String, offerAttempt: Long, courierId: String): Int? =
        jdbc.queryForObject(
            "select count(*) from delivery_offer_declines where mission_id = ? and offer_attempt = ? and courier_id = ?",
            Int::class.java, missionId, offerAttempt, courierId,
        )

    private fun assertRejected(code: String, response: HttpResponse<String>) {
        assertEquals(400, response.statusCode(), response.body())
        assertEquals(code, json.readTree(response.body())["code"].asText())
    }

    private fun read(response: HttpResponse<String>): JsonNode {
        assertEquals(200, response.statusCode())
        return json.readTree(response.body())
    }

    private fun call(method: String, path: String, token: String? = null, body: Map<String, Any?>? = null): HttpResponse<String> =
        client.send(request(method, path, token, body), HttpResponse.BodyHandlers.ofString())

    private fun photoReport(
        path: String,
        token: String,
        report: Map<String, Any?>,
        jpeg: ByteArray,
        evidenceSource: String = "CAMERA_CAPTURE",
        copies: Int = 1,
    ): HttpResponse<String> {
        val boundary = "sequo-incident-fixture-${UUID.randomUUID()}"
        val parts = buildList {
            add("--$boundary\r\nContent-Disposition: form-data; name=\"report\"\r\nContent-Type: application/json\r\n\r\n".encodeToByteArray())
            add(json.writeValueAsBytes(report))
            add("\r\n--$boundary\r\nContent-Disposition: form-data; name=\"evidenceSource\"\r\n\r\n$evidenceSource\r\n".encodeToByteArray())
            repeat(copies) {
                add("--$boundary\r\nContent-Disposition: form-data; name=\"photo\"; filename=\"fixture.jpg\"\r\nContent-Type: image/jpeg\r\n\r\n".encodeToByteArray())
                add(jpeg)
                add("\r\n".encodeToByteArray())
            }
            add("--$boundary--\r\n".encodeToByteArray())
        }
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
            .timeout(Duration.ofSeconds(15))
            .header("Authorization", "Bearer $token")
            .header("Content-Type", "multipart/form-data; boundary=$boundary")
            .POST(HttpRequest.BodyPublishers.ofByteArrays(parts))
            .build()
        return client.send(request, HttpResponse.BodyHandlers.ofString())
    }

    private fun request(method: String, path: String, token: String?, body: Map<String, Any?>? = null): HttpRequest {
        val builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).timeout(Duration.ofSeconds(15))
        token?.let { builder.header("Authorization", "Bearer $it") }
        if (body != null) builder.header("Content-Type", "application/json")
        val payload = if (body == null) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))
        return builder.method(method, payload).build()
    }

    private companion object {
        const val missionsPath = "/api/rider/missions"
        const val statusPath = "$missionsPath/availability"
        const val operationsPath = "/api/delivery/missions"
    }
}
