package dev.orestegabo.sequo_api.domain.notification

import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.auth.AppSource
import dev.orestegabo.sequo_api.domain.auth.AuthService
import dev.orestegabo.sequo_api.domain.auth.DeviceBinding
import dev.orestegabo.sequo_api.domain.auth.JwtService
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.User
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import dev.orestegabo.sequo_api.domain.party.RelayPointRecord
import dev.orestegabo.sequo_api.domain.relay.RelayPointRepository
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.net.http.WebSocketHandshakeException
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.messaging.simp.user.SimpUserRegistry
import org.springframework.transaction.support.TransactionTemplate

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "spring.datasource.url=jdbc:h2:mem:admin_operations_realtime_http;DB_CLOSE_DELAY=-1",
    "sequo.security.cors.allowed-origins=https://admin.fixture.invalid",
    "sequo.notifications.outbox-worker.enabled=false",
    "sequo.notifications.provider-delivery-worker.enabled=false",
    "sequo.notifications.admin-test-enabled=true",
])
class AdminOperationsRealtimeHttpTest @Autowired constructor(
    private val users: UserRepository,
    private val auth: AuthService,
    private val jwt: JwtService,
    private val registry: SimpUserRegistry,
    private val relayPoints: RelayPointRepository,
    private val messages: NotificationMessageRepository,
    private val deliveries: NotificationDeliveryRepository,
    private val outbox: NotificationOutboxRepository,
    private val transactions: TransactionTemplate,
) {
    @LocalServerPort private var port = 0
    private val client = HttpClient.newHttpClient()
    private val json = ObjectMapper()

    @Test
    fun persistedChangeReachesAnAuthorizedBrowserWithoutAnHttpBearer() {
        val admin = account(RoleCode.ADMIN)
        openBrowserSocket().use { socket ->
            socket.connect(adminToken(admin))
            socket.expect("CONNECTED")
            socket.subscribe()
            val adminId = requireNotNull(admin.id)
            awaitSubscription(adminId)

            socket.send("SEND\ndestination:$AdminOperationsChangesTopic\n\nclient write\u0000")
            // The subsequent valid subscription gives the ordered inbound channel a checkpoint.
            socket.subscribe(NotificationsTopic, "after-send")
            awaitSubscription(adminId, NotificationsTopic)
            persistRelayChange()

            val payload = json.readTree(socket.expect("MESSAGE").substringAfter("\n\n").removeSuffix("\u0000"))
            assertEquals(setOf("version", "areas"), payload.fieldNames().asSequence().toSet())
            assertEquals(1, payload["version"].intValue())
            assertEquals(setOf("DELIVERIES", "LOCKERS"), payload["areas"].map { it.asText() }.toSet())
            socket.expectNoDelivery()
        }
    }

    @Test
    fun unknownOriginsAndNonUpgradeRequestsRemainBlocked() {
        val failure = assertFailsWith<ExecutionException> { openBrowserSocket("https://other.fixture.invalid") }
        val rejected = assertIs<WebSocketHandshakeException>(failure.cause)
        assertEquals(403, rejected.response.statusCode())
        val plain = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/ws"))
            .header("Origin", AllowedOrigin).GET().build()
        assertEquals(403, client.send(plain, HttpResponse.BodyHandlers.discarding()).statusCode())
    }

    @Test
    fun anonymousAndRevokedSessionsCannotSubscribeAndNonAdminRolesAreRejected() {
        val openSockets = mutableListOf<StompFixture>()
        fun openTracked() = openBrowserSocket().also(openSockets::add)
        try {
            val listener = account(RoleCode.ADMIN)
            val authorized = openTracked()
            authorized.connect(adminToken(listener))
            authorized.expect("CONNECTED")
            authorized.subscribe()
            awaitSubscription(requireNotNull(listener.id))

            val anonymous = openTracked()
            anonymous.connect()
            anonymous.subscribe()
            for (role in listOf(RoleCode.CUSTOMER, RoleCode.SUPPORT_AGENT)) {
                val user = account(role)
                val socket = openTracked()
                socket.connect(jwt.generateAccessToken(auth.accountSession(user)))
                socket.expect("CONNECTED")
                socket.subscribe()
                socket.subscribe(NotificationsTopic, "after-denial")
                awaitSubscription(requireNotNull(user.id), NotificationsTopic)
            }

            val admin = account(RoleCode.ADMIN)
            val token = adminToken(admin)
            val revoked = openTracked()
            revoked.connect(token)
            revoked.expect("CONNECTED")
            val sessionId = requireNotNull(jwt.parseAccessToken(token)?.sessionId)
            assertTrue(auth.revokeSession(sessionId, requireNotNull(admin.id)))
            revoked.subscribe()

            persistRelayChange()
            authorized.expect("MESSAGE")
            openSockets.filterNot { it === authorized }.forEach(StompFixture::expectNoDelivery)
        } finally {
            openSockets.forEach(StompFixture::close)
        }
    }

    @Test
    fun notificationCountExcludesReadArchivedOtherAppsAndOtherAccountsWithoutTheInboxLimit() {
        val operator = account(RoleCode.ADMIN)
        val token = adminToken(operator)
        val userId = requireNotNull(operator.id)
        val otherId = requireNotNull(account(RoleCode.SUPER_ADMIN).id)
        val now = Instant.now()
        messages.saveAllAndFlush(List(101) { notification(userId) } + listOf(
            notification(userId, readAt = now),
            notification(userId, archivedAt = now),
            notification(userId, family = NotificationAppFamily.SEQUO_CUSTOMER),
            notification(otherId),
        ))

        assertSummary(token, count = 101)
        assertEquals(403, api("POST", TestNotificationPath, token).statusCode())
    }

    @Test
    fun ownerCanSendAnInAppTestWithAnAfterCommitHintToOnlyTheirAdminTabs() {
        val owner = account(RoleCode.SUPER_ADMIN)
        val ownerId = requireNotNull(owner.id)
        val token = adminToken(owner)
        val other = account(RoleCode.ADMIN)
        val otherId = requireNotNull(other.id)
        openBrowserSocket().use { firstTab ->
            openBrowserSocket().use { secondTab ->
                openBrowserSocket().use { otherTab ->
                    subscribeToInbox(firstTab, token, ownerId)
                    subscribeToInbox(secondTab, token, ownerId, subscriberCount = 2)
                    subscribeToInbox(otherTab, adminToken(other), otherId)
                    assertSummary(token, count = 0, testEnabled = true)

                    assertEquals(204, api("POST", TestNotificationPath, token).statusCode())
                    expectInboxChange(firstTab)
                    expectInboxChange(secondTab)
                    otherTab.expectNoDelivery()
                    assertSummary(token, count = 1, testEnabled = true)
                    val test = messages.findByRecipientUserIdOrderByCreatedAtDesc(ownerId).single()
                    assertEquals(NotificationEventType.ADMIN_LIVE_UPDATE_TEST, test.eventType)
                    assertEquals(setOf(NotificationChannel.IN_APP), deliveries.findByMessageId(requireNotNull(test.id)).map { it.channel }.toSet())
                    assertNull(outbox.findByEventId(test.eventId))
                    assertTrue(messages.findByRecipientUserIdOrderByCreatedAtDesc(otherId).isEmpty())
                    assertEquals(429, api("POST", TestNotificationPath, token).statusCode())

                    assertEquals(200, api("PATCH", "/api/notifications/inbox/${test.id}/read", token).statusCode())
                    expectInboxChange(firstTab)
                    expectInboxChange(secondTab)
                    assertSummary(token, count = 0, testEnabled = true)
                    assertEquals(200, api("POST", "/api/notifications/inbox/${test.id}/archive", token).statusCode())
                    expectInboxChange(firstTab)
                    expectInboxChange(secondTab)
                }
            }
        }
    }

    @Test
    fun notificationChangesSkipRollbackAndOtherAppsAndRequireACurrentAdminWebSession() {
        val operator = account(RoleCode.ADMIN)
        val operatorId = requireNotNull(operator.id)
        val token = adminToken(operator)
        val mobileToken = requireNotNull(auth.issueTokensForExistingUser(
            operatorId, operator.provider, DeviceBinding("fixture-mobile-${UUID.randomUUID()}", AppSource.SEQUO_APP, null),
        )).accessToken
        val support = account(RoleCode.SUPPORT_AGENT)
        val supportId = requireNotNull(support.id)
        val supportToken = adminToken(support)
        assertEquals(401, api("GET", UnreadCountPath).statusCode())
        assertEquals(403, api("GET", UnreadCountPath, mobileToken).statusCode())
        assertEquals(403, api("GET", UnreadCountPath, supportToken).statusCode())

        openBrowserSocket().use { adminTab ->
            openBrowserSocket().use { mobileSocket ->
                openBrowserSocket().use { supportSocket ->
                    subscribeToInbox(adminTab, token, operatorId)
                    for ((socket, restrictedToken, accountId) in listOf(
                        Triple(mobileSocket, mobileToken, operatorId),
                        Triple(supportSocket, supportToken, supportId),
                    )) {
                        socket.connect(restrictedToken)
                        socket.expect("CONNECTED")
                        socket.subscribe(AdminNotificationChangesDestination)
                        // Confirm the server has processed the restricted request before testing delivery.
                        socket.subscribe(NotificationsTopic, "after-inbox-subscription")
                        awaitSubscription(accountId, NotificationsTopic)
                    }

                    transactions.executeWithoutResult { transaction ->
                        messages.saveAndFlush(notification(operatorId))
                        adminTab.expectNoDelivery()
                        transaction.setRollbackOnly()
                    }
                    messages.saveAndFlush(notification(operatorId, family = NotificationAppFamily.SEQUO_CUSTOMER))
                    adminTab.expectNoDelivery()
                    transactions.executeWithoutResult {
                        messages.saveAndFlush(notification(operatorId))
                        messages.saveAndFlush(notification(operatorId))
                        adminTab.expectNoDelivery()
                    }
                    expectInboxChange(adminTab)
                    adminTab.expectNoDelivery()
                    mobileSocket.expectNoDelivery()
                    supportSocket.expectNoDelivery()
                    assertSummary(token, count = 2)

                    val sessionId = requireNotNull(jwt.parseAccessToken(token)?.sessionId)
                    assertTrue(auth.revokeSession(sessionId, operatorId))
                    messages.saveAndFlush(notification(operatorId))
                    adminTab.expectNoDelivery()
                    assertEquals(401, api("GET", UnreadCountPath, token).statusCode())
                }
            }
        }
    }

    private fun notification(
        recipientUserId: String,
        family: NotificationAppFamily = NotificationAppFamily.SEQUO_ADMIN,
        readAt: Instant? = null,
        archivedAt: Instant? = null,
    ) = NotificationMessage(
        eventId = "fixture-${UUID.randomUUID()}",
        recipientUserId = recipientUserId,
        appFamily = family,
        eventType = NotificationEventType.ORDER_CREATED,
        severity = NotificationSeverity.INFO,
        title = "Fixture notification",
        body = "Fixture message",
        readAt = readAt,
        archivedAt = archivedAt,
    )

    private fun api(method: String, path: String, token: String? = null): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
            .method(method, HttpRequest.BodyPublishers.noBody())
        if (token != null) request.header("Authorization", "Bearer $token")
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun assertSummary(token: String, count: Int, testEnabled: Boolean = false) {
        val response = api("GET", UnreadCountPath, token)
        assertEquals(200, response.statusCode(), response.body())
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElse(null))
        val body = json.readTree(response.body())
        assertEquals(count, body["unreadCount"].intValue())
        assertEquals(testEnabled, body["testEnabled"].booleanValue())
    }

    private fun subscribeToInbox(socket: StompFixture, token: String, userId: String, subscriberCount: Int = 1) {
        socket.connect(token)
        socket.expect("CONNECTED")
        socket.subscribe(AdminNotificationChangesDestination)
        awaitSubscription(userId, AdminNotificationChangesDestination, subscriberCount)
    }

    private fun expectInboxChange(socket: StompFixture) {
        val payload = json.readTree(socket.expect("MESSAGE").substringAfter("\n\n").removeSuffix("\u0000"))
        assertEquals(json.readTree("""{"version":1}"""), payload)
    }

    private fun openBrowserSocket(origin: String = AllowedOrigin): StompFixture {
        val frames = LinkedBlockingQueue<String>()
        val socket = client.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(5))
            .header("Origin", origin)
            .subprotocols("v12.stomp")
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
        return StompFixture(socket, frames)
    }

    private fun awaitSubscription(userId: String, destination: String = AdminOperationsChangesTopic, count: Int = 1) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            if (registry.getUser(userId)?.sessions.orEmpty().count { session ->
                    session.subscriptions.any { it.destination == destination }
                } >= count) return
            Thread.sleep(20)
        }
        error("Admin operations subscription did not become ready")
    }

    private fun persistRelayChange() {
        relayPoints.saveAndFlush(RelayPointRecord(id = "fixture-relay-${UUID.randomUUID()}", name = "Fixture relay"))
    }

    private fun account(role: RoleCode): User = users.saveAndFlush(
        User(email = "fixture-${UUID.randomUUID()}@fixture.invalid", roles = mutableSetOf(role)),
    )

    private fun adminToken(user: User): String = requireNotNull(auth.issueAdminWebTokensForExistingUser(
        requireNotNull(user.id), user.provider, DeviceBinding("fixture-browser-${UUID.randomUUID()}", AppSource.SEQUO_ADMIN, null),
    )).accessToken

    private class StompFixture(private val socket: WebSocket, private val frames: LinkedBlockingQueue<String>) : AutoCloseable {
        fun connect(token: String? = null) {
            val authorization = if (token == null) "" else "Authorization:Bearer $token\n"
            send("CONNECT\naccept-version:1.2\nhost:127.0.0.1\n$authorization\n\u0000")
        }

        fun subscribe(destination: String = AdminOperationsChangesTopic, id: String = "operations-fixture") =
            send("SUBSCRIBE\nid:$id\ndestination:$destination\n\n\u0000")

        fun send(frame: String) {
            socket.sendText(frame, true).get(5, TimeUnit.SECONDS)
        }

        fun expect(command: String): String {
            val frame = assertNotNull(frames.poll(5, TimeUnit.SECONDS), "Expected $command frame")
            assertEquals(command, frame.lineSequence().first())
            return frame
        }

        fun expectNoDelivery() {
            val frame = frames.poll(250, TimeUnit.MILLISECONDS)
            assertTrue(frame == null || frame.startsWith("ERROR\n"), "Unexpected WebSocket frame: ${frame?.lineSequence()?.first()}")
        }

        override fun close() = socket.abort()
    }

    private companion object {
        const val AllowedOrigin = "https://admin.fixture.invalid"
        const val NotificationsTopic = "/user/queue/notifications"
        const val UnreadCountPath = "/api/admin/web/notifications/unread-count"
        const val TestNotificationPath = "/api/admin/web/notifications/test"
    }
}
