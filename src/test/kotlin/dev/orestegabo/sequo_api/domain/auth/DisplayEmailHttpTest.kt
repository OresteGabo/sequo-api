package dev.orestegabo.sequo_api.domain.auth

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.context.bean.override.mockito.MockitoBean

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "spring.datasource.url=jdbc:h2:mem:display_email;DB_CLOSE_DELAY=-1",
    "server.address=127.0.0.1",
])
class DisplayEmailHttpTest @Autowired constructor(
    private val users: UserRepository,
    private val identities: UserIdentityRepository,
    private val auth: AuthService,
    private val jwt: JwtService,
    private val rateLimiter: AuthRateLimiter,
) {
    @LocalServerPort private var port = 0
    @MockitoBean private lateinit var googleVerifier: GoogleTokenVerifier
    private val json = ObjectMapper()
    private val http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build()

    @BeforeEach
    fun resetRateLimits() = rateLimiter.resetForTests()

    @Test
    fun verifiedDottedGoogleEmailUsesTheExistingCanonicalOwnerAndSurvivesADotlessClaim() {
        val canonical = "gmailowner@gmail.com"
        val originalSpelling = "Gmail.Owner@googlemail.com"
        val existing = users.saveAndFlush(User(email = canonical, roles = mutableSetOf(RoleCode.SUPER_ADMIN)))
        val tokens = googleLogin("fixture-existing-subject", originalSpelling)
        val profile = profile(tokens)
        assertEquals(existing.id, profile["id"].asText())
        assertEquals(canonical, profile["email"].asText())
        assertEquals(originalSpelling, profile["displayEmail"].asText())
        assertEquals(canonical, jwt.parseAccessToken(tokens)?.email)
        assertTrue(profile["canEditDisplayEmail"].asBoolean())
        assertTrue(profile["roles"].any { it.asText() == "SUPER_ADMIN" })
        assertEquals(existing.id, identities.findByProviderAndProviderUserId(AuthProvider.GOOGLE, "fixture-existing-subject")?.userId)
        assertNull(users.findByEmail(originalSpelling))

        assertEquals(originalSpelling, profile(googleLogin("fixture-existing-subject", canonical))["displayEmail"].asText())
        assertEquals(canonical, users.findById(requireNotNull(existing.id)).orElseThrow().email)
    }

    @Test
    fun theSignedInOwnerCanPinAnEquivalentSpellingIncludingTheCanonicalForm() {
        val canonical = "profilemailbox@gmail.com"
        val initial = googleLogin("fixture-editable-subject", canonical)
        val profileId = profile(initial)["id"].asText()
        val dotted = "Profile.Mailbox+profile@gmail.com"
        assertEquals(401, putDisplay(dotted).statusCode())
        assertEquals(401, putDisplay(dotted, apiPrefix = "/api/v1/auth").statusCode())
        assertError("display_email_invalid", putDisplay("Profile..Mailbox@gmail.com", initial))
        assertError("display_email_invalid", putDisplay(null, initial))
        assertError("display_email_not_equivalent", putDisplay("differentmailbox@gmail.com", initial))
        assertError("display_email_not_equivalent", putDisplay("profile.mailbox@different.example", initial))

        val edited = parse(putDisplay(dotted, initial, apiPrefix = "/api/v1/auth"))
        assertEquals(profileId, edited["id"].asText())
        assertEquals(canonical, edited["email"].asText())
        assertEquals(dotted, edited["displayEmail"].asText())
        assertEquals(dotted, profile(initial)["displayEmail"].asText())

        val pinned = parse(putDisplay(canonical, initial))
        assertEquals(canonical, pinned["displayEmail"].asText())
        assertEquals(canonical, profile(googleLogin("fixture-editable-subject", dotted))["displayEmail"].asText())
        assertEquals(canonical, users.findById(profileId).orElseThrow().displayEmail)
    }

    @Test
    fun protonProfileSpellingAllowsSameDomainAliasesWithoutChangingIdentityLookup() {
        for (domain in listOf("proton.me", "protonmail.com", "pm.me", "protonmail.ch")) {
            val storedAddress = "proton.profile@$domain"
            val requestedSpelling = "Proton_Pro-file+profile@$domain"
            val owner = users.saveAndFlush(User(email = storedAddress))
            val other = users.saveAndFlush(User(email = "proton_profile@$domain"))
            val bearer = jwt.generateAccessToken(auth.accountSession(owner))
            assertTrue(profile(bearer)["canEditDisplayEmail"].asBoolean())
            val edited = parse(putDisplay(requestedSpelling, bearer))
            assertEquals(owner.id, edited["id"].asText())
            assertEquals(storedAddress, edited["email"].asText())
            assertEquals(requestedSpelling, edited["displayEmail"].asText())
            assertEquals(other.id, users.findByEmail(requireNotNull(other.email))?.id)
            assertEquals(owner.id, users.findByEmail(storedAddress)?.id)
            assertNull(users.findByEmail(requestedSpelling))
            val differentDomain = if (domain == "proton.me") "protonmail.com" else "proton.me"
            assertError("display_email_not_equivalent", putDisplay("proton.profile@$differentDomain", bearer))
        }
    }

    @Test
    fun workspaceAddressesRetainIdentityDotsAndCannotUseTheProfileSpellingEditor() {
        val stored = "workspace.staff@organization.example"
        val first = googleLogin("fixture-workspace-dotted", "Workspace.Staff@organization.example")
        val originalProfile = profile(first)
        assertEquals(stored, originalProfile["email"].asText())
        assertFalse(originalProfile["canEditDisplayEmail"].asBoolean())
        assertTrue(originalProfile.path("displayEmail").isNull || originalProfile.path("displayEmail").isMissingNode)
        assertError("display_email_not_equivalent", putDisplay("workspacestaff@organization.example", first))
        val separate = profile(googleLogin("fixture-workspace-dotless", "workspacestaff@organization.example"))
        assertNotEquals(originalProfile["id"].asText(), separate["id"].asText())
    }

    @Test
    fun anUnverifiedOrNonEquivalentGoogleClaimNeverBecomesTheDisplayEmail() {
        val canonical = "linkedmailbox@gmail.com"
        val bearer = googleLogin("fixture-linked-subject", canonical)
        val userId = profile(bearer)["id"].asText()
        assertError("display_email_invalid", putDisplay("lin\u212Aedmailbox@gmail.com", bearer))
        assertEquals(401, googleSignIn("fixture-linked-subject", "Linked.Mailbox@gmail.com", emailVerified = false).statusCode())
        val later = profile(googleLogin("fixture-linked-subject", "unrelated.mailbox@gmail.com"))
        assertEquals(userId, later["id"].asText())
        assertEquals(canonical, later["email"].asText())
        assertNull(users.findById(userId).orElseThrow().displayEmail)
    }

    private fun googleLogin(subject: String, email: String): String =
        parse(googleSignIn(subject, email))["accessToken"].asText()

    private fun googleSignIn(subject: String, email: String, emailVerified: Boolean = true): HttpResponse<String> {
        val token = "fixture-google-${UUID.randomUUID()}"
        Mockito.`when`(googleVerifier.verify(token)).thenReturn(
            SocialUser(subject, AuthProvider.GOOGLE, email, "Isolated fixture", null, emailVerified)
        )
        return call("POST", "/api/auth/social/GOOGLE", body = mapOf(
            "token" to token,
            "device" to mapOf("deviceId" to UUID.randomUUID().toString(), "appSource" to "SEQUO_APP"),
        ))
    }

    private fun profile(bearer: String): JsonNode = parse(call("GET", "/api/auth/me", bearer))

    private fun putDisplay(value: String?, bearer: String? = null, apiPrefix: String = "/api/auth") =
        call("PUT", "$apiPrefix/me/display-email", bearer, mapOf("displayEmail" to value))

    private fun call(method: String, path: String, bearer: String? = null, body: Map<String, Any?>? = null): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).timeout(Duration.ofSeconds(10))
        bearer?.let { request.header("Authorization", "Bearer $it") }
        if (body != null) request.header("Content-Type", "application/json")
        val payload = body?.let { HttpRequest.BodyPublishers.ofString(json.writeValueAsString(it)) } ?: HttpRequest.BodyPublishers.noBody()
        return http.send(request.method(method, payload).build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun parse(response: HttpResponse<String>): JsonNode {
        assertEquals(200, response.statusCode())
        return json.readTree(response.body())
    }

    private fun assertError(code: String, response: HttpResponse<String>) {
        assertEquals(400, response.statusCode())
        assertEquals(code, json.readTree(response.body())["code"].asText())
    }
}
