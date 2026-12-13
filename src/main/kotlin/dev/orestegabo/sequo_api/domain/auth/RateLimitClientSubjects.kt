package dev.orestegabo.sequo_api.domain.auth

import jakarta.servlet.http.HttpServletRequest
import java.net.InetAddress
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.Base64
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component

@Component
class RateLimitClientSubjects(
    @Value("\${SEQUO_RATE_LIMIT_TRUSTED_PROXIES:}") trustedProxies: String,
) {
    private val trustedAddresses = trustedProxies.split(',').map(String::trim).filter(String::isNotEmpty)
        .map { requireNotNull(ipLiteral(it)) { "Rate limit trusted proxies must be literal IP addresses." } }.toSet()

    fun httpSubject(request: HttpServletRequest): String {
        val peer = request.remoteAddr ?: "unknown"
        val peerAddress = ipLiteral(peer)
        val client = if (peerAddress != null && peerAddress in trustedAddresses) {
            val headers = request.getHeaders(CLIENT_IP_HEADER)
            val forwarded = if (headers.hasMoreElements()) ipLiteral(headers.nextElement()) else null
            if (headers.hasMoreElements()) null else forwarded
        } else null

        return rateLimitSubjectHash(client ?: peerAddress ?: peer)
    }

    private fun ipLiteral(value: String): String? {
        if (value.length > 45) return null
        if (IPV4.matches(value)) {
            val octets = value.split('.').map(String::toInt)
            return octets.takeIf { it.all { octet -> octet <= 255 } }?.joinToString(".")
        }
        // Restrict parsing to IPv6 literals so the address lookup cannot resolve hostnames.
        if (':' !in value || !IPV6.matches(value)) return null
        return try {
            InetAddress.getByName(value).hostAddress
        } catch (_: UnknownHostException) {
            null
        }
    }

    private companion object {
        const val CLIENT_IP_HEADER = "X-Sequo-Client-IP"
        val IPV4 = Regex("[0-9]{1,3}(\\.[0-9]{1,3}){3}")
        val IPV6 = Regex("[0-9a-fA-F:.]+")
    }
}

internal fun rateLimitSubjectHash(value: String): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)),
    )
