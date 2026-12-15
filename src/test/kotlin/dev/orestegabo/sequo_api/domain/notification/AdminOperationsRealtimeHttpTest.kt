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
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.messaging.simp.user.SimpUserRegistry

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "spring.datasource.url=jdbc:h2:mem:admin_operations_realtime_http;DB_CLOSE_DELAY=-1",
    "sequo.security.cors.allowed-origins=https://admin.fixture.invalid",
    "sequo.notifications.outbox-worker.enabled=false",
    "sequo.notifications.provider-delivery-worker.enabled=false",
])
class AdminOperationsRealtimeHttpTest @Autowired constructor(
    private val users: UserRepository,
    private val auth: AuthService,
    private val jwt: JwtService,
    private val registry: SimpUserRegistry,
    private val relayPoints: RelayPointRepository,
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

    private fun awaitSubscription(userId: String, destination: String = AdminOperationsChangesTopic) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            if (registry.getUser(userId)?.sessions.orEmpty().any { session ->
                    session.subscriptions.any { it.destination == destination }
                }) return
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
    }
}
