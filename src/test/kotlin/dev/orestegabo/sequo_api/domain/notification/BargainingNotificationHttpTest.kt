package dev.orestegabo.sequo_api.domain.notification

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.auth.AuthService
import dev.orestegabo.sequo_api.domain.auth.JwtService
import dev.orestegabo.sequo_api.domain.auth.MerchantMembership
import dev.orestegabo.sequo_api.domain.auth.MerchantMembershipRepository
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.User
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import dev.orestegabo.sequo_api.domain.catalog.CatalogProductKind
import dev.orestegabo.sequo_api.domain.catalog.ProductRecord
import dev.orestegabo.sequo_api.domain.commerce.CommerceMerchantRepository
import dev.orestegabo.sequo_api.domain.commerce.CommerceProductRepository
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.time.Duration
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.messaging.simp.user.SimpUserRegistry

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "spring.datasource.url=jdbc:h2:mem:bargaining_notification_http;DB_CLOSE_DELAY=-1",
    "sequo.notifications.outbox-worker.enabled=false",
    "sequo.notifications.provider-delivery-worker.enabled=false",
])
class BargainingNotificationHttpTest @Autowired constructor(
    private val users: UserRepository,
    private val memberships: MerchantMembershipRepository,
    private val merchants: CommerceMerchantRepository,
    private val products: CommerceProductRepository,
    private val messages: NotificationMessageRepository,
    private val outbox: NotificationOutboxRepository,
    private val worker: NotificationOutboxWorker,
    private val sockets: SimpUserRegistry,
    private val auth: AuthService,
    private val jwt: JwtService,
) {
    @LocalServerPort private var port = 0
    private val client = HttpClient.newHttpClient()
    private val json = ObjectMapper()
    private val bargaining = "/api/bargaining/threads"
    private val inbox = "/api/notifications/inbox"

    @Test
    fun persistedOfferEventsReachCurrentMembersAndBuyerOnceThroughTheOutbox() {
        val buyer = account(RoleCode.CUSTOMER)
        val unrelatedBuyerWithMerchantId = account(RoleCode.CUSTOMER)
        val shop = shop(id(unrelatedBuyerWithMerchantId))
        val otherShop = shop()
        val owner = account(RoleCode.MERCHANT_OWNER)
        val staff = account(RoleCode.MERCHANT_STAFF)
        val removedStaff = account(RoleCode.MERCHANT_STAFF)
        val outsider = account(RoleCode.MERCHANT_OWNER)
        enroll(owner, shop, RoleCode.MERCHANT_OWNER)
        enroll(owner, otherShop, RoleCode.MERCHANT_OWNER)
        enroll(staff, shop, RoleCode.MERCHANT_STAFF)
        val removedMembership = enroll(removedStaff, shop, RoleCode.MERCHANT_STAFF)
        val removedStaffToken = token(removedStaff)
        enroll(outsider, otherShop, RoleCode.MERCHANT_OWNER)
        val product = products.saveAndFlush(ProductRecord(
            id = "product-${UUID.randomUUID()}", merchantId = shop.id, name = "Fixture item",
            kind = CatalogProductKind.GenericSealedItem, basePriceCfa = 2000, bargainingEnabled = true,
            imageUrl = "https://fixture.invalid/item.jpg",
        ))
        val buyerToken = token(buyer)
        val ownerToken = token(owner)
        val proposal = mapOf("productId" to product.id, "amountCfa" to 1400,
            "message" to "Synthetic message kept inside the thread", "idempotencyKey" to "proposal-fixture")
        val initial = read(call("POST", bargaining, buyerToken, proposal))
        val replay = read(call("POST", bargaining, buyerToken, proposal))
        val threadId = initial.path("id").asText()
        val proposalId = initial.lastOfferId()
        assertEquals(proposalId, replay.lastOfferId())
        assertEquals(1, outbox.count())
        assertEquals(0, messages.count())
        assertNull(outbox.findByEventId("bargaining:$proposalId")?.payload)

        removedMembership.active = false
        memberships.saveAndFlush(removedMembership)
        val destination = "/user/queue/bargaining"
        val frames = LinkedBlockingQueue<String>()
        val socket = subscribe(ownerToken, id(owner), destination, frames)
        try {
            assertEquals(2, worker.dispatchReady("bargaining-fixture-worker").dispatchedMessages)
            val live = assertNotNull(frames.poll(10, TimeUnit.SECONDS))
            assertTrue(live.contains("BARGAINING_PROPOSAL_CREATED"))
            assertTrue(live.contains("sequo://merchant/bargaining/threads/$threadId"))
        } finally {
            socket.abort()
        }
        val ownerMessage = read(call("GET", "$inbox?merchantId=${shop.id}", ownerToken)).single()
        assertEquals("BARGAINING_PROPOSAL_CREATED", ownerMessage.path("eventType").asText())
        assertEquals("sequo://merchant/bargaining/threads/$threadId", ownerMessage.path("actionUrl").asText())
        assertEquals(json.valueToTree<JsonNode>(mapOf("merchantId" to shop.id, "threadId" to threadId, "productId" to product.id)),
            json.readTree(ownerMessage.path("payload").asText()))
        assertEquals(1, read(call("GET", "$inbox?merchantId=${shop.id}", token(staff))).size())
        assertEquals(0, read(call("GET", "$inbox?merchantId=${otherShop.id}", ownerToken)).size())
        assertEquals(0, read(call("GET", "$inbox?merchantId=${otherShop.id}", token(outsider))).size())
        assertEquals(403, call("GET", "$inbox?merchantId=${shop.id}", removedStaffToken).statusCode())
        assertTrue(messages.findByRecipientUserIdOrderByCreatedAtDesc(id(removedStaff)).isEmpty())
        assertTrue(messages.findByRecipientUserIdOrderByCreatedAtDesc(id(unrelatedBuyerWithMerchantId)).isEmpty())
        assertTrue(messages.findByRecipientUserIdOrderByCreatedAtDesc(id(buyer)).isEmpty())
        assertEquals(0, worker.dispatchReady("bargaining-fixture-worker").dispatchedMessages)

        val offerPath = "$bargaining/$threadId/offers"
        val counter = mapOf("offerType" to "COUNTER_OFFER", "expectedOfferId" to proposalId,
            "amountCfa" to 1600, "idempotencyKey" to "counter-fixture")
        assertEquals(403, call("POST", offerPath, token(outsider), counter).statusCode())
        assertEquals(1, outbox.count())
        val countered = read(call("POST", offerPath, ownerToken, counter))
        assertEquals(1, worker.dispatchReady("bargaining-fixture-worker").dispatchedMessages)
        val customerMessage = read(call("GET", inbox, buyerToken)).single()
        assertEquals("BARGAINING_COUNTERED", customerMessage.path("eventType").asText())
        assertEquals("sequo://bargaining/threads/$threadId", customerMessage.path("actionUrl").asText())
        assertEquals(json.valueToTree<JsonNode>(mapOf("threadId" to threadId, "productId" to product.id)),
            json.readTree(customerMessage.path("payload").asText()))
        val accept = mapOf("offerType" to "ACCEPT", "expectedOfferId" to countered.lastOfferId(),
            "idempotencyKey" to "accept-fixture")
        val accepted = read(call("POST", offerPath, buyerToken, accept))
        assertEquals(1600, accepted.path("acceptedPriceCfa").asInt())
        assertEquals(accepted.lastOfferId(), read(call("POST", offerPath, buyerToken, accept)).lastOfferId())
        assertEquals(3, outbox.count())
        assertEquals(3, worker.dispatchReady("bargaining-fixture-worker").dispatchedMessages)
        assertEquals(0, worker.dispatchReady("bargaining-fixture-worker").dispatchedMessages)
        assertEquals(6, messages.count())
    }

    private fun subscribe(token: String, userId: String, destination: String, frames: LinkedBlockingQueue<String>): WebSocket {
        val socket = client.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(5))
            .header("Authorization", "Bearer $token")
            .buildAsync(URI("ws://127.0.0.1:$port/ws"), object : WebSocket.Listener {
                private val buffer = StringBuilder()
                override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): java.util.concurrent.CompletionStage<*>? {
                    buffer.append(data)
                    if (last) {
                        frames.add(buffer.toString())
                        buffer.clear()
                    }
                    webSocket.request(1)
                    return null
                }
            }).get(5, TimeUnit.SECONDS)
        try {
            socket.sendText("CONNECT\naccept-version:1.2\nhost:127.0.0.1\nAuthorization:Bearer $token\nx-sequo-app-family:SEQUO_MERCHANT\n\n\u0000", true)
                .get(5, TimeUnit.SECONDS)
            assertTrue(frames.poll(5, TimeUnit.SECONDS)?.startsWith("CONNECTED") == true, "Authenticated socket did not connect")
            socket.sendText("SUBSCRIBE\nid:bargaining-fixture\ndestination:$destination\n\n\u0000", true).get(5, TimeUnit.SECONDS)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline) {
                if (sockets.getUser(userId)?.sessions.orEmpty().any { session ->
                    session.subscriptions.any { it.destination == destination }
                }) return socket
                Thread.sleep(20)
            }
            error("Authenticated bargaining subscription did not become ready")
        } catch (failure: Throwable) {
            socket.abort()
            throw failure
        }
    }

    private fun id(user: User) = requireNotNull(user.id)
    private fun token(user: User) = jwt.generateAccessToken(auth.accountSession(users.findById(id(user)).orElseThrow()))
    private fun account(role: RoleCode) = users.saveAndFlush(User(email = "fixture-${UUID.randomUUID()}@fixture.invalid", roles = mutableSetOf(role)))
    private fun shop(shopId: String = UUID.randomUUID().toString()) = merchants.saveAndFlush(MerchantRecord(shopId, name = "Fixture shop"))
    private fun enroll(user: User, shop: MerchantRecord, role: RoleCode) = memberships.saveAndFlush(MerchantMembership(userId = id(user), merchantId = shop.id, role = role))
    private fun JsonNode.lastOfferId() = path("offers").last().path("id").asText()
    private fun read(response: HttpResponse<String>): JsonNode {
        assertEquals(200, response.statusCode())
        return json.readTree(response.body())
    }

    private fun call(method: String, path: String, token: String, body: Map<String, Any>? = null): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
            .header("Authorization", "Bearer $token")
        if (body != null) request.header("Content-Type", "application/json")
        request.method(method, body?.let { HttpRequest.BodyPublishers.ofString(json.writeValueAsString(it)) } ?: HttpRequest.BodyPublishers.noBody())
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }
}
