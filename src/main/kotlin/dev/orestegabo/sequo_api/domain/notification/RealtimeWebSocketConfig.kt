package dev.orestegabo.sequo_api.domain.notification

import dev.orestegabo.sequo_api.domain.auth.JwtService
import dev.orestegabo.sequo_api.domain.auth.AccountAccessPolicy
import dev.orestegabo.sequo_api.domain.auth.JwtAuthenticationDetails
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.UserSession
import dev.orestegabo.sequo_api.domain.auth.hasAnyRole
import dev.orestegabo.sequo_api.domain.auth.toGrantedAuthority
import java.security.Principal
import java.util.concurrent.ConcurrentHashMap
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Configuration
import org.springframework.context.event.EventListener
import org.springframework.messaging.Message
import org.springframework.messaging.MessageChannel
import org.springframework.messaging.simp.SimpMessageHeaderAccessor
import org.springframework.messaging.simp.SimpMessageType
import org.springframework.messaging.simp.config.ChannelRegistration
import org.springframework.messaging.simp.config.MessageBrokerRegistry
import org.springframework.messaging.simp.stomp.StompCommand
import org.springframework.messaging.simp.stomp.StompHeaderAccessor
import org.springframework.messaging.support.ChannelInterceptor
import org.springframework.messaging.support.MessageHeaderAccessor
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Component
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker
import org.springframework.web.socket.config.annotation.StompEndpointRegistry
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer
import org.springframework.web.socket.messaging.SessionDisconnectEvent

@Configuration
@EnableWebSocketMessageBroker
class RealtimeWebSocketConfig(
    private val sessionAccess: RealtimeSessionAccess,
    @Value("\${sequo.security.cors.allowed-origins:}") private val corsAllowedOrigins: List<String>,
) : WebSocketMessageBrokerConfigurer {
    override fun registerStompEndpoints(registry: StompEndpointRegistry) {
        val origins = corsAllowedOrigins.map { it.trim() }.filter { it.isNotBlank() }.toTypedArray()
        registry.addEndpoint("/ws").setAllowedOrigins(*origins)
    }

    override fun configureMessageBroker(registry: MessageBrokerRegistry) {
        registry.setApplicationDestinationPrefixes("/app")
        registry.setUserDestinationPrefix("/user")
        registry.enableSimpleBroker("/topic", "/queue")
    }

    override fun configureClientInboundChannel(registration: ChannelRegistration) {
        registration.interceptors(
            sessionAccess,
            StompSubscriptionAuthorizationInterceptor(RealtimeSubscriptionAuthorizationService()),
        )
    }

    override fun configureClientOutboundChannel(registration: ChannelRegistration) {
        registration.interceptors(object : ChannelInterceptor {
            override fun preSend(message: Message<*>, channel: MessageChannel): Message<*>? =
                sessionAccess.authorizeDelivery(message)
        })
    }
}

@Component
class RealtimeSessionAccess(
    private val jwtService: JwtService,
    private val accountAccess: AccountAccessPolicy,
) : ChannelInterceptor {
    private val sessions = ConcurrentHashMap<String, UserSession>()

    override fun preSend(message: Message<*>, channel: MessageChannel): Message<*>? {
        val accessor = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor::class.java) ?: return message
        if (accessor.command != StompCommand.CONNECT) {
            if (accessor.command in ProtectedCommands && !isAllowed(accessor.sessionId)) {
                throw RealtimeAuthenticationException()
            }
            return message
        }

        val rawHeader = accessor.getFirstNativeHeader("Authorization")
            ?: accessor.getFirstNativeHeader("authorization")
            ?: throw RealtimeAuthenticationException()
        if (!rawHeader.startsWith("Bearer ")) {
            throw RealtimeAuthenticationException()
        }

        val session = jwtService.parseAccessToken(rawHeader.removePrefix("Bearer ").trim())
            ?: throw RealtimeAuthenticationException()
        val connectionId = accessor.sessionId ?: throw RealtimeAuthenticationException()
        if (!accountAccess.allows(session)) throw RealtimeAuthenticationException()
        val authentication = UsernamePasswordAuthenticationToken(
            session.userId,
            null,
            session.roles.map { it.toGrantedAuthority() },
        )
        authentication.details = JwtAuthenticationDetails(
            webAuthenticationDetails = null,
            sessionId = session.sessionId,
            merchantScopeIds = session.merchantScopeIds,
        )
        val appFamily = accessor.getFirstNativeHeader(WebSocketPresenceEventListener.NotificationAppFamilyHeader)
            ?.let(::parseAppFamily)
            ?: NotificationAppFamily.SEQUO_CUSTOMER
        accessor.sessionAttributes?.put(WebSocketPresenceEventListener.NotificationAppFamilyAttribute, appFamily)
        accessor.user = authentication
        sessions[connectionId] = session
        return message
    }

    fun authorizeDelivery(message: Message<*>): Message<*>? =
        if (SimpMessageHeaderAccessor.getMessageType(message.headers) == SimpMessageType.MESSAGE &&
            !isAllowed(SimpMessageHeaderAccessor.getSessionId(message.headers))
        ) null else message

    @EventListener
    fun disconnected(event: SessionDisconnectEvent) {
        sessions.remove(event.sessionId)
    }

    private fun isAllowed(connectionId: String?): Boolean =
        connectionId?.let(sessions::get)?.let(accountAccess::allows) == true

    private fun parseAppFamily(rawValue: String): NotificationAppFamily? =
        NotificationAppFamily.entries.firstOrNull { it.name == rawValue.trim().uppercase() }

    private companion object {
        val ProtectedCommands = setOf(StompCommand.SUBSCRIBE, StompCommand.SEND)
    }
}

class StompSubscriptionAuthorizationInterceptor(
    private val authorization: RealtimeSubscriptionAuthorizationService,
) : ChannelInterceptor {
    override fun preSend(message: Message<*>, channel: MessageChannel): Message<*>? {
        val accessor = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor::class.java) ?: return message
        if (accessor.command != StompCommand.SUBSCRIBE) return message

        val authentication = accessor.user as? Authentication
            ?: throw RealtimeAuthenticationException()
        val destination = accessor.destination
            ?: throw RealtimeAuthorizationException()
        val decision = authorization.authorize(authentication, destination)
        if (!decision.allowed) throw RealtimeAuthorizationException()
        return message
    }
}

data class RealtimeAuthorizationDecision(
    val allowed: Boolean,
    val reason: String,
)

class RealtimeSubscriptionAuthorizationService {
    fun authorize(principal: Principal?, destination: String): RealtimeAuthorizationDecision {
        val authentication = principal as? Authentication
            ?: return deny("Realtime subscription requires authentication.")
        if (!authentication.isAuthenticated) return deny("Realtime subscription requires authentication.")

        return when {
            destination == "/user/queue/notifications" -> allow("Authenticated user notification queue.")
            destination == "/user/queue/rider-missions" -> requireAnyRole(
                authentication,
                setOf(RoleCode.COURIER),
                "Courier mission queue requires courier role.",
            )
            destination == "/user/queue/bargaining" -> requireAnyRole(
                authentication,
                setOf(RoleCode.CUSTOMER, RoleCode.MERCHANT_OWNER, RoleCode.MERCHANT_STAFF),
                "Bargaining queue requires customer or merchant role.",
            )
            destination == "/topic/admin/operations" -> requireAnyRole(
                authentication,
                dev.orestegabo.sequo_api.domain.auth.RoleGroups.AdminOperations,
                "Admin operations topic requires support or admin role.",
            )
            else -> deny("Realtime destination is not allowed.")
        }
    }

    private fun requireAnyRole(
        authentication: Authentication,
        roles: Set<RoleCode>,
        denial: String,
    ): RealtimeAuthorizationDecision =
        if (authentication.hasAnyRole(roles)) allow("Realtime role authorized.") else deny(denial)

    private fun allow(reason: String) = RealtimeAuthorizationDecision(true, reason)

    private fun deny(reason: String) = RealtimeAuthorizationDecision(false, reason)
}

class RealtimeAuthenticationException : RuntimeException("WebSocket authentication failed.")
class RealtimeAuthorizationException : RuntimeException("WebSocket subscription is not allowed.")
