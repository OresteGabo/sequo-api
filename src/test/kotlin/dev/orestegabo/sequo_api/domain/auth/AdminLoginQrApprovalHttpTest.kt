package dev.orestegabo.sequo_api.domain.auth

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.JdbcTemplate

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "spring.datasource.url=jdbc:h2:mem:admin_login_qr_http;DB_CLOSE_DELAY=-1",
    "spring.flyway.enabled=true",
    "spring.jpa.hibernate.ddl-auto=validate",
    "server.address=127.0.0.1",
])
class AdminLoginQrApprovalHttpTest @Autowired constructor(
    private val users: UserRepository,
    private val devices: UserDeviceRepository,
    private val requests: AdminLoginRequestRepository,
    private val auth: AuthService,
    private val adminAuth: AdminAuthService,
    private val jwt: JwtService,
    private val tokens: PasswordResetTokenService,
    private val limiter: AuthRateLimiter,
    private val jdbc: JdbcTemplate,
) {
    @LocalServerPort private var port = 0
    private val json = ObjectMapper()
    private val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(5)).build()

    @BeforeEach
    fun resetRateLimits() = limiter.resetForTests()

    @Test
    fun qrPreviewAndApprovalUseOneProofAndBrowserExchangeKeepsItsOwnProof() {
        val owner = user("owner")
        val app = session(owner)
        val start = start(requireNotNull(owner.email))
        val pending = get("/api/admin-auth/mobile/login-requests", app)
        assertEquals(200, pending.statusCode())
        val entry = tree(pending).single { it["requestId"].asText() == start.id }
        assertTrue(entry["qrAvailable"].asBoolean())
        assertTrue(entry["keypadKeys"].isTextual)
        val stored = requests.findById(start.id).orElseThrow()
        assertTrue(stored.qrApprovalTokenHash == tokens.hash(start.token))
        assertTrue(stored.browserExchangeTokenHash == tokens.hash(start.exchangeToken))
        assertTrue(start.token != start.exchangeToken)

        val preview = post(PREVIEW, app, mapOf("token" to start.token))
        assertEquals(200, preview.statusCode())
        assertNoStore(preview)
        val summary = tree(preview)
        assertEquals(start.id, summary["requestId"].asText())
        assertEquals("Fixture browser", summary["deviceLabel"].asText())
        assertTrue(summary["qrAvailable"].asBoolean())
        assertFalse(summary.has("keypadKeys"))
        assertFalse(summary.has("qrMatrix"))
        for (secret in listOf(start.token, start.code, start.exchangeToken, requireNotNull(owner.email))) {
            assertFalse(preview.body().contains(secret))
        }
        assertEquals(AdminLoginRequestStatus.PENDING, requests.findById(start.id).orElseThrow().status)
        assertEquals(401, exchange(start, start.exchangeToken).statusCode())

        val approved = post(APPROVE, app, mapOf("token" to start.token))
        assertEquals(200, approved.statusCode())
        assertNoStore(approved)
        assertEquals("APPROVED", tree(approved)["status"].asText())
        assertNull(requests.findById(start.id).orElseThrow().qrApprovalTokenHash)
        assertDenied(post(PREVIEW, app, mapOf("token" to start.token)))
        assertDenied(post(APPROVE, app, mapOf("token" to start.token)))
        assertEquals(401, exchange(start, null).statusCode())
        assertEquals(401, exchange(start, start.token).statusCode())
        assertEquals(401, exchange(start, start.exchangeToken, "000-000").statusCode())

        val response = exchange(start, start.exchangeToken)
        assertEquals(200, response.statusCode())
        assertNoStore(response)
        val session = assertNotNull(jwt.parseAccessToken(tree(response)["accessToken"].asText()))
        assertEquals(owner.id, session.userId)
        assertEquals(AppSource.SEQUO_ADMIN, devices.findById(requireNotNull(session.sessionId)).orElseThrow().appSource)
        assertEquals(AdminLoginRequestStatus.CONSUMED, requests.findById(start.id).orElseThrow().status)
        assertEquals(401, exchange(start, start.exchangeToken).statusCode())
        assertEquals(1, countApprovals(start.id))
    }

    @Test
    fun browserAndUnboundSessionsCannotUseQrProofNorDoesItIdentifyAnotherAccount() {
        val owner = user("target")
        val anotherOwner = user("other-owner")
        val start = start(requireNotNull(owner.email))
        val token = mapOf("token" to start.token)
        val deniedForOther = post(PREVIEW, session(anotherOwner), token)
        assertDenied(deniedForOther)
        assertEquals(401, post(APPROVE, body = token).statusCode())

        val adminBrowser = session(owner, AppSource.SEQUO_ADMIN)
        val hub = session(owner, AppSource.SEQUO_HUB)
        val withoutDevice = jwt.generateAccessToken(auth.accountSession(owner))
        val forbidden = listOf(
            post(PREVIEW, adminBrowser, token + ("appSource" to "SEQUO_APP")),
            post(APPROVE, hub, token),
            post(APPROVE, withoutDevice, token),
            post(PREVIEW, session(owner), mapOf("token" to tokens.generate().rawToken)),
            post(APPROVE, session(owner), mapOf("token" to "SQ1.${start.token}")),
        )
        for (response in forbidden) {
            assertDenied(response)
            assertEquals(tree(deniedForOther)["message"].asText(), tree(response)["message"].asText())
        }
        assertEquals(AdminLoginRequestStatus.PENDING, requests.findById(start.id).orElseThrow().status)
    }

    @Test
    fun sameDeviceApprovalStillRequiresCurrentEmailAndRole() {
        val owner = user("current-identity")
        val app = session(owner)
        val email = requireNotNull(owner.email)
        val start = start(email)
        val token = mapOf("token" to start.token)
        owner.email = "changed-identity@sequo.test"
        users.saveAndFlush(owner)
        assertDenied(post(PREVIEW, app, token))
        assertDenied(post(APPROVE, app, token))

        val updated = users.findById(requireNotNull(owner.id)).orElseThrow()
        updated.email = email
        updated.roles.clear()
        updated.roles.add(RoleCode.CUSTOMER)
        users.saveAndFlush(updated)
        assertDenied(post(APPROVE, app, token))
        assertEquals(AdminLoginRequestStatus.PENDING, requests.findById(start.id).orElseThrow().status)
    }

    @Test
    fun expiredAndRevokedSessionsCannotApproveAndExpiredQrLooksUnavailable() {
        val owner = user("expiry")
        val email = requireNotNull(owner.email)
        val expired = adminAuth.createLoginRequest(email, null, null,
            now = Instant.now().minus(Duration.ofHours(1)), compactKeypad = true, qrApproval = true)
        val app = session(owner)
        val expiredToken = mapOf("token" to decode(assertNotNull(expired.qrMatrix)).removePrefix("SQ1."))
        assertDenied(post(PREVIEW, app, expiredToken))
        assertDenied(post(APPROVE, app, expiredToken))
        assertEquals(0, countApprovals(expired.requestId))

        val sessionId = requireNotNull(jwt.parseAccessToken(app)?.sessionId)
        val start = start(email)
        val token = mapOf("token" to start.token)
        jdbc.update("update user_devices set revoked_at = current_timestamp where id = ?", sessionId)
        assertEquals(401, post(APPROVE, app, token).statusCode())
        val expiredDevice = session(owner)
        val expiredSessionId = requireNotNull(jwt.parseAccessToken(expiredDevice)?.sessionId)
        jdbc.update("update user_devices set expires_at = dateadd('SECOND', -1, current_timestamp) where id = ?", expiredSessionId)
        assertEquals(401, post(PREVIEW, expiredDevice, token).statusCode())
        assertEquals(AdminLoginRequestStatus.PENDING, requests.findById(start.id).orElseThrow().status)
    }

    @Test
    fun approvalSerializesConcurrentScansAndEmitsOneAuditEvent() {
        val owner = user("concurrent")
        val start = start(requireNotNull(owner.email))
        val request = request(APPROVE, session(owner), mapOf("token" to start.token))
        val responses = List(2) { client.sendAsync(request, HttpResponse.BodyHandlers.ofString()) }
            .map { it.get(20, TimeUnit.SECONDS) }

        assertEquals(listOf(200, 403), responses.map { it.statusCode() }.sorted())
        assertEquals(1, countApprovals(start.id))
    }

    @Test
    fun qrIsOptInAndRateLimitedSeparatelyFromBrowserExchange() {
        val owner = user("opt-in")
        val email = requireNotNull(owner.email)
        for (body in listOf(
            mapOf("email" to email),
            mapOf("email" to email, "compactKeypad" to true),
            mapOf("email" to email, "qrApproval" to true),
        )) {
            val response = post(START, body = body)
            assertEquals(200, response.statusCode())
            assertFalse(tree(response).has("qrMatrix"))
        }

        val start = start("unknown-admin-qr@sequo.test")
        val app = session(owner)
        val token = mapOf("token" to start.token)
        repeat(8) { assertDenied(post(PREVIEW, app, token)) }
        val rateLimited = post(APPROVE, app, token)
        assertEquals(429, rateLimited.statusCode())
        assertNoStore(rateLimited)
        assertTrue(rateLimited.headers().firstValue("Retry-After").isPresent)
        assertEquals(401, exchange(start, start.exchangeToken).statusCode())
    }

    private fun user(name: String): User =
        users.saveAndFlush(User(email = "qr-$name@sequo.test", roles = mutableSetOf(RoleCode.SUPER_ADMIN)))

    private fun session(owner: User, source: AppSource = AppSource.SEQUO_APP): String {
        val device = DeviceBinding("qr-fixture-${UUID.randomUUID()}", source, null)
        return assertNotNull(auth.issueTokensForExistingUser(requireNotNull(owner.id), owner.provider, device)).accessToken
    }

    private class Start(val id: String, val code: String, val exchangeToken: String, val token: String)

    private fun start(email: String): Start {
        val response = post(START, body = mapOf(
            "email" to email, "deviceLabel" to "Fixture browser", "compactKeypad" to true, "qrApproval" to true,
        ))
        assertEquals(200, response.statusCode())
        assertNoStore(response)
        val data = tree(response)
        val payload = decode(data["qrMatrix"].map(JsonNode::asText))
        assertTrue(Regex("SQ1\\.[A-Za-z0-9_-]{43}").matches(payload))
        assertFalse(response.body().contains(payload))
        return Start(data["requestId"].asText(), data["code"].asText(), data["exchangeToken"].asText(), payload.removePrefix("SQ1."))
    }

    private fun decode(matrix: List<String>): String {
        assertTrue(matrix.size in 29..65 && matrix.all { row -> row.length == matrix.size && row.all { it == '0' || it == '1' } })
        assertTrue(matrix.take(4).plus(matrix.takeLast(4)).all { row -> row.all { it == '0' } })
        assertTrue(matrix.all { row -> row.take(4).plus(row.takeLast(4)).all { it == '0' } })
        val scale = 4
        val size = matrix.size * scale
        val pixels = IntArray(size * size) { offset ->
            if (matrix[offset / size / scale][offset % size / scale] == '1') 0 else 0xffffff
        }
        return QRCodeReader().decode(BinaryBitmap(HybridBinarizer(RGBLuminanceSource(size, size, pixels)))).text
    }

    private fun exchange(start: Start, exchangeToken: String?, code: String = start.code) =
        post("$START/${start.id}/exchange", body = buildMap {
            put("code", code)
            if (exchangeToken != null) put("exchangeToken", exchangeToken)
        })

    private fun countApprovals(requestId: String): Int? = jdbc.queryForObject(
        "select count(*) from activity_journal where operation_id = ? and action = ?",
        Int::class.java, requestId, "ADMIN_AUTH LOGIN_REQUEST_APPROVED",
    )

    private fun assertDenied(response: HttpResponse<String>) {
        assertEquals(403, response.statusCode())
        assertEquals("admin_login_qr_denied", tree(response)["code"].asText())
        assertNoStore(response)
    }

    private fun assertNoStore(response: HttpResponse<String>) {
        assertTrue(response.headers().firstValue("Cache-Control").orElse("").contains("no-store"))
    }

    private fun request(path: String, access: String?, body: Map<String, Any>): HttpRequest =
        HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).timeout(Duration.ofSeconds(15))
            .header("Content-Type", "application/json")
            .apply { access?.let { header("Authorization", "Bearer $it") } }
            .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build()

    private fun post(path: String, access: String? = null, body: Map<String, Any> = emptyMap()): HttpResponse<String> =
        client.send(request(path, access, body), HttpResponse.BodyHandlers.ofString())

    private fun get(path: String, access: String): HttpResponse<String> = client.send(
        HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).timeout(Duration.ofSeconds(15))
            .header("Authorization", "Bearer $access").GET().build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    private fun tree(response: HttpResponse<String>): JsonNode = json.readTree(response.body())

    private companion object {
        const val START = "/api/admin-auth/login-requests"
        const val PREVIEW = "/api/admin-auth/mobile/login-requests/qr/preview"
        const val APPROVE = "/api/admin-auth/mobile/login-requests/qr/approve"
    }
}
