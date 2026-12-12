package dev.orestegabo.sequo_api.domain.auth

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.notification.DeviceFcmTokenRepository
import dev.orestegabo.sequo_api.domain.notification.DeviceFcmTokenStatus
import dev.orestegabo.sequo_api.domain.notification.NotificationAppFamily
import dev.orestegabo.sequo_api.domain.testaccess.TestAccountCredential
import dev.orestegabo.sequo_api.domain.testaccess.TestAccountCredentialRepository
import dev.orestegabo.sequo_api.domain.testaccess.TestAccountPassword
import org.junit.jupiter.api.BeforeEach
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoBean
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.datasource.url=jdbc:h2:mem:account_switch_http;DB_CLOSE_DELAY=-1",
        "sequo.auth.test-accounts.enabled=true",
    ],
)
class DeviceAccountSwitchHttpTest @Autowired constructor(
    private val rateLimiter: InMemoryRateLimiter,
    private val deviceRepository: UserDeviceRepository,
    private val pushRepository: DeviceFcmTokenRepository,
    private val credentials: TestAccountCredentialRepository,
    private val jdbc: JdbcTemplate,
) {
    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun isolatedPostgres(registry: DynamicPropertyRegistry) {
            val url = System.getenv("SEQUO_DEVICE_SWITCH_TEST_URL") ?: return
            require(url.matches(Regex("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/sequo_switch_[a-z0-9_]+"))) {
                "Use a disposable local device-switch fixture database."
            }
            registry.add("spring.datasource.url") { url }
            registry.add("spring.datasource.username") { "sequo_fixture" }
            registry.add("spring.datasource.password") { "" }
            registry.add("spring.datasource.driver-class-name") { "org.postgresql.Driver" }
            registry.add("spring.jpa.database-platform") { "org.hibernate.dialect.PostgreSQLDialect" }
            registry.add("spring.jpa.hibernate.ddl-auto") { "validate" }
        }
    }

    @LocalServerPort private var port = 0
    @MockitoBean private lateinit var googleVerifier: GoogleTokenVerifier
    private val json = ObjectMapper()
    private val http = HttpClient.newHttpClient()

    @BeforeEach
    fun resetRateLimit() = rateLimiter.resetForTests()

    @Test
    fun switchRequiresProofAndInvalidatesOnlyTheOldInstallationIncludingWhenSwitchingBack() {
        val device = newId()
        val otherDevice = newId()
        val firstGoogle = googleCredential()
        val secondGoogle = googleCredential()
        val original = tokens(googleLogin(firstGoogle, device))
        val other = tokens(googleLogin(firstGoogle, otherDevice))
        val owner = me(original)["id"].asText()
        val originalSessionId = assertNotNull(deviceRepository.findByDeviceId(device)).id
        registerPush(device, original)
        registerPush(otherDevice, other)

        val conflict = googleLogin(secondGoogle, device)
        assertSwitchConflict(conflict)
        assertFalse(conflict.body().contains(owner))
        assertFalse(conflict.body().contains(firstGoogle))
        assertEquals(401, googleLogin("unverified-credential", device, original.refresh).statusCode())
        assertSwitchConflict(googleLogin(secondGoogle, device, "malformed-proof"))
        assertSwitchConflict(googleLogin(secondGoogle, device, other.refresh))
        assertSwitchConflict(googleLogin(secondGoogle, device, original.refresh, "SEQUO_HUB"))
        assertEquals(owner, me(original)["id"].asText())
        assertNotNull(pushRepository.findFirstByUserIdAndDeviceIdAndAppFamilyAndStatus(
            owner, device, NotificationAppFamily.SEQUO_CUSTOMER, DeviceFcmTokenStatus.ACTIVE,
        ))

        val replacement = tokens(googleLogin(secondGoogle, device, original.refresh))
        assertNotEquals(owner, me(replacement)["id"].asText())
        val newDevice = assertNotNull(deviceRepository.findByDeviceId(device))
        assertNotEquals(originalSessionId, newDevice.id)
        assertEquals(AppSource.SEQUO_APP, newDevice.appSource)
        assertEquals(401, call("auth/me", access = original.access).statusCode())
        assertEquals(401, refresh(device, original).statusCode())
        assertEquals(owner, me(other)["id"].asText())
        assertNotNull(pushRepository.findFirstByUserIdAndDeviceIdAndAppFamilyAndStatus(
            owner, device, NotificationAppFamily.SEQUO_CUSTOMER, DeviceFcmTokenStatus.REVOKED,
        ))
        assertNotNull(pushRepository.findFirstByUserIdAndDeviceIdAndAppFamilyAndStatus(
            owner, otherDevice, NotificationAppFamily.SEQUO_CUSTOMER, DeviceFcmTokenStatus.ACTIVE,
        ))

        val back = tokens(googleLogin(firstGoogle, device, replacement.refresh))
        assertEquals(owner, me(back)["id"].asText())
        assertEquals(401, call("auth/me", access = original.access).statusCode())
        assertEquals(401, call("auth/me", access = replacement.access).statusCode())
        assertSwitchConflict(googleLogin(secondGoogle, device, original.refresh))
        val backSession = assertNotNull(deviceRepository.findByDeviceId(device)).id
        val refreshed = tokens(refresh(device, back))
        assertEquals(backSession, assertNotNull(deviceRepository.findByDeviceId(device)).id)
        assertEquals(owner, me(refreshed)["id"].asText())
    }

    @Test
    fun scopedTestPasswordRequiresValidCredentialsAndTheSamePriorProof() {
        val device = newId()
        val original = tokens(googleLogin(googleCredential(), device))
        val testUser = "live-test-v1-customer"
        jdbc.update("""
            insert into users(id, email, display_name, is_active, provider, status, created_at, updated_at)
            values (?, 'switch-test@fixture.invalid', '[TEST] Switch', true, 'EMAIL', 'ACTIVE', current_timestamp, current_timestamp)
        """.trimIndent(), testUser)
        jdbc.update("insert into user_roles(user_id, role_code) values (?, 'CUSTOMER')", testUser)
        val username = newId()
        val password = "scoped-device-switch-fixture-password"
        credentials.saveAndFlush(TestAccountCredential(
            username, testUser, "CUSTOMER", TestAccountPassword.hash(password), expiresAt = Instant.now().plusSeconds(600),
        ))

        fun testLogin(secret: String, proof: String? = null) = call("auth/test-accounts/session", mapOf(
            "username" to username, "password" to secret, "appFamily" to "CUSTOMER",
            "device" to deviceRequest(device, proof),
        ))
        assertSwitchConflict(testLogin(password))
        assertEquals(401, testLogin("incorrect-password-from-fixture", original.refresh).statusCode())
        assertEquals(200, call("auth/me", access = original.access).statusCode())
        val switched = tokens(testLogin(password, original.refresh))
        assertEquals(testUser, me(switched)["id"].asText())
        assertEquals(401, call("auth/me", access = original.access).statusCode())
    }

    @Test
    fun expiredProofNeverRebindsButNormalLoginCanUseAnExpiredInstallation() {
        val device = newId()
        val old = tokens(googleLogin(googleCredential(), device))
        val next = googleCredential()
        jdbc.update("update user_devices set expires_at = ? where device_id = ?",
            java.sql.Timestamp.from(Instant.now().minusSeconds(10)), device)

        assertSwitchConflict(googleLogin(next, device, old.refresh))
        val newSession = tokens(googleLogin(next, device))
        assertEquals(200, call("auth/me", access = newSession.access).statusCode())
        assertEquals(401, call("auth/me", access = old.access).statusCode())
    }

    @Test
    fun competingConfirmedSwitchesConsumeProofOnlyOnce() {
        val device = newId()
        val original = tokens(googleLogin(googleCredential(), device))
        val second = googleCredential()
        val third = googleCredential()
        tokens(googleLogin(second, newId()))
        tokens(googleLogin(third, newId()))
        val responses = listOf(second, third).map { token ->
            http.sendAsync(googleRequest(token, device, original.refresh), HttpResponse.BodyHandlers.ofString())
        }.map { it.get(15, TimeUnit.SECONDS) }
        assertEquals(listOf(200, 409), responses.map { it.statusCode() }.sorted())
        assertSwitchConflict(responses.single { it.statusCode() == 409 })
        assertEquals(401, refresh(device, original).statusCode())
        assertEquals(200, call("auth/me", access = tokens(responses.single { it.statusCode() == 200 }).access).statusCode())
    }

    private data class Tokens(val access: String, val refresh: String)

    private fun tokens(response: HttpResponse<String>): Tokens {
        assertEquals(200, response.statusCode())
        val body = json.readTree(response.body())
        return Tokens(body["accessToken"].asText(), body["refreshToken"].asText())
    }

    private fun assertSwitchConflict(response: HttpResponse<String>) {
        assertEquals(409, response.statusCode())
        val body = json.readTree(response.body())
        assertEquals("device_session_conflict", body["code"].asText())
        assertEquals(emptySet(), body["details"].fieldNames().asSequence().toSet())
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElse(null))
    }

    private fun googleCredential(): String = newId().also { key ->
        `when`(googleVerifier.verify(key)).thenReturn(SocialUser(key, AuthProvider.GOOGLE, "$key@fixture.invalid", null, null, true))
    }

    private fun googleRequest(token: String, device: String, proof: String? = null, source: String = "SEQUO_APP") =
        request("auth/social/GOOGLE", mapOf("token" to token, "device" to deviceRequest(device, proof, source)))

    private fun googleLogin(token: String, device: String, proof: String? = null, source: String = "SEQUO_APP") =
        http.send(googleRequest(token, device, proof, source), HttpResponse.BodyHandlers.ofString())

    private fun deviceRequest(device: String, proof: String?, source: String = "SEQUO_APP") = buildMap {
        put("deviceId", device)
        put("appSource", source)
        if (proof != null) put("previousRefreshToken", proof)
    }

    private fun me(tokens: Tokens): JsonNode {
        val response = call("auth/me", access = tokens.access)
        assertEquals(200, response.statusCode())
        return json.readTree(response.body())
    }

    private fun refresh(device: String, tokens: Tokens) =
        call("auth/refresh", mapOf("deviceId" to device, "refreshToken" to tokens.refresh))

    private fun registerPush(device: String, tokens: Tokens) {
        assertEquals(200, call("notifications/devices/fcm", mapOf(
            "deviceId" to device, "fcmToken" to newId(), "appFamily" to "SEQUO_CUSTOMER", "platform" to "ANDROID",
        ), tokens.access).statusCode())
    }

    private fun call(path: String, body: Any? = null, access: String? = null) =
        http.send(request(path, body, access), HttpResponse.BodyHandlers.ofString())

    private fun request(path: String, body: Any?, access: String? = null): HttpRequest =
        HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/$path")).apply {
            if (access != null) header("Authorization", "Bearer $access")
            if (body == null) GET() else {
                header("Content-Type", "application/json")
                POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
            }
        }.build()

    private fun newId() = UUID.randomUUID().toString()
}
