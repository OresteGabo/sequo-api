package dev.orestegabo.sequo_api.domain.auth

import io.jsonwebtoken.Jwts
import io.jsonwebtoken.security.Keys
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.util.*
import java.time.Instant
import javax.crypto.SecretKey

@Service
class JwtService(
    @Value("\${sequo.auth.jwt.secret}") private val secret: String,
    @Value("\${sequo.auth.jwt.access-expiration}") private val accessExpiration: Long,
    @Value("\${sequo.auth.jwt.refresh-expiration}") private val refreshExpiration: Long,
    @Value("\${sequo.auth.jwt.issuer:sequo-api}") private val issuer: String,
    @Value("\${sequo.auth.jwt.audience:sequo-mobile}") private val audience: String
) {
    private val key: SecretKey = Keys.hmacShaKeyFor(secret.toByteArray())

    fun generateAccessToken(session: UserSession): String {
        val now = Date()
        val builder = Jwts.builder()
            .issuer(issuer)
            .subject(session.userId)
            .id(UUID.randomUUID().toString())
            .claim("aud", audience)
            .claim("email", session.email)
            .claim("provider", session.provider.name)
            .claim("roles", session.roles.map { it.name })
            .claim("merchant_scope_ids", session.merchantScopeIds.toList())
            .claim("token_use", TokenUse.ACCESS.name)
            .issuedAt(now)
            .notBefore(now)
            .expiration(Date(now.time + accessExpiration))

        session.sessionId?.let { builder.claim("sid", it) }
        session.authorizationVersion?.let { builder.claim("authorization_version", it) }

        return builder
            .signWith(key)
            .compact()
    }

    fun accessExpiresInSeconds(): Long = accessExpiration / 1000

    fun generateTokens(session: UserSession): AuthTokens {
        val now = Date()
        val refreshToken = Jwts.builder()
            .issuer(issuer)
            .subject(session.userId)
            .id(UUID.randomUUID().toString())
            .claim("aud", audience)
            .claim("email", session.email)
            .claim("provider", session.provider.name)
            .claim("token_use", TokenUse.REFRESH.name)
            .issuedAt(now)
            .notBefore(now)
            .expiration(Date(now.time + refreshExpiration))
            .signWith(key)
            .compact()

        return AuthTokens(
            accessToken = generateAccessToken(session),
            refreshToken = refreshToken,
            expiresIn = accessExpiration / 1000
        )
    }

    fun refreshExpiresAt(now: Instant = Instant.now()): Instant =
        now.plusMillis(refreshExpiration)

    fun validateToken(token: String): String? {
        return validateAccessToken(token)
    }

    fun validateAccessToken(token: String): String? {
        return parseAccessToken(token)?.userId
    }

    fun parseAccessToken(token: String): UserSession? {
        return try {
            val claims = parseClaims(token) ?: return null
            if (!claimsMatchTokenUse(claims, TokenUse.ACCESS)) return null
            val authorizationVersion = claims["authorization_version"]?.let { it as? String ?: return null }
            if (authorizationVersion != null && (authorizationVersion.isBlank() || authorizationVersion.length > 64)) return null

            UserSession(
                userId = claims.subject?.takeIf { it.isNotBlank() } ?: return null,
                email = claims["email"] as? String,
                provider = parseProvider(claims["provider"]) ?: return null,
                roles = parseRoles(claims["roles"]) ?: return null,
                merchantScopeIds = parseStringSet(claims["merchant_scope_ids"]) ?: return null,
                sessionId = parseSessionId(claims["sid"]),
                authorizationVersion = authorizationVersion,
                accessTokenExpiresAt = claims.expiration.toInstant(),
            )
        } catch (e: Exception) {
            null
        }
    }

    fun parseToken(token: String): UserSession? = parseRefreshToken(token)

    fun parseRefreshToken(token: String): UserSession? {
        return try {
            val claims = parseClaims(token) ?: return null
            if (!claimsMatchTokenUse(claims, TokenUse.REFRESH)) return null
            
            UserSession(
                userId = claims.subject?.takeIf { it.isNotBlank() } ?: return null,
                email = claims["email"] as? String,
                provider = parseProvider(claims["provider"]) ?: return null,
            )
        } catch (e: Exception) {
            null
        }
    }

    private fun parseProvider(providerClaim: Any?): AuthProvider? {
        val providerName = providerClaim as? String ?: return null
        return AuthProvider.entries.firstOrNull { it.name == providerName }
    }

    private fun parseRoles(rolesClaim: Any?): Set<RoleCode>? {
        val roleNames = when (rolesClaim) {
            is Collection<*> -> rolesClaim.mapNotNull { it as? String }
            is String -> listOf(rolesClaim)
            null -> emptyList()
            else -> return null
        }

        return roleNames
            .map { roleName -> RoleCode.entries.firstOrNull { it.name == roleName } ?: return null }
            .toSet()
            .ifEmpty { setOf(RoleCode.CUSTOMER) }
    }

    private fun parseStringSet(claim: Any?): Set<String>? =
        when (claim) {
            is Collection<*> -> claim.map { it as? String ?: return null }
            is String -> listOf(claim)
            null -> emptyList()
            else -> return null
        }
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .toSet()

    private fun parseSessionId(sessionIdClaim: Any?): String? =
        (sessionIdClaim as? String)?.takeIf { it.isNotBlank() }

    private fun parseClaims(token: String) = try {
        val claims = Jwts.parser()
            .verifyWith(key)
            .build()
            .parseSignedClaims(token)
            .payload

        if (claims.expiration == null || claims.issuer != issuer || !audienceMatches(claims)) {
            null
        } else {
            claims
        }
    } catch (e: Exception) {
        null
    }

    private fun claimsMatchTokenUse(
        claims: io.jsonwebtoken.Claims,
        expectedTokenUse: TokenUse
    ): Boolean = claims["token_use"] == expectedTokenUse.name

    private fun audienceMatches(claims: io.jsonwebtoken.Claims): Boolean {
        val audienceClaim = claims["aud"]
        return when (audienceClaim) {
            is String -> audienceClaim == audience
            is Collection<*> -> audienceClaim.contains(audience)
            else -> false
        }
    }
}
