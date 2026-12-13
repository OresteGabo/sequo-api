package dev.orestegabo.sequo_api.config

import dev.orestegabo.sequo_api.domain.auth.InMemoryRateLimiter
import dev.orestegabo.sequo_api.domain.auth.RateLimitClientSubjects
import jakarta.servlet.FilterChain
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.filter.OncePerRequestFilter

class ApiRequestRateLimitFilterTest {
    private val limiter = InMemoryRateLimiter(200, Clock.fixed(Instant.parse("2026-09-10T12:00:00Z"), ZoneOffset.UTC))
    private val filter = ApiRequestRateLimitFilter(limiter, RateLimitClientSubjects(""))
    private val chain = Mockito.mock(FilterChain::class.java)

    @Test
    fun limitsBusinessApiRequestsAndReturnsRetryAfter() {
        repeat(300) { assertEquals(200, request("GET", "/api/orders").status) }
        val blocked = request("GET", "/api/orders")

        assertEquals(429, blocked.status)
        assertTrue(blocked.getHeader("Retry-After")!!.toLong() > 0)
        assertTrue(blocked.contentAsString.contains("rate_limited"))
    }

    @Test
    fun limitsBothAuthAliasesWhileLeavingCorsPreflightAndHealthChecksAlone() {
        repeat(180) { assertEquals(200, request("POST", "/api/auth/whatsapp/request").status) }
        assertEquals(429, request("POST", "/api/v1/auth/whatsapp/request").status)
        assertEquals(200, request("OPTIONS", "/api/auth/whatsapp/request").status)
        assertEquals(200, request("GET", "/actuator/health").status)
    }

    @Test
    fun givesSearchesWebhooksAndRealtimeTheirOwnBudgets() {
        repeat(180) { assertEquals(200, request("GET", "/api/admin/web/users/search").status) }
        assertEquals(429, request("POST", "/api/references/resolve").status)
        repeat(600) { assertEquals(200, request("POST", "/api/payments/kkiapay/webhook").status) }
        assertEquals(429, request("POST", "/api/payments/webhooks/yas_togo").status)
        repeat(120) { assertEquals(200, request("GET", "/ws").status) }
        assertEquals(429, request("GET", "/ws").status)
        assertEquals(200, request("GET", "/api/orders").status)
    }

    @Test
    fun accountMutationLimitsSurviveNetworkChangesAndKeepOtherOperatorsIndependent() {
        val accountFilter = AccountApiRateLimitFilter(limiter)
        try {
            setActor("operator-one")
            repeat(30) { assertEquals(200, request("PUT", "/api/admin/web/users/person-$it/access", rateFilter = accountFilter).status) }
            assertEquals(429, request("DELETE", "/api/admin/web/users/another-person/roles/ADMIN", "192.0.2.11", accountFilter).status)
            assertEquals(200, request("GET", "/api/admin/web/users/person-1/access", rateFilter = accountFilter).status)
            setActor("operator-two")
            assertEquals(200, request("PUT", "/api/admin/web/users/person-1/access", rateFilter = accountFilter).status)
        } finally {
            SecurityContextHolder.clearContext()
        }
    }

    private fun setActor(actor: String) {
        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken.authenticated(actor, null, emptyList())
    }

    private fun request(
        method: String,
        path: String,
        ip: String = "192.0.2.10",
        rateFilter: OncePerRequestFilter = filter,
    ): MockHttpServletResponse {
        val request = MockHttpServletRequest(method, path).apply { remoteAddr = ip }
        return MockHttpServletResponse().also { rateFilter.doFilter(request, it, chain) }
    }
}
