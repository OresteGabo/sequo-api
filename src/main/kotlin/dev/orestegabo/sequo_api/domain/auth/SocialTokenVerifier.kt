package dev.orestegabo.sequo_api.domain.auth

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.google.api.client.googleapis.auth.oauth2.GoogleIdTokenVerifier
import com.google.api.client.googleapis.auth.oauth2.GooglePublicKeysManager
import com.google.api.client.http.HttpResponseException
import com.google.api.client.http.HttpTransport
import com.google.api.client.json.gson.GsonFactory
import dev.orestegabo.sequo_api.config.BoundedGoogleTransport
import dev.orestegabo.sequo_api.config.outboundFailureOutcome
import dev.orestegabo.sequo_api.config.reportOutboundFailure
import dev.orestegabo.sequo_api.config.sendWithinDeadline
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import org.springframework.web.util.UriComponentsBuilder
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.time.Duration
import java.time.Instant
import java.util.Base64

interface SocialTokenVerifier {
    fun verify(token: String): SocialUser?
}

interface GoogleTokenVerifier : SocialTokenVerifier {
    fun verifyAccount(idToken: String): VerifiedGoogleAccount?

    override fun verify(token: String): SocialUser? =
        verifyAccount(token)?.let {
            SocialUser(
                providerId = it.subject,
                provider = AuthProvider.GOOGLE,
                email = it.email,
                name = it.name,
                pictureUrl = it.pictureUrl,
                emailVerified = it.emailVerified,
            )
        }
}

@Service
class GoogleIdTokenVerifierAdapter internal constructor(
    allowedClientIds: List<String>,
    transport: HttpTransport,
) : GoogleTokenVerifier {
    @Autowired
    constructor(@Value("\${sequo.auth.google.allowed-client-ids}") allowedClientIds: List<String>) :
        this(allowedClientIds, BoundedGoogleTransport())

    private val logger = LoggerFactory.getLogger(GoogleIdTokenVerifierAdapter::class.java)
    private val objectMapper = ObjectMapper()
    private val audiences = allowedClientIds
        .map { it.trim() }
        .filter { it.isNotBlank() }
        .filterNot { it.startsWith("replace_with_") }

    private val verifier = GoogleIdTokenVerifier.Builder(BackoffGooglePublicKeys(transport))
        .setAudience(audiences)
        .build()

    override fun verifyAccount(idToken: String): VerifiedGoogleAccount? {
        var claims: GoogleIdTokenClaims? = null
        return try {
            if (audiences.isEmpty()) reject(GoogleTokenRejection(reason = "missing_allowed_audience"))
            claims = decodeClaims(idToken)
                ?: reject(GoogleTokenRejection(reason = "malformed_token"))
            preflightClaims(claims)

            val token = verifier.verify(idToken) ?: reject(
                claims.toRejection(reason = "invalid_signature")
            )
            val payload = token.payload
            val subject = payload.subject?.takeIf { it.isNotBlank() }
                ?: reject(claims.toRejection(reason = "missing_subject"))
            val email = payload.email?.takeIf { it.isNotBlank() }
                ?: reject(claims.toRejection(reason = "missing_email"))
            val audience = payload.audience?.toString()?.takeIf { it.isNotBlank() }
                ?: reject(claims.toRejection(reason = "invalid_audience"))
            if (payload.emailVerified != true) reject(claims.toRejection(reason = "unverified_email"))
            if (audience !in audiences) reject(claims.toRejection(reason = "invalid_audience"))
            VerifiedGoogleAccount(
                subject = subject,
                email = email,
                emailVerified = payload.emailVerified == true,
                name = payload["name"] as? String,
                pictureUrl = payload["picture"] as? String,
                audience = audience,
            )
        } catch (e: InvalidGoogleTokenException) {
            throw e
        } catch (e: Exception) {
            if (e is IOException && e !is GoogleKeyRefreshDeferred) {
                val status = (e as? HttpResponseException)?.statusCode
                reportOutboundFailure("google", "signing_keys", if (status == null) e.outboundFailureOutcome() else "http_error", status, e)
            }
            reject(
                claims?.toRejection(reason = "invalid_signature")
                    ?: GoogleTokenRejection(reason = "invalid_signature")
            )
        }
    }

    private fun preflightClaims(claims: GoogleIdTokenClaims) {
        if (claims.audience !in audiences) reject(claims.toRejection(reason = "invalid_audience"))
        if (claims.issuer !in allowedIssuers) reject(claims.toRejection(reason = "invalid_issuer"))
        if (claims.expiresAtEpochSeconds == null || claims.expiresAtEpochSeconds < Instant.now().epochSecond) {
            reject(claims.toRejection(reason = "expired_token"))
        }
        if (!claims.subPresent) reject(claims.toRejection(reason = "missing_subject"))
        if (!claims.emailPresent) reject(claims.toRejection(reason = "missing_email"))
        if (claims.emailVerified != true) reject(claims.toRejection(reason = "unverified_email"))
    }

    private fun decodeClaims(idToken: String): GoogleIdTokenClaims? {
        val payload = idToken.split('.').getOrNull(1) ?: return null
        return try {
            val json = String(Base64.getUrlDecoder().decode(payload))
            val values = objectMapper.readValue(json, object : TypeReference<Map<String, Any?>>() {})
            GoogleIdTokenClaims(
                audience = values["aud"].asClaimString(),
                issuer = values["iss"] as? String,
                expiresAtEpochSeconds = values["exp"].asLongClaim(),
                emailVerified = values["email_verified"].asBooleanClaim(),
                subPresent = (values["sub"] as? String)?.isNotBlank() == true,
                emailPresent = (values["email"] as? String)?.isNotBlank() == true,
            )
        } catch (e: Exception) {
            null
        }
    }

    private fun GoogleIdTokenClaims.toRejection(reason: String): GoogleTokenRejection =
        GoogleTokenRejection(
            reason = reason,
            audience = audience,
            issuer = issuer,
            emailVerified = emailVerified,
            subPresent = subPresent,
        )

    private fun reject(rejection: GoogleTokenRejection): Nothing {
        logger.warn(
            "Google login rejected reason={} emailVerified={} subPresent={}",
            rejection.reason,
            rejection.emailVerified,
            rejection.subPresent,
        )
        throw InvalidGoogleTokenException(rejection)
    }

    private fun Any?.asClaimString(): String? =
        when (this) {
            is String -> takeIf { it.isNotBlank() }
            is List<*> -> firstOrNull { it is String && it.isNotBlank() } as? String
            else -> null
        }

    private fun Any?.asLongClaim(): Long? =
        when (this) {
            is Number -> toLong()
            is String -> toLongOrNull()
            else -> null
        }

    private fun Any?.asBooleanClaim(): Boolean? =
        when (this) {
            is Boolean -> this
            is String -> toBooleanStrictOrNull()
            else -> null
        }

    private data class GoogleIdTokenClaims(
        val audience: String?,
        val issuer: String?,
        val expiresAtEpochSeconds: Long?,
        val emailVerified: Boolean?,
        val subPresent: Boolean,
        val emailPresent: Boolean,
    )

    private companion object {
        val allowedIssuers = setOf("accounts.google.com", "https://accounts.google.com")
    }
}

private class BackoffGooglePublicKeys(transport: HttpTransport) : GooglePublicKeysManager(transport, GsonFactory()) {
    @Volatile private var retryAt = Instant.MIN

    override fun refresh(): GooglePublicKeysManager {
        // The SDK serializes refreshes. An outage must not queue one fetch per waiting sign-in.
        if (Instant.now().isBefore(retryAt)) throw GoogleKeyRefreshDeferred()
        return try {
            super.refresh()
        } catch (failure: Exception) {
            retryAt = Instant.now().plusSeconds(10)
            throw failure
        }
    }
}

private class GoogleKeyRefreshDeferred : IOException("Google signing key refresh is temporarily delayed.")

@Service
class FacebookTokenVerifier(
    @Value("\${sequo.auth.facebook.app-id}") private val appId: String,
    @Value("\${sequo.auth.facebook.app-access-token:}") private val appAccessToken: String,
) : SocialTokenVerifier {
    private val logger = LoggerFactory.getLogger(FacebookTokenVerifier::class.java)
    private val json = ObjectMapper()
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
        .followRedirects(HttpClient.Redirect.NEVER).build()
    private val configuredAppId = appId
        .trim()
        .takeIf { it.isNotBlank() && !it.startsWith("facebook_dev_") && !it.startsWith("facebook_docker_dev_") }
    private val configuredAppAccessToken = appAccessToken.trim().takeIf { it.isNotBlank() }

    override fun verify(token: String): SocialUser? {
        if (!validateTokenForApp(token)) return null
        val response = fetchFacebookProfile(token) ?: return null
        val providerId = response.path("id").textValue()?.takeIf(String::isNotBlank)
        if (providerId == null) {
            reportOutboundFailure("facebook", "profile", "invalid_response")
            return null
        }
        return SocialUser(
            providerId = providerId,
            provider = AuthProvider.FACEBOOK,
            email = response.path("email").textValue(),
            name = response.path("name").textValue(),
            pictureUrl = response.path("picture").path("data").path("url").textValue(),
            emailVerified = true,
        )
    }

    private fun validateTokenForApp(token: String): Boolean {
        val accessToken = configuredAppAccessToken ?: run {
            logger.warn("Facebook app access token is not configured; skipping debug_token audience validation.")
            return true
        }
        val expectedAppId = configuredAppId ?: run {
            logger.warn("Facebook app id is not configured; skipping debug_token audience validation.")
            return true
        }
        val url = UriComponentsBuilder
            .fromUriString("https://graph.facebook.com/debug_token")
            .queryParam("input_token", "{token}")
            .queryParam("access_token", "{accessToken}")
            .encode()
            .buildAndExpand(token, accessToken)
            .toUri()
        val data = facebookObject(url, "token_validation")?.path("data") ?: return false
        if (!data.isObject) {
            reportOutboundFailure("facebook", "token_validation", "invalid_response")
            return false
        }
        val isValid = data.path("is_valid").booleanValue()
        val tokenAppId = data.path("app_id").asText("")
        val userId = data.path("user_id").asText("")
        if (!isValid || tokenAppId != expectedAppId || userId.isNullOrBlank()) {
            logger.warn(
                "Facebook login rejected: valid={} appIdMatches={} userIdPresent={}",
                isValid,
                tokenAppId == expectedAppId,
                !userId.isNullOrBlank(),
            )
            return false
        }
        return true
    }

    private fun fetchFacebookProfile(token: String): JsonNode? {
        val url = UriComponentsBuilder
            .fromUriString("https://graph.facebook.com/me")
            .queryParam("fields", "id,name,email,picture")
            .queryParam("access_token", "{token}")
            .encode()
            .buildAndExpand(token)
            .toUri()
        return facebookObject(url, "profile")
    }

    private fun facebookObject(url: URI, operation: String): JsonNode? {
        val deadline = Duration.ofSeconds(5)
        return try {
            val response = http.sendWithinDeadline(HttpRequest.newBuilder(url).timeout(deadline).GET().build(), deadline)
            if (response.statusCode() !in 200..299) {
                reportOutboundFailure("facebook", operation, "http_error", response.statusCode())
                return null
            }
            val body = json.readTree(response.body())
            if (body?.isObject == true) body else {
                reportOutboundFailure("facebook", operation, "invalid_response")
                null
            }
        } catch (failure: Exception) {
            reportOutboundFailure("facebook", operation, failure.outboundFailureOutcome(), failure = failure)
            null
        }
    }
}
