package dev.orestegabo.sequo_api.config

import dev.orestegabo.sequo_api.domain.auth.InMemoryRateLimiter
import dev.orestegabo.sequo_api.domain.auth.RateLimitClientSubjects
import dev.orestegabo.sequo_api.domain.auth.RateLimitRule
import dev.orestegabo.sequo_api.domain.auth.rateLimitSubjectHash
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.time.Duration
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.security.authentication.AnonymousAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.filter.OncePerRequestFilter

/** Caps work from each network origin before authentication or body parsing. */
class ApiRequestRateLimitFilter(
    private val rateLimiter: InMemoryRateLimiter,
    private val subjects: RateLimitClientSubjects,
) : OncePerRequestFilter() {
    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
    ) {
        val path = request.requestURI.removePrefix(request.contextPath)
        val method = request.method
        val bucket = when {
            method == HttpMethod.OPTIONS.name() -> null
            method == HttpMethod.GET.name() && path == "/ws" -> realtimeUpgrade
            path == "/payments/kkiapay" || path == "/api/payments/kkiapay/complete" -> paymentPage
            !path.startsWith("/api/") -> null
            isWrite(method) && path.startsWith("/api/delivery-requests/link/") -> deliveryLinkByOrigin
            method == HttpMethod.POST.name() && partnerDocumentUpload.matches(path) -> partnerDocumentByOrigin
            path.startsWith("/api/payments/webhooks/") || path == "/api/payments/kkiapay/webhook" -> paymentWebhook
            isWrite(method) && authPrefixes.any(path::startsWith) -> authWrite
            isSearch(method, path) -> searchByOrigin
            else -> apiByOrigin
        }
        if (bucket == null || rateLimiter.allow(bucket, subjects.httpSubject(request), response)) {
            filterChain.doFilter(request, response)
        }
    }

    private companion object {
        val authPrefixes = listOf("/api/auth/", "/api/v1/auth/", "/api/admin-auth/")
        val apiByOrigin = ApiRateBudget("api.request.ip", 300)
        val authWrite = ApiRateBudget("api.auth.write.ip", 180)
        val paymentWebhook = ApiRateBudget("api.payment.webhook.ip", 600)
        val paymentPage = ApiRateBudget("api.payment.confirmation.ip", 120)
        val realtimeUpgrade = ApiRateBudget("api.realtime.upgrade.ip", 120)
        val searchByOrigin = ApiRateBudget("api.search.ip", 180)
        val deliveryLinkByOrigin = ApiRateBudget("api.delivery-request.link.ip", 30)
        val partnerDocumentByOrigin = ApiRateBudget("api.partner-document.ip", 30)
        val partnerDocumentUpload = Regex("/api/partner-applications/(?:vendor/me|[a-f0-9-]{36})/documents/[^/]+")
    }
}

/** Authenticated account budgets are independent of network origin and resource IDs. */
class AccountApiRateLimitFilter(private val rateLimiter: InMemoryRateLimiter) : OncePerRequestFilter() {
    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
    ) {
        val actor = SecurityContextHolder.getContext().authentication
        val account = actor?.takeIf { it.isAuthenticated && it !is AnonymousAuthenticationToken }?.principal as? String
        val path = request.requestURI.removePrefix(request.contextPath)
        val method = request.method
        val bucket = when {
            account == null || !path.startsWith("/api/") -> null
            isSearch(method, path) -> searchByAccount
            !isWrite(method) -> null
            path == "/api/delivery-requests" -> deliveryRequestCreate
            sensitiveAdminPrefixes.any(path::startsWith) -> accessManagement
            paymentOperations.matches(path) -> finance
            credentialOperations.matches(path) -> handoff
            else -> mutations
        }
        if (bucket == null || rateLimiter.allow(bucket, rateLimitSubjectHash(requireNotNull(account)), response)) {
            filterChain.doFilter(request, response)
        }
    }

    private companion object {
        val searchByAccount = ApiRateBudget("api.search.account", 120)
        val mutations = ApiRateBudget("api.write.account", 120)
        val accessManagement = ApiRateBudget("api.account-management.account", 30)
        val finance = ApiRateBudget("api.finance.account", 30)
        val handoff = ApiRateBudget("api.handoff.account", 45)
        val deliveryRequestCreate = ApiRateBudget("api.delivery-request.create.account", 10)
        val sensitiveAdminPrefixes = listOf(
            "/api/admin/web/users/", "/api/admin/web/directory/", "/api/admin/web/enrollment/",
            "/api/admin/web/merchant-memberships/", "/api/admin/web/partner-applications/", "/api/admin/web/account-deletion-requests/",
        )
        val paymentOperations = Regex("/api/(orders/checkouts(?:/.*)?|returns/[^/]+/refund|settlements/merchant-payouts/evaluate-eligible)")
        val credentialOperations = Regex(
            "/api/(relay/parcels/[^/]+/(release|pickup-code|release-to-rider)|returns/[^/]+/relay-dropoff|" +
                "delivery/missions/[^/]+/(deliver|delivery-pin|relay-release)|rider/missions/[^/]+/delivery/complete|" +
                "orders/[^/]+/(deliveries/[^/]+/delivery-pin|relay-pickups/[^/]+/credential))",
        )
    }
}

private fun isSearch(method: String, path: String): Boolean =
    ((method == HttpMethod.GET.name() || method == HttpMethod.HEAD.name()) && path in searchPaths) ||
        (method == HttpMethod.POST.name() && path == "/api/references/resolve")

private val searchPaths = setOf(
    "/api/admin/web/users/search", "/api/admin/web/merchants/search",
    "/api/admin/web/kyc-verification",
    "/api/admin/web/catalog/listings",
    "/api/catalog/products", "/api/catalog/merchants", "/api/catalog/product-references",
)

private fun isWrite(method: String): Boolean = method in writeMethods

private val writeMethods = setOf(HttpMethod.POST.name(), HttpMethod.PUT.name(), HttpMethod.PATCH.name(), HttpMethod.DELETE.name())

private class ApiRateBudget(val scope: String, maxAttempts: Int) {
    val rule = RateLimitRule(maxAttempts, Duration.ofMinutes(1))
}

private fun InMemoryRateLimiter.allow(budget: ApiRateBudget, subject: String, response: HttpServletResponse): Boolean {
    val decision = consume(budget.scope, subject, budget.rule)
    if (decision.allowed) return true
    response.setHeader("Retry-After", decision.retryAfterSeconds.toString())
    ApiBoundaryErrors.respond(response, HttpStatus.TOO_MANY_REQUESTS.value(), extra = mapOf("retryAfterSeconds" to decision.retryAfterSeconds))
    return false
}
