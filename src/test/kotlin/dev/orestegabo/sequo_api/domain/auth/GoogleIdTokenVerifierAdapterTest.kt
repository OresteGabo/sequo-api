package dev.orestegabo.sequo_api.domain.auth

import com.google.api.client.testing.http.MockHttpTransport
import com.google.api.client.testing.http.MockLowLevelHttpRequest
import com.google.api.client.testing.http.MockLowLevelHttpResponse
import com.fasterxml.jackson.databind.ObjectMapper
import java.time.Instant
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class GoogleIdTokenVerifierAdapterTest {
    private val objectMapper = ObjectMapper()
    private val androidClientId = "92804430098-q66d842cprjnae9eats5l81ja95hgdoo.apps.googleusercontent.com"
    private val iosClientId = "92804430098-q92ufo08vjdsu285cek8993os6tgv2gl.apps.googleusercontent.com"

    @Test
    fun unknownAudienceIsRejectedBeforeSignatureVerification() {
        val verifier = verifier()
        val exception = assertFailsWith<InvalidGoogleTokenException> {
            verifier.verifyAccount(
                unsignedGoogleToken(
                    audience = "unknown-client.apps.googleusercontent.com",
                    expiresAt = Instant.now().plusSeconds(300).epochSecond,
                )
            )
        }

        assertEquals("invalid_audience", exception.rejection.reason)
        assertEquals("unknown-client.apps.googleusercontent.com", exception.rejection.audience)
        assertEquals("https://accounts.google.com", exception.rejection.issuer)
        assertEquals(true, exception.rejection.emailVerified)
        assertEquals(true, exception.rejection.subPresent)
    }

    @Test
    fun expiredAndroidAudienceTokenReportsExpiredToken() {
        val verifier = verifier()
        val exception = assertFailsWith<InvalidGoogleTokenException> {
            verifier.verifyAccount(
                unsignedGoogleToken(
                    audience = androidClientId,
                    expiresAt = Instant.now().minusSeconds(30).epochSecond,
                )
            )
        }

        assertEquals("expired_token", exception.rejection.reason)
        assertEquals(androidClientId, exception.rejection.audience)
    }

    @Test
    fun missingEmailForIosAudienceReportsMissingEmail() {
        val verifier = verifier()
        val exception = assertFailsWith<InvalidGoogleTokenException> {
            verifier.verifyAccount(
                unsignedGoogleToken(
                    audience = iosClientId,
                    expiresAt = Instant.now().plusSeconds(300).epochSecond,
                    email = null,
                )
            )
        }

        assertEquals("missing_email", exception.rejection.reason)
        assertEquals(iosClientId, exception.rejection.audience)
    }

    @Test
    fun unverifiedEmailForIosAudienceReportsUnverifiedEmail() {
        val verifier = verifier()
        val exception = assertFailsWith<InvalidGoogleTokenException> {
            verifier.verifyAccount(
                unsignedGoogleToken(
                    audience = iosClientId,
                    expiresAt = Instant.now().plusSeconds(300).epochSecond,
                    emailVerified = false,
                )
            )
        }

        assertEquals("unverified_email", exception.rejection.reason)
        assertEquals(iosClientId, exception.rejection.audience)
        assertEquals(false, exception.rejection.emailVerified)
    }

    @Test
    fun configuredAndroidAudienceReachesSignatureVerification() {
        val verifier = verifier()
        val exception = assertFailsWith<InvalidGoogleTokenException> {
            verifier.verifyAccount(
                unsignedGoogleToken(
                    audience = androidClientId,
                    expiresAt = Instant.now().plusSeconds(300).epochSecond,
                )
            )
        }

        assertEquals("invalid_signature", exception.rejection.reason)
        assertEquals(androidClientId, exception.rejection.audience)
    }

    @Test
    fun configuredIosAudienceReachesSignatureVerification() {
        val verifier = verifier()
        val exception = assertFailsWith<InvalidGoogleTokenException> {
            verifier.verifyAccount(
                unsignedGoogleToken(
                    audience = iosClientId,
                    expiresAt = Instant.now().plusSeconds(300).epochSecond,
                )
            )
        }

        assertEquals("invalid_signature", exception.rejection.reason)
        assertEquals(iosClientId, exception.rejection.audience)
    }

    @Test
    fun failedSigningKeyFetchDoesNotRepeatForWaitingSignIns() {
        var fetches = 0
        val transport = object : MockHttpTransport() {
            override fun buildRequest(method: String, url: String): MockLowLevelHttpRequest {
                fetches++
                return MockLowLevelHttpRequest().setResponse(MockLowLevelHttpResponse().setStatusCode(503))
            }
        }
        val verifier = GoogleIdTokenVerifierAdapter(listOf(iosClientId), transport)
        val token = unsignedGoogleToken(audience = iosClientId, expiresAt = Instant.now().plusSeconds(300).epochSecond)

        repeat(2) { assertFailsWith<InvalidGoogleTokenException> { verifier.verifyAccount(token) } }
        assertEquals(1, fetches)
    }

    private fun verifier(): GoogleIdTokenVerifierAdapter =
        GoogleIdTokenVerifierAdapter(
            listOf(androidClientId, iosClientId),
            MockHttpTransport.Builder()
                .setLowLevelHttpResponse(MockLowLevelHttpResponse().setStatusCode(503))
                .build(),
        )

    private fun unsignedGoogleToken(
        audience: String,
        expiresAt: Long,
        issuer: String = "https://accounts.google.com",
        subject: String? = "google-subject",
        email: String? = "customer@sequo.test",
        emailVerified: Boolean = true,
    ): String {
        val header = mapOf("alg" to "RS256", "kid" to "test-key")
        val payload = buildMap<String, Any> {
            put("aud", audience)
            put("iss", issuer)
            put("exp", expiresAt)
            put("iat", minOf(Instant.now().epochSecond, expiresAt - 300))
            subject?.let { put("sub", it) }
            email?.let { put("email", it) }
            put("email_verified", emailVerified)
        }
        return "${encode(header)}.${encode(payload)}.unsigned"
    }

    private fun encode(value: Map<String, Any>): String =
        Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString(objectMapper.writeValueAsBytes(value))
}
