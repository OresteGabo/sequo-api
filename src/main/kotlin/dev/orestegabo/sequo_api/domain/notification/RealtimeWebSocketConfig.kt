package dev.orestegabo.sequo_api.domain.notification

import dev.orestegabo.sequo_api.domain.auth.JwtService
import dev.orestegabo.sequo_api.domain.auth.AccountAccessPolicy
import dev.orestegabo.sequo_api.domain.auth.JwtAuthenticationDetails
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.RoleGroups
import dev.orestegabo.sequo_api.domain.auth.UserSession
import dev.orestegabo.sequo_api.domain.auth.hasAnyRole
import dev.orestegabo.sequo_api.domain.auth.toGrantedAuthority
import dev.orestegabo.sequo_api.config.ApiRequestContext
import java.security.Principal
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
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
import org.springframework.messaging.support.MessageBuilder
import org.springframework.scheduling.TaskScheduler
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Component
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker
import org.springframework.web.socket.config.annotation.StompEndpointRegistry
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer
import org.springframework.web.socket.messaging.SessionDisconnectEvent
import org.springframework.web.socket.messaging.StompSubProtocolErrorHandler

@Configuration
@EnableWebSocketMessageBroker
class RealtimeWebSocketConfig(
    private val sessionAccess: RealtimeSessionAccess,
    @Qualifier("stompHeartbeatScheduler") private val heartbeatScheduler: TaskScheduler,
    @Value("\${sequo.security.cors.allowed-origins:}") private val corsAllowedOrigins: List<String>,
) : WebSocketMessageBrokerConfigurer {
    override fun registerStompEndpoints(registry: StompEndpointRegistry) {
        val origins = corsAllowedOrigins.map { it.trim() }.filter { it.isNotBlank() }.toTypedArray()
        registry.addEndpoint("/ws").setAllowedOrigins(*origins)
        registry.setPreserveReceiveOrder(true)
        registry.setErrorHandler(RealtimeClientErrorHandler())
    }

    override fun configureMessageBroker(registry: MessageBrokerRegistry) {
        registry.setApplicationDestinationPrefixes("/app")
        registry.setUserDestinationPrefix("/user")
        registry.enableSimpleBroker("/topic", "/queue")
            .setTaskScheduler(heartbeatScheduler)
            .setHeartbeatValue(longArrayOf(15_000, 15_000))
    }

    override fun configureClientInboundChannel(registration: ChannelRegistration) {
        registration.interceptors(
            sessionAccess,
            StompSubscriptionAuthorizationInterceptor(RealtimeSubscriptionAuthorizationService(), sessionAccess),
        )
    }

    override fun configureClientOutboundChannel(registration: ChannelRegistration) {
        registration.interceptors(object : ChannelInterceptor {
            override fun preSend(message: Message<*>, channel: MessageChannel): Message<*>? =
                sessionAccess.authorizeDelivery(message)
        })
    }
}

@Configuration(proxyBeanMethods = false)
class RealtimeHeartbeatConfiguration {
    @Bean(defaultCandidate = false)
    fun stompHeartbeatScheduler() = ThreadPoolTaskScheduler().apply {
        poolSize = 1
        setThreadNamePrefix("stomp-heartbeat-")
        setRemoveOnCancelPolicy(true)
    }
}

internal class RealtimeClientErrorHandler : StompSubProtocolErrorHandler() {
    private val logger = LoggerFactory.getLogger(javaClass)

    override fun handleClientMessageProcessingError(clientMessage: Message<ByteArray>?, ex: Throwable): Message<ByteArray> {
        val receipt = clientMessage?.let { StompHeaderAccessor.wrap(it).receipt }
        val requestId = UUID.randomUUID().toString()
        // Messaging exceptions can retain the inbound frame, including a CONNECT bearer token.
        logger.warn("Realtime request failed requestId={} errorType={}", requestId, (ex.cause ?: ex).javaClass.simpleName)
        return errorFrame(receipt, requestId)
    }

    override fun handleErrorMessageToClient(errorMessage: Message<ByteArray>): Message<ByteArray> {
        val receipt = StompHeaderAccessor.wrap(errorMessage).receiptId
        val requestId = UUID.randomUUID().toString()
        logger.warn("Realtime server sent an error frame requestId={}", requestId)
        return errorFrame(receipt, requestId)
    }

    private fun errorFrame(receipt: String?, requestId: String): Message<ByteArray> {
        val headers = StompHeaderAccessor.create(StompCommand.ERROR)
        headers.message = "Live updates were interrupted. Reconnect to try again."
        if (receipt != null) headers.receiptId = receipt
        headers.setNativeHeader(ApiRequestContext.HEADER, requestId)
        return MessageBuilder.createMessage(ByteArray(0), headers.messageHeaders)
    }
}

@Component
class RealtimeSessionAccess(
    private val jwtService: JwtService,
    private val accountAccess: AccountAccessPolicy,
) : ChannelInterceptor {
    private val sessions = ConcurrentHashMap<String, Connection>()

    override fun preSend(message: Message<*>, channel: MessageChannel): Message<*>? {
        val accessor = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor::class.java) ?: return message
        val rawHeader = accessor.getFirstNativeHeader("Authorization") ?: accessor.getFirstNativeHeader("authorization")
        // The channel may log a rejected frame. Remove credentials before validation or forwarding.
        accessor.toNativeHeaderMap().keys.filter { it.equals("Authorization", ignoreCase = true) }
            .forEach(accessor::removeNativeHeader)
        if (accessor.command != StompCommand.CONNECT) {
            if (accessor.command in ProtectedCommands && !isAllowed(accessor.sessionId)) {
                throw RealtimeAuthenticationException()
            }
            // This channel delivers server events. Writes use their authorized HTTP endpoints.
            if (accessor.command == StompCommand.SEND) throw RealtimeAuthorizationException()
            return message
        }

        if (rawHeader == null || !rawHeader.startsWith("Bearer ")) {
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
            authorizationVersion = session.authorizationVersion,
        )
        val requestedFamily = accessor.getFirstNativeHeader(WebSocketPresenceEventListener.NotificationAppFamilyHeader)
            ?.let(::parseAppFamily)
        val verifiedAdminWeb = session.roles.any { it in RoleGroups.AdminOnly } && accountAccess.isAdminWebSession(authentication)
        val appFamily = if (verifiedAdminWeb) {
            NotificationAppFamily.SEQUO_ADMIN
        } else requestedFamily?.takeUnless { it == NotificationAppFamily.SEQUO_ADMIN } ?: NotificationAppFamily.SEQUO_CUSTOMER
        if (sessions.putIfAbsent(connectionId, Connection(session, verifiedAdminWeb)) != null) throw RealtimeAuthenticationException()
        accessor.sessionAttributes?.put(WebSocketPresenceEventListener.NotificationAppFamilyAttribute, appFamily)
        accessor.user = authentication
        return message
    }

    fun authorizeDelivery(message: Message<*>): Message<*>? {
        if (SimpMessageHeaderAccessor.getMessageType(message.headers) != SimpMessageType.MESSAGE) return message
        val connectionId = SimpMessageHeaderAccessor.getSessionId(message.headers)
        val allowed = when (SimpMessageHeaderAccessor.getDestination(message.headers)) {
            AdminOperationsChangesTopic -> isAdminOperationsConnection(connectionId)
            AdminPartnerApplicationChangesTopic -> isPartnerReviewerConnection(connectionId)
            else -> isAllowed(connectionId)
        }
        return message.takeIf { allowed }
    }

    @EventListener
    fun disconnected(event: SessionDisconnectEvent) {
        sessions.remove(event.sessionId)
    }

    internal fun isAllowed(connectionId: String?, now: Instant = Instant.now()): Boolean =
        isAllowed(connectionId, now, policy = accountAccess::allows)

    internal fun isPartnerReviewerConnection(connectionId: String?): Boolean =
        isAllowed(connectionId, Instant.now(), requireAdminWeb = true) { accountAccess.allows(it, RoleGroups.StaffManagers) }

    internal fun isAdminOperationsConnection(connectionId: String?): Boolean =
        isAllowed(connectionId, Instant.now(), requireAdminWeb = true) { accountAccess.allows(it, RoleGroups.AdminOnly) }

    private fun isAllowed(
        connectionId: String?, now: Instant, requireAdminWeb: Boolean = false, policy: (UserSession) -> Boolean,
    ): Boolean =
        connectionId?.let(sessions::get)?.takeIf { !requireAdminWeb || it.verifiedAdminWeb }?.session?.let { session ->
            session.accessTokenExpiresAt?.isAfter(now) == true && policy(session)
        } == true

    internal fun addSubscription(connectionId: String, id: String, destination: String) {
        val connection = sessions[connectionId] ?: throw RealtimeAuthenticationException()
        synchronized(connection) {
            val subscriptions = connection.subscriptions
            if (subscriptions.size >= MaxSubscriptions || id in subscriptions || destination in subscriptions.values) {
                throw RealtimeAuthorizationException()
            }
            subscriptions[id] = destination
        }
    }

    internal fun removeSubscription(connectionId: String, id: String) {
        val connection = sessions[connectionId] ?: return
        synchronized(connection) { connection.subscriptions.remove(id) }
    }

    private fun parseAppFamily(rawValue: String): NotificationAppFamily? =
        NotificationAppFamily.entries.firstOrNull { it.name == rawValue.trim().uppercase() }

    private class Connection(
        val session: UserSession,
        val verifiedAdminWeb: Boolean,
        val subscriptions: MutableMap<String, String> = mutableMapOf(),
    )

    private companion object {
        const val MaxSubscriptions = 4
        val ProtectedCommands = setOf(StompCommand.SUBSCRIBE, StompCommand.SEND)
    }
}

class StompSubscriptionAuthorizationInterceptor(
    private val authorization: RealtimeSubscriptionAuthorizationService,
    private val sessionAccess: RealtimeSessionAccess,
) : ChannelInterceptor {
    override fun preSend(message: Message<*>, channel: MessageChannel): Message<*>? {
        val accessor = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor::class.java) ?: return message
        if (accessor.command !in SubscriptionCommands) return message

        val connectionId = accessor.sessionId ?: throw RealtimeAuthenticationException()
        val id = accessor.subscriptionId?.takeIf(SubscriptionIdPattern::matches) ?: throw RealtimeAuthorizationException()
        if (accessor.command == StompCommand.UNSUBSCRIBE) {
            sessionAccess.removeSubscription(connectionId, id)
            return message
        }

        val authentication = accessor.user as? Authentication
            ?: throw RealtimeAuthenticationException()
        val destination = accessor.destination
            ?: throw RealtimeAuthorizationException()
        val decision = authorization.authorize(authentication, destination)
        if (!decision.allowed) throw RealtimeAuthorizationException()
        val allowed = when (destination) {
            AdminOperationsChangesTopic, AdminNotificationChangesDestination ->
                sessionAccess.isAdminOperationsConnection(connectionId)
            AdminPartnerApplicationChangesTopic -> sessionAccess.isPartnerReviewerConnection(connectionId)
            else -> true
        }
        if (!allowed) throw RealtimeAuthorizationException()
        sessionAccess.addSubscription(connectionId, id, destination)
        return message
    }

    private companion object {
        val SubscriptionCommands = setOf(StompCommand.SUBSCRIBE, StompCommand.UNSUBSCRIBE)
        val SubscriptionIdPattern = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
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
                RoleGroups.AdminReaders,
                "Admin operations topic requires support or admin role.",
            )
            destination == AdminOperationsChangesTopic -> requireAnyRole(
                authentication,
                RoleGroups.AdminOnly,
                "Admin operations changes require admin access.",
            )
            destination == AdminPartnerApplicationChangesTopic -> requireAnyRole(
                authentication,
                RoleGroups.StaffManagers,
                "Partner application changes require reviewer access.",
            )
            destination == AdminNotificationChangesDestination -> requireAnyRole(
                authentication,
                RoleGroups.AdminOnly,
                "Admin notification changes require admin access.",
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
