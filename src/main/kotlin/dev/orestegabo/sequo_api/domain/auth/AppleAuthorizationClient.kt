package dev.orestegabo.sequo_api.domain.auth

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.config.outboundFailureOutcome
import dev.orestegabo.sequo_api.config.reportOutboundFailure
import dev.orestegabo.sequo_api.config.sendWithinDeadline
import io.jsonwebtoken.Jwts
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.interfaces.ECPrivateKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Clock
import java.time.Duration
import java.util.Base64
import java.util.Date
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service

class AppleAuthorizationGrant(val refreshToken: String, val identityToken: String)

@Service
class AppleAuthorizationClient internal constructor(
    clientId: String,
    teamId: String,
    keyId: String,
    privateKeyBase64: String,
    private val clock: Clock,
    private val send: (HttpRequest) -> HttpResponse<ByteArray>,
) {
    @Autowired
    constructor(
        @Value("\${sequo.auth.apple.revocation.client-id:}") clientId: String,
        @Value("\${sequo.auth.apple.revocation.team-id:}") teamId: String,
        @Value("\${sequo.auth.apple.revocation.key-id:}") keyId: String,
        @Value("\${sequo.auth.apple.revocation.private-key-base64:}") privateKeyBase64: String,
    ) : this(clientId, teamId, keyId, privateKeyBase64, Clock.systemUTC(), boundedAppleTransport())

    private val configuration = appleAuthorizationConfiguration(clientId.trim(), teamId.trim(), keyId.trim(), privateKeyBase64.trim())
    val clientId: String? = configuration?.clientId

    private val mapper = ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

    fun exchange(authorizationCode: String): AppleAuthorizationGrant? {
        if (!authorizationCode.isUsableToken(maxLength = 4096)) return null
        val response = sendForm(TokenEndpoint, "exchange_code", mapOf(
            "code" to authorizationCode,
            "grant_type" to "authorization_code",
        )) ?: return null
        val grant = try {
            val payload = mapper.readTree(response.body())
            val refreshToken = payload?.tokenField("refresh_token")
            val identityToken = payload?.tokenField("id_token")
            if (refreshToken != null && identityToken != null) AppleAuthorizationGrant(refreshToken, identityToken) else null
        } catch (_: Exception) {
            null
        }
        if (grant == null) reportOutboundFailure("apple", "exchange_code", "invalid_response")
        return grant
    }

    fun revoke(refreshToken: String): Boolean {
        if (!refreshToken.isUsableToken(maxLength = MaxTokenLength)) return false
        return sendForm(RevocationEndpoint, "revoke_token", mapOf(
            "token" to refreshToken,
            "token_type_hint" to "refresh_token",
        )) != null
    }

    private fun sendForm(endpoint: URI, operation: String, fields: Map<String, String>): HttpResponse<ByteArray>? {
        val settings = configuration ?: return null
        return try {
            val params = mapOf("client_id" to settings.clientId, "client_secret" to settings.clientSecret(clock)) + fields
            val form = params.entries.joinToString("&") { (key, value) ->
                "$key=${URLEncoder.encode(value, Charsets.UTF_8)}"
            }
            val request = HttpRequest.newBuilder(endpoint)
                .timeout(AppleAuthorizationDeadline)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(form))
                .build()
            val response = send(request)
            if (response.statusCode() == 200) response else {
                reportOutboundFailure("apple", operation, "http_error", response.statusCode())
                null
            }
        } catch (failure: Exception) {
            if (failure is InterruptedException) Thread.currentThread().interrupt()
            reportOutboundFailure("apple", operation, failure.outboundFailureOutcome(), failure = failure)
            null
        }
    }

    private fun JsonNode.tokenField(name: String): String? = get(name)?.takeIf(JsonNode::isTextual)
        ?.textValue()?.takeIf { it.isUsableToken(MaxTokenLength) }
}

private const val AppleIssuer = "https://appleid.apple.com"
private const val MaxTokenLength = 16_384
private val TokenEndpoint = URI.create("$AppleIssuer/auth/token")
private val RevocationEndpoint = URI.create("$AppleIssuer/auth/revoke")
private val AppleAuthorizationDeadline = Duration.ofSeconds(4)

private fun boundedAppleTransport(): (HttpRequest) -> HttpResponse<ByteArray> {
    val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
        .followRedirects(HttpClient.Redirect.NEVER).build()
    return { client.sendWithinDeadline(it, AppleAuthorizationDeadline, maxResponseBytes = 65_536) }
}

private fun String.isUsableToken(maxLength: Int): Boolean = length in 1..maxLength && none { it.isWhitespace() || it.isISOControl() }

private class AppleAuthorizationConfiguration(
    val clientId: String,
    private val teamId: String,
    private val keyId: String,
    private val privateKey: ECPrivateKey,
) {
    fun clientSecret(clock: Clock): String {
        val now = clock.instant()
        return Jwts.builder().header().keyId(keyId).and()
            .issuer(teamId).subject(clientId).audience().add(AppleIssuer).and()
            .issuedAt(Date.from(now)).expiration(Date.from(now.plusSeconds(300)))
            .signWith(privateKey, Jwts.SIG.ES256).compact()
    }
}

private fun appleAuthorizationConfiguration(
    clientId: String,
    teamId: String,
    keyId: String,
    privateKeyBase64: String,
): AppleAuthorizationConfiguration? {
    if (clientId.isEmpty() && teamId.isEmpty() && keyId.isEmpty() && privateKeyBase64.isEmpty()) return null
    return try {
        val appleIdentifier = Regex("[A-Z0-9]{10}")
        require(appleIdentifier.matches(teamId) && appleIdentifier.matches(keyId))
        require(clientId.matches(Regex("[A-Za-z0-9][A-Za-z0-9.-]{1,254}")) && !clientId.startsWith("$teamId."))
        require(privateKeyBase64.length in 1..16_384)
        AppleAuthorizationConfiguration(clientId, teamId, keyId, readApplePrivateKey(privateKeyBase64))
    } catch (failure: Exception) {
        reportOutboundFailure("apple", "authorization_config", "invalid_configuration", failure = failure)
        null
    }
}

private fun readApplePrivateKey(base64: String): ECPrivateKey {
    val decoded = Base64.getDecoder().decode(base64)
    try {
        val encoded = if (decoded.firstOrNull() == '-'.code.toByte()) {
            val pem = decoded.toString(Charsets.US_ASCII).trim()
            val start = "-----BEGIN PRIVATE KEY-----"
            val end = "-----END PRIVATE KEY-----"
            require(pem.startsWith(start) && pem.endsWith(end))
            Base64.getDecoder().decode(pem.removePrefix(start).removeSuffix(end).filterNot(Char::isWhitespace))
        } else decoded
        val key = try {
            KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(encoded)) as ECPrivateKey
        } finally {
            encoded.fill(0)
        }
        val expected = AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }
            .getParameterSpec(ECParameterSpec::class.java)
        val actual = key.params
        require(actual.curve == expected.curve && actual.generator == expected.generator &&
            actual.order == expected.order && actual.cofactor == expected.cofactor)
        return key
    } finally {
        decoded.fill(0)
    }
}
