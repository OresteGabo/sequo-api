package dev.orestegabo.sequo_api.domain.auth

import io.jsonwebtoken.Jwts
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URLDecoder
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.ByteBuffer
import java.security.KeyPairGenerator
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.Date
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Flow
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock

class AppleAuthorizationClientTest {
    private val now = Instant.parse("2026-12-31T12:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val bundleId = "dev.orestegabo.sequovendor.SequoVendor"
    private val teamId = "TEAM123456"
    private val keyId = "KEY1234567"
    private val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val privateKeyBase64 = Base64.getEncoder().encodeToString(
        ("-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder().encodeToString(keys.private.encoded) +
            "\n-----END PRIVATE KEY-----\n").toByteArray(),
    )

    @Test
    fun `exchanges native code at the fixed endpoint using a signed Apple client secret`() {
        val code = "code+with&special=characters"
        val client = client { request ->
            assertAppleRequest(request, "https://appleid.apple.com/auth/token")
            val fields = request.form()
            assertEquals(bundleId, fields.getValue("client_id"))
            assertEquals(code, fields.getValue("code"))
            assertEquals("authorization_code", fields.getValue("grant_type"))
            assertEquals(setOf("client_id", "client_secret", "code", "grant_type"), fields.keys)

            val secret = Jwts.parser().verifyWith(keys.public as ECPublicKey).clock { Date.from(now) }
                .build().parseSignedClaims(fields.getValue("client_secret"))
            assertEquals("ES256", secret.header.algorithm)
            assertEquals(keyId, secret.header.keyId)
            assertEquals(teamId, secret.payload.issuer)
            assertEquals(bundleId, secret.payload.subject)
            assertEquals(setOf("https://appleid.apple.com"), secret.payload.audience)
            assertEquals(now, secret.payload.issuedAt.toInstant())
            assertEquals(now.plusSeconds(300), secret.payload.expiration.toInstant())

            stubResponse(200, """{"refresh_token":"mock-refresh","id_token":"mock-id","access_token":"unused"}""")
        }

        assertEquals(bundleId, client.clientId)
        val grant = assertNotNull(client.exchange(code))
        assertEquals("mock-refresh", grant.refreshToken)
        assertEquals("mock-id", grant.identityToken)
    }

    @Test
    fun `revokes the refresh token only on Apple HTTP 200`() {
        val token = "mock+refresh&token"
        val client = client { request ->
            assertAppleRequest(request, "https://appleid.apple.com/auth/revoke")
            val form = request.form()
            assertEquals(bundleId, form.getValue("client_id"))
            assertEquals(token, form.getValue("token"))
            assertEquals("refresh_token", form.getValue("token_type_hint"))
            assertEquals(setOf("client_id", "client_secret", "token", "token_type_hint"), form.keys)
            stubResponse(200)
        }
        assertTrue(client.revoke(token))

        for (status in listOf(204, 302, 400, 429, 500)) {
            val failure = client { stubResponse(status, """{"error":"untrusted response"}""") }
            assertFalse(failure.revoke(token), "HTTP $status must not confirm revocation")
        }
    }

    @Test
    fun `rejects invalid exchange results and transport errors`() {
        for (body in listOf(
            "not-json",
            """{"refresh_token":"mock-refresh"}""",
            """{"refresh_token":123,"id_token":"mock-id"}""",
            """{"refresh_token":" ","id_token":"mock-id"}""",
            """{"refresh_token":"mock-refresh","id_token":"mock-id"} {}""",
        )) {
            assertNull(client { stubResponse(200, body) }.exchange("mock-code"))
        }
        assertNull(client { stubResponse(302) }.exchange("mock-code"))
        val timedOut = client { throw HttpTimeoutException("Upstream provider details") }
        assertNull(timedOut.exchange("mock-code"))
        assertFalse(timedOut.revoke("mock-refresh"))
    }

    @Test
    fun `absent or invalid configuration and malformed credentials do not contact Apple`() {
        val disabledTransport: (HttpRequest) -> HttpResponse<ByteArray> = { fail("Unexpected Apple request") }
        val disabled = AppleAuthorizationClient("", "", "", "", clock, disabledTransport)
        val invalid = AppleAuthorizationClient(bundleId, teamId, keyId, "invalid-key", clock, disabledTransport)
        val prefixed = AppleAuthorizationClient("$teamId.$bundleId", teamId, keyId, privateKeyBase64, clock, disabledTransport)
        for (client in listOf(disabled, invalid, prefixed)) {
            assertNull(client.clientId)
            assertNull(client.exchange("mock-code"))
            assertFalse(client.revoke("mock-refresh"))
        }

        val enabled = client(disabledTransport)
        assertNull(enabled.exchange("\n"))
        assertNull(enabled.exchange("x".repeat(4097)))
        assertFalse(enabled.revoke("a\nb"))
        assertFalse(enabled.revoke("x".repeat(16_385)))
    }

    private fun client(send: (HttpRequest) -> HttpResponse<ByteArray>) =
        AppleAuthorizationClient(bundleId, teamId, keyId, privateKeyBase64, clock, send)

    @Suppress("UNCHECKED_CAST")
    private fun stubResponse(status: Int, body: String = ""): HttpResponse<ByteArray> {
        val response = mock(HttpResponse::class.java) as HttpResponse<ByteArray>
        `when`(response.statusCode()).thenReturn(status)
        `when`(response.body()).thenReturn(body.toByteArray())
        return response
    }

    private fun assertAppleRequest(request: HttpRequest, endpoint: String) {
        assertEquals(URI.create(endpoint), request.uri())
        assertEquals("POST", request.method())
        assertEquals("application/x-www-form-urlencoded", request.headers().firstValue("Content-Type").orElseThrow())
        assertEquals(Duration.ofSeconds(4), request.timeout().orElseThrow())
    }

    private fun HttpRequest.form(): Map<String, String> {
        val bytes = ByteArrayOutputStream()
        val complete = CompletableFuture<String>()
        bodyPublisher().orElseThrow().subscribe(object : Flow.Subscriber<ByteBuffer> {
            override fun onSubscribe(subscription: Flow.Subscription) = subscription.request(Long.MAX_VALUE)
            override fun onNext(chunk: ByteBuffer) {
                val part = ByteArray(chunk.remaining())
                chunk.get(part)
                bytes.write(part)
            }
            override fun onError(error: Throwable) { complete.completeExceptionally(error) }
            override fun onComplete() { complete.complete(bytes.toString(Charsets.UTF_8)) }
        })
        return complete.get(2, TimeUnit.SECONDS).split('&').associate { field ->
            field.substringBefore('=') to URLDecoder.decode(field.substringAfter('='), Charsets.UTF_8)
        }
    }
}
