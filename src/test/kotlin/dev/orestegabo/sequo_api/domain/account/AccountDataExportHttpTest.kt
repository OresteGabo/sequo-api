package dev.orestegabo.sequo_api.domain.account

import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.auth.*
import dev.orestegabo.sequo_api.domain.catalog.*
import dev.orestegabo.sequo_api.domain.commerce.*
import dev.orestegabo.sequo_api.domain.hub.AccountDeletionRequestRecord
import dev.orestegabo.sequo_api.domain.hub.AccountDeletionRequestRepository
import dev.orestegabo.sequo_api.domain.hub.AccountDeletionRequestStatus
import dev.orestegabo.sequo_api.domain.notification.DeviceFcmTokenRepository
import dev.orestegabo.sequo_api.domain.notification.DeviceFcmTokenStatus
import dev.orestegabo.sequo_api.domain.notification.DeviceTokenService
import dev.orestegabo.sequo_api.domain.notification.FcmNotificationSender
import dev.orestegabo.sequo_api.domain.notification.NotificationAppFamily
import dev.orestegabo.sequo_api.domain.notification.NotificationChannel
import dev.orestegabo.sequo_api.domain.notification.NotificationDelivery
import dev.orestegabo.sequo_api.domain.notification.NotificationDeliveryRepository
import dev.orestegabo.sequo_api.domain.notification.NotificationDeliveryStatus
import dev.orestegabo.sequo_api.domain.notification.NotificationEventType
import dev.orestegabo.sequo_api.domain.notification.NotificationMessage
import dev.orestegabo.sequo_api.domain.notification.NotificationMessageRepository
import dev.orestegabo.sequo_api.domain.notification.NotificationOutbox
import dev.orestegabo.sequo_api.domain.notification.NotificationOutboxRepository
import dev.orestegabo.sequo_api.domain.notification.NotificationPlatform
import dev.orestegabo.sequo_api.domain.notification.NotificationProviderDeliveryServiceContract
import dev.orestegabo.sequo_api.domain.notification.NotificationSeverity
import dev.orestegabo.sequo_api.domain.notification.RealtimeAuthenticationException
import dev.orestegabo.sequo_api.domain.notification.RealtimeSessionAccess
import dev.orestegabo.sequo_api.domain.notification.RegisterFcmTokenCommand
import dev.orestegabo.sequo_api.domain.platform.*
import java.time.Instant
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.messaging.simp.SimpMessageHeaderAccessor
import org.springframework.messaging.simp.SimpMessageType
import org.springframework.messaging.simp.stomp.StompCommand
import org.springframework.messaging.simp.stomp.StompHeaderAccessor
import org.springframework.messaging.support.ExecutorSubscribableChannel
import org.springframework.messaging.support.MessageBuilder
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.web.socket.CloseStatus
import org.springframework.web.socket.messaging.SessionDisconnectEvent
import java.io.ByteArrayInputStream
import java.net.URI
import java.net.http.*
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import kotlin.test.*

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "spring.datasource.url=jdbc:h2:mem:account_exports;DB_CLOSE_DELAY=-1"
])
class AccountDataExportHttpTest @Autowired constructor(private val jdbc: JdbcTemplate, private val users: UserRepository,
    private val jwt: JwtService, private val products: CommerceProductRepository,
    private val addresses: CustomerAddressRepository, private val devices: UserDeviceRepository,
    private val cart: CustomerCartItemRepository,
    private val auth: AuthService,
    private val legacySessions: RefreshSessionService,
    private val requests: AccountDeletionRequestRepository,
    private val identities: UserIdentityRepository,
    private val deviceTokens: DeviceTokenService,
    private val fcmTokens: DeviceFcmTokenRepository,
    private val realtimeAccess: RealtimeSessionAccess,
    private val notificationOutbox: NotificationOutboxRepository,
    private val notifications: NotificationMessageRepository,
    private val notificationDeliveries: NotificationDeliveryRepository,
    private val notificationSender: NotificationProviderDeliveryServiceContract,
) {
    @MockitoBean private lateinit var google: GoogleTokenVerifier
    @MockitoBean private lateinit var fcmSender: FcmNotificationSender
    @LocalServerPort private var port = 0
    private val json = ObjectMapper()
    private val http = HttpClient.newHttpClient()
    private fun account(name: String = "Export customer", email: String = "${UUID.randomUUID()}@fixture.invalid", displayEmail: String? = null): Pair<String, String> {
        val user = users.saveAndFlush(User(email = email, name = name, displayEmail = displayEmail))
        val id = requireNotNull(user.id)
        return id to jwt.generateAccessToken(UserSession(id, user.email, AuthProvider.EMAIL))
    }
    private fun request(path: String, token: String? = null, body: Any? = null): HttpRequest {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/$path"))
            .header("Content-Type", "application/json")
        token?.let { request.header("Authorization", "Bearer $it") }
        if (body == null) request.GET() else request.POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
        return request.build()
    }
    private fun api(path: String, token: String? = null, body: Any? = null): HttpResponse<ByteArray> =
        http.send(request(path, token, body), HttpResponse.BodyHandlers.ofByteArray())

    private fun call(path: String, token: String? = null, body: Any? = null): HttpResponse<ByteArray> =
        api("account/$path", token, body)

    private fun unzip(bytes: ByteArray): Map<String, ByteArray> = buildMap {
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) { val entry = zip.nextEntry ?: break; put(entry.name, zip.readBytes()) }
        }
    }
    @Test fun authenticatedArchiveIsCompleteScopedEscapedAndExcludesSecrets() {
        val own = account("<script>alert('unsafe')</script>", "myarchiveprofile@gmail.com", "my.archive.profile@gmail.com")
        val other = account("OTHER_CUSTOMER_PRIVATE", "otherarchiveprofile@gmail.com", "other.archive.profile@gmail.com")
        for ((id, label) in listOf(own.first to "MY_PRIVATE_ADDRESS", other.first to "OTHER_ADDRESS_SECRET")) {
            addresses.saveAndFlush(CustomerAddressRecord("address-$id", id, CustomerAddressKind.HOME, label, "Recipient", "+22800000000", "Lome"))
        }
        devices.saveAndFlush(UserDevice(userId = own.first, deviceId = "own-device-${own.first}", appSource = AppSource.SEQUO_APP,
            refreshTokenHash = "NEVER_EXPORT_REFRESH_SECRET", expiresAt = Instant.now().plusSeconds(3600)))
        val response = call("data-export", own.second, mapOf("devicePreferences" to mapOf("language" to "French", "accessToken" to "NEVER_EXPORT_CLIENT_SECRET"), "userId" to other.first))
        assertEquals(200, response.statusCode(), response.body().toString(Charsets.UTF_8))
        assertTrue(response.headers().firstValue("Cache-Control").orElse("").contains("no-store"))
        val files = unzip(response.body())
        assertTrue(files.keys.containsAll(listOf("START_HERE.html", "data.json", "data.txt", "README.txt")))
        val data = files.getValue("data.json").toString(Charsets.UTF_8)
        assertTrue(data.contains("MY_PRIVATE_ADDRESS")); assertTrue(data.contains("French"))
        for (secret in listOf("OTHER_CUSTOMER_PRIVATE", "OTHER_ADDRESS_SECRET", "NEVER_EXPORT_REFRESH_SECRET", "NEVER_EXPORT_CLIENT_SECRET", "other.archive.profile@gmail.com")) assertFalse(data.contains(secret), secret)
        assertFalse(files.getValue("START_HERE.html").toString(Charsets.UTF_8).contains("<script>"))
        assertTrue(files.getValue("START_HERE.html").toString(Charsets.UTF_8).contains("&lt;script&gt;"))
        val tree = json.readTree(data)
        assertEquals("myarchiveprofile@gmail.com", tree["sections"]["Account"].single()["email"].asText())
        assertEquals("my.archive.profile@gmail.com", tree["sections"]["Account"].single()["display_email"].asText())
        assertEquals(1, tree["sections"]["Saved addresses"].size())
        assertEquals(0, tree["sections"]["Orders"].size())
    }
    @Test fun storedPhotoAttachmentIsLimitedToProductsInOwnCart() {
        val own = account(); val other = account()
        val ids = listOf("photo-${UUID.randomUUID()}", "photo-${UUID.randomUUID()}")
        ids.forEach { products.saveAndFlush(ProductRecord(id = it, name = "Export photo")) }
        val ownBytes = byteArrayOf(-1, -40, -1, 42)
        jdbc.update("insert into catalog_camera_payloads(product_id,jpeg) values (?,?)", ids[0], ownBytes)
        jdbc.update("insert into catalog_camera_payloads(product_id,jpeg) values (?,?)", ids[1], byteArrayOf(77, 88, 99))
        for ((userId, productId) in listOf(own.first to ids[0], other.first to ids[1])) cart.saveAndFlush(
            CustomerCartItemRecord(UUID.randomUUID().toString(), userId, productId, quantity = 1))
        val response = call("data-export", own.second, emptyMap<String, Any>())
        assertEquals(200, response.statusCode(), response.body().toString(Charsets.UTF_8))
        val files = unzip(response.body()); val photos = files.filterKeys { it.startsWith("attachments/") }
        assertEquals(1, photos.size); assertContentEquals(ownBytes, photos.values.single())
        assertFalse(files.getValue("data.json").toString(Charsets.UTF_8).contains(requireNotNull(ids[1])))
        jdbc.update("delete from catalog_camera_payloads where product_id in (?,?)", ids[0], ids[1])
    }
    @Test fun deletionPersistsRequestAndImmediatelyRevokesAccessOnEveryDevice() {
        val own = account(); val other = account()
        val (userId, legacyAccessToken) = own
        val email = users.findById(userId).orElseThrow().email
        val socialToken = "existing-google-$userId"
        val socialSubject = "existing-google-subject-$userId"
        Mockito.`when`(google.verify(socialToken)).thenReturn(
            SocialUser(socialSubject, AuthProvider.GOOGLE, email, "Fixture customer", null, true)
        )
        val socialDevice = "social-device-$userId"
        val login = mapOf("token" to socialToken, "device" to mapOf("deviceId" to socialDevice, "appSource" to "SEQUO_APP"))
        val loginResponse = api("auth/social/GOOGLE", body = login)
        assertEquals(200, loginResponse.statusCode())
        val social = json.readTree(loginResponse.body())
        val secondDevice = "second-device-$userId"
        val secondSession = assertNotNull(auth.issueTokensForExistingUser(
            userId, AuthProvider.EMAIL, DeviceBinding(secondDevice, AppSource.SEQUO_APP, null)
        ))
        val pushToken = deviceTokens.registerOrRotate(RegisterFcmTokenCommand(
            userId, socialDevice, "fixture-notification-token-$userId",
            NotificationAppFamily.SEQUO_CUSTOMER, NotificationPlatform.ANDROID,
        ))
        val legacyRefresh = legacySessions.issueRawToken()
        legacySessions.create(userId, legacyRefresh, Instant.now().plusSeconds(600))

        val invalid = call("deletion-requests", own.second, mapOf("confirmation" to "not-confirmed"))
        assertEquals(400, invalid.statusCode())
        assertTrue(users.findById(userId).orElseThrow().active)
        assertEquals(200, api("auth/me", social["accessToken"].asText()).statusCode())
        val confirmation = mapOf("confirmation" to "DELETE_MY_ACCOUNT")
        val response = call("deletion-requests", social["accessToken"].asText(), confirmation)
        assertEquals(200, response.statusCode(), response.body().toString(Charsets.UTF_8))
        val payload = json.readTree(response.body())
        assertEquals(userId, payload["userId"].asText())
        assertEquals("REQUESTED", payload["status"].asText())
        assertEquals(AccountDeletionRequestStatus.REQUESTED, requests.findById(payload["id"].asText()).orElseThrow().status)
        assertEquals(403, call("deletion-requests", legacyAccessToken, confirmation).statusCode())
        assertEquals(403, call("deletion-requests", legacyAccessToken).statusCode())
        assertEquals(0, json.readTree(call("deletion-requests", other.second).body()).size())
        assertEquals(200, api("auth/me", other.second).statusCode())
        for (accessToken in listOf(legacyAccessToken, social["accessToken"].asText(), secondSession.accessToken)) {
            assertEquals(401, api("auth/me", accessToken).statusCode())
            assertEquals(403, call("data-export", accessToken, emptyMap<String, Any>()).statusCode())
        }
        for ((deviceId, refreshToken) in listOf(socialDevice to social["refreshToken"].asText(), secondDevice to secondSession.refreshToken)) {
            assertEquals(401, api("auth/refresh", body = mapOf("deviceId" to deviceId, "refreshToken" to refreshToken)).statusCode())
        }
        assertEquals(401, api("auth/social/GOOGLE", body = login).statusCode())

        val unknownSocialToken = "unlinked-google-$userId"
        val unknownSocialSubject = "unlinked-google-subject-$userId"
        Mockito.`when`(google.verify(unknownSocialToken)).thenReturn(
            SocialUser(unknownSocialSubject, AuthProvider.GOOGLE, email, "Fixture customer", null, true)
        )
        assertEquals(401, api("auth/social/GOOGLE", body = login + ("token" to unknownSocialToken)).statusCode())
        assertNull(identities.findByProviderAndProviderUserId(AuthProvider.GOOGLE, unknownSocialSubject))

        val locked = users.findById(userId).orElseThrow()
        assertFalse(locked.active)
        assertEquals(UserStatus.LOCKED, locked.status)
        assertNotNull(locked.authorizationVersion)
        assertEquals(email, locked.email)
        assertEquals(setOf(RoleCode.CUSTOMER), locked.roles)
        assertEquals(2, devices.findTop100ByUserIdOrderByCreatedAtDesc(userId).count { it.revokedAt != null })
        assertNotNull(legacySessions.findByToken(legacyRefresh)?.revokedAt)
        assertEquals(DeviceFcmTokenStatus.REVOKED, fcmTokens.findById(pushToken.id).orElseThrow().status)
    }

    @Test fun simultaneousRequestsCannotCreateDuplicateDeletionRecords() {
        val (userId, token) = account()
        val confirmation = mapOf("confirmation" to "DELETE_MY_ACCOUNT")
        val attempts = List(2) {
            http.sendAsync(request("account/deletion-requests", token, confirmation), HttpResponse.BodyHandlers.ofByteArray())
        }.map { it.get(20, TimeUnit.SECONDS) }
        assertTrue(attempts.any { it.statusCode() == 200 })
        assertTrue(attempts.all { it.statusCode() in setOf(200, 403) })
        val id = attempts.filter { it.statusCode() == 200 }.map { json.readTree(it.body())["id"].asText() }.distinct().single()
        assertEquals(1, jdbc.queryForObject("select count(*) from account_deletion_requests where user_id=?", Int::class.java, userId))
        assertEquals(userId, requests.findById(id).orElseThrow().userId)
    }

    @Test fun legacyDeletionRequestBlocksAccessWithoutAUserBackfill() {
        val (userId, legacyAccess) = account()
        val device = DeviceBinding("legacy-deletion-$userId", AppSource.SEQUO_APP, null)
        val session = assertNotNull(auth.issueTokensForExistingUser(userId, AuthProvider.EMAIL, device))
        requests.saveAndFlush(AccountDeletionRequestRecord(
            userId = userId,
            confirmation = "DELETE_MY_ACCOUNT",
            status = AccountDeletionRequestStatus.UNDER_REVIEW,
        ))

        assertEquals(401, api("auth/me", legacyAccess).statusCode())
        assertEquals(401, api("auth/me", session.accessToken).statusCode())
        assertEquals(401, api("auth/refresh", body = mapOf("refreshToken" to session.refreshToken, "deviceId" to device.deviceId)).statusCode())
        assertNull(auth.issueTokensForExistingUser(userId, AuthProvider.EMAIL, device))
        assertTrue(users.findById(userId).orElseThrow().active)
    }

    @Test fun deletionStopsRealtimeAndQueuedPushForExistingConnections() {
        val (userId, token) = account()
        val sessionId = "fixture-ws-$userId"
        val channel = ExecutorSubscribableChannel()
        val connect = StompHeaderAccessor.create(StompCommand.CONNECT).apply {
            setSessionId(sessionId)
            setNativeHeader("Authorization", "Bearer $token")
            setLeaveMutable(true)
        }.let { MessageBuilder.createMessage(byteArrayOf(), it.messageHeaders) }
        val subscribe = StompHeaderAccessor.create(StompCommand.SUBSCRIBE).apply {
            setSessionId(sessionId)
            setDestination("/user/queue/notifications")
            setLeaveMutable(true)
        }.let { MessageBuilder.createMessage(byteArrayOf(), it.messageHeaders) }
        val deliveryMessage = SimpMessageHeaderAccessor.create(SimpMessageType.MESSAGE).apply {
            setSessionId(sessionId)
        }.let { MessageBuilder.createMessage(byteArrayOf(), it.messageHeaders) }
        assertSame(connect, realtimeAccess.preSend(connect, channel))
        assertSame(subscribe, realtimeAccess.preSend(subscribe, channel))
        assertSame(deliveryMessage, realtimeAccess.authorizeDelivery(deliveryMessage))

        val event = notificationOutbox.saveAndFlush(NotificationOutbox(
            eventId = "deletion-notification-$userId",
            eventType = NotificationEventType.ORDER_CREATED,
            aggregateType = "ORDER",
            aggregateId = "fixture-order-$userId",
        ))
        val notification = notifications.saveAndFlush(NotificationMessage(
            eventId = event.eventId,
            recipientUserId = userId,
            appFamily = NotificationAppFamily.SEQUO_CUSTOMER,
            eventType = NotificationEventType.ORDER_CREATED,
            severity = NotificationSeverity.INFO,
            title = "Order update",
            body = "Fixture notification.",
        ))
        val queued = notificationDeliveries.saveAndFlush(NotificationDelivery(
            messageId = requireNotNull(notification.id),
            channel = NotificationChannel.FCM,
            targetRef = "fcm:user:$userId",
        ))
        try {
            assertEquals(200, call("deletion-requests", token, mapOf("confirmation" to "DELETE_MY_ACCOUNT")).statusCode())
            assertFailsWith<RealtimeAuthenticationException> { realtimeAccess.preSend(subscribe, channel) }
            assertNull(realtimeAccess.authorizeDelivery(deliveryMessage))
            val skipped = assertNotNull(notificationSender.send(requireNotNull(queued.id)))
            assertEquals(NotificationDeliveryStatus.FAILED_FINAL, skipped.status)
            assertEquals("recipient_account_unavailable", skipped.failureCode)
            Mockito.verifyNoInteractions(fcmSender)
        } finally {
            realtimeAccess.disconnected(SessionDisconnectEvent(this, connect, sessionId, CloseStatus.NORMAL))
        }
    }
    @Test fun exportsRequireAuthenticationAndAreRateLimited() {
        assertTrue(call("data-export", body = emptyMap<String, Any>()).statusCode() in setOf(401,403))
        assertTrue(call("deletion-requests").statusCode() in setOf(401,403))
        val own = account()
        repeat(3) { assertEquals(200, call("data-export", own.second, emptyMap<String, Any>()).statusCode()) }
        assertEquals(429, call("data-export", own.second, emptyMap<String, Any>()).statusCode())
    }
    @Test fun inactiveAccountCannotExportWithALegacyToken() {
        val own = account(); jdbc.update("update users set is_active=false where id=?", own.first)
        assertEquals(401, call("data-export", own.second, emptyMap<String, Any>()).statusCode())
    }
}
