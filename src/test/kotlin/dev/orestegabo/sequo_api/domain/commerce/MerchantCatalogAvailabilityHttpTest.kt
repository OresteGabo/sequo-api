package dev.orestegabo.sequo_api.domain.commerce

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.auth.AuthProvider
import dev.orestegabo.sequo_api.domain.auth.JwtService
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.UserSession
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import dev.orestegabo.sequo_api.domain.catalog.CatalogProductStatus
import dev.orestegabo.sequo_api.domain.catalog.ProductRecord
import dev.orestegabo.sequo_api.support.ensureActiveFixtureActor
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.JdbcTemplate

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["spring.datasource.url=jdbc:h2:mem:merchant_catalog_availability_http;DB_CLOSE_DELAY=-1"],
)
class MerchantCatalogAvailabilityHttpTest @Autowired constructor(
    private val merchants: CommerceMerchantRepository,
    private val products: CommerceProductRepository,
    private val jwt: JwtService,
    private val jdbc: JdbcTemplate,
) {
    @LocalServerPort
    private var port = 0
    private val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
    private val json = ObjectMapper()
    private val endpoint = "/api/merchant/catalog/products"

    @Test
    fun merchantAvailabilityKeepsRestockPublicAndPauseDetailsPrivate() {
        val shop = "merchant-availability-fixture"
        val id = "merchant-availability-offer"
        val staff = token(shop, RoleCode.MERCHANT_STAFF)
        merchants.saveAndFlush(MerchantRecord(id = shop, name = "Availability fixture shop"))
        val product = products.saveAndFlush(ProductRecord(id = id, merchantId = shop, name = "Availability fixture offer", basePriceCfa = 1500))
        val unpublished = products.saveAndFlush(ProductRecord(
            id = "unpublished-availability-offer", merchantId = shop, name = "Unpublished fixture offer",
            basePriceCfa = 1000, status = CatalogProductStatus.INACTIVE, photoRequired = true,
        ))
        val date = LocalDate.now(ZoneOffset.UTC).plusDays(14)
        val edit = "$endpoint/$id/availability?merchantId=$shop"
        val public = "/api/catalog/products/$id"
        fun put(data: Map<String, Any>, actor: String? = staff, path: String = edit) =
            request("PUT", path, actor, json.writeValueAsString(data))
        fun jsonOk(response: HttpResponse<String>): JsonNode {
            assertEquals(200, response.statusCode(), response.body())
            return json.readTree(response.body())
        }
        fun update(availability: String, revision: Long, vararg details: Pair<String, Any>) =
            mapOf("availability" to availability, "expectedRevision" to revision, *details)

        val soldOut = update("OUT_OF_STOCK", product.version, "estimatedRestockDate" to date.toString())
        assertEquals(401, put(soldOut, actor = null).statusCode())
        assertEquals(403, put(soldOut, token("other-availability-merchant")).statusCode())
        assertEquals(403, put(soldOut, token(shop, RoleCode.CUSTOMER)).statusCode())
        assertEquals(400, put(soldOut - "expectedRevision").statusCode())
        assertEquals(400, put(soldOut + ("estimatedRestockDate" to date.minusDays(30).toString())).statusCode())
        assertEquals(400, put(soldOut + ("estimatedRestockDate" to "2027-02-31")).statusCode())
        assertEquals(400, put(soldOut + ("pauseReason" to "SHOP_PAUSE")).statusCode())
        assertEquals(400, put(update("IN_STOCK", unpublished.version),
            path = "$endpoint/${unpublished.id}/availability?merchantId=$shop").statusCode())

        val changed = jsonOk(put(soldOut))
        val firstRevision = changed.path("revision").asLong()
        assertEquals(product.version + 1, firstRevision)
        assertEquals("OUT_OF_STOCK", changed.path("availability").asText())
        assertEquals("ACTIVE", changed.path("status").asText())
        assertTrue(changed.path("outOfStock").asBoolean())
        assertEquals(date.toString(), changed.path("estimatedRestockDate").asText())
        assertEquals(firstRevision, jsonOk(put(soldOut)).path("revision").asLong())
        assertEquals(409, put(soldOut + ("estimatedRestockDate" to date.plusDays(2).toString())).statusCode())

        val detail = jsonOk(request("GET", public))
        assertEquals(date.toString(), detail.path("estimatedRestockDate").asText())
        assertEquals(false, detail.path("canAcceptOrders").asBoolean())
        assertTrue(detail.path("availability").isMissingNode)
        assertTrue(detail.path("pauseReason").isMissingNode)
        assertEquals("product_out_of_stock", json.readTree(request("POST", "$public/customizations/quote",
            body = """{"selections":[]}""").body()).path("code").asText())

        val paused = jsonOk(put(update("PAUSED", firstRevision, "pauseReason" to "SUPPLIER_DELAY")))
        val pauseRevision = paused.path("revision").asLong()
        assertEquals("INACTIVE", paused.path("status").asText())
        assertEquals("PAUSED", paused.path("availability").asText())
        assertEquals("SUPPLIER_DELAY", paused.path("pauseReason").asText())
        assertTrue(paused.path("estimatedRestockDate").isMissingNode)
        assertEquals(404, request("GET", public).statusCode())
        val scopedList = jsonOk(request("GET", "$endpoint?merchantId=$shop", staff))
        assertEquals("SUPPLIER_DELAY", scopedList.single { it.path("id").asText() == id }.path("pauseReason").asText())
        assertTrue(scopedList.single { it.path("id").asText() == unpublished.id }.path("availability").isMissingNode)

        val archived = jsonOk(put(update("ARCHIVED", pauseRevision)))
        val archiveRevision = archived.path("revision").asLong()
        assertEquals("ARCHIVED", archived.path("availability").asText())
        assertTrue(archived.path("pauseReason").isMissingNode)
        assertEquals(404, request("GET", public).statusCode())
        assertEquals(400, put(update("PAUSED", archiveRevision)).statusCode())
        val restored = jsonOk(put(update("IN_STOCK", archiveRevision)))
        assertEquals("IN_STOCK", restored.path("availability").asText())
        assertEquals(200, request("GET", public).statusCode())

        val pausedWithoutReason = jsonOk(put(update("PAUSED", restored.path("revision").asLong())))
        assertEquals("PAUSED", pausedWithoutReason.path("availability").asText())
        assertTrue(pausedWithoutReason.path("pauseReason").isMissingNode)
    }

    private fun token(merchant: String, role: RoleCode = RoleCode.MERCHANT_OWNER): String {
        val id = "user-$merchant-${role.name}"
        jdbc.ensureActiveFixtureActor(id, role)
        return jwt.generateAccessToken(UserSession(id, null, AuthProvider.EMAIL, setOf(role), setOf(merchant)))
    }

    private fun request(method: String, path: String, token: String? = null, body: String? = null): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
        token?.let { request.header("Authorization", "Bearer $it") }
        body?.let { request.header("Content-Type", "application/json") }
        request.method(method, body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody())
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }
}
