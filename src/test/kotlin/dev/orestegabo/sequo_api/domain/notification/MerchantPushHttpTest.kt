package dev.orestegabo.sequo_api.domain.notification

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.auth.AppSource
import dev.orestegabo.sequo_api.domain.auth.AuthProvider
import dev.orestegabo.sequo_api.domain.auth.AuthService
import dev.orestegabo.sequo_api.domain.auth.AuthTokens
import dev.orestegabo.sequo_api.domain.auth.DeviceBinding
import dev.orestegabo.sequo_api.domain.auth.InMemoryRateLimiter
import dev.orestegabo.sequo_api.domain.auth.MerchantMembership
import dev.orestegabo.sequo_api.domain.auth.MerchantMembershipRepository
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.User
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import dev.orestegabo.sequo_api.domain.commerce.CommerceMerchantRepository
import dev.orestegabo.sequo_api.domain.delivery.CreateMerchantSubOrderCommand
import dev.orestegabo.sequo_api.domain.delivery.MerchantFulfillmentService
import dev.orestegabo.sequo_api.domain.delivery.MerchantSubOrderSnapshot
import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecord
import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecordRepository
import dev.orestegabo.sequo_api.domain.order.CustomerOrderStatus
import dev.orestegabo.sequo_api.domain.order.FulfillmentPriority
import dev.orestegabo.sequo_api.domain.order.OrderRoute
import dev.orestegabo.sequo_api.domain.order.OrderServiceLevel
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import dev.orestegabo.sequo_api.domain.payment.PaymentValidationStatus
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoBean

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "server.address=127.0.0.1",
    "spring.datasource.url=jdbc:h2:mem:merchant_push;DB_CLOSE_DELAY=-1",
    "sequo.merchant-fulfillment.response-deadline.scheduler.enabled=false",
    "sequo.notifications.outbox-worker.enabled=false",
    "sequo.notifications.provider-delivery-worker.enabled=false",
    "sequo.notifications.fcm.enabled=false",
])
class MerchantPushHttpTest @Autowired constructor(
    private val auth: AuthService,
    private val users: UserRepository,
    private val memberships: MerchantMembershipRepository,
    private val merchants: CommerceMerchantRepository,
    private val orders: CustomerOrderRecordRepository,
    private val fulfillment: MerchantFulfillmentService,
    private val registrations: DeviceFcmTokenRepository,
    private val inbox: NotificationMessageRepository,
    private val deliveries: NotificationDeliveryRepository,
    private val outbox: NotificationOutboxWorker,
    private val provider: NotificationProviderDeliveryService,
    private val preferences: NotificationPreferenceService,
    private val rateLimiter: InMemoryRateLimiter,
) {
    @LocalServerPort private var port = 0
    @MockitoBean private lateinit var fcm: FcmNotificationSender
    private val http = HttpClient.newHttpClient()
    private val json = ObjectMapper()
    private val captures = mutableListOf<NotificationProviderSendCommand>()

    @BeforeEach
    fun prepare() {
        rateLimiter.resetForTests()
        Mockito.doAnswer {
            captures += it.getArgument<NotificationProviderSendCommand>(0)
            NotificationProviderSendResult.Sent("fixture-provider-receipt")
        }.`when`(fcm).send(Mockito.any(NotificationProviderSendCommand::class.java) ?: NotificationProviderSendCommand(
            "fixture", NotificationChannel.FCM, "fixture", "Fixture", "Fixture", null, null,
        ))
    }

    @Test
    fun paidOrderPlansActualInstallationsAndTapReadChecksOwnerFamilyWorkspaceAndArchive() {

        val owner = user()
        val shop = shop(owner)
        val otherShop = shop(owner)
        val stranger = user()
        memberships.saveAndFlush(MerchantMembership(userId = stranger.id!!, merchantId = shop.id, role = RoleCode.MERCHANT_STAFF))
        val android = device(owner)
        val ios = device(owner)
        val foreign = device(stranger)
        val firstAndroid = register(android, fixtureToken(), "ANDROID")
        val iosToken = register(ios, fixtureToken(), "IOS", locale = "en-US")
        register(android, fixtureToken(), "ANDROID", family = "SEQUO_CUSTOMER")
        val paid = incoming(shop)
        val queued = pushDeliveries(paid.id, owner.id!!)
        assertEquals(2, queued.size)
        assertEquals(1, queued.map { it.messageId }.distinct().size)
        assertTrue(queued.all { it.targetRef.startsWith("fcm:installation:") })

        val rotated = register(android, fixtureToken(), "ANDROID")
        assertTokenState(firstAndroid, DeviceFcmTokenStatus.REVOKED)
        queued.forEach {
            assertEquals(NotificationDeliveryStatus.SENT, provider.send(it.id!!)!!.status)
            assertEquals(NotificationDeliveryStatus.SENT, provider.send(it.id!!)!!.status)
        }
        assertEquals(setOf(rotated, iosToken), captures.map { it.installation?.id }.toSet())
        assertEquals(2, captures.size)
        val noticeId = queued.first().messageId
        for (command in captures) {
            assertEquals(noticeId, command.notificationId)
            assertNull(command.actionUrl)
            assertNull(command.payload)
            assertEquals("Sequo Vendor", command.title)
            val target = assertNotNull(command.installation)
            val wire = json.valueToTree<JsonNode>(merchantFcmPayload(command, target.platform, "synthetic-installation", Instant.now())).path("message")
            assertEquals(setOf("appFamily", "notificationId"), wire.path("data").fieldNames().asSequence().toSet())
            assertEquals("SEQUO_MERCHANT", wire.path("data").path("appFamily").asText())
            assertEquals(noticeId, wire.path("data").path("notificationId").asText())
            assertFalse(wire.toString().contains(paid.id))
            assertFalse(wire.has("notification"))
            if (target.platform == NotificationPlatform.ANDROID) {
                assertFalse(wire.has("apns"))
                assertEquals("HIGH", wire.path("android").path("priority").asText())
                assertEquals(setOf("priority", "ttl"), wire.path("android").fieldNames().asSequence().toSet())
            } else {
                assertFalse(wire.has("android"))
                assertEquals("An update is available in your merchant workspace.", wire.at("/apns/payload/aps/alert/body").asText())
                assertEquals(paid.responseDeadlineAt!!.epochSecond.toString(), wire.at("/apns/headers/apns-expiration").asText())
            }
        }
        val path = "/api/notifications/inbox/$noticeId"
        val scoped = "$path?merchantId=${shop.id}&appFamily=SEQUO_MERCHANT"
        val resolved = request("GET", scoped, android)
        assertEquals(200, resolved.statusCode())
        assertEquals("no-store", resolved.headers().firstValue("Cache-Control").orElse(null))
        assertEquals(noticeId, json.readTree(resolved.body()).path("id").asText())
        assertEquals(404, request("GET", "$path?merchantId=${otherShop.id}&appFamily=SEQUO_MERCHANT", android).statusCode())
        assertEquals(404, request("GET", "$path?merchantId=${shop.id}&appFamily=SEQUO_CUSTOMER", android).statusCode())
        assertEquals(404, request("GET", scoped, foreign).statusCode())
        assertEquals(401, request("GET", scoped).statusCode())
        assertEquals(200, request("POST", "$path/archive?merchantId=${shop.id}", android).statusCode())
        assertEquals(404, request("GET", scoped, android).statusCode())
    }

    @Test
    fun registrationRequiresAnAuthorizedInstallationAndLogoutRevokesOnlyThatInstall() {
        val owner = user()
        val first = device(owner)
        val second = device(owner)
        val raw = fixtureToken()
        assertEquals(403, request("POST", RegistrationPath, first, registration(first, raw, "ANDROID")).statusCode())
        val shop = shop(owner)
        val refreshed = device(owner, first.id)
        assertEquals(403, request("POST", RegistrationPath, refreshed, registration(second, raw, "ANDROID")).statusCode())
        val one = register(refreshed, raw, "ANDROID")
        val two = register(second, "t".repeat(4096), "IOS")
        assertEquals(409, request("POST", RegistrationPath, refreshed, registration(refreshed, raw, "ANDROID", family = "SEQUO_CUSTOMER")).statusCode())
        val customerRegistration = register(refreshed, fixtureToken(), "ANDROID", family = "SEQUO_CUSTOMER")

        assertEquals(204, request("DELETE", "/api/notifications/devices/SEQUO_MERCHANT/${second.id}", device(user())).statusCode())
        assertTokenState(two, DeviceFcmTokenStatus.ACTIVE)
        assertEquals(204, request("POST", "/api/auth/logout", body = mapOf("refreshToken" to refreshed.tokens.refreshToken)).statusCode())
        assertTokenState(one, DeviceFcmTokenStatus.REVOKED)
        assertTokenState(two, DeviceFcmTokenStatus.ACTIVE)
        assertTokenState(customerRegistration, DeviceFcmTokenStatus.ACTIVE)
        assertEquals(401, request("POST", RegistrationPath, refreshed, registration(refreshed, raw, "ANDROID")).statusCode())

        val replacement = user()
        memberships.saveAndFlush(MerchantMembership(userId = replacement.id!!, merchantId = shop.id, role = RoleCode.MERCHANT_STAFF))
        val switched = device(replacement, first.id)
        assertEquals(one, register(switched, raw, "ANDROID"))
        assertEquals(replacement.id, registrations.findById(one).orElseThrow().userId)
        assertEquals(204, request("POST", "/api/auth/logout-all", second).statusCode())
        assertTokenState(two, DeviceFcmTokenStatus.REVOKED)
        assertTokenState(one, DeviceFcmTokenStatus.ACTIVE)
        assertTokenState(customerRegistration, DeviceFcmTokenStatus.ACTIVE)
    }

    @Test
    fun providerSkipsRevokedMembershipDisabledPreferencesAndExpiredOrders() {
        for (condition in listOf("membership", "preferences", "deadline")) {
            val owner = user()
            val shop = shop(owner)
            val device = device(owner)
            register(device, fixtureToken(), "IOS")
            val part = incoming(shop)
            val pending = pushDeliveries(part.id, owner.id!!).single()
            val at = if (condition == "deadline") part.responseDeadlineAt!! else Instant.now()
            when (condition) {
                "membership" -> memberships.findAllByUserIdAndActiveTrue(owner.id!!).single().let {
                    it.active = false
                    memberships.saveAndFlush(it)
                }
                "preferences" -> preferences.savePreference(SaveNotificationPreferenceCommand(owner.id!!, NotificationAppFamily.SEQUO_MERCHANT,
                    pushEnabled = false))
            }
            val result = assertNotNull(provider.send(pending.id!!, at))
            assertEquals(NotificationDeliveryStatus.FAILED_FINAL, result.status)
            assertEquals(when (condition) {
                "membership" -> "merchant_push_target_unavailable"
                "preferences" -> "merchant_push_disabled"
                else -> "merchant_notice_expired"
            }, result.failureCode)
            assertEquals(0, deliveries.findById(pending.id!!).orElseThrow().attemptCount)
        }
        assertTrue(captures.isEmpty())
    }

    @Test
    fun removedMemberNeverReceivesAnInboxMessageAfterTheOrderWasQueued() {
        val owner = user()
        val shop = shop(owner)
        val device = device(owner)
        register(device, fixtureToken(), "ANDROID")
        val paid = incoming(shop)
        memberships.findAllByUserIdAndActiveTrue(owner.id!!).single().let {
            it.active = false
            memberships.saveAndFlush(it)
        }
        val result = outbox.dispatchReady("fixture-merchant-worker", 20)
        assertTrue(result.sentEventIds.any { it.startsWith("${paid.id}:incoming-paid:") })
        assertTrue(inbox.findByRecipientUserIdOrderByCreatedAtDesc(owner.id!!).isEmpty())
        assertEquals(403, request("GET", "/api/notifications/inbox?merchantId=${shop.id}", device).statusCode())
    }

    private fun user() = users.saveAndFlush(User(email = "${UUID.randomUUID()}@fixture.invalid", name = "Fixture user", provider = AuthProvider.EMAIL))

    private fun shop(owner: User): MerchantRecord {
        val shop = merchants.saveAndFlush(MerchantRecord("fixture-${UUID.randomUUID()}", name = "Fixture shop"))
        memberships.saveAndFlush(MerchantMembership(userId = owner.id!!, merchantId = shop.id, role = RoleCode.MERCHANT_OWNER))
        return shop
    }

    private fun device(user: User, id: String = "fixture-device-${UUID.randomUUID()}") = Device(
        id, assertNotNull(auth.issueTokensForExistingUser(user.id!!, AuthProvider.EMAIL, DeviceBinding(id, AppSource.SEQUO_HUB, null))),
    )

    private fun incoming(shop: MerchantRecord): MerchantSubOrderSnapshot {
        val buyer = user()
        val now = Instant.now()
        val order = orders.saveAndFlush(CustomerOrderRecord(
            id = "fixture-${UUID.randomUUID()}", checkoutId = "fixture-${UUID.randomUUID()}", customerId = buyer.id!!,
            serviceLevel = OrderServiceLevel.Regular, route = OrderRoute.FastDelivery, fulfillmentPriority = FulfillmentPriority.Standard,
            requiresConsolidation = false, customerFacingStatus = "Fixture paid order", itemSubtotalCfa = 1500, deliveryFeeCfa = 200,
            totalCfa = 1700, paymentProvider = "FIXTURE", paymentReference = "fixture-${UUID.randomUUID()}", providerReference = "fixture-event",
            paymentStatus = PaymentValidationStatus.Validated, orderStatus = CustomerOrderStatus.ACCEPTED_FOR_FULFILLMENT,
            createdAt = now, updatedAt = now,
        ))
        // Include sub-microsecond precision on every host to exercise the exact persisted deadline boundary.
        val sourceTime = now.truncatedTo(java.time.temporal.ChronoUnit.MICROS).plusNanos(789)
        return fulfillment.create(
            CreateMerchantSubOrderCommand("fixture-${UUID.randomUUID()}", order.id, shop.id, 1500),
            createdAt = sourceTime,
            responseDeadlineEligible = true,
        )
    }

    private fun pushDeliveries(partId: String, userId: String): List<NotificationDelivery> {
        outbox.dispatchReady("fixture-merchant-worker", 20)
        val message = inbox.findByRecipientUserIdOrderByCreatedAtDesc(userId).single { it.eventId.startsWith("$partId:incoming-paid:") }
        return deliveries.findByMessageId(message.id!!).filter { it.channel == NotificationChannel.FCM }
    }

    private fun register(device: Device, token: String, platform: String, family: String = "SEQUO_MERCHANT", locale: String = "fr-TG"): String {
        val response = request("POST", RegistrationPath, device, registration(device, token, platform, family, locale))
        assertEquals(200, response.statusCode())
        val registered = json.readTree(response.body())
        assertEquals("ACTIVE", registered.path("status").asText())
        assertFalse(registered.has("fcmToken"))
        assertFalse(registered.has("tokenHash"))
        return registered.path("id").asText()
    }

    private fun registration(device: Device, token: String, platform: String, family: String = "SEQUO_MERCHANT", locale: String = "fr-TG") = mapOf(
        "deviceId" to device.id, "fcmToken" to token, "appFamily" to family, "platform" to platform,
        "locale" to locale, "timezone" to "Africa/Lome",
    )

    private fun fixtureToken() = "fixture-transport-${UUID.randomUUID()}"

    private fun assertTokenState(id: String, expected: DeviceFcmTokenStatus) {
        assertEquals(expected, registrations.findById(id).orElseThrow().status)
    }

    private fun request(method: String, path: String, auth: Device? = null, body: Map<String, String>? = null): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
        auth?.let { request.header("Authorization", "Bearer ${it.tokens.accessToken}") }
        body?.let { request.header("Content-Type", "application/json") }
        return http.send(request.method(method, body?.let { HttpRequest.BodyPublishers.ofString(json.writeValueAsString(it)) }
            ?: HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString())
    }

    private data class Device(val id: String, val tokens: AuthTokens)

    companion object {
        private const val RegistrationPath = "/api/notifications/devices/fcm"

        @JvmStatic @DynamicPropertySource
        fun isolatedPostgres(registry: DynamicPropertyRegistry) {
            val url = System.getenv("SEQUO_MERCHANT_PUSH_TEST_URL") ?: return
            require(url.matches(Regex("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/sequo_push_fixture_[a-z0-9_]+")))
            registry.add("spring.datasource.url") { url }
            registry.add("spring.datasource.username") { "sequo_fixture" }
            registry.add("spring.datasource.password") { "" }
            registry.add("spring.datasource.driver-class-name") { "org.postgresql.Driver" }
            registry.add("spring.jpa.database-platform") { "org.hibernate.dialect.PostgreSQLDialect" }
            registry.add("spring.jpa.hibernate.ddl-auto") { "validate" }
            registry.add("spring.flyway.enabled") { "true" }
        }
    }
}
