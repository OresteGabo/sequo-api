package dev.orestegabo.sequo_api.domain.admin

import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.auth.AuthService
import dev.orestegabo.sequo_api.domain.auth.JwtService
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.User
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import dev.orestegabo.sequo_api.domain.hub.AccountDeletionRequestRepository
import dev.orestegabo.sequo_api.domain.hub.AccountDeletionReviewRepository
import dev.orestegabo.sequo_api.domain.party.RelayPointRecord
import dev.orestegabo.sequo_api.domain.relay.RelayPointRepository
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID
import java.util.concurrent.CompletableFuture
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "spring.datasource.url=jdbc:h2:mem:account_deletion_review;DB_CLOSE_DELAY=-1",
])
class AdminAccountDeletionHttpTest @Autowired constructor(
    private val users: UserRepository,
    private val requests: AccountDeletionRequestRepository,
    private val reviews: AccountDeletionReviewRepository,
    private val relayPoints: RelayPointRepository,
    private val auth: AuthService,
    private val jwt: JwtService,
) {
    @LocalServerPort private var port = 0
    private val http = HttpClient.newHttpClient()
    private val json = ObjectMapper()

    @BeforeEach
    fun reset() {
        reviews.deleteAll()
        requests.deleteAll()
        relayPoints.deleteAll()
        users.deleteAll()
    }

    @Test
    fun lastOwnerCanRequestDeletionAndAnotherOwnerCompletesTheHandover() {
        val requester = user(RoleCode.SUPER_ADMIN)
        val originalCredential = token(requester)
        val receipt = submit(originalCredential)
        val id = receipt["id"].asText()
        assertTrue(receipt["accessRevocationDeferred"].asBoolean())
        assertEquals(200, call("auth/me", originalCredential).statusCode())
        assertEquals(id, submit(originalCredential)["id"].asText())
        assertEquals(409, review(id, originalCredential, "REQUESTED", "APPROVED").statusCode())

        val reviewer = user(RoleCode.SUPER_ADMIN)
        val reviewerCredential = token(reviewer)
        assertEquals(403, review(id, token(user(RoleCode.STAFF_MANAGER)), "REQUESTED", "UNDER_REVIEW").statusCode())
        val reviewInput = reviewInput("REQUESTED", "UNDER_REVIEW")
        val firstReview = call("admin/web/account-deletion-requests/$id/review", reviewerCredential, reviewInput)
        assertEquals(200, firstReview.statusCode(), firstReview.body())
        assertEquals(200, call("admin/web/account-deletion-requests/$id/review", reviewerCredential, reviewInput).statusCode())
        assertEquals(1, reviews.count())

        val approved = review(id, reviewerCredential, "UNDER_REVIEW", "APPROVED")
        assertEquals(200, approved.statusCode(), approved.body())
        assertFalse(tree(approved)["accessRevocationDeferred"].asBoolean())
        assertTrue(call("auth/me", originalCredential).statusCode() in setOf(401, 403))
        assertEquals(200, call("auth/me", reviewerCredential).statusCode())
        assertEquals(400, review(id, reviewerCredential, "APPROVED", "COMPLETED").statusCode())

        val completed = review(id, reviewerCredential, "APPROVED", "COMPLETED", "privacy-case-427")
        assertEquals(200, completed.statusCode(), completed.body())
        val history = tree(completed)["reviewHistory"]
        assertEquals(listOf("UNDER_REVIEW", "APPROVED", "COMPLETED"), history.map { it["status"].asText() })
        assertEquals("privacy-case-427", history.last()["completionEvidence"].asText())
        assertEquals(reviewer.id, history.last()["actorUserId"].asText())
        assertEquals(0, tree(call("admin/web/account-deletion-requests/$id", token(user(RoleCode.ADMIN))))["reviewHistory"].size())
        val filter = "admin/web/account-deletion-requests?status=COMPLETED&limit=1"
        assertEquals(id, tree(call(filter, reviewerCredential)).first()["id"].asText())
        assertEquals(0, tree(call("$filter&page=1", reviewerCredential)).size())
    }

    @Test
    fun hubOperatorKeepsAccessUntilReassignedAndCustomerIntakeStillRevokesImmediately() {
        val reviewer = token(user(RoleCode.SUPER_ADMIN))
        val operator = user(RoleCode.RELAY_PARTNER)
        val operatorCredential = token(operator)
        val relay = relayPoints.saveAndFlush(RelayPointRecord(UUID.randomUUID().toString(), name = "Handoff hub", operatorUserId = operator.id))
        val receipt = submit(operatorCredential)
        val id = receipt["id"].asText()
        assertTrue(receipt["accessRevocationDeferred"].asBoolean())
        assertEquals(200, call("auth/me", operatorCredential).statusCode())
        val blocked = review(id, reviewer, "REQUESTED", "APPROVED")
        assertEquals(409, blocked.statusCode(), blocked.body())
        assertTrue(blocked.body().contains("relay_operator_unbind_required"))

        val replacement = user(RoleCode.RELAY_PARTNER)
        val revision = tree(call("admin/web/relay-sites/${relay.id}", reviewer))["site"]["updatedAt"].asText()
        val assignment = call("admin/web/relay-sites/${relay.id}/operator", reviewer, mapOf(
            "operatorUserId" to replacement.id, "expectedUpdatedAt" to revision,
            "reason" to "Confirmed operator handoff", "idempotencyKey" to UUID.randomUUID().toString(),
        ), "PUT")
        assertEquals(200, assignment.statusCode(), assignment.body())
        assertEquals(200, review(id, reviewer, "REQUESTED", "APPROVED").statusCode())
        assertTrue(call("auth/me", operatorCredential).statusCode() in setOf(401, 403))

        val customer = token(user(RoleCode.CUSTOMER))
        val customerReceipt = submit(customer)
        assertFalse(customerReceipt["accessRevocationDeferred"].asBoolean())
        assertTrue(call("auth/me", customer).statusCode() in setOf(401, 403))
        assertEquals(200, review(customerReceipt["id"].asText(), reviewer, "REQUESTED", "REJECTED").statusCode())
    }

    @Test
    fun concurrentOwnerDeletionRequestsLeaveAnActiveOwnerAvailable() {
        val credentials = List(2) { token(user(RoleCode.SUPER_ADMIN)) }
        val receipts = credentials.map { credential -> CompletableFuture.supplyAsync { submit(credential) } }
            .map { it.join() }
        assertEquals(1, receipts.count { it["accessRevocationDeferred"].asBoolean() })
        assertEquals(1, credentials.count { call("auth/me", it).statusCode() == 200 })
    }

    private fun user(role: RoleCode): User =
        users.saveAndFlush(User(email = "${UUID.randomUUID()}@fixture.invalid", roles = mutableSetOf(role)))

    private fun token(user: User): String = jwt.generateAccessToken(auth.accountSession(user))

    private fun submit(credential: String) =
        call("account/deletion-requests", credential, mapOf("confirmation" to "DELETE_MY_ACCOUNT"))
            .also { assertEquals(200, it.statusCode(), it.body()) }.let(::tree)

    private fun review(id: String, credential: String, expected: String, status: String, evidence: String? = null) =
        call("admin/web/account-deletion-requests/$id/review", credential, reviewInput(expected, status, evidence))

    private fun reviewInput(expected: String, status: String, evidence: String? = null) = mapOf(
        "expectedStatus" to expected, "status" to status, "reason" to "Reviewed request with Sequo support",
        "idempotencyKey" to UUID.randomUUID().toString(), "completionEvidence" to evidence,
    )

    private fun call(path: String, credential: String, body: Any? = null, method: String = if (body == null) "GET" else "POST"): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/$path"))
            .header("Authorization", "Bearer $credential")
        if (body != null) request.header("Content-Type", "application/json")
        request.method(method, body?.let { HttpRequest.BodyPublishers.ofString(json.writeValueAsString(it)) } ?: HttpRequest.BodyPublishers.noBody())
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun tree(result: HttpResponse<String>) = json.readTree(result.body())
}
