package dev.orestegabo.sequo_api.domain.auth

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.springframework.mock.web.MockHttpServletRequest

class AuthRateLimiterTest {
    @Test
    fun inMemoryLimiterRejectsRequestsAfterWindowBudgetIsConsumed() {
        val limiter = InMemoryRateLimiter()
        val rule = RateLimitRule(maxAttempts = 2, window = Duration.ofMinutes(1))
        val now = Instant.parse("2026-08-04T10:00:00Z")

        val first = limiter.consume("auth.login.email", "customer", rule, now)
        val second = limiter.consume("auth.login.email", "customer", rule, now.plusSeconds(1))
        val third = limiter.consume("auth.login.email", "customer", rule, now.plusSeconds(2))

        assertTrue(first.allowed)
        assertTrue(second.allowed)
        assertFalse(third.allowed)
        assertEquals(28, third.retryAfterSeconds)
        assertEquals(0, third.remainingAttempts)
    }

    @Test
    fun inMemoryLimiterResetsAfterWindowExpires() {
        val limiter = InMemoryRateLimiter()
        val rule = RateLimitRule(maxAttempts = 1, window = Duration.ofSeconds(30))
        val now = Instant.parse("2026-08-04T10:00:00Z")

        limiter.consume("auth.forgot-password.email", "customer", rule, now)
        val blocked = limiter.consume("auth.forgot-password.email", "customer", rule, now.plusSeconds(10))
        val allowedAfterWindow = limiter.consume("auth.forgot-password.email", "customer", rule, now.plusSeconds(31))

        assertFalse(blocked.allowed)
        assertTrue(allowedAfterWindow.allowed)
        assertEquals(0, allowedAfterWindow.remainingAttempts)
    }

    @Test
    fun leakyBucketReleasesCapacityGraduallyInsteadOfResettingAllAtOnce() {
        val limiter = InMemoryRateLimiter()
        val rule = RateLimitRule(maxAttempts = 2, window = Duration.ofMinutes(1))
        val now = Instant.parse("2026-08-04T10:00:00Z")

        assertTrue(limiter.consume("api", "client", rule, now).allowed)
        assertTrue(limiter.consume("api", "client", rule, now.plusSeconds(1)).allowed)
        assertFalse(limiter.consume("api", "client", rule, now.plusSeconds(2)).allowed)
        assertTrue(limiter.consume("api", "client", rule, now.plusSeconds(31)).allowed)
        assertFalse(limiter.consume("api", "client", rule, now.plusSeconds(32)).allowed)
    }

    @Test
    fun capacityDenialPreservesKnownBucketsAndReclaimsFullyDrainedEntries() {
        val limiter = InMemoryRateLimiter(2)
        val rule = RateLimitRule(maxAttempts = 2, window = Duration.ofSeconds(30))
        val now = Instant.parse("2026-08-04T10:00:00Z")

        assertTrue(limiter.consume("api", "first", rule, now).allowed)
        assertTrue(limiter.consume("api", "second", rule, now).allowed)
        assertFalse(limiter.consume("api", "new", rule, now).allowed)
        assertTrue(limiter.consume("api", "first", rule, now).allowed)
        assertFalse(limiter.consume("api", "first", rule, now.minusSeconds(1)).allowed)
        assertTrue(limiter.consume("api", "new", rule, now.plusSeconds(15)).allowed)
        assertFalse(limiter.consume("api", "further", rule, now.plusSeconds(15)).allowed)
    }

    @Test
    fun blockedOriginCannotAllocateMoreOtpSubjectBuckets() {
        val clock = Clock.fixed(Instant.parse("2026-08-04T10:00:00Z"), ZoneOffset.UTC)
        val limiter = InMemoryRateLimiter(14, clock)
        val auth = AuthRateLimiter(limiter, RateLimitClientSubjects(""))

        repeat(12) { auth.checkOtpRequest("+155512300${it.toString().padStart(2, '0')}") }
        assertFailsWith<RateLimitExceededException> { auth.checkOtpRequest("+15551239999") }
        assertTrue(limiter.consume("unrelated", "existing-client", RateLimitRule(2, Duration.ofMinutes(1))).allowed)
    }

    @Test
    fun forwardedClientAddressRequiresAnExplicitProxyAndASingleIpLiteral() {
        val direct = RateLimitClientSubjects("")
        val proxied = RateLimitClientSubjects("192.0.2.10")
        val proxy = MockHttpServletRequest().apply {
            remoteAddr = "192.0.2.10"
            addHeader("X-Sequo-Client-IP", "2001:db8::11")
            addHeader("X-Forwarded-For", "192.0.2.123")
        }
        val client = MockHttpServletRequest().apply { remoteAddr = "2001:db8:0:0:0:0:0:11" }

        assertEquals(direct.httpSubject(client), proxied.httpSubject(proxy))
        proxy.addHeader("X-Sequo-Client-IP", "192.0.2.50")
        assertEquals(direct.httpSubject(proxy), proxied.httpSubject(proxy))
        val otherPeer = MockHttpServletRequest().apply {
            remoteAddr = "192.0.2.20"
            addHeader("X-Sequo-Client-IP", "2001:db8::11")
        }
        assertEquals(direct.httpSubject(otherPeer), proxied.httpSubject(otherPeer))
    }
}
