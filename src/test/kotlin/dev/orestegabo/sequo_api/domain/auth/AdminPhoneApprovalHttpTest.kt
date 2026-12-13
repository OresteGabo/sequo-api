package dev.orestegabo.sequo_api.domain.auth

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.JdbcTemplate

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "spring.datasource.url=jdbc:h2:mem:admin_phone_approval;DB_CLOSE_DELAY=-1",
    "server.address=127.0.0.1",
])
class AdminPhoneApprovalHttpTest @Autowired constructor(
    private val users: UserRepository,
    private val requests: AdminLoginRequestRepository,
    private val auth: AuthService,
    private val jwt: JwtService,
    private val jdbc: JdbcTemplate,
) {
    @LocalServerPort private var port = 0
    private val json = ObjectMapper()
    private val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(5)).build()

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun phoneRequiresTheBrowserCodeAndOnlyOneApprovalAndExchangeWin(compact: Boolean) {
        val scenario = if (compact) "compact" else "legacy"
        val ownerEmail = "phone-approval-owner-$scenario@sequo.test"
        val owner = credential(user(ownerEmail, RoleCode.SUPER_ADMIN))
        val otherOwner = credential(user("different-phone-owner-$scenario@sequo.test", RoleCode.SUPER_ADMIN))
        val startBody = mutableMapOf<String, Any>("email" to ownerEmail, "deviceLabel" to "Fixture browser")
        if (compact) startBody["compactKeypad"] = true
        val start = call(request("POST", "/login-requests", body = startBody))
        assertEquals(200, start.statusCode())
        assertEquals("no-store", start.headers().firstValue("Cache-Control").orElseThrow())
        val started = tree(start)
        val requestId = started["requestId"].asText()
        val code = started["code"].asText()
        val exchangeBody = mutableMapOf("code" to code)
        if (compact) {
            val exchangeToken = started["exchangeToken"].asText()
            assertTrue(exchangeToken.matches(Regex("[A-Za-z0-9_-]{43}")))
            exchangeBody["exchangeToken"] = exchangeToken
        } else {
            assertFalse(started.has("exchangeToken"))
        }
        assertFalse(started.has("keypadKeys"))
        val mobile = "/mobile/login-requests"
        val approval = "$mobile/$requestId/approve"
        val exchange = "/login-requests/$requestId/exchange"

        assertEquals(401, call(request("GET", mobile)).statusCode())
        assertEquals(401, call(request("POST", approval, "stale-bearer", mapOf("code" to code))).statusCode())
        assertEquals(0, tree(call(request("GET", mobile, otherOwner))).size())
        val listing = call(request("GET", mobile, owner))
        assertEquals(200, listing.statusCode())
        assertEquals("no-store", listing.headers().firstValue("Cache-Control").orElseThrow())
        val summary = tree(listing).single()
        assertEquals(requestId, summary["requestId"].asText())
        assertEquals("Fixture browser", summary["deviceLabel"].asText())
        assertFalse(summary.has("code"))
        assertFalse(summary.has("codeHash"))
        assertFalse(summary.has("codeCiphertext"))
        assertFalse(summary.has("targetUserId"))
        assertFalse(summary.has("exchangeToken"))
        assertFalse(summary.has("browserExchangeTokenHash"))
        val keys = if (compact) {
            summary["keypadKeys"].asText().also {
                assertEquals(13, it.toSet().size)
                assertEquals(6, it.count { key -> key in 'A'..'Z' })
                assertEquals(7, it.count { key -> key in '2'..'9' })
                assertTrue(it.all { key -> key in AdminLoginCodeService.Alphabet })
                assertTrue(code.filterNot { key -> key == '-' }.all { key -> key in it })
            }
        } else {
            assertFalse(summary.has("keypadKeys"))
            AdminLoginCodeService.Alphabet
        }

        val other = call(request("POST", approval, otherOwner, mapOf("code" to code)))
        assertEquals(403, other.statusCode())
        assertEquals("admin_login_approval_denied", tree(other)["code"].asText())

        val absent = call(request("POST", approval, owner, emptyMap()))
        assertEquals(400, absent.statusCode())
        assertEquals("admin_login_code_incorrect", tree(absent)["code"].asText())
        val incorrectCode = keys.first { it != code.first() } + code.drop(1)
        val incorrect = call(request("POST", approval, owner, mapOf("code" to incorrectCode)))
        assertEquals(400, incorrect.statusCode())
        assertEquals("admin_login_code_incorrect", tree(incorrect)["code"].asText())
        assertEquals("PENDING", tree(call(request("GET", "/login-requests/$requestId")))["status"].asText())
        assertEquals(401, call(request("POST", exchange, body = exchangeBody)).statusCode())

        val manualApproval = request("POST", approval, owner, mapOf("code" to code.lowercase()))
        val approvals = List(2) { client.sendAsync(manualApproval, HttpResponse.BodyHandlers.ofString()) }.map { it.join() }
        assertEquals(listOf(200, 409), approvals.map { it.statusCode() }.sorted())
        assertEquals("APPROVED", tree(approvals.single { it.statusCode() == 200 })["status"].asText())
        assertEquals("admin_login_request_resolved", tree(approvals.single { it.statusCode() == 409 })["code"].asText())
        assertEquals(0, tree(call(request("GET", mobile, owner))).size())
        val polled = tree(call(request("GET", "/login-requests/$requestId")))
        assertEquals("APPROVED", polled["status"].asText())
        assertFalse(polled.has("exchangeToken"))
        if (compact) {
            val otherProof = tree(call(request("POST", "/login-requests", body = startBody)))["exchangeToken"].asText()
            assertEquals(401, call(request("POST", exchange, body = mapOf("code" to code))).statusCode())
            assertEquals(401, call(request("POST", exchange, body = mapOf("code" to code, "exchangeToken" to otherProof))).statusCode())
            assertEquals(401, call(request("POST", exchange, body = exchangeBody + ("code" to incorrectCode))).statusCode())
        }

        val exchanges = List(2) { index ->
            val browser = request("POST", exchange, body = exchangeBody + ("deviceId" to "approval-exchange-$scenario-$index"))
            client.sendAsync(browser, HttpResponse.BodyHandlers.ofString())
        }.map { it.join() }
        assertEquals(listOf(200, 401), exchanges.map { it.statusCode() }.sorted())
        val authenticated = tree(exchanges.single { it.statusCode() == 200 })
        assertTrue(authenticated["user"]["roles"].any { it.asText() == "SUPER_ADMIN" })
        val exchangedProfile = call(request("GET", "/me", authenticated["accessToken"].asText(), apiPrefix = "/api/auth"))
        assertEquals(200, exchangedProfile.statusCode())
        assertEquals(ownerEmail, tree(exchangedProfile)["email"].asText())
        assertEquals(AdminLoginRequestStatus.CONSUMED, requests.findById(requestId).orElseThrow().status)
        assertEquals(1, countAudit(requestId, "LOGIN_REQUEST_APPROVED"))
        assertEquals(1, countAudit(requestId, "LOGIN_REQUEST_EXCHANGED"))
        assertEquals(2, countAudit(requestId, "LOGIN_REQUEST_APPROVAL_CODE_REJECTED"))
    }

    @Test
    fun aReassignedEmailDoesNotTransferThePendingRequestToAnotherAccount() {
        val email = "phone-address-transfer@sequo.test"
        val original = user(email, RoleCode.ADMIN)
        val start = call(request("POST", "/login-requests", body = mapOf("email" to email)))
        assertEquals(200, start.statusCode())
        val started = tree(start)
        assertFalse(started.has("targetUserId"))
        val requestId = started["requestId"].asText()
        val manualApproval = mapOf("code" to started["code"].asText())
        val mobile = "/mobile/login-requests"

        original.email = "phone-address-transferred@sequo.test"
        users.saveAndFlush(original)
        val replacement = credential(user(email, RoleCode.SUPER_ADMIN))
        for (actor in listOf(credential(original), replacement)) {
            assertEquals(0, tree(call(request("GET", mobile, actor))).size())
            val denied = call(request("POST", "$mobile/$requestId/approve", actor, manualApproval))
            assertEquals(403, denied.statusCode())
            assertEquals("admin_login_approval_denied", tree(denied)["code"].asText())
        }
        val saved = requests.findById(requestId).orElseThrow()
        assertEquals(original.id, saved.targetUserId)
        assertEquals(AdminLoginRequestStatus.PENDING, saved.status)
    }

    private fun user(email: String, role: RoleCode): User = users.saveAndFlush(User(email = email, roles = mutableSetOf(role)))

    private fun credential(user: User): String = jwt.generateAccessToken(auth.accountSession(user))

    private fun countAudit(requestId: String, action: String): Int? =
        jdbc.queryForObject(
            "select count(*) from activity_journal where operation_id = ? and action = ?",
            Int::class.java, requestId, "ADMIN_AUTH $action",
        )

    private fun request(
        method: String,
        path: String,
        token: String? = null,
        body: Map<String, Any>? = null,
        apiPrefix: String = "/api/admin-auth",
    ): HttpRequest {
        val builder = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$apiPrefix$path")).timeout(Duration.ofSeconds(15))
        token?.let { builder.header("Authorization", "Bearer $it") }
        if (body != null) builder.header("Content-Type", "application/json")
        val payload = body?.let { HttpRequest.BodyPublishers.ofString(json.writeValueAsString(it)) } ?: HttpRequest.BodyPublishers.noBody()
        return builder.method(method, payload).build()
    }

    private fun call(request: HttpRequest): HttpResponse<String> = client.send(request, HttpResponse.BodyHandlers.ofString())

    private fun tree(response: HttpResponse<String>): JsonNode = json.readTree(response.body())
}
