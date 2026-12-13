package dev.orestegabo.sequo_api.domain.auth

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.bean.override.mockito.MockitoBean

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "spring.datasource.url=jdbc:h2:mem:apple_owner_link_http;DB_CLOSE_DELAY=-1",
    "spring.flyway.enabled=true",
    "spring.jpa.hibernate.ddl-auto=validate",
    "server.address=127.0.0.1",
])
class AppleOwnerLinkHttpTest @Autowired constructor(
    private val users: UserRepository,
    private val identities: UserIdentityRepository,
    private val devices: UserDeviceRepository,
    private val challenges: AuthChallengeRepository,
    private val auth: AuthService,
    private val jwt: JwtService,
    private val tokens: PasswordResetTokenService,
    private val jdbc: JdbcTemplate,
) {
    @LocalServerPort private var port = 0
    @MockitoBean private lateinit var apple: AppleTokenVerifier
    @MockitoBean private lateinit var adminEmail: AdminEmailCodeSender
    private val json = ObjectMapper()
    private val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(5)).build()

    @Test
    fun startRequiresAnAuthenticatedOwnerInAnActiveAdminWebDeviceSession() {
        val owner = user("apple-link-start-owner")
        val staff = user("apple-link-start-staff", RoleCode.ADMIN)
        assertEquals(401, call(START).statusCode())
        assertEquals(401, call(START, "invalid-access-token").statusCode())
        assertError(403, "apple_link_admin_session_required", call(START, adminSession(staff)))
        val native = genericSession(owner, device())
        assertError(403, "apple_link_admin_session_required", call(START, native))
        val browserDevice = device(AppSource.SEQUO_ADMIN)
        val mislabeled = genericSession(owner, browserDevice)
        assertOwner(owner, mislabeled)
        assertError(403, "apple_link_admin_session_required", call(START, mislabeled))
        assertError(403, "apple_link_admin_session_required", call(START, jwt.generateAccessToken(auth.accountSession(owner))))

        val browser = adminSession(owner, browserDevice)
        assertEquals(401, call(START, mislabeled).statusCode())
        val before = Instant.now()
        val response = call(START, browser)
        assertEquals(200, response.statusCode())
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow())
        val started = tree(response)
        val proof = started["linkToken"].asText()
        assertTrue(proof.matches(Regex("[A-Za-z0-9_-]{43}")))
        val expiresAt = Instant.parse(started["expiresAt"].asText())
        assertTrue(expiresAt in before.plusSeconds(300)..Instant.now().plusSeconds(300))
        val storedHash = jdbc.queryForObject(
            "select token_hash from apple_owner_links where owner_user_id = ?",
            String::class.java, owner.id,
        )
        assertTrue(storedHash == tokens.hash(proof) && storedHash != proof)
    }

    @Test
    fun linkIsSingleUseAndRegularAppleLoginCanApproveAdminAccessForTheSameOwner() {
        val owner = user("apple-link-success")
        val adminAccess = adminSession(owner)
        val proof = start(adminAccess)
        val customerDevice = device()
        val challenge = challenge(customerDevice)
        val subject = "linked-apple-owner-subject"
        mockApple(challenge, subject, requireNotNull(owner.email).uppercase())

        val linkRequest = request(COMPLETE, body = completeBody(proof, challenge, customerDevice))
        val attempts = List(2) { client.sendAsync(linkRequest, HttpResponse.BodyHandlers.ofString()) }.map { it.join() }
        assertEquals(listOf(200, 401), attempts.map { it.statusCode() }.sorted())
        val completed = attempts.single { it.statusCode() == 200 }
        assertEquals("no-store", completed.headers().firstValue("Cache-Control").orElseThrow())
        assertOwner(owner, tree(completed)["accessToken"].asText())
        assertError(401, "apple_link_invalid", send(linkRequest))
        assertNotNull(challenges.findById(challenge.id).orElseThrow().consumedAt)
        assertNotNull(jdbc.queryForObject("select consumed_at from apple_owner_links where token_hash = ?",
            OffsetDateTime::class.java, tokens.hash(proof)))
        assertEquals(owner.id, identities.findByProviderAndProviderUserId(AuthProvider.APPLE, subject)?.userId)
        assertEquals(owner.id, devices.findByDeviceId(customerDevice.deviceId)?.userId)
        assertEquals(AuthProvider.EMAIL, users.findById(requireNotNull(owner.id)).orElseThrow().provider)
        assertOwner(owner, adminAccess)
        assertEquals(1, countAudit(owner, "APPLE_OWNER_LINK_STARTED"))
        assertEquals(1, countAudit(owner, "APPLE_OWNER_LINK_COMPLETED"))

        val ordinaryChallenge = challenge(customerDevice)
        mockApple(ordinaryChallenge, subject, "subsequent-login@privaterelay.appleid.com")
        val regular = call("/api/auth/social/APPLE", body = mapOf(
            "token" to ordinaryChallenge.fixtureAppleToken,
            "challengeId" to ordinaryChallenge.id,
            "device" to deviceBody(customerDevice),
        ))
        assertEquals(200, regular.statusCode())
        val mobileAccess = tree(regular)["accessToken"].asText()
        assertOwner(owner, mobileAccess)
        val newLogin = call("/api/admin-auth/login-requests", body = mapOf("email" to requireNotNull(owner.email)))
        assertEquals(200, newLogin.statusCode())
        val login = tree(newLogin)
        val requestId = login["requestId"].asText()
        val approvalBody = mapOf("code" to login["code"].asText())
        val listing = call("/api/admin-auth/mobile/login-requests", mobileAccess, method = "GET")
        assertEquals(200, listing.statusCode())
        assertEquals(requestId, tree(listing).single()["requestId"].asText())
        assertEquals(200, call("/api/admin-auth/mobile/login-requests/$requestId/approve", mobileAccess, approvalBody).statusCode())
        val exchange = call("/api/admin-auth/login-requests/$requestId/exchange", body = approvalBody)
        assertEquals(200, exchange.statusCode())
        val exchangeAccess = tree(exchange)["accessToken"].asText()
        assertOwner(owner, exchangeAccess)
        assertEquals(200, call(START, exchangeAccess).statusCode())
    }

    @Test
    fun mismatchRelayIncorrectNonceAndAlreadyLinkedSubjectsLeaveBothProofsUnused() {
        val owner = user("apple-link-mismatch")
        val proof = start(adminSession(owner))
        val customerDevice = device()
        val challenge = challenge(customerDevice)
        val blockedSubject = "already-linked-apple-subject"
        val otherUser = user("apple-link-other-user", RoleCode.CUSTOMER)
        identities.saveAndFlush(UserIdentity(userId = requireNotNull(otherUser.id), provider = AuthProvider.APPLE, providerUserId = blockedSubject))

        assertError(400, "invalid_request", call(COMPLETE, body = emptyMap()))
        assertError(401, "apple_link_denied", call(COMPLETE, body = completeBody(proof, challenge, customerDevice)))
        mockApple(challenge, blockedSubject, requireNotNull(owner.email))
        assertError(401, "apple_link_denied", call(COMPLETE, body = completeBody(proof, challenge, device())))
        assertError(401, "apple_link_denied", call(COMPLETE, body = completeBody(proof, challenge, customerDevice.copy(appSource = AppSource.SEQUO_HUB))))
        assertError(409, "apple_link_already_linked", call(COMPLETE, body = completeBody(proof, challenge, customerDevice)))
        mockApple(challenge, "unverified", requireNotNull(owner.email), emailVerified = false)
        assertError(409, "apple_link_email_mismatch", call(COMPLETE, body = completeBody(proof, challenge, customerDevice)))
        mockApple(challenge, "private-relay", "apple-link-fixture@privaterelay.appleid.com")
        assertError(409, "apple_link_email_mismatch", call(COMPLETE, body = completeBody(proof, challenge, customerDevice)))
        mockApple(challenge, "wrong-mailbox", requireNotNull(otherUser.email))
        assertError(409, "apple_link_email_mismatch", call(COMPLETE, body = completeBody(proof, challenge, customerDevice)))
        identities.saveAndFlush(UserIdentity(
            userId = requireNotNull(owner.id), provider = AuthProvider.APPLE, providerUserId = "owner-existing-identity",
        ))
        mockApple(challenge, "replacement-identity", requireNotNull(owner.email))
        assertError(409, "apple_link_already_linked", call(COMPLETE, body = completeBody(proof, challenge, customerDevice)))

        assertPending(proof, challenge)
        assertNull(devices.findByDeviceId(customerDevice.deviceId))
        assertEquals(otherUser.id, identities.findByProviderAndProviderUserId(AuthProvider.APPLE, blockedSubject)?.userId)
        assertEquals("owner-existing-identity", identities.findAllByUserIdAndProvider(requireNotNull(owner.id), AuthProvider.APPLE).single().providerUserId)
        assertEquals(0, countAudit(owner, "APPLE_OWNER_LINK_COMPLETED"))
    }

    @Test
    fun expiredReplacedRevokedAndEmailChangedLinksCannotCreateAnIdentity() {
        val owner = user("apple-link-lifecycle")
        val browser = adminSession(owner)
        val expired = start(browser)
        val old = OffsetDateTime.ofInstant(Instant.now().minusSeconds(1), ZoneOffset.UTC)
        jdbc.update("update apple_owner_links set created_at = ?, expires_at = ? where token_hash = ?",
            old.minusMinutes(5), old, tokens.hash(expired))
        val customerDevice = device()
        val challenge = challenge(customerDevice)
        mockApple(challenge, "apple-link-lifecycle-subject", requireNotNull(owner.email))
        assertError(401, "apple_link_invalid", call(COMPLETE, body = completeBody(expired, challenge, customerDevice)))

        val superseded = start(browser)
        val current = start(browser)
        assertError(401, "apple_link_invalid", call(COMPLETE, body = completeBody(superseded, challenge, customerDevice)))
        val sessionId = requireNotNull(jwt.parseAccessToken(browser)?.sessionId)
        assertTrue(auth.revokeSession(sessionId, requireNotNull(owner.id)))
        assertError(401, "apple_link_denied", call(COMPLETE, body = completeBody(current, challenge, customerDevice)))
        assertPending(current, challenge)
        assertEquals(401, call(START, browser).statusCode())

        val emailProof = start(adminSession(owner))
        owner.email = "apple-link-lifecycle-renamed@sequo.test"
        users.saveAndFlush(owner)
        assertError(401, "apple_link_denied", call(COMPLETE, body = completeBody(emailProof, challenge, customerDevice)))
        assertPending(emailProof, challenge)
        assertNull(identities.findByProviderAndProviderUserId(AuthProvider.APPLE, "apple-link-lifecycle-subject"))
    }

    @Test
    fun anOwnerLinkCannotOutliveTheAbsoluteAdminSessionDeadline() {
        val owner = user("apple-link-admin-deadline")
        val browser = adminSession(owner)
        val proof = start(browser)
        val sessionId = requireNotNull(jwt.parseAccessToken(browser)?.sessionId)
        val now = OffsetDateTime.now(ZoneOffset.UTC)
        jdbc.update("update user_devices set created_at = ?, expires_at = ? where id = ?",
            now.minusDays(1).minusSeconds(1), now.plusDays(30), sessionId)
        val customerDevice = device()
        val challenge = challenge(customerDevice)
        val appleSubject = "apple-link-admin-deadline-subject"
        mockApple(challenge, appleSubject, requireNotNull(owner.email))

        assertError(401, "apple_link_denied", call(COMPLETE, body = completeBody(proof, challenge, customerDevice)))
        assertPending(proof, challenge)
        assertNull(identities.findByProviderAndProviderUserId(AuthProvider.APPLE, appleSubject))
    }

    @Test
    fun genericSignInOnTheBrowserDeviceCannotInheritAdminProof() {
        val owner = user("apple-link-browser-reuse")
        val browserDevice = device(AppSource.SEQUO_ADMIN)
        val original = adminSession(owner, browserDevice)
        val proof = start(original)
        val generic = genericSession(owner, browserDevice)
        assertOwner(owner, generic)
        assertEquals(401, call(START, original).statusCode())
        assertError(403, "apple_link_admin_session_required", call(START, generic))
        val customerDevice = device()
        val challenge = challenge(customerDevice)
        mockApple(challenge, "apple-link-browser-reuse-subject", requireNotNull(owner.email))
        assertError(401, "apple_link_invalid", call(COMPLETE, body = completeBody(proof, challenge, customerDevice)))
        assertNull(challenges.findById(challenge.id).orElseThrow().consumedAt)
    }

    @Test
    fun aDeviceSwitchConflictRollsBackIdentityAndBothProofs() {
        val owner = user("apple-link-device-switch-owner")
        val previous = user("apple-link-device-switch-customer", RoleCode.CUSTOMER)
        val customerDevice = device()
        val previousSession = assertNotNull(auth.issueTokensForExistingUser(requireNotNull(previous.id), AuthProvider.EMAIL, customerDevice))
        val proof = start(adminSession(owner))
        val challenge = challenge(customerDevice)
        val subject = "apple-link-device-switch-subject"
        mockApple(challenge, subject, requireNotNull(owner.email))

        assertError(409, "device_session_conflict", call(COMPLETE, body = completeBody(proof, challenge, customerDevice)))
        assertPending(proof, challenge)
        assertNull(identities.findByProviderAndProviderUserId(AuthProvider.APPLE, subject))
        assertEquals(previous.id, devices.findByDeviceId(customerDevice.deviceId)?.userId)
        assertEquals(0, countAudit(owner, "APPLE_OWNER_LINK_COMPLETED"))
        val complete = call(COMPLETE, body = completeBody(proof, challenge, customerDevice.copy(previousRefreshToken = previousSession.refreshToken)))
        assertEquals(200, complete.statusCode())
        assertOwner(owner, tree(complete)["accessToken"].asText())
        assertEquals(owner.id, devices.findByDeviceId(customerDevice.deviceId)?.userId)
    }

    private fun user(name: String, role: RoleCode = RoleCode.SUPER_ADMIN): User =
        users.saveAndFlush(User(email = "$name@sequo.test", roles = mutableSetOf(role)))

    private fun device(source: AppSource = AppSource.SEQUO_APP): DeviceBinding =
        DeviceBinding("apple-owner-fixture-${UUID.randomUUID()}", source, null)

    private fun genericSession(user: User, device: DeviceBinding): String =
        assertNotNull(auth.issueTokensForExistingUser(requireNotNull(user.id), AuthProvider.EMAIL, device)).accessToken

    private fun adminSession(user: User, device: DeviceBinding = device(AppSource.SEQUO_ADMIN)): String {
        val email = requireNotNull(user.email)
        assertEquals(200, call("/api/admin-auth/email-codes", body = mapOf("email" to email)).statusCode())
        val fixtureCode = Mockito.mockingDetails(adminEmail).invocations
            .last { it.method.name == "send" && it.arguments[0] == email }.arguments[1] as String
        val response = call("/api/admin-auth/email-codes/verify", body = mapOf(
            "email" to email, "code" to fixtureCode, "deviceId" to device.deviceId,
        ))
        assertEquals(200, response.statusCode())
        return tree(response)["accessToken"].asText()
    }

    private fun start(access: String): String {
        val response = call(START, access)
        assertEquals(200, response.statusCode())
        return tree(response)["linkToken"].asText()
    }

    private data class Challenge(val id: String, val nonce: String) {
        val fixtureAppleToken: String get() = "fixture-apple-token-$id"
    }

    private fun challenge(device: DeviceBinding): Challenge {
        val response = call("/api/auth/apple/challenge", body = deviceBody(device))
        assertEquals(200, response.statusCode())
        val payload = tree(response)
        return Challenge(payload["challengeId"].asText(), payload["nonce"].asText())
    }

    private fun mockApple(challenge: Challenge, subject: String, email: String, emailVerified: Boolean = true) {
        Mockito.`when`(apple.verify(challenge.fixtureAppleToken, challenge.nonce))
            .thenReturn(SocialUser(subject, AuthProvider.APPLE, email, null, null, emailVerified))
    }

    private fun completeBody(proof: String, challenge: Challenge, device: DeviceBinding): Map<String, Any> = mapOf(
        "linkToken" to proof, "token" to challenge.fixtureAppleToken, "challengeId" to challenge.id, "device" to deviceBody(device),
    )

    private fun deviceBody(device: DeviceBinding): Map<String, Any> = buildMap {
        put("deviceId", device.deviceId)
        put("appSource", device.appSource.name)
        device.previousRefreshToken?.let { put("previousRefreshToken", it) }
    }

    private fun assertPending(proof: String, challenge: Challenge) {
        assertNull(challenges.findById(challenge.id).orElseThrow().consumedAt)
        assertEquals(1, jdbc.queryForObject(
            "select count(*) from apple_owner_links where token_hash = ? and consumed_at is null",
            Int::class.java, tokens.hash(proof),
        ))
    }

    private fun countAudit(user: User, event: String): Int? = jdbc.queryForObject(
        "select count(*) from activity_journal where actor_user_id = ? and action = ?",
        Int::class.java, user.id, "ADMIN_AUTH $event",
    )

    private fun assertOwner(owner: User, access: String) {
        val response = call("/api/auth/me", access, method = "GET")
        assertEquals(200, response.statusCode())
        val profile = tree(response)
        assertEquals(owner.id, profile["id"].asText())
        assertEquals(owner.email, profile["email"].asText())
        assertTrue(profile["active"].asBoolean())
        assertTrue(profile["roles"].any { it.asText() == "SUPER_ADMIN" })
    }

    private fun assertError(status: Int, code: String, response: HttpResponse<String>) {
        assertEquals(status, response.statusCode())
        assertEquals(code, tree(response)["code"].asText())
    }

    private fun request(path: String, access: String? = null, body: Map<String, Any>? = null, method: String = "POST"): HttpRequest {
        val builder = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).timeout(Duration.ofSeconds(15))
        access?.let { builder.header("Authorization", "Bearer $it") }
        if (body != null) builder.header("Content-Type", "application/json")
        val payload = body?.let { HttpRequest.BodyPublishers.ofString(json.writeValueAsString(it)) } ?: HttpRequest.BodyPublishers.noBody()
        return builder.method(method, payload).build()
    }

    private fun call(path: String, access: String? = null, body: Map<String, Any>? = null, method: String = "POST"): HttpResponse<String> =
        send(request(path, access, body, method))

    private fun send(request: HttpRequest): HttpResponse<String> = client.send(request, HttpResponse.BodyHandlers.ofString())

    private fun tree(response: HttpResponse<String>): JsonNode = json.readTree(response.body())

    private companion object {
        const val START = "/api/admin-auth/apple-link"
        const val COMPLETE = "/api/auth/apple/link"
    }
}
