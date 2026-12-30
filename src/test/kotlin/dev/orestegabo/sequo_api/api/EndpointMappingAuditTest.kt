package dev.orestegabo.sequo_api.api

import jakarta.servlet.Filter
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.web.bind.annotation.RequestMethod
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@SpringBootTest
class EndpointMappingAuditTest @Autowired constructor(
    @Qualifier("requestMappingHandlerMapping")
    private val handlerMapping: RequestMappingHandlerMapping,
    @Qualifier("springSecurityFilterChain")
    private val security: Filter,
) {
    @Test
    fun activeHttpMappingsHaveNoOverlappingMethodAndPathPairs() {
        val mappings = handlerMapping.handlerMethods.keys.flatMap { mapping ->
            val methods = mapping.methodsCondition.methods.ifEmpty { HTTP_METHODS }
            val consumes = mapping.consumesCondition.expressions.map { it.toString() }.toSet()
            methods.flatMap { method ->
                mapping.patternValues.filter { it != "/error" }.map { pattern -> "$method $pattern" to consumes }
            }
        }
        val overlapping = mappings.groupBy({ it.first }, { it.second })
            .filterValues { it.size > 1 && !it.hasComplementaryConsumes() }

        assertTrue(overlapping.isEmpty(), "Overlapping endpoint mappings: $overlapping")
    }

    private fun List<Set<String>>.hasComplementaryConsumes(): Boolean {
        if (size != 2) return false
        val included = flatten().singleOrNull { !it.startsWith("!") } ?: return false
        val excluded = "!$included"
        return toSet() == setOf(setOf(included), setOf(excluded))
    }

    @Test
    fun retiredAliasesAndLegacyProductRouteAreAbsent() {
        val paths = handlerMapping.handlerMethods.keys.flatMap { it.patternValues }

        assertFalse(paths.contains("/api/customer/orders"))
        assertFalse(paths.contains("/api/customer/notifications"))
        assertFalse(paths.contains("/api/v1/products/{id}/related"))
        assertTrue(paths.contains("/api/catalog/products/{productId}/related"))
    }

    @Test
    fun everyMappedNonPublicApiRouteRejectsAnonymousRequestsBeforeTheController() {
        val protectedRoutes = handlerMapping.handlerMethods.keys.flatMap { mapping ->
            val methods = mapping.methodsCondition.methods.ifEmpty { HTTP_METHODS }
            mapping.patternValues.filter { it.startsWith("/api/") }.flatMap { path -> methods.map { it to path } }
        }.distinct().filterNot { it in PUBLIC_ROUTES }
        assertTrue(protectedRoutes.size > 200, "The fixture must cover protected business routes.")
        protectedRoutes.forEachIndexed { index, (method, path) ->
            val concrete = path.replace(Regex("\\{[^}]+\\}"), "audit-fixture")
            val (status, reachedController) = anonymousRequest(method, concrete, index)
            assertFalse(reachedController, "$method $path bypassed authentication.")
            assertTrue(status == 401 || status == 403, "$method $path returned $status.")
        }
    }

    @Test
    fun newAuthNamespaceRoutesRequireAuthenticationUntilExplicitlyPublished() {
        for (prefix in listOf("/api/auth", "/api/v1/auth")) {
            assertEquals(403 to false, anonymousRequest(RequestMethod.POST, "$prefix/authenticated-only-fixture"))
            assertEquals(403 to false, anonymousRequest(RequestMethod.GET, "$prefix/refresh"))
            assertEquals(200 to true, anonymousRequest(RequestMethod.POST, "$prefix/refresh"))
        }
    }

    private fun anonymousRequest(method: RequestMethod, path: String, index: Int = 0): Pair<Int, Boolean> {
        val request = MockHttpServletRequest(method.name, path).apply {
            remoteAddr = "192.0.${2 + index / 250}.${1 + index % 250}"
        }
        val response = MockHttpServletResponse()
        val chain = MockFilterChain()
        security.doFilter(request, response, chain)
        return response.status to (chain.request != null)
    }

    private companion object {
        val HTTP_METHODS = setOf(RequestMethod.GET, RequestMethod.POST, RequestMethod.PUT, RequestMethod.PATCH, RequestMethod.DELETE)

        // These entry points serve public data or authenticate a credential inside the handler.
        val PUBLIC_ROUTES = buildSet {
            for (prefix in listOf("/api/auth", "/api/v1/auth")) {
                for (suffix in listOf(
                    "/apple/challenge", "/apple/link", "/social/{provider}", "/whatsapp/request", "/whatsapp/verify",
                    "/passkey/authenticate/challenge", "/passkey/authenticate/finish",
                    "/cross-device/initiate", "/refresh", "/logout",
                )) add(RequestMethod.POST to prefix + suffix)
            }
            listOf(
                "/api/auth/development-access", "/api/auth/test-accounts", "/api/admin-auth/development-access",
                "/api/admin-auth/login-requests/{requestId}", "/api/demo/images/{id}",
                "/api/catalog/home", "/api/catalog/weekly-ranking", "/api/catalog/product-references",
                "/api/catalog/product-references/essentials", "/api/catalog/categories", "/api/catalog/merchants",
                "/api/catalog/merchants/{merchantId}", "/api/catalog/merchant-images/{merchantId}/{kind}/{imageId}",
                "/api/catalog/products", "/api/catalog/products/{productId}", "/api/catalog/products/{productId}/related",
                "/api/catalog/products/{productId}/image", "/api/catalog/products/{productId}/customizations",
                "/api/catalog/products/{productId}/gallery/{imageId}/image",
                "/api/catalog/packaged-items", "/api/catalog/packaged-items/{id}", "/api/catalog/packaged-items/{id}/images/{imageId}",
                "/api/catalog/packaged-items/{id}/offers", "/api/catalog/packaged-items/barcode",
                "/api/subscriptions/plans", "/api/payments/providers",
                "/api/partner-applications/{id}/documents",
            ).forEach { add(RequestMethod.GET to it) }
            listOf(
                "/api/auth/development-session", "/api/auth/demo/session", "/api/auth/test-accounts/session",
                "/api/admin-auth/development-access", "/api/admin-auth/development-session",
                "/api/admin-auth/login-requests", "/api/admin-auth/login-requests/{requestId}/exchange",
                "/api/admin-auth/email-codes", "/api/admin-auth/email-codes/verify",
                "/api/delivery-requests/link/view", "/api/delivery-requests/link/reply",
                "/api/partner-applications", "/api/payments/webhooks/yas_togo", "/api/payments/webhooks/moov_africa",
                "/api/partner-applications/{id}/documents/{kind}",
                "/api/payments/kkiapay/webhook", "/api/payments/kkiapay/complete", "/api/catalog/products/{productId}/customizations/quote",
            ).forEach { add(RequestMethod.POST to it) }
        }
    }
}
