package dev.orestegabo.sequo_api.domain.admin

import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.support.ensureActiveFixtureActor
import org.springframework.jdbc.core.JdbcTemplate
import dev.orestegabo.sequo_api.domain.auth.AuthProvider
import dev.orestegabo.sequo_api.domain.auth.JwtService
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.User
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import dev.orestegabo.sequo_api.domain.auth.UserSession
import dev.orestegabo.sequo_api.domain.commerce.CommerceMerchantRepository
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import dev.orestegabo.sequo_api.domain.returns.ReturnRequestRecord
import dev.orestegabo.sequo_api.domain.returns.ReturnRequestRecordRepository
import dev.orestegabo.sequo_api.domain.returns.ReturnStatus
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import dev.orestegabo.sequo.reference.HumanReference
import dev.orestegabo.sequo.reference.PublicReferenceKind
import dev.orestegabo.sequo_api.domain.reference.PublicReferenceRegistry
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.datasource.url=jdbc:h2:mem:admin_web_reads;DB_CLOSE_DELAY=-1",
        "sequo.auth.jwt.secret=admin_read_test_signing_key_for_local_fixtures",
    ],
)
class AdminWebReadHttpTest @Autowired constructor(
    private val jwt: JwtService,
    private val jdbc: JdbcTemplate,
    private val returns: ReturnRequestRecordRepository,
    private val references: PublicReferenceRegistry,
    private val users: UserRepository,
    private val merchants: CommerceMerchantRepository,
) {
    @LocalServerPort
    private var port = 0
    private val client = HttpClient.newHttpClient()

    @Test
    fun workspaceReadsRequireLiveAdminCredentials() {
        val admin = jwt.generateAccessToken(session(RoleCode.ADMIN))
        val nonAdmin = jwt.generateAccessToken(session(RoleCode.CUSTOMER))
        val expired = JwtService("admin_read_test_signing_key_for_local_fixtures", -60_000, 60_000, "sequo-api", "sequo-mobile")
            .generateAccessToken(session(RoleCode.ADMIN))
        val paths = listOf("overview", "users", "users/search", "merchants", "merchants/search", "orders", "deliveries", "payments",
            "commissions", "delivery-pricing", "business-parameters", "relay", "returns")
            .map { "/api/admin/web/$it" } + "/api/admin/monitoring/operations"

        for (path in paths) {
            assertEquals(200, get(path, admin).statusCode(), path)
            assertEquals(403, get(path, nonAdmin).statusCode(), path)
            assertTrue(get(path, expired).statusCode() in setOf(401, 403), path)
            assertTrue(get(path).statusCode() in setOf(401, 403), path)
        }
    }

    @Test
    fun directoryFindsAccountsAndMerchantsOutsideTheFirstPageWithoutBroadeningTextMatches() {
        val owner = jwt.generateAccessToken(session(RoleCode.SUPER_ADMIN))
        val early = Instant.parse("2021-01-01T10:00:00Z")
        val oldUser = users.saveAndFlush(User(name = "Older José", email = "old_jose@fixture.invalid",
            phoneNumber = "+22890000000", roles = mutableSetOf(RoleCode.CUSTOMER, RoleCode.COURIER), createdAt = early))
        users.saveAllAndFlush(List(51) { index ->
            User(name = "Later fixture $index", email = "later-${index}@fixture.invalid",
                createdAt = early.plusSeconds(index + 1L))
        })
        val oldMerchant = merchants.saveAndFlush(MerchantRecord("directory-old", ownerUserId = oldUser.id,
            name = "Older Market! O'Neil_Stand", createdAt = early))
        merchants.saveAllAndFlush(List(51) { index ->
            MerchantRecord("directory-later-$index", name = "Later market $index", createdAt = early.plusSeconds(index + 1L))
        })
        val userRef = references.reference(PublicReferenceKind.USER, requireNotNull(oldUser.id))
        val merchantRef = references.reference(PublicReferenceKind.MERCHANT, oldMerchant.id)
        val mapper = ObjectMapper()
        fun search(resource: String, query: String? = null, extra: String = "") = get(
            "/api/admin/web/$resource/search?limit=50" +
                (query?.let { "&q=${URLEncoder.encode(it, Charsets.UTF_8)}" } ?: "") + extra,
            owner,
        ).let { response ->
            assertEquals(200, response.statusCode(), response.body())
            assertEquals("no-store", response.headers().firstValue("Cache-Control").orElse(null))
            mapper.readTree(response.body())
        }

        assertTrue(search("users")["hasNext"].asBoolean())
        assertTrue(search("merchants")["hasNext"].asBoolean())
        assertEquals(1, search("users", extra = "&page=1")["page"].asInt())
        assertTrue(search("users", extra = "&page=1")["items"].any { it["id"].asText() == oldUser.id })
        assertTrue(search("merchants", extra = "&page=1")["items"].any { it["id"].asText() == oldMerchant.id })
        for (query in listOf("OLDER JOSÉ", "old_jose@", "+22890000000", userRef.lowercase())) {
            assertEquals(userRef, search("users", query, "&role=COURIER")["items"].single()["publicReference"].asText())
        }
        assertTrue(search("users", "old_jose", "&role=SUPER_ADMIN")["items"].isEmpty)
        assertTrue(search("users", "later-%")["items"].isEmpty)
        for (query in listOf("older market", "market! O'Neil_", merchantRef, userRef)) {
            assertEquals(merchantRef, search("merchants", query)["items"].single()["publicReference"].asText())
        }
        val supportReference = search("merchants", merchantRef)["items"].single()["supportReference"].asText()
        assertTrue(supportReference.matches(Regex("OLDERMARKETO-[0-9]{4}")))
        merchants.saveAndFlush(MerchantRecord("shop-name-matches-reference", name = supportReference))
        oldMerchant.name = "Renamed Market"
        merchants.saveAndFlush(oldMerchant)
        val exactSupportMatch = search("merchants", supportReference.lowercase().replace('-', ' '))["items"].single()
        assertEquals(oldMerchant.id, exactSupportMatch["id"].asText())
        assertEquals("Renamed Market", exactSupportMatch["name"].asText())
        assertEquals(supportReference, exactSupportMatch["supportReference"].asText())
        assertEquals(merchantRef, exactSupportMatch["publicReference"].asText())
        assertTrue(search("merchants", "older_market")["items"].isEmpty)
        assertTrue(mapper.readTree(get("/api/admin/web/users", owner).body()).isArray)
        assertEquals(400, get("/api/admin/web/users/search?page=-1", owner).statusCode())
        assertEquals(400, get("/api/admin/web/merchants/search?page=1001", owner).statusCode())
    }

    @Test
    fun returnSummaryUsesPersistedStatusAndOnlyExposesOperationalFields() {
        val now = Instant.parse("2026-10-01T10:00:00Z")
        returns.save(ReturnRequestRecord(
            id = "fixture-return",
            orderId = "fixture-order",
            customerId = "fixture-customer",
            status = ReturnStatus.DroppedAtRelay,
            reason = "Private return reason",
            requestedRefundCfa = 2750,
            returnPinHash = "fixture-private-hash",
            relayPointId = "fixture-relay",
            receiptIdempotencyKey = "fixture-receipt-key",
            refundIdempotencyKey = "fixture-refund-key",
            createdAt = now,
            updatedAt = now,
        ))
        val response = get("/api/admin/web/returns", jwt.generateAccessToken(session(RoleCode.SUPER_ADMIN)))
        assertEquals(200, response.statusCode(), response.body())
        val row = ObjectMapper().readTree(response.body()).single { it.get("id").asText() == "fixture-return" }
        assertEquals("DroppedAtRelay", row.get("status").asText())
        assertEquals(2750, row.get("requestedRefundCfa").asInt())
        assertTrue(HumanReference.isValid(row.get("publicReference").asText(), PublicReferenceKind.RETURN))
        assertEquals(references.reference(PublicReferenceKind.RETURN, "fixture-return"), row.get("publicReference").asText())
        assertEquals(references.reference(PublicReferenceKind.ORDER, "fixture-order"), row.get("orderReference").asText())
        val repeated = ObjectMapper().readTree(get("/api/admin/web/returns", jwt.generateAccessToken(session(RoleCode.ADMIN))).body())
            .single { it.get("id").asText() == "fixture-return" }
        assertEquals(row.get("publicReference"), repeated.get("publicReference"))
        assertEquals(setOf("id", "orderId", "status", "requestedRefundCfa", "relayPointId", "updatedAt", "publicReference", "orderReference", "relayReference"), row.fieldNames().asSequence().toSet())
    }

    private fun session(role: RoleCode): UserSession {
        val id = "fixture-$role"
        jdbc.ensureActiveFixtureActor(id, role)
        return UserSession(id, null, AuthProvider.EMAIL, setOf(role))
    }

    private fun get(path: String, token: String? = null): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create("http://localhost:$port$path"))
        token?.let { request.header("Authorization", "Bearer $it") }
        return client.send(request.GET().build(), HttpResponse.BodyHandlers.ofString())
    }
}
