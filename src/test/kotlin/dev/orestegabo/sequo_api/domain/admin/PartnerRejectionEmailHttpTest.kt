package dev.orestegabo.sequo_api.domain.admin

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.auth.AdminEmailTransport
import dev.orestegabo.sequo_api.domain.auth.AuthService
import dev.orestegabo.sequo_api.domain.auth.JwtService
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.User
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.verifyNoInteractions
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "spring.datasource.url=jdbc:h2:mem:partner_rejection_email;DB_CLOSE_DELAY=-1",
    "spring.flyway.enabled=true",
    "spring.jpa.hibernate.ddl-auto=validate",
    "server.address=127.0.0.1",
    "sequo.admin-auth.email.enabled=false",
    "sequo.admin-auth.email.from=partners@fixture.invalid",
])
class PartnerRejectionEmailHttpTest @Autowired constructor(
    private val users: UserRepository,
    private val auth: AuthService,
    private val jwt: JwtService,
    private val applications: PartnerApplicationRepository,
    private val emails: PartnerRejectionEmailRepository,
    private val onboarding: PartnerOnboardingService,
    private val outbox: PartnerRejectionEmailOutbox,
    private val transactions: PlatformTransactionManager,
) {
    @LocalServerPort private var port = 0
    @MockitoBean private lateinit var productionTransport: AdminEmailTransport

    private val json = ObjectMapper()
    private val http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(5)).build()

    @Test
    fun firstSuccessfulDeclineQueuesOnceAndRetryKeepsTheExactMail() {
        val manager = staff()
        val ops = staff(RoleCode.ADMIN)
        val address = "Decline-${UUID.randomUUID()}@Fixture.Invalid"
        val application = submit(email = address)
        val path = "/api/admin/web/partner-applications/${application.id}"
        val key = UUID.randomUUID().toString()
        val reason = "La zone indiquée n’est pas encore desservie. <Motif de test>"
        val body = mapOf("reason" to reason, "idempotencyKey" to key, "expectedApplicationUpdatedAt" to application.updatedAt.toString())
        assertEquals(403, call("$path/reject", ops, body).statusCode())
        assertEquals(409, call("$path/reject", manager, body + ("expectedApplicationUpdatedAt" to Instant.EPOCH.toString())).statusCode())
        assertTrue(emails.findAll().none { it.applicationId == application.id })

        val decision = result(call("$path/reject", manager, body))
        val operationId = decision["id"].asText()
        assertEquals("QUEUED", decision["rejectionEmailStatus"].asText())
        assertEquals("REJECTED", result(call(path, manager))["state"].asText())
        assertEquals(operationId, result(call("$path/reject", manager, body))["id"].asText())
        assertEquals(409, call("$path/reject", manager, body + ("reason" to "Changed reason after decline")).statusCode())
        assertEquals(1, emails.findAll().count { it.applicationId == application.id })
        verifyNoInteractions(productionTransport)

        val sends = mutableListOf<Pair<String, String>>()
        val fakeTransport = AdminEmailTransport { _, payload, idempotencyKey ->
            sends += idempotencyKey to payload
            if (sends.size == 1) throw IOException("Synthetic lost acknowledgement")
            true
        }
        val worker = PartnerRejectionEmailWorker(outbox, PartnerRejectionMailer(true, "fixture-key", "partners@fixture.invalid", fakeTransport))
        val now = Instant.now().plusSeconds(1)
        worker.deliverReady { now }
        assertEquals(1, sends.size)
        assertEquals("QUEUED", result(call("/api/admin/web/onboarding/operations/$key", manager))["operation"]["rejectionEmailStatus"].asText())
        worker.deliverReady { now.plusSeconds(59) }
        assertEquals(1, sends.size)
        worker.deliverReady { now.plusSeconds(61) }
        assertEquals(2, sends.size)
        assertTrue(sends[0] == sends[1], "The same provider key and exact payload must be reused")
        assertEquals("sequo-partner-rejection-$operationId", sends[0].first)
        val mail = json.readTree(sends[0].second)
        assertTrue(mail["to"].single().asText() == address.lowercase())
        assertTrue(mail["text"].asText().contains(reason))
        assertTrue(mail["html"].asText().contains("&lt;Motif de test&gt;"))
        assertFalse(mail["html"].asText().contains(reason))
        assertEquals("SENT", result(call("$path/reject", manager, body))["rejectionEmailStatus"].asText())
        assertEquals("SENT", result(call(path, manager))["operation"]["rejectionEmailStatus"].asText())
        assertNull(emails.findById(operationId).orElseThrow().providerPayload)
        worker.deliverReady { now.plus(Duration.ofHours(1)) }
        assertEquals(2, sends.size)
        verifyNoInteractions(productionTransport)
    }

    @Test
    fun phoneOnlyDeclineDoesNotCreateAnEmail() {
        val actor = staff()
        val application = submit(phone = "+22890123457")
        val key = UUID.randomUUID().toString()
        val path = "/api/admin/web/partner-applications/${application.id}"
        val body = mapOf("reason" to "Submitted fixture does not match the requirements", "idempotencyKey" to key,
            "expectedApplicationUpdatedAt" to application.updatedAt.toString())
        assertEquals("NO_EMAIL", result(call("$path/reject", actor, body))["rejectionEmailStatus"].asText())
        assertEquals("NO_EMAIL", result(call(path, actor))["operation"]["rejectionEmailStatus"].asText())
        assertTrue(emails.findAll().none { it.applicationId == application.id })
        verifyNoInteractions(productionTransport)
    }

    @Test
    fun rollbackDoesNotLeaveAnEmailAndExpiredClaimsRefuseLateReplay() {
        val actor = staff()
        val application = submit(email = "${UUID.randomUUID()}@fixture.invalid")
        val command = PartnerRejectRequest("This is a fictional test reason", UUID.randomUUID().toString(), application.updatedAt)
        val actorId = requireNotNull(jwt.parseAccessToken(actor)).userId
        val rolledBackId = assertNotNull(TransactionTemplate(transactions).execute { status ->
            val operation = onboarding.reject(actorId, application.id, command)
            assertEquals(PartnerRejectionEmailStatus.QUEUED, operation.rejectionEmailStatus)
            status.setRollbackOnly()
            operation.id
        })
        assertEquals(PartnerApplicationState.PENDING, applications.findById(application.id).orElseThrow().state)
        assertFalse(emails.existsById(rolledBackId))

        val operation = onboarding.reject(actorId, application.id, command)
        val now = Instant.now().plusSeconds(1)
        val first = assertNotNull(outbox.claim(operation.id, now))
        assertNull(outbox.claim(operation.id, now.plusSeconds(30)))
        val second = assertNotNull(outbox.claim(operation.id, now.plusSeconds(121)))
        assertTrue(first.leaseToken != second.leaseToken)
        assertTrue(first.payload == second.payload, "Reclaim must keep the original provider payload")
        outbox.recordResult(first, sent = true, now = now.plusSeconds(122))
        assertEquals(PartnerRejectionEmailStatus.QUEUED, outbox.status(operation.id))

        assertNull(outbox.claim(operation.id, now.plus(Duration.ofHours(24))))
        assertEquals(PartnerRejectionEmailStatus.FAILED, outbox.status(operation.id))
        assertEquals(PartnerApplicationState.REJECTED, applications.findById(application.id).orElseThrow().state)
        assertNull(emails.findById(operation.id).orElseThrow().providerPayload)
        verifyNoInteractions(productionTransport)
    }

    private fun staff(role: RoleCode = RoleCode.STAFF_MANAGER): String = jwt.generateAccessToken(auth.accountSession(
        users.saveAndFlush(User(email = "${UUID.randomUUID()}@fixture.invalid", roles = mutableSetOf(role))),
    ))

    private fun submit(email: String? = null, phone: String? = null): PartnerApplicationRecord {
        val details = mapOf("email" to email, "phoneNumber" to phone, "displayName" to "Synthetic applicant", "city" to "Lomé",
            "neighborhood" to "Tokoin", "vehicleType" to "Moto")
        val response = call("/api/partner-applications", body = mapOf("kind" to "RIDER", "details" to details,
            "acknowledged" to true, "idempotencyKey" to UUID.randomUUID().toString()))
        return applications.findById(result(response)["id"].asText()).orElseThrow()
    }

    private fun call(path: String, token: String? = null, body: Map<String, Any>? = null): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).timeout(Duration.ofSeconds(10))
        token?.let { request.header("Authorization", "Bearer $it") }
        if (body != null) request.header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun result(response: HttpResponse<String>): JsonNode {
        assertEquals(200, response.statusCode())
        return json.readTree(response.body())
    }
}
