package dev.orestegabo.sequo_api.domain.notification

import dev.orestegabo.sequo_api.domain.auth.AccountAccessPolicy
import dev.orestegabo.sequo_api.domain.auth.AuthProvider
import dev.orestegabo.sequo_api.domain.auth.JwtService
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.UserSession
import dev.orestegabo.sequo_api.domain.auth.toGrantedAuthority
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.mockito.Mockito
import org.springframework.messaging.Message
import org.springframework.messaging.MessageChannel
import org.springframework.messaging.simp.stomp.StompCommand
import org.springframework.messaging.simp.stomp.StompHeaderAccessor
import org.springframework.messaging.support.MessageBuilder
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.web.socket.CloseStatus
import org.springframework.web.socket.messaging.SessionDisconnectEvent

class RealtimeSessionAccessTest {
    private val jwt = JwtService(
        secret = "isolated-stomp-test-signing-key-fixture",
        accessExpiration = 60_000,
        refreshExpiration = 120_000,
        issuer = "sequo-api-test",
        audience = "sequo-mobile-test",
    )
    private val policy = Mockito.mock(AccountAccessPolicy::class.java)
    private val channel = Mockito.mock(MessageChannel::class.java)
    private val access = RealtimeSessionAccess(jwt, policy)

    @Test
    fun connectedClientsCanSubscribeAndCannotPublish() {
        connectFixture()

        assertNotNull(access.preSend(frame(StompCommand.SUBSCRIBE), channel))
        assertFailsWith<RealtimeAuthorizationException> {
            access.preSend(frame(StompCommand.SEND), channel)
        }
    }

    @Test
    fun rejectedFramesDoNotRetainTheBearerHeader() {
        val rejectedConnect = frame(StompCommand.CONNECT, "invalid-fixture-token")
        assertFailsWith<RealtimeAuthenticationException> { access.preSend(rejectedConnect, channel) }
        assertNull(StompHeaderAccessor.wrap(rejectedConnect).getFirstNativeHeader("Authorization"))

        connectFixture()
        val rejectedSend = frame(StompCommand.SEND, "fixture-token", destination = AdminOperationsChangesTopic)
        assertFailsWith<RealtimeAuthorizationException> { access.preSend(rejectedSend, channel) }
        assertNull(StompHeaderAccessor.wrap(rejectedSend).getFirstNativeHeader("Authorization"))
    }

    @Test
    fun connectedSessionsHonorJwtExpiryAndStopDeliveringAfterRevocation() {
        val session = connectFixture()
        val expiry = requireNotNull(session.accessTokenExpiresAt)
        val presence = WebSocketPresenceService(access)
        val app = NotificationAppFamily.SEQUO_MERCHANT
        presence.connected(session.userId, app, ConnectionId)
        assertTrue(access.isAllowed(ConnectionId, expiry.minusMillis(1)))
        assertFalse(access.isAllowed(ConnectionId, expiry))
        assertEquals(1, presence.activeSessionCount(session.userId, app, expiry.minusMillis(1)))
        assertEquals(0, presence.activeSessionCount(session.userId, app, expiry))

        val delivery = frame(StompCommand.MESSAGE)
        assertNotNull(access.authorizeDelivery(delivery))
        Mockito.`when`(policy.allows(session)).thenReturn(false)
        assertNull(access.authorizeDelivery(delivery))
        assertEquals(0, presence.activeSessionCount(session.userId, app, expiry.minusMillis(1)))
    }

    @Test
    fun subscriptionsAreUniqueAndReleasedAfterUnsubscribeOrDisconnect() {
        connectFixture()
        val subscriptions = StompSubscriptionAuthorizationInterceptor(RealtimeSubscriptionAuthorizationService(), access)
        val notifications = "/user/queue/notifications"
        fun subscribe(id: String?, destination: String = notifications) =
            subscriptions.preSend(frame(StompCommand.SUBSCRIBE, subscriptionId = id, destination = destination), channel)

        assertFailsWith<RealtimeAuthorizationException> { subscribe(null) }
        assertFailsWith<RealtimeAuthorizationException> { subscribe("a".repeat(129)) }
        assertNotNull(subscribe("notifications"))
        assertFailsWith<RealtimeAuthorizationException> { subscribe("duplicate-destination") }
        assertFailsWith<RealtimeAuthorizationException> { subscribe("notifications", "/user/queue/bargaining") }
        assertNotNull(subscribe("vendor-bargaining", "/user/queue/bargaining"))
        assertNotNull(subscribe("rider", "/user/queue/rider-missions"))
        assertNotNull(subscribe("admin", "/topic/admin/operations"))

        subscriptions.preSend(frame(StompCommand.UNSUBSCRIBE, subscriptionId = "notifications"), channel)
        assertNotNull(subscribe("replacement"))
        access.disconnected(SessionDisconnectEvent(this, frame(StompCommand.DISCONNECT), ConnectionId, CloseStatus.NORMAL))
        connectFixture()
        assertNotNull(subscribe("replacement"))
    }

    private fun connectFixture(): UserSession {
        val token = jwt.generateAccessToken(UserSession("fixture-user", null, AuthProvider.EMAIL))
        val session = requireNotNull(jwt.parseAccessToken(token))
        Mockito.`when`(policy.allows(session)).thenReturn(true)
        access.preSend(frame(StompCommand.CONNECT, token), channel)
        return session
    }

    private fun frame(command: StompCommand, token: String? = null, subscriptionId: String? = null,
        destination: String? = null): Message<ByteArray> {
        val headers = StompHeaderAccessor.create(command)
        headers.sessionId = ConnectionId
        if (token != null) headers.setNativeHeader("Authorization", "Bearer $token")
        if (subscriptionId != null) headers.subscriptionId = subscriptionId
        if (destination != null) {
            headers.destination = destination
            headers.user = UsernamePasswordAuthenticationToken("fixture-user", null, listOf(RoleCode.CUSTOMER, RoleCode.COURIER,
                RoleCode.ADMIN).map { it.toGrantedAuthority() })
        }
        headers.setLeaveMutable(true)
        return MessageBuilder.createMessage(ByteArray(0), headers.messageHeaders)
    }

    private companion object {
        const val ConnectionId = "fixture-connection"
    }
}
