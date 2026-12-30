package dev.orestegabo.sequo_api.domain.auth

import dev.orestegabo.sequo_api.config.AccountApiRateLimitFilter
import dev.orestegabo.sequo_api.config.ApiBoundaryErrors
import dev.orestegabo.sequo_api.config.ApiContentTypeFilter
import dev.orestegabo.sequo_api.config.ApiRequestContext
import dev.orestegabo.sequo_api.config.ApiRequestRateLimitFilter
import dev.orestegabo.sequo_api.config.isApiRequest
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.web.AuthenticationEntryPoint
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.access.AccessDeniedHandlerImpl
import org.springframework.security.web.access.intercept.AuthorizationFilter
import org.springframework.security.web.authentication.DelegatingAuthenticationEntryPoint
import org.springframework.security.web.authentication.Http403ForbiddenEntryPoint
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter
import org.springframework.security.web.firewall.HttpStatusRequestRejectedHandler
import org.springframework.security.web.firewall.RequestRejectedHandler
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher
import org.springframework.security.web.util.matcher.OrRequestMatcher
import org.springframework.security.web.util.matcher.RequestMatcher
import org.springframework.web.cors.CorsConfiguration
import org.springframework.web.cors.CorsConfigurationSource
import org.springframework.web.cors.UrlBasedCorsConfigurationSource

@Configuration
@EnableWebSecurity
@EnableMethodSecurity
class SecurityConfig(
    private val jwtAuthenticationFilter: JwtAuthenticationFilter,
    private val inMemoryRateLimiter: InMemoryRateLimiter,
    private val rateLimitClientSubjects: RateLimitClientSubjects,
    @Value("\${sequo.security.cors.allowed-origins:}")
    corsAllowedOrigins: List<String>
) {
    private val allowedOrigins = corsAllowedOrigins.map(String::trim).filter(String::isNotBlank)

    @Bean
    fun securityFilterChain(http: HttpSecurity): SecurityFilterChain {
        val paths = PathPatternRequestMatcher.withDefaults()
        val websocketPath = paths.matcher(HttpMethod.GET, "/ws")
        // Browsers send the bearer token in STOMP CONNECT, after an origin-checked upgrade.
        val browserWebSocketUpgrade = RequestMatcher { request ->
            websocketPath.matches(request) && request.queryString.isNullOrEmpty() &&
                request.getHeader(HttpHeaders.ORIGIN) in allowedOrigins &&
                request.getHeader(HttpHeaders.UPGRADE).equals("websocket", ignoreCase = true) &&
                request.getHeaders(HttpHeaders.CONNECTION).asSequence().any { header ->
                    header.split(',').any { it.trim().equals("upgrade", ignoreCase = true) }
                }
        }
        val publicHealthPaths = arrayOf("/actuator/health", "/actuator/health/liveness", "/actuator/health/readiness")
        val publicAuthPostRoutes = listOf("/api/auth", "/api/v1/auth").flatMap { prefix ->
            listOf(
                "/apple/challenge", "/apple/link", "/social/{provider}",
                "/whatsapp/request", "/whatsapp/verify",
                "/passkey/authenticate/challenge", "/passkey/authenticate/finish",
                "/cross-device/initiate", "/refresh", "/logout",
            ).map { prefix + it }
        }.toTypedArray()
        val renewableSessionPaths = OrRequestMatcher(
            paths.matcher("/api/auth/me"),
            paths.matcher("/api/v1/auth/me"),
            paths.matcher("/api/auth/me/display-email"),
            paths.matcher("/api/v1/auth/me/display-email"),
            paths.matcher("/api/admin-auth/mobile/**"),
            paths.matcher(HttpMethod.POST, "/api/admin-auth/apple-link"),
            paths.matcher("/api/partner-applications/vendor/me"),
            paths.matcher(HttpMethod.POST, "/api/partner-applications/vendor/me/documents/{kind}"),
            paths.matcher("/api/partner-applications/rider/me"),
            paths.matcher(HttpMethod.POST, "/api/partner-applications/rider/me/verification-method"),
            paths.matcher(HttpMethod.POST, "/api/partner-applications/rider/me/review-requests/{requestId}/respond"),
            paths.matcher("/api/merchant/storefront/profile/**"),
            paths.matcher("/api/merchant/moderation/**"),
            paths.matcher(HttpMethod.POST, "/api/shop-reports"),
            paths.matcher("/api/merchant/catalog/packaged-item-requests"),
            paths.matcher(HttpMethod.GET, "/api/merchant/catalog/products"),
            paths.matcher(HttpMethod.GET, "/api/merchant/catalog/readiness"),
            paths.matcher(HttpMethod.GET, "/api/merchant/catalog/products/{productId}/image"),
            paths.matcher(HttpMethod.GET, "/api/merchant/catalog/products/{productId}/gallery"),
            paths.matcher(HttpMethod.GET, "/api/merchant/catalog/products/{productId}/gallery/{imageId}/image"),
            paths.matcher(HttpMethod.PUT, "/api/merchant/catalog/products/{productId}/gallery"),
            paths.matcher(HttpMethod.PUT, "/api/merchant/catalog/products/{productId}/customizations"),
            paths.matcher(HttpMethod.PUT, "/api/merchant/catalog/products/{productId}/availability"),
            paths.matcher(HttpMethod.POST, "/api/merchant/catalog/products/{productId}/activate"),
            paths.matcher(HttpMethod.POST, "/api/merchant/catalog/products/{productId}/deactivate"),
            paths.matcher(HttpMethod.POST, "/api/merchant/catalog/products"),
            paths.matcher(HttpMethod.POST, "/api/merchant/catalog/products/{productId}/photos"),
            paths.matcher(HttpMethod.POST, "/api/merchant/catalog/products/{productId}/photos/camera"),
            paths.matcher(HttpMethod.POST, "/api/merchant/catalog/products/{productId}/gallery/photos/camera"),
            paths.matcher(HttpMethod.PATCH, "/api/merchant/catalog/products/{productId}"),
            paths.matcher("/api/rider/missions/**"),
            paths.matcher("/api/rider/payouts/account"),
            paths.matcher("/api/rider/zones/preferences"),
            paths.matcher("/api/notifications/inbox/**"),
            paths.matcher("/api/admin/web/notifications/**"),
            paths.matcher(HttpMethod.POST, "/api/admin/web/merchants/{merchantId}/catalog/offers"),
            paths.matcher("/api/notifications/devices/**"),
            paths.matcher("/api/notifications/preferences/**"),
            paths.matcher("/api/delivery-requests/**"),
        )
        val defaultEntryPoint = Http403ForbiddenEntryPoint()
        val entryPoint = DelegatingAuthenticationEntryPoint(
            linkedMapOf(renewableSessionPaths to AuthenticationEntryPoint { _, response, _ ->
                ApiBoundaryErrors.respond(response, HttpStatus.UNAUTHORIZED.value())
            })
        ).apply {
            setDefaultEntryPoint { request, response, denied ->
                if (request.isApiRequest()) ApiBoundaryErrors.respond(response, HttpStatus.FORBIDDEN.value())
                else defaultEntryPoint.commence(request, response, denied)
            }
        }
        val defaultDeniedHandler = AccessDeniedHandlerImpl()
        http
            .exceptionHandling {
                it.authenticationEntryPoint(entryPoint).accessDeniedHandler { request, response, denied ->
                    if (request.isApiRequest()) ApiBoundaryErrors.respond(response, HttpStatus.FORBIDDEN.value())
                    else defaultDeniedHandler.handle(request, response, denied)
                }
            }
            .cors { }
            .csrf { it.disable() }
            .sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
            .authorizeHttpRequests { auth ->
                auth
                    .requestMatchers(browserWebSocketUpgrade).permitAll()
                    .requestMatchers(HttpMethod.GET, "/relay-operator.html", "/relay-operator.js", "/api/demo/images/*").permitAll()
                    .requestMatchers(HttpMethod.GET, "/delivery-request.html", "/delivery-request.css", "/delivery-request.js").permitAll()
                    .requestMatchers(HttpMethod.POST, "/api/delivery-requests/link/view", "/api/delivery-requests/link/reply").permitAll()
                    .requestMatchers(HttpMethod.GET, *publicHealthPaths).permitAll()
                    .requestMatchers(HttpMethod.HEAD, *publicHealthPaths).permitAll()
                    .requestMatchers("/actuator/health/**").denyAll()
                    .requestMatchers(HttpMethod.POST, "/api/admin-auth/apple-link").authenticated()
                    .requestMatchers(HttpMethod.POST, *publicAuthPostRoutes).permitAll()
                    .requestMatchers(HttpMethod.GET, "/api/auth/development-access", "/api/auth/test-accounts").permitAll()
                    .requestMatchers(
                        HttpMethod.POST, "/api/auth/development-session", "/api/auth/demo/session", "/api/auth/test-accounts/session",
                    ).permitAll()
                    .requestMatchers(HttpMethod.POST, "/api/partner-applications").permitAll()
                    .requestMatchers(HttpMethod.GET, "/api/partner-applications/{id}/documents").permitAll()
                    .requestMatchers(HttpMethod.POST, "/api/partner-applications/{id}/documents/{kind}").permitAll()
                    .requestMatchers(HttpMethod.POST, "/api/admin-auth/login-requests").permitAll()
                    .requestMatchers(HttpMethod.GET, "/api/admin-auth/login-requests/*").permitAll()
                    .requestMatchers(HttpMethod.POST, "/api/admin-auth/login-requests/*/exchange").permitAll()
                    .requestMatchers(HttpMethod.POST, "/api/admin-auth/email-codes").permitAll()
                    .requestMatchers(HttpMethod.POST, "/api/admin-auth/email-codes/verify").permitAll()
                    .requestMatchers(HttpMethod.GET, "/api/admin-auth/development-access").permitAll()
                    .requestMatchers(HttpMethod.POST, "/api/admin-auth/development-access").permitAll()
                    .requestMatchers(HttpMethod.POST, "/api/admin-auth/development-session").permitAll()
                    .requestMatchers("/api/admin-auth/mobile/**").authenticated()
                    .requestMatchers(HttpMethod.POST,
                        "/api/admin/web/catalog/packaged-offer-links/approve", "/api/admin/web/catalog/packaged-offer-links/reverse",
                    ).hasAnyRole(*RoleGroups.StaffManagers.map { it.name }.toTypedArray())
                    .requestMatchers(
                        "/api/admin/web/merchants/*/catalog/offers",
                        "/api/admin/web/catalog/packaged-items", "/api/admin/web/catalog/packaged-items/**",
                        "/api/admin/web/catalog/packaged-families",
                        "/api/admin/web/catalog/packaged-brands", "/api/admin/web/catalog/packaged-brands/**",
                        "/api/admin/web/catalog/packaged-item-requests", "/api/admin/web/catalog/packaged-item-requests/**",
                        "/api/admin/web/catalog/packaged-offer-links", "/api/admin/web/catalog/packaged-offer-links/**",
                    ).hasAnyRole(*RoleGroups.AdminOnly.map { it.name }.toTypedArray())
                    .requestMatchers("/api/merchant/catalog/packaged-item-requests")
                    .hasAnyRole(RoleCode.MERCHANT_OWNER.name, RoleCode.MERCHANT_STAFF.name)
                    .requestMatchers("/api/rider/payouts/account", "/api/rider/zones/preferences").hasRole(RoleCode.COURIER.name)
                    .requestMatchers(
                        "/api/shop-reports",
                        "/api/cart/**",
                        "/api/delivery-requests/**",
                        "/api/orders/**",
                        "/api/customer/profile",
                        "/api/customer/addresses/**",
                        "/api/subscriptions/me",
                        "/api/referrals/credits",
                    ).hasRole(RoleCode.CUSTOMER.name)
                    .requestMatchers(HttpMethod.POST, "/api/payments/webhooks/yas_togo", "/api/payments/webhooks/moov_africa", "/api/payments/kkiapay/webhook", "/api/payments/kkiapay/complete").permitAll()
                    .requestMatchers(HttpMethod.POST, "/api/catalog/products/*/customizations/quote").permitAll()
                    .requestMatchers(
                        HttpMethod.GET,
                        "/api/catalog/home",
                        "/api/catalog/weekly-ranking",
                        "/api/catalog/packaged-items",
                        "/api/catalog/packaged-items/*",
                        "/api/catalog/packaged-items/*/offers",
                        "/api/catalog/packaged-items/*/images/*",
                        "/api/catalog/product-references",
                        "/api/catalog/product-references/essentials",
                        "/api/catalog/categories",
                        "/api/catalog/merchants",
                        "/api/catalog/merchants/*",
                        "/api/catalog/merchant-images/*/*/*",
                        "/api/catalog/products",
                        "/api/catalog/products/*",
                        "/api/catalog/products/*/related",
                        "/api/catalog/products/*/image",
                        "/api/catalog/products/*/gallery/*/image",
                        "/api/catalog/products/*/customizations",
                        "/api/subscriptions/plans",
                        "/api/payments/providers",
                        "/payments/kkiapay",
                    ).permitAll()
                    .anyRequest().authenticated()
            }
            .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter::class.java)
            .addFilterBefore(ApiRequestRateLimitFilter(inMemoryRateLimiter, rateLimitClientSubjects), JwtAuthenticationFilter::class.java)
            .addFilterAfter(AccountApiRateLimitFilter(inMemoryRateLimiter), AuthorizationFilter::class.java)
            .addFilterAfter(ApiContentTypeFilter(), AccountApiRateLimitFilter::class.java)
        
        return http.build()
    }

    @Bean
    fun requestRejectedHandler(): RequestRejectedHandler =
        HttpStatusRequestRejectedHandler(HttpStatus.FORBIDDEN.value())

    @Bean
    fun corsConfigurationSource(): CorsConfigurationSource {
        val configuration = CorsConfiguration().apply {
            allowedOrigins = this@SecurityConfig.allowedOrigins
            allowedMethods = listOf("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")
            allowedHeaders = listOf("Authorization", "Content-Type", "Accept", "X-Requested-With")
            exposedHeaders = listOf("Retry-After", ApiRequestContext.HEADER)
            allowCredentials = true
            maxAge = 3600
        }

        return UrlBasedCorsConfigurationSource().apply {
            registerCorsConfiguration("/**", configuration)
        }
    }
}
