package dev.orestegabo.sequo_api.config

import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.auth.JwtService
import dev.orestegabo.sequo_api.domain.auth.User
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import dev.orestegabo.sequo_api.domain.auth.UserSession
import jakarta.servlet.Filter
import jakarta.servlet.http.HttpServletResponse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestComponent
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.io.ByteArrayInputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "spring.datasource.url=jdbc:h2:mem:api_request_context;DB_CLOSE_DELAY=-1",
    "sequo.security.cors.allowed-origins=https://admin.fixture.invalid",
])
@Import(ApiRequestContextHttpTest.Fixture::class)
@ExtendWith(OutputCaptureExtension::class)
class ApiRequestContextHttpTest @Autowired constructor(
    private val users: UserRepository,
    private val jwt: JwtService,
) {
    @LocalServerPort private var port = 0
    private val http = HttpClient.newHttpClient()
    private val json = ObjectMapper()
    private val transportToken by lazy {
        val actor = users.saveAndFlush(User(name = "Error transport fixture"))
        jwt.generateAccessToken(UserSession(requireNotNull(actor.id), actor.email, actor.provider))
    }

    @Test
    fun escapedFilterFailureReturnsSafeResponseAndLogsOriginalFailureWithSameId(output: CapturedOutput) {
        val response = call("$FIXTURE/failure?trace=true&message=true")
        val id = assertEnvelope(response, 500, "internal_error")
        assertTrue(output.all.contains("Unhandled API request failure requestId=$id"))
        assertTrue(output.all.contains(DETAIL))
        assertTrue(output.all.contains("IllegalStateException"))
        assertFailureLog(output, 500, id)
        assertTrue(response.headers().firstValue("Access-Control-Expose-Headers").orElse("").contains(ApiRequestContext.HEADER, true))
        assertEquals(ORIGIN, response.headers().firstValue("Access-Control-Allow-Origin").orElse(""))
    }

    @Test
    fun servletErrorDispatchKeepsHttpStatusAndOnlyPublicMessage(output: CapturedOutput) {
        val response = call("$FIXTURE/not-found?trace=true&message=true")
        val id = assertEnvelope(response, 404, "not_found")
        assertFalse(response.body().contains("exception"))
        assertFalse(response.body().contains("trace"))
        assertFailureLog(output, 404, id)
        assertEquals(1, output.all.lineSequence().count { it.contains("HTTP request failed status=404") })
    }

    @Test
    fun securityErrorsHaveDistinctServerGeneratedIdsAndKeepTheirStatuses(output: CapturedOutput) {
        val unauthenticated = assertEnvelope(call("/api/auth/me"), 401, "unauthenticated")
        val forbidden = assertEnvelope(call("/api/admin/web/activity"), 403, "forbidden")
        assertNotEquals(unauthenticated, forbidden)
        assertFailureLog(output, 401, unauthenticated)
        assertFailureLog(output, 403, forbidden)
    }

    @Test
    fun unsupportedContentTypeKeepsItsSafeErrorContract() {
        val response = call("$FIXTURE/failure", body = "not-json")
        assertEnvelope(response, 415, "unsupported_media_type")
        assertTrue(response.body().contains("Request bodies must use application/json."))
    }

    @Test
    fun jsonBindingRejectsAmbiguousValuesAndPreservesOrdinaryRequests() {
        val valid = call("$FIXTURE/arguments", """{"limit":2,"mode":"OPEN"}""", contentType = "application/json")
        assertEquals(200, valid.statusCode())
        assertEquals(2, json.readTree(valid.body()).get("limit").asInt())

        val invalid = listOf(
            """{"limit":1,"limit":2,"mode":"OPEN"}""",
            """{"limit":1,"mode":"OPEN"} {}""",
            """{"limit":1.5,"mode":"OPEN"}""",
            """{"limit":"1","mode":"OPEN"}""",
            """{"limit":null,"mode":"OPEN"}""",
            """{"limit":1,"mode":0}""",
            """{"limit":1,"mode":"OPEN","note":false}""",
            """{"limit":1,"mode":"OPEN","unused":${"[".repeat(34)}0${"]".repeat(34)}}""",
        )
        invalid.forEach { assertInvalidInput(call("$FIXTURE/arguments", it, contentType = "application/json"), "malformed_json") }
    }

    @Test
    fun oversizedFixedAndStreamedBodiesFailWithTheSameSafeEnvelope() {
        val body = " ".repeat(MAX_JSON_BODY_BYTES + 1)
        for (streamed in listOf(false, true)) {
            val response = call("$FIXTURE/arguments", body, contentType = "application/json", streamed = streamed)
            assertEnvelope(response, 413, "request_too_large")
        }
    }

    @Test
    fun pathAndScalarQueryValidationRejectsInvalidInputBeforeBinding() {
        val path = "$FIXTURE/arguments/item-1"
        val valid = call("$path?q=Cr%C3%A8me%20d%27Or")
        assertEquals(200, valid.statusCode())
        assertEquals("Crème d'Or", json.readTree(valid.body()).get("q").asText())
        assertInvalidInput(call("$path?q=one&q=two"), "invalid_request")
        assertInvalidInput(call("$path?q=control%0A"), "invalid_request")
        assertInvalidInput(call("$path?q=%FF"), "invalid_request")
        assertInvalidInput(call("$path?q=${"a".repeat(2049)}"), "invalid_request")
        assertInvalidInput(call("$FIXTURE/arguments/item%20name"), "invalid_request")
    }

    @Test
    fun relayDocumentKeepsItsResourcesSameOriginAndOmitsTheInternalFixtureAddress() {
        val page = call("/relay-operator.html")
        val script = call("/relay-operator.js")
        assertEquals(200, page.statusCode())
        assertEquals(200, script.statusCode())
        val policy = page.headers().firstValue("Content-Security-Policy").orElseThrow()
        assertTrue(policy.contains("script-src 'self'"))
        assertTrue(policy.contains("connect-src 'self';"))
        assertTrue(policy.contains("frame-ancestors 'none'"))
        assertFalse(policy.contains("https://"))
        assertTrue(script.body().contains("fetch('/api/admin-auth/development-access', { method: 'POST'"))
        assertFalse(script.body().contains("55840"))
    }

    @Test
    fun relayCapabilityProbeIsDisabledWithTheLocalAccessFlagOff() {
        val capability = call("/api/admin-auth/development-access", method = "POST")
        assertEquals(200, capability.statusCode())
        assertFalse(json.readTree(capability.body()).path("enabled").asBoolean())
        assertEquals("no-store", capability.headers().firstValue("Cache-Control").orElseThrow())
    }

    @Test
    fun hstsRequiresARequestThatTheServerRecognizesAsSecure() {
        fun headers(secure: Boolean): MockHttpServletResponse {
            val request = MockHttpServletRequest("GET", "/api/auth/me").apply {
                isSecure = secure
                addHeader("X-Forwarded-Proto", "https")
            }
            return MockHttpServletResponse().also { response ->
                ApiRequestContextFilter().doFilter(request, response) { _, _ -> }
            }
        }
        assertFalse(headers(false).containsHeader("Strict-Transport-Security"))
        assertEquals("max-age=31536000", headers(true).getHeader("Strict-Transport-Security"))
    }

    private fun call(path: String, body: String? = null, method: String = "GET", contentType: String = "text/plain",
        streamed: Boolean = false): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
            .header("Accept", "application/json")
            .header("Origin", ORIGIN)
            .header(ApiRequestContext.HEADER, CLIENT_ID)
        if (path.startsWith("$FIXTURE/")) request.header("Authorization", "Bearer $transportToken")
        if (body != null) {
            val publisher = if (streamed) HttpRequest.BodyPublishers.ofInputStream { ByteArrayInputStream(body.toByteArray()) }
                else HttpRequest.BodyPublishers.ofString(body)
            request.header("Content-Type", contentType).POST(publisher)
        } else request.method(method, HttpRequest.BodyPublishers.noBody())
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun assertEnvelope(response: HttpResponse<String>, status: Int, code: String): String {
        assertEquals(status, response.statusCode())
        val id = response.headers().firstValue(ApiRequestContext.HEADER).orElseThrow()
        assertEquals(id, UUID.fromString(id).toString())
        assertNotEquals(CLIENT_ID, id)
        val body = json.readTree(response.body())
        assertEquals(code, body.path("code").asText())
        assertEquals(id, body.path("requestId").asText())
        assertTrue(response.headers().firstValue("Cache-Control").orElse("").contains("no-store"))
        assertEquals("nosniff", response.headers().firstValue("X-Content-Type-Options").orElse(""))
        assertEquals("DENY", response.headers().firstValue("X-Frame-Options").orElse(""))
        assertEquals("strict-origin-when-cross-origin", response.headers().firstValue("Referrer-Policy").orElse(""))
        assertTrue(response.headers().firstValue("Permissions-Policy").orElse("").contains("camera=()"))
        assertTrue(response.headers().firstValue("Content-Security-Policy").orElse("").contains("frame-ancestors 'none'"))
        assertFalse(response.body().contains(DETAIL))
        return id
    }

    private fun assertInvalidInput(response: HttpResponse<String>, code: String) {
        assertEquals(400, response.statusCode())
        assertEquals(code, json.readTree(response.body()).path("code").asText())
        assertTrue(response.headers().firstValue(ApiRequestContext.HEADER).isPresent)
    }

    private fun assertFailureLog(output: CapturedOutput, status: Int, id: String) {
        val summaries = output.all.lineSequence().filter { it.contains("HTTP request failed") && it.contains(id) }.toList()
        assertEquals(1, summaries.size)
        assertTrue(summaries.single().endsWith("HTTP request failed status=$status requestId=$id"))
    }

    @TestConfiguration
    class Fixture {
        @Bean
        fun fixtureController() = FixtureController()

        @Bean
        fun fixtureFilter() = FilterRegistrationBean(Filter { request, response, chain ->
            val httpResponse = response as HttpServletResponse
            when ((request as jakarta.servlet.http.HttpServletRequest).requestURI.substringAfterLast('/')) {
                "failure" -> {
                    httpResponse.writer.write(DETAIL)
                    throw IllegalStateException(DETAIL)
                }
                "not-found" -> httpResponse.sendError(404, DETAIL)
                else -> chain.doFilter(request, response)
            }
        }).apply { addUrlPatterns("$FIXTURE/*") }
    }

    @TestComponent
    @RestController
    class FixtureController {
        enum class Mode { OPEN, CLOSED }
        data class Arguments(val limit: Int, val mode: Mode, val note: String? = null)

        @PostMapping("$FIXTURE/arguments")
        fun arguments(@RequestBody arguments: Arguments) = arguments

        @GetMapping("$FIXTURE/arguments/{id}")
        fun query(@PathVariable id: String, @RequestParam q: String) = mapOf("id" to id, "q" to q)
    }

    companion object {
        private const val FIXTURE = "/api/auth/error-transport-fixture"
        private const val ORIGIN = "https://admin.fixture.invalid"
        private const val CLIENT_ID = "00000000-0000-0000-0000-000000000001"
        private const val DETAIL = "internal synthetic database failure at /private/api-fixture.sql"
    }
}
