package dev.orestegabo.sequo_api.domain.auth

import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.config.outboundFailureOutcome
import dev.orestegabo.sequo_api.config.reportOutboundFailure
import dev.orestegabo.sequo_api.config.sendWithinDeadline
import io.jsonwebtoken.Jwts
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.math.BigInteger
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.security.KeyFactory
import java.security.interfaces.RSAPublicKey
import java.security.spec.RSAPublicKeySpec
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.Date
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

@Service
class AppleTokenVerifier(
    @Value("\${sequo.auth.apple.client-id}") clientIds: String,
) : SocialTokenVerifier {
    private val keys = ApplePublicKeys()
    private val validator = AppleIdentityTokenValidator(clientIds.split(",").map(String::trim).toSet(), keys::find)

    // Apple authentication must be bound to a server-issued challenge.
    override fun verify(token: String): SocialUser? = null

    fun verify(token: String, nonce: String): SocialUser? = validator.verify(token, nonce)
}

internal class AppleIdentityTokenValidator(
    private val audiences: Set<String>,
    private val keyProvider: (String) -> RSAPublicKey?,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val mapper = ObjectMapper()

    fun verify(token: String, nonce: String): SocialUser? = try {
        require(token.length in 1..16384 && nonce.length in 32..128)
        val parts = token.split('.')
        require(parts.size == 3)
        val header = mapper.readTree(Base64.getUrlDecoder().decode(parts[0]))
        require(header.path("alg").asText() == "RS256")
        val kid = header.path("kid").asText()
        require(kid.length in 1..128)
        val key = keyProvider(kid) ?: error("Unknown Apple signing key")
        val parsed = Jwts.parser().verifyWith(key)
            .requireIssuer("https://appleid.apple.com")
            .require("nonce", nonce)
            .clock { Date.from(clock.instant()) }
            .build().parseSignedClaims(token)
        val claims = parsed.payload
        val clientId = claims.audience.singleOrNull()?.takeIf { it.isNotBlank() && it in audiences }
            ?: error("Unknown Apple audience")
        require(claims.expiration?.toInstant()?.isAfter(clock.instant()) == true)
        require(claims.issuedAt?.toInstant()?.isAfter(clock.instant().plusSeconds(30)) == false)
        val subject = claims.subject?.takeIf { it.isNotBlank() && it.length <= 255 } ?: error("Missing subject")
        val email = (claims["email"] as? String)?.takeIf { it.isNotBlank() }
        val verified = claims["email_verified"] == true || claims["email_verified"] == "true"
        require(email == null || verified)
        SocialUser(subject, AuthProvider.APPLE, email, null, null, verified, appleClientId = clientId)
    } catch (_: Exception) {
        null
    }
}

private class ApplePublicKeys {
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
        .followRedirects(HttpClient.Redirect.NEVER).build()
    private val mapper = ObjectMapper()
    private val refreshLock = ReentrantLock()
    @Volatile private var cache = AppleKeyCache(emptyMap(), Instant.EPOCH)
    private var lastFetch = Instant.EPOCH

    fun find(kid: String): RSAPublicKey? {
        cache.validKey(kid, Instant.now())?.let { return it }
        val locked = try {
            refreshLock.tryLock(FetchDeadline.toMillis(), TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return null
        }
        if (!locked) return null
        try {
            val now = Instant.now()
            cache.validKey(kid, now)?.let { return it }
            if (!now.isAfter(lastFetch.plusSeconds(60))) return null
            lastFetch = now
            val keys = fetchKeys() ?: return null
            cache = AppleKeyCache(keys, now.plusSeconds(3600))
            return keys[kid]
        } finally {
            refreshLock.unlock()
        }
    }

    private fun fetchKeys(): Map<String, RSAPublicKey>? {
        return try {
            // Only Apple's fixed JWKS endpoint is trusted; token-supplied URLs are ignored.
            val response = http.sendWithinDeadline(
                HttpRequest.newBuilder(URI.create("https://appleid.apple.com/auth/keys")).timeout(FetchDeadline).GET().build(),
                FetchDeadline,
            )
            if (response.statusCode() !in 200..299) {
                reportOutboundFailure("apple", "signing_keys", "http_error", response.statusCode())
                return null
            }
            val refreshed = mapper.readTree(response.body()).path("keys").mapNotNull { jwk ->
                if (jwk.path("kty").asText() != "RSA" || jwk.path("alg").asText() != "RS256" || jwk.path("use").asText() != "sig") return@mapNotNull null
                val decoder = Base64.getUrlDecoder()
                val spec = RSAPublicKeySpec(
                    BigInteger(1, decoder.decode(jwk.path("n").asText())),
                    BigInteger(1, decoder.decode(jwk.path("e").asText())),
                )
                jwk.path("kid").asText() to (KeyFactory.getInstance("RSA").generatePublic(spec) as RSAPublicKey)
            }.toMap()
            require(refreshed.isNotEmpty())
            refreshed
        } catch (failure: Exception) {
            reportOutboundFailure("apple", "signing_keys", failure.outboundFailureOutcome(), failure = failure)
            null
        }
    }

    private data class AppleKeyCache(val keys: Map<String, RSAPublicKey>, val expiresAt: Instant) {
        fun validKey(kid: String, now: Instant): RSAPublicKey? = keys[kid]?.takeIf { now.isBefore(expiresAt) }
    }

    private companion object {
        val FetchDeadline: Duration = Duration.ofSeconds(5)
    }
}
