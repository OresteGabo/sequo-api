package dev.orestegabo.sequo_api.domain.admin

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo.reference.PublicReferenceKind
import dev.orestegabo.sequo_api.domain.auth.*
import dev.orestegabo.sequo_api.domain.auth.AdminAuthAuditEventType.*
import dev.orestegabo.sequo_api.domain.reference.PublicReferenceRegistry
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.http.ResponseEntity
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.bind.annotation.*
import java.net.URI
import java.net.http.*
import java.time.Instant
import java.util.UUID
import kotlin.test.*

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "spring.datasource.url=jdbc:h2:mem:activity_journal;DB_CLOSE_DELAY=-1",
])
@Import(ActivityJournalHttpTest.Fixture::class)
class ActivityJournalHttpTest @Autowired constructor(
    private val users: UserRepository, private val auth: AuthService, private val jwt: JwtService,
    private val records: ActivityJournalRepository, private val writer: ActivityJournalWriter,
    private val transactions: PlatformTransactionManager, private val authAudit: AdminAuthAuditService,
    private val references: PublicReferenceRegistry,
) {
    @LocalServerPort private var port = 0
    private val client = HttpClient.newHttpClient()
    private val json = ObjectMapper()

    @Test fun authenticatedMutationsRecordActorTargetAndOutcomeWithoutSecrets() {
        val user = user(RoleCode.ADMIN)
        val target = UUID.randomUUID().toString()
        val token = token(user)
        assertEquals(200, call("/api/activity-fixture/$target?password=QUERY_SECRET", token, "POST", "{\"code\":\"BODY_SECRET\"}").statusCode())
        val entries = records.findAll().filter { it.actorUserId == user.id }
        assertEquals(setOf("STARTED", "HTTP_SUCCEEDED"), entries.map { it.phase }.toSet())
        assertEquals(1, entries.map { it.operationId }.distinct().size)
        assertTrue(entries.all { it.action == "POST /api/activity-fixture/{userId}" && it.targetReference == "userId=$target" })
        assertTrue(entries.all { it.actorRoles.contains("ADMIN") })
        val history = call("/api/admin/web/activity?actorUserId=${user.id}", token)
        assertEquals(200, history.statusCode())
        assertTrue(history.headers().firstValue("cache-control").orElse("").contains("no-store"))
        assertEquals(2, json.readTree(history.body()).size())
        val operation = entries.first().operationId
        assertEquals(2, json.readTree(call("/api/admin/web/activity?operationId=$operation&since=2000-01-01T00:00:00Z&until=2100-01-01T00:00:00Z", token).body()).size())
        assertEquals(2, json.readTree(call("/api/admin/web/activity?targetReference=userId%3D$target", token).body()).size())
        assertEquals(0, json.readTree(call("/api/admin/web/activity?operationId=$operation&page=1", token).body()).size())
        assertEquals(400, call("/api/admin/web/activity?actorUserId=not%20an%20id", token).statusCode())
        assertEquals(400, call("/api/admin/web/activity?targetReference=${"x".repeat(1001)}", token).statusCode())
        assertFalse(history.body().contains("SECRET"))
        assertFalse(history.body().contains(token))
        // Reads do not create noise in the mutation history.
        assertEquals(2, records.findAll().count { it.actorUserId == user.id })
    }

    @Test fun rejectedMutationsAreNotPresentedAsSuccessfulChangesAndHistoryIsAdminOnly() {
        val user = user(RoleCode.CUSTOMER)
        val token = token(user)
        assertEquals(403, call("/api/activity-fixture/denied/reject", token, "DELETE").statusCode())
        val entries = records.findAll().filter { it.actorUserId == user.id }
        assertEquals(setOf("STARTED", "HTTP_FAILED"), entries.map { it.phase }.toSet())
        assertEquals(403, entries.single { it.phase == "HTTP_FAILED" }.httpStatus)
        assertEquals(403, call("/api/admin/web/activity", token).statusCode())
        assertTrue(call("/api/admin/web/activity", null).statusCode() in setOf(401, 403))
        assertEquals(400, call("/api/admin/web/activity?limit=101", token(user(RoleCode.SUPER_ADMIN))).statusCode())
    }

    @Test fun operationalHistorySkipsReferenceLookupsBeforePaginationWhileRawHistoryRetainsThem() {
        val actor = user(RoleCode.ADMIN)
        val actorId = assertNotNull(actor.id)
        val token = token(actor)
        val reference = references.reference(PublicReferenceKind.USER, actorId)
        assertEquals(200, call("/api/activity-fixture/$actorId", token, "POST").statusCode())
        assertEquals(200, call("/api/references/resolve", token, "POST", """{"kind":"USER","reference":"$reference"}""").statusCode())

        val history = "/api/admin/web/activity?actorUserId=$actorId"
        val raw = call(history, token)
        assertEquals(200, raw.statusCode())
        val lookup = json.readTree(raw.body()).filter { it.path("action").asText() == "POST /api/references/resolve" }
        assertEquals(2, lookup.size)
        assertEquals(setOf("STARTED", "HTTP_SUCCEEDED"), lookup.map { it.path("phase").asText() }.toSet())
        assertEquals(200, lookup.single { it.path("phase").asText() == "HTTP_SUCCEEDED" }.path("httpStatus").asInt())

        val operational = "$history&operationalOnly=true&limit=1"
        val phases = (0..1).map { page ->
            val response = call("$operational&page=$page", token)
            assertEquals(200, response.statusCode())
            val row = json.readTree(response.body()).single()
            assertEquals("POST /api/activity-fixture/{userId}", row.path("action").asText())
            row.path("phase").asText()
        }
        assertEquals(setOf("STARTED", "HTTP_SUCCEEDED"), phases.toSet())
        assertTrue(json.readTree(call("$operational&page=2", token).body()).isEmpty)
    }

    @Test fun operationalHistoryShowsOneCompletedQrSignInBeforePagination() {
        val actor = user(RoleCode.ADMIN)
        val actorId = assertNotNull(actor.id)
        val token = token(actor)
        val requestedAt = Instant.parse("2030-01-01T10:00:00Z")
        val exchangedAt = requestedAt.plusSeconds(5)
        val requestId = UUID.randomUUID().toString()
        recordAuth(LOGIN_REQUEST_CREATED, requestId, requestedAt)
        recordTransport("POST /api/admin-auth/mobile/login-requests/qr/preview", actorId, requestedAt.plusSeconds(1), 200)
        recordTransport("POST /api/admin-auth/mobile/login-requests/qr/approve", actorId, requestedAt.plusSeconds(3), 200)
        recordAuth(LOGIN_REQUEST_APPROVED, requestId, requestedAt.plusSeconds(3), actorId)
        recordAuth(LOGIN_REQUEST_EXCHANGED, requestId, exchangedAt, actorId)

        val timeFilter = "since=$requestedAt&until=${exchangedAt.plusSeconds(1)}"
        val operational = "$timeFilter&operationalOnly=true&limit=1"
        val latest = activity(operational, token).single()
        assertEquals("ADMIN_AUTH LOGIN_REQUEST_EXCHANGED", latest.path("action").asText())
        assertEquals(requestId, latest.path("operationId").asText())
        assertEquals(actorId, latest.path("actorUserId").asText())
        assertTrue(activity("$operational&page=1", token).isEmpty)
        assertEquals(7, activity(timeFilter, token).size())
        assertEquals(latest, activity("operationalOnly=true&actorUserId=$actorId&targetReference=requestId%3D$requestId", token).single())
        assertTrue(activity("operationalOnly=true&operationId=$requestId&until=$exchangedAt", token).isEmpty)
    }

    @Test fun operationalHistoryKeepsIndependentSignInsAndFailureEvidence() {
        val actor = user(RoleCode.ADMIN)
        val actorId = assertNotNull(actor.id)
        val token = token(actor)
        val now = Instant.parse("2030-01-02T10:00:00Z")
        val successfulRequest = UUID.randomUUID().toString()
        val deniedRequest = UUID.randomUUID().toString()
        recordAuth(LOGIN_REQUEST_CREATED, successfulRequest, now)
        recordAuth(LOGIN_REQUEST_CREATED, deniedRequest, now)
        recordAuth(LOGIN_REQUEST_APPROVAL_CODE_REJECTED, successfulRequest, now, actorId)
        recordAuth(LOGIN_REQUEST_EXCHANGED, successfulRequest, now.plusSeconds(2), actorId)
        recordAuth(LOGIN_REQUEST_REJECTED, deniedRequest, now.plusSeconds(2), actorId)
        recordAuth(LOGIN_REQUEST_EXPIRED, successfulRequest, now.plusSeconds(3))
        val failedTransport = recordTransport("POST /api/admin-auth/mobile/login-requests/qr/approve", actorId, now, 403)
        val incompleteTransport = recordTransport("POST /api/admin-auth/mobile/login-requests/qr/approve", actorId, now, null)

        val rows = activity("operationalOnly=true&since=$now&until=${now.plusSeconds(4)}", token)
        assertEquals(5, rows.size())
        val domainActions = rows.filter { it.path("phase").asText() == "AUTH_EVENT" }
            .associate { it.path("action").asText() to it.path("operationId").asText() }
        assertEquals(mapOf(
            "ADMIN_AUTH LOGIN_REQUEST_EXCHANGED" to successfulRequest,
            "ADMIN_AUTH LOGIN_REQUEST_APPROVAL_CODE_REJECTED" to successfulRequest,
            "ADMIN_AUTH LOGIN_REQUEST_REJECTED" to deniedRequest,
        ), domainActions)
        assertEquals("HTTP_FAILED", rows.single { it.path("operationId").asText() == failedTransport }.path("phase").asText())
        assertEquals("STARTED", rows.single { it.path("operationId").asText() == incompleteTransport }.path("phase").asText())
    }

    @Test fun operationalHistorySummarizesEmailSignInAndRetainsAFailedDelivery() {
        val actor = user(RoleCode.ADMIN)
        val actorId = assertNotNull(actor.id)
        val token = token(actor)
        val now = Instant.parse("2030-01-03T10:00:00Z")
        val verifiedRequest = UUID.randomUUID().toString()
        val failedRequest = UUID.randomUUID().toString()
        recordAuth(EMAIL_OTP_REQUESTED, verifiedRequest, now, actorId)
        recordAuth(EMAIL_OTP_REQUESTED, failedRequest, now, actorId)
        recordAuth(EMAIL_OTP_VERIFIED, verifiedRequest, now.plusSeconds(1), actorId)
        recordAuth(EMAIL_OTP_DELIVERY_FAILED, failedRequest, now.plusSeconds(1), actorId)

        val rows = activity("operationalOnly=true&actorUserId=$actorId&since=$now", token)
        assertEquals(2, rows.size())
        assertEquals(mapOf(
            verifiedRequest to "ADMIN_AUTH EMAIL_OTP_VERIFIED",
            failedRequest to "ADMIN_AUTH EMAIL_OTP_DELIVERY_FAILED",
        ), rows.associate { it.path("operationId").asText() to it.path("action").asText() })
    }

    @Test fun accountHistoryFiltersAndDeduplicatesBeforePaginationWithoutInternalIdentifiers() {
        val actor = user(RoleCode.ADMIN)
        val actorId = assertNotNull(actor.id)
        val actorReference = references.reference(PublicReferenceKind.USER, actorId)
        val token = token(actor)
        val now = Instant.parse("2030-01-04T10:00:00Z")
        val create = "POST /api/admin/web/directory/accounts"
        val access = "PUT /api/admin/web/users/{userId}/access"
        val membership = "PUT /api/admin/web/merchant-memberships/{merchantId}/{userId}/{roleCode}"
        val deletion = "POST /api/admin/web/account-deletion-requests/{id}/review"
        recordTransport(create, actorId, now, 200)
        recordTransport(access, actorId, now.plusSeconds(1), 403)
        recordTransport(membership, actorId, now.plusSeconds(2), null)
        recordTransport(deletion, actorId, now.plusSeconds(3), 200)

        val signIn = UUID.randomUUID().toString()
        recordAuth(LOGIN_REQUEST_CREATED, signIn, now.plusSeconds(4), actorId)
        recordAuth(LOGIN_REQUEST_EXCHANGED, signIn, now.plusSeconds(5), actorId)
        recordTransport("PATCH /api/admin/web/directory/{kind}/{id}", actorId, now.plusSeconds(6), 200)
        recordTransport("POST /api/references/resolve", actorId, now.plusSeconds(7), 200)

        val filter = "actorUserId=$actorId&since=$now&until=${now.plusSeconds(8)}"
        val account = "$filter&accountOnly=true&operationalOnly=true&limit=1"
        val rows = (0..4).map { activity("$account&page=$it", token).single() }
        assertEquals(listOf(
            "ADMIN_AUTH LOGIN_REQUEST_EXCHANGED" to "AUTH_EVENT",
            deletion to "HTTP_SUCCEEDED",
            membership to "STARTED",
            access to "HTTP_FAILED",
            create to "HTTP_SUCCEEDED",
        ), rows.map { it.path("action").asText() to it.path("phase").asText() })
        assertTrue(activity("$account&page=5", token).isEmpty)
        rows.forEach { row ->
            assertEquals(actorReference, row.path("actorReference").asText())
            assertTrue(row.path("actorRecorded").asBoolean())
            assertFalse(row.has("actorUserId"))
            assertFalse(row.has("targetReference"))
            assertFalse(row.has("operationId"))
        }
        assertEquals(13, activity(filter, token).size())
        assertEquals(403, call("/api/admin/web/activity?$account", token(user(RoleCode.CUSTOMER))).statusCode())
    }

    @Test fun accountProfileEditsHaveAnExactActivityType() {
        val owner = user(RoleCode.SUPER_ADMIN)
        val account = user(RoleCode.CUSTOMER)
        val token = token(owner)
        val input = """
            {"name":"Fixture account renamed","expectedUpdatedAt":"${account.updatedAt}","reason":"Fixture profile edit",
             "idempotencyKey":"${UUID.randomUUID()}"}
        """.trimIndent()
        val response = call("/api/admin/web/directory/accounts/${account.id}", token, "PATCH", input)
        assertEquals(200, response.statusCode(), response.body())
        val row = activity("actorUserId=${owner.id}&accountOnly=true", token).single()
        assertEquals(ACCOUNT_PROFILE_ACTIVITY, row.path("action").asText())
        assertEquals("HTTP_SUCCEEDED", row.path("phase").asText())
        assertFalse(row.toString().contains("Fixture account renamed"))
    }

    @Test fun auditSurvivesBusinessRollbackAndAuthEventsArePersisted() {
        val operation = UUID.randomUUID().toString()
        assertFailsWith<IllegalStateException> {
            TransactionTemplate(transactions).executeWithoutResult {
                writer.append(ActivityJournalRecord(operationId = operation, phase = "STARTED", actorUserId = "durable-actor", action = "TEST"))
                error("business rollback")
            }
        }
        assertEquals(1, records.findAll().count { it.operationId == operation })
        authAudit.record(AdminAuthAuditEvent(AdminAuthAuditEventType.EMAIL_OTP_VERIFIED, userId = "auth-actor", requestId = operation))
        assertTrue(records.findAll().any { it.operationId == operation && it.phase == "AUTH_EVENT" && it.actorUserId == "auth-actor" })
    }

    private fun recordAuth(type: AdminAuthAuditEventType, requestId: String, at: Instant, actorId: String? = null) {
        authAudit.record(AdminAuthAuditEvent(type, occurredAt = at, userId = actorId, requestId = requestId))
    }

    private fun recordTransport(action: String, actorId: String, at: Instant, status: Int?): String {
        val operationId = UUID.randomUUID().toString()
        writer.append(ActivityJournalRecord(operationId = operationId, phase = "STARTED", actorUserId = actorId,
            actorRoles = "ROLE_ADMIN", action = action, createdAt = at))
        if (status != null) {
            val phase = if (status in 200..299) "HTTP_SUCCEEDED" else "HTTP_FAILED"
            writer.append(ActivityJournalRecord(operationId = operationId, phase = phase, actorUserId = actorId,
                actorRoles = "ROLE_ADMIN", action = action, httpStatus = status, createdAt = at.plusMillis(1)))
        }
        return operationId
    }

    private fun activity(query: String, token: String): JsonNode {
        val response = call("/api/admin/web/activity?$query", token)
        assertEquals(200, response.statusCode(), response.body())
        return json.readTree(response.body())
    }

    private fun user(role: RoleCode) = users.saveAndFlush(User(email = "${UUID.randomUUID()}@fixture.invalid", name = "Audit fixture", roles = mutableSetOf(role)))
    private fun token(user: User) = jwt.generateAccessToken(auth.accountSession(user))
    private fun call(path: String, token: String?, method: String = "GET", body: String? = null): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
        if (token != null) request.header("Authorization", "Bearer $token")
        if (body != null) request.header("Content-Type", "application/json")
        return client.send(request.method(method, body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString())
    }
    @TestConfiguration class Fixture { @Bean fun fixtureController() = FixtureController() }
    @RestController class FixtureController {
        @PostMapping("/api/activity-fixture/{userId}") fun success() = ResponseEntity.ok().build<Void>()
        @DeleteMapping("/api/activity-fixture/{userId}/reject") fun rejected() = ResponseEntity.status(403).build<Void>()
    }
}
