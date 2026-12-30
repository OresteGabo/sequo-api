package dev.orestegabo.sequo_api.domain.settlement

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.admin.PartnerApplicationRecord
import dev.orestegabo.sequo_api.domain.admin.PartnerApplicationRepository
import dev.orestegabo.sequo_api.domain.admin.PartnerApplicationState
import dev.orestegabo.sequo_api.domain.admin.PartnerKind
import dev.orestegabo.sequo_api.domain.admin.PartnerOnboardingOperation
import dev.orestegabo.sequo_api.domain.admin.PartnerOnboardingRepository
import dev.orestegabo.sequo_api.domain.auth.AuthProvider
import dev.orestegabo.sequo_api.domain.auth.InMemoryRateLimiter
import dev.orestegabo.sequo_api.domain.auth.JwtService
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.User
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import dev.orestegabo.sequo_api.domain.auth.UserSession
import dev.orestegabo.sequo_api.domain.party.CourierRecord
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["spring.datasource.url=jdbc:h2:mem:rider_payout_account_http;DB_CLOSE_DELAY=-1"],
)
class RiderPayoutAccountHttpTest @Autowired constructor(
    private val users: UserRepository,
    private val couriers: SettlementCourierRecordRepository,
    private val jwt: JwtService,
    private val accounts: RiderPayoutAccountService,
    private val rateLimiter: InMemoryRateLimiter,
    private val applications: PartnerApplicationRepository,
    private val onboarding: PartnerOnboardingRepository,
    private val ledger: SettlementLedgerEntryRecordRepository,
) {
    @LocalServerPort private var port = 0
    private val json = ObjectMapper()
    private val client = HttpClient.newHttpClient()

    @BeforeEach
    fun resetRequestBudget() = rateLimiter.resetForTests()

    @Test
    fun settlementsWorkspaceSharesLedgerClassificationAndRestrictsAccountStatus() {
        val workspacePath = "/api/admin/web/rider-settlements"
        val staff = actor(RoleCode.STAFF_MANAGER)
        val admin = actor(RoleCode.ADMIN)
        val rider = rider()
        val courierId = requireNotNull(rider.courierId)
        val legacy = couriers.save(CourierRecord("legacy-${UUID.randomUUID()}"))
        val earningId = UUID.randomUUID().toString()
        val at = Instant.now()
        val startingPending = read(call("GET", staff, path = workspacePath))["totals"]["pendingAccountReviews"].asInt()
        ledger.saveAllAndFlush(listOf(
            SettlementLedgerEntryRecord(earningId, SettlementLedgerAccount.CourierPayable, SettlementLedgerDirection.Credit, 1350,
                courierId = courierId, sourceType = SettlementSourceType.DeliveryMission, sourceId = earningId, description = "Fixture earning", createdAt = at),
            SettlementLedgerEntryRecord(UUID.randomUUID().toString(), SettlementLedgerAccount.Adjustment, SettlementLedgerDirection.Debit, 150,
                courierId = courierId, sourceType = SettlementSourceType.Adjustment, sourceId = earningId, description = "Fixture correction", createdAt = at),
            SettlementLedgerEntryRecord(UUID.randomUUID().toString(), SettlementLedgerAccount.Hold, SettlementLedgerDirection.Debit, 250,
                courierId = courierId, sourceType = SettlementSourceType.DeliveryMission, sourceId = earningId, description = "Fixture hold", createdAt = at),
            SettlementLedgerEntryRecord(UUID.randomUUID().toString(), SettlementLedgerAccount.CourierPayable, SettlementLedgerDirection.Debit, 100,
                courierId = courierId, sourceType = SettlementSourceType.Payout, sourceId = earningId, description = "Fixture unverified transfer", createdAt = at),
            SettlementLedgerEntryRecord(UUID.randomUUID().toString(), SettlementLedgerAccount.CourierPayable, SettlementLedgerDirection.Credit, 80,
                courierId = legacy.id, sourceType = SettlementSourceType.DeliveryMission, sourceId = legacy.id, description = "Fixture legacy earning", createdAt = at),
        ))

        val first = read(call("PUT", rider, submission()))["latestRequest"]
        accounts.decide(courierId, first["id"].asText(), staff.id, decision(first, RiderPayoutAccountDecision.APPROVE))
        read(call("PUT", rider, submission(provider = "MOOV_AFRICA", phone = "+22899000001")))

        val result = call("GET", staff, path = workspacePath)
        val snapshot = read(result)
        val row = snapshot["riders"].single { it["id"].asText() == courierId }
        val account = row["payoutAccount"]
        assertEquals("PENDING", account["latestStatus"].asText())
        assertEquals("MOOV_AFRICA", account["provider"].asText())
        assertTrue(account["hasVerifiedAccount"].asBoolean())
        assertEquals(setOf("latestStatus", "provider", "hasVerifiedAccount"), account.fieldNames().asSequence().toSet())
        assertTrue(row["publicReference"].asText().isNotBlank())
        assertEquals(1200, row["earnedTotalCfa"].asInt())
        assertEquals(850, row["availableBalanceCfa"].asInt())
        assertEquals(250, row["onHoldCfa"].asInt())
        assertEquals(100, row["unverifiedTransferCfa"].asInt())
        assertEquals(1, row["correctedEntryCount"].asInt())
        assertEquals(4, row["historyCount"].asInt())
        assertEquals(1, row["settledMissionCount"].asInt())
        assertEquals(80, snapshot["riders"].single { it["id"].asText() == legacy.id }["reviewRequiredCfa"].asInt())
        assertEquals("REVIEW_REQUIRED", read(call("GET", admin, path = "/api/admin/web/couriers/${legacy.id}/payout-history"))["entries"][0]["status"].asText())
        assertEquals(startingPending + 1, snapshot["totals"]["pendingAccountReviews"].asInt())
        for (field in listOf("availableBalanceCfa", "earnedTotalCfa", "reviewRequiredCfa", "unverifiedTransferCfa", "onHoldCfa")) {
            assertEquals(snapshot["riders"].sumOf { it[field].asLong() }, snapshot["totals"][field].asLong(), field)
        }
        assertFalse(result.body().contains("+228"))
        assertFalse(result.body().contains("Amivi d’Almeida"))
        assertFalse(result.body().contains("Fixture"))
        assertFalse(result.body().contains("legacy_reference"))

        val ordinaryAdmin = read(call("GET", admin, path = workspacePath))
        assertEquals(850, ordinaryAdmin["riders"].single { it["id"].asText() == courierId }["availableBalanceCfa"].asInt())
        assertTrue(ordinaryAdmin["riders"].all { it.path("payoutAccount").isNull })
        assertTrue(ordinaryAdmin["totals"].path("pendingAccountReviews").isNull)
        assertEquals(403, call("GET", rider, path = workspacePath).statusCode())
        assertEquals(403, call("GET", actor(RoleCode.SUPPORT_AGENT), path = workspacePath).statusCode())
    }

    @Test
    fun receivesOnlyOwnAccountAndKeepsPayoutAndContactRecordsIndependent() {
        val rider = rider()
        val other = rider()
        val customer = actor(RoleCode.CUSTOMER)
        val unlinked = actor(RoleCode.COURIER)
        assertEquals(401, call("GET").statusCode())
        assertEquals(403, call("GET", customer).statusCode())
        assertEquals(403, call("PUT", customer, submission()).statusCode())
        assertEquals(404, call("GET", unlinked).statusCode())
        assertEquals(404, call("PUT", unlinked, submission()).statusCode())

        val saved = read(call("PUT", rider, submission(phone = "+228 90-12-34-56")))
        assertTrue(saved["verifiedAccount"].isNull)
        assertEquals("PENDING", saved["latestRequest"]["status"].asText())
        assertEquals("+22890123456", saved["latestRequest"]["phoneNumber"].asText())
        assertEquals("Amivi d’Almeida", saved["latestRequest"]["accountHolderName"].asText())
        assertEquals(saved, read(call("GET", rider)))
        val foreign = read(call("GET", other, path = "$path?courierId=${rider.courierId}"))
        assertTrue(foreign["latestRequest"].isNull)
        assertTrue(foreign["verifiedAccount"].isNull)
        assertNull(accounts.adminPendingRequest(requireNotNull(other.courierId), saved["latestRequest"]["id"].asText()))

        val stored = couriers.findById(requireNotNull(rider.courierId)).orElseThrow()
        assertEquals("legacy_provider", stored.walletProvider)
        assertEquals("legacy_reference", stored.walletAccountRef)
        assertNull(users.findById(rider.id).orElseThrow().phoneNumber)
        val payout = read(call("GET", rider, path = "/api/rider/payouts/summary"))
        assertEquals("NOT_INTEGRATED", payout["transferStatus"].asText())
        assertEquals(0, payout["paidCfa"].asInt())
    }

    @Test
    fun validatesReceivingDetailsAndRejectsMismatchedReuse() {
        val rider = rider()
        for (invalid in listOf(
            submission(provider = "KKIAPAY"),
            submission(phone = "+33123456789"),
            submission(phone = "+2289012345"),
            submission(holder = "123456"),
            submission(holder = "A\nB"),
            submission(key = "short"),
        )) {
            assertEquals(400, call("PUT", rider, invalid).statusCode())
        }
        assertTrue(read(call("GET", rider))["latestRequest"].isNull)
        val key = UUID.randomUUID().toString()
        val initial = read(call("PUT", rider, submission(key = key)))
        assertEquals(initial, read(call("PUT", rider, submission(key = key, phone = "+228 90 12 34 56"))))
        assertEquals(409, call("PUT", rider, submission(key = key, phone = "+22890123457")).statusCode())
        assertEquals(initial, read(call("GET", rider)))
    }

    @Test
    fun concurrentRetryPersistsOnePendingRequest() {
        val rider = rider()
        val body = submission()
        val first = client.sendAsync(httpRequest("PUT", rider, body), HttpResponse.BodyHandlers.ofString())
        val second = client.sendAsync(httpRequest("PUT", rider, body), HttpResponse.BodyHandlers.ofString())
        assertEquals(read(first.get(15, TimeUnit.SECONDS)), read(second.get(15, TimeUnit.SECONDS)))
        assertEquals(1, accounts.adminOverview(requireNotNull(rider.courierId))?.requests?.size)
    }

    @Test
    fun verificationAndRejectionPreserveThePriorVerifiedAccountUntilReplacementIsApproved() {
        val rider = rider()
        val anotherRider = rider()
        val reviewer = actor(RoleCode.ADMIN)
        val courierId = requireNotNull(rider.courierId)
        val initialBody = submission()
        val first = read(call("PUT", rider, initialBody))["latestRequest"]
        val firstId = first["id"].asText()
        val approval = decision(first, RiderPayoutAccountDecision.APPROVE)
        val deniedSelfReview = assertFailsWith<ResponseStatusException> {
            accounts.decide(courierId, firstId, rider.id, approval)
        }
        assertEquals(HttpStatus.FORBIDDEN, deniedSelfReview.statusCode)
        assertEquals(HttpStatus.NOT_FOUND, assertFailsWith<ResponseStatusException> {
            accounts.decide(requireNotNull(anotherRider.courierId), firstId, reviewer.id, approval)
        }.statusCode)

        val approved = accounts.decide(courierId, firstId, reviewer.id, approval)
        assertEquals("+228 •••• 3456", approved.verifiedAccount?.phoneNumber)
        assertEquals(approved, accounts.decide(courierId, firstId, reviewer.id, approval))
        assertNull(accounts.adminPendingRequest(courierId, firstId))
        val afterApproval = read(call("PUT", rider, initialBody))
        assertEquals(firstId, afterApproval["latestRequest"]["id"].asText())
        assertEquals("VERIFIED", afterApproval["verifiedAccount"]["status"].asText())

        val sameAccountRecheck = read(call("PUT", rider, submission()))["latestRequest"]
        val sameAccountId = sameAccountRecheck["id"].asText()
        assertNotEquals(firstId, sameAccountId)
        assertEquals("PENDING", sameAccountRecheck["status"].asText())

        val replacement = read(call("PUT", rider, submission(provider = "MOOV_AFRICA", phone = "+22870123457")))
        val next = replacement["latestRequest"]
        val nextId = next["id"].asText()
        assertEquals(firstId, replacement["verifiedAccount"]["id"].asText())
        assertEquals("+22870123457", accounts.adminPendingRequest(courierId, nextId)?.phoneNumber)
        assertNull(accounts.adminPendingRequest(courierId, sameAccountId))
        assertEquals(HttpStatus.CONFLICT, assertFailsWith<ResponseStatusException> {
            accounts.decide(courierId, sameAccountId, reviewer.id, decision(sameAccountRecheck, RiderPayoutAccountDecision.APPROVE))
        }.statusCode)

        val reason = "The wallet holder could not be verified."
        accounts.decide(courierId, nextId, reviewer.id, decision(next, RiderPayoutAccountDecision.REJECT, reason))
        val rejected = read(call("GET", rider))
        assertEquals(firstId, rejected["verifiedAccount"]["id"].asText())
        assertEquals("REJECTED", rejected["latestRequest"]["status"].asText())
        assertEquals(reason, rejected["latestRequest"]["reason"].asText())
        val updated = read(call("PUT", rider, submission(provider = "MOOV_AFRICA", phone = "+22870123457")))["latestRequest"]
        val updatedId = updated["id"].asText()
        accounts.decide(courierId, updatedId, reviewer.id, decision(updated, RiderPayoutAccountDecision.APPROVE))
        assertEquals(updatedId, read(call("GET", rider))["verifiedAccount"]["id"].asText())
    }

    @Test
    fun staffReviewMasksTheListAndOnlyRevealsAndDecidesTheCurrentScopedRequest() {
        val rider = rider()
        val unrelated = rider()
        val staff = actor(RoleCode.STAFF_MANAGER)
        val ops = actor(RoleCode.ADMIN)
        val courierId = requireNotNull(rider.courierId)
        val application = applications.saveAndFlush(PartnerApplicationRecord(
            kind = PartnerKind.RIDER,
            submittedJson = """{"displayName":"Name at submission"}""",
            applicantUserId = rider.id,
            state = PartnerApplicationState.APPROVED,
        ))
        val enrollment = onboarding.saveAndFlush(PartnerOnboardingOperation(
            actorUserId = staff.id, applicationId = application.id, kind = PartnerKind.RIDER, action = "APPROVE",
            userId = rider.id, entityId = courierId,
            detailsJson = """{"displayName":"Name checked at enrollment"}""",
            reason = "Document inspected", idempotencyKey = UUID.randomUUID().toString(), intentHash = "fixture",
        ))
        application.operationId = enrollment.id
        applications.saveAndFlush(application)

        val first = read(call("PUT", rider, submission()))["latestRequest"]
        val reviewPath = "/api/admin/web/couriers/$courierId/payout-account"
        val requestId = first["id"].asText()
        val requestPath = "$reviewPath/requests/$requestId"
        assertEquals(403, call("GET", ops, path = reviewPath).statusCode())
        assertEquals(403, call("GET", rider, path = requestPath).statusCode())
        val overview = call("GET", staff, path = reviewPath)
        assertFalse(overview.body().contains("+22890123456"))
        val masked = read(overview)
        assertEquals(courierId, masked["courierId"].asText())
        assertEquals("Name checked at enrollment", masked["identity"]["reviewedName"].asText())
        assertEquals(application.id, masked["identity"]["approvedApplicationId"].asText())
        assertEquals("+228 •••• 3456", masked["requests"][0]["phoneNumber"].asText())
        assertEquals(404, call("GET", staff, path = "/api/admin/web/couriers/${unrelated.courierId}/payout-account/requests/$requestId").statusCode())
        val pending = read(call("GET", staff, path = requestPath))
        assertEquals(courierId, pending["courierId"].asText())
        assertEquals("+22890123456", pending["request"]["phoneNumber"].asText())

        val decisionPath = "$requestPath/decision"
        fun approval(revision: String, key: String, ownershipChecked: Boolean = true) = """{
            "decision":"APPROVE", "expectedUpdatedAt":"$revision", "idempotencyKey":"$key",
            "identityMatched":true, "walletOwnershipChecked":$ownershipChecked
        }""".trimIndent()
        val current = first["updatedAt"].asText()
        val intended = approval(current, "current-approval")
        assertEquals(403, call("POST", ops, intended, decisionPath).statusCode())
        assertEquals(400, call("POST", staff, approval(current, "missing-wallet-check", false), decisionPath).statusCode())
        assertEquals(409, call("POST", staff, approval("2026-01-01T00:00:00Z", "stale-approval"), decisionPath).statusCode())
        val approvedResponse = call("POST", staff, intended, decisionPath)
        assertFalse(approvedResponse.body().contains("+22890123456"))
        val approved = read(approvedResponse)
        assertEquals(requestId, approved["verifiedAccount"]["id"].asText())
        assertEquals("+228 •••• 3456", approved["verifiedAccount"]["phoneNumber"].asText())
        assertEquals(approved, read(call("POST", staff, intended, decisionPath)))
        assertEquals(404, call("GET", staff, path = requestPath).statusCode())
        assertEquals(requestId, read(call("GET", rider))["verifiedAccount"]["id"].asText())
    }

    private fun decision(
        request: JsonNode,
        decision: RiderPayoutAccountDecision,
        reason: String? = null,
    ) = RiderPayoutAccountReviewRequest(
        decision = decision,
        expectedUpdatedAt = Instant.parse(request["updatedAt"].asText()),
        idempotencyKey = UUID.randomUUID().toString(),
        reason = reason,
        identityMatched = decision == RiderPayoutAccountDecision.APPROVE,
        walletOwnershipChecked = decision == RiderPayoutAccountDecision.APPROVE,
    )

    private fun actor(role: RoleCode): Actor {
        val user = users.save(User(email = "payout-account-${UUID.randomUUID()}@fixture.invalid", provider = AuthProvider.EMAIL, roles = mutableSetOf(role)))
        val id = requireNotNull(user.id)
        val token = jwt.generateAccessToken(UserSession(id, user.email, user.provider, setOf(role), emptySet()))
        return Actor(id, token)
    }

    private fun rider(): Actor {
        val actor = actor(RoleCode.COURIER)
        val id = "courier-${actor.id}"
        couriers.save(CourierRecord(id, userId = actor.id, workforceType = "FREELANCER", walletProvider = "legacy_provider", walletAccountRef = "legacy_reference"))
        return actor.copy(courierId = id)
    }

    private fun submission(
        key: String = UUID.randomUUID().toString(),
        provider: String = "YAS_TOGO",
        phone: String = "+22890123456",
        holder: String = " Amivi d’Almeida ",
    ): String = json.writeValueAsString(mapOf(
        "provider" to provider, "phoneNumber" to phone, "accountHolderName" to holder, "idempotencyKey" to key,
    ))

    private fun read(response: HttpResponse<String>): JsonNode {
        assertEquals(200, response.statusCode(), response.body())
        assertTrue(response.headers().firstValue("Cache-Control").orElse("").contains("no-store"))
        return json.readTree(response.body())
    }

    private fun call(method: String, actor: Actor? = null, body: String? = null, path: String = this.path): HttpResponse<String> =
        client.send(httpRequest(method, actor, body, path), HttpResponse.BodyHandlers.ofString())

    private fun httpRequest(method: String, actor: Actor?, body: String?, path: String = this.path): HttpRequest =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).apply {
            actor?.let { header("Authorization", "Bearer ${it.token}") }
            body?.let { header("Content-Type", "application/json") }
            method(method, body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody())
        }.build()

    private data class Actor(val id: String, val token: String, val courierId: String? = null)
    private val path = "/api/rider/payouts/account"
}
