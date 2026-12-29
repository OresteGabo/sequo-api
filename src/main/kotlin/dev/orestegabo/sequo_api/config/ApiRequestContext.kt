package dev.orestegabo.sequo_api.config

import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.DispatcherType
import jakarta.servlet.FilterChain
import jakarta.servlet.RequestDispatcher
import jakarta.servlet.ServletRequest
import jakarta.servlet.ServletResponse
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.apache.catalina.core.StandardHost
import org.apache.catalina.valves.ErrorReportValve
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory
import org.springframework.boot.web.server.WebServerFactoryCustomizer
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.Ordered
import org.springframework.web.filter.GenericFilterBean
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID

object ApiRequestContext {
    const val HEADER = "X-Request-ID"
    internal const val MDC_KEY = "requestId"

    fun currentId(): String? = MDC.get(MDC_KEY)
}

@Configuration(proxyBeanMethods = false)
class ApiRequestContextConfiguration {
    @Bean
    fun apiRequestContextFilter(): FilterRegistrationBean<ApiRequestContextFilter> =
        FilterRegistrationBean(ApiRequestContextFilter()).apply {
            order = Ordered.HIGHEST_PRECEDENCE + 5
            setDispatcherTypes(DispatcherType.REQUEST, DispatcherType.ASYNC, DispatcherType.ERROR)
        }

    @Bean
    fun suppressTomcatDiagnostics(): WebServerFactoryCustomizer<TomcatServletWebServerFactory> =
        WebServerFactoryCustomizer { factory ->
            factory.addContextCustomizers({ context ->
                (context.parent as? StandardHost)?.errorReportValveClass = SafeTomcatErrorReportValve::class.java.name
            })
        }
}

/** Covers errors before the request can enter a servlet filter, such as a malformed HTTP request. */
class SafeTomcatErrorReportValve : ErrorReportValve() {
    init {
        isShowReport = false
        isShowServerInfo = false
    }
}

class ApiRequestContextFilter : GenericFilterBean() {
    private val requestLogger = LoggerFactory.getLogger(javaClass)
    private val failureLogger = LoggerFactory.getLogger("dev.orestegabo.sequo_api.requests")

    override fun doFilter(request: ServletRequest, response: ServletResponse, chain: FilterChain) {
        val httpRequest = request as HttpServletRequest
        val httpResponse = response as HttpServletResponse
        val id = httpRequest.getAttribute(REQUEST_ID_ATTRIBUTE) as? String ?: UUID.randomUUID().toString().also {
            httpRequest.setAttribute(REQUEST_ID_ATTRIBUTE, it)
        }
        val previousId = ApiRequestContext.currentId()
        MDC.put(ApiRequestContext.MDC_KEY, id)
        httpResponse.setHeader(ApiRequestContext.HEADER, id)
        ApiSecurityHeaders.write(httpRequest, httpResponse)
        try {
            val errorStatus = httpRequest.getAttribute(RequestDispatcher.ERROR_STATUS_CODE) as? Int
            if (httpRequest.dispatcherType == DispatcherType.ERROR && httpRequest.isApiRequest() &&
                errorStatus != null && !httpResponse.isCommitted
            ) {
                val failure = httpRequest.getAttribute(RequestDispatcher.ERROR_EXCEPTION) as? Throwable
                if (failure != null) requestLogger.error("Unhandled API error dispatch requestId={}", id, failure)
                ApiBoundaryErrors.respond(httpResponse, errorStatus)
                return
            }
            chain.doFilter(request, response)
        } catch (failure: Exception) {
            if (!httpRequest.isApiRequest()) throw failure
            requestLogger.error("Unhandled API request failure requestId={}", id, failure)
            if (httpResponse.isCommitted) throw failure
            ApiBoundaryErrors.respond(httpResponse, HttpServletResponse.SC_INTERNAL_SERVER_ERROR)
        } finally {
            if (!httpRequest.isAsyncStarted && httpResponse.status >= 400 &&
                httpRequest.getAttribute(FAILURE_LOGGED_ATTRIBUTE) == null
            ) {
                httpRequest.setAttribute(FAILURE_LOGGED_ATTRIBUTE, true)
                failureLogger.info("HTTP request failed status={} requestId={}", httpResponse.status, id)
            }
            if (previousId == null) MDC.remove(ApiRequestContext.MDC_KEY) else MDC.put(ApiRequestContext.MDC_KEY, previousId)
        }
    }

    private companion object {
        val REQUEST_ID_ATTRIBUTE = ApiRequestContextFilter::class.java.name + ".requestId"
        val FAILURE_LOGGED_ATTRIBUTE = ApiRequestContextFilter::class.java.name + ".failureLogged"
    }
}

internal fun HttpServletRequest.isApiRequest(): Boolean {
    val path = responsePath()
    return path == "/api" || path.startsWith("/api/")
}

private fun HttpServletRequest.responsePath(): String =
    ((getAttribute(RequestDispatcher.ERROR_REQUEST_URI) as? String) ?: requestURI).removePrefix(contextPath)

internal object ApiSecurityHeaders {
    const val PAYMENT_NONCE_ATTRIBUTE = "sequo.payment.cspNonce"
    private const val DEFAULT_CSP = "default-src 'none'; base-uri 'none'; object-src 'none'; frame-ancestors 'none'; form-action 'none'"
    private const val RELAY_CSP = "default-src 'none'; script-src 'self'; style-src 'unsafe-inline'; connect-src 'self'; base-uri 'none'; object-src 'none'; frame-ancestors 'none'; form-action 'self'"
    private const val DELIVERY_REQUEST_CSP = "$DEFAULT_CSP; script-src 'self'; style-src 'self'; connect-src 'self'"
    private const val RESTRICTED_FEATURES = "camera=(), microphone=(), geolocation=(), usb=()"
    private const val DELIVERY_REQUEST_FEATURES = "camera=(), microphone=(), geolocation=(self), usb=(), payment=()"
    private val random = SecureRandom()

    fun write(request: HttpServletRequest, response: HttpServletResponse) {
        val path = request.responsePath()
        val paymentPage = path == "/payments/kkiapay"
        val deliveryRequestPage = path == "/delivery-request.html"
        response.setHeader("X-Content-Type-Options", "nosniff")
        response.setHeader("X-Frame-Options", "DENY")
        response.setHeader("Referrer-Policy", if (paymentPage || deliveryRequestPage) "no-referrer" else "strict-origin-when-cross-origin")
        // Leave the browser's default payment policy in place for the embedded KKiaPay widget.
        val permissions = when {
            deliveryRequestPage -> DELIVERY_REQUEST_FEATURES
            paymentPage -> RESTRICTED_FEATURES
            else -> "$RESTRICTED_FEATURES, payment=()"
        }
        response.setHeader("Permissions-Policy", permissions)
        if (request.isSecure) response.setHeader("Strict-Transport-Security", "max-age=31536000")
        val csp = when (path) {
            "/relay-operator.html" -> RELAY_CSP
            "/payments/kkiapay" -> paymentCsp(request)
            "/delivery-request.html" -> DELIVERY_REQUEST_CSP
            else -> DEFAULT_CSP
        }
        response.setHeader("Content-Security-Policy", csp)
    }

    private fun paymentCsp(request: HttpServletRequest): String {
        val nonce = request.getAttribute(PAYMENT_NONCE_ATTRIBUTE) as? String
            ?: Base64.getEncoder().encodeToString(ByteArray(18).also(random::nextBytes))
                .also { request.setAttribute(PAYMENT_NONCE_ATTRIBUTE, it) }
        return "default-src 'none'; script-src 'self' 'nonce-$nonce' https://cdn.kkiapay.me; " +
            "style-src 'unsafe-inline'; frame-src https://*.kkiapay.me; connect-src 'self' https://*.kkiapay.me wss://*.kkiapay.me; " +
            "img-src 'self' data: https://*.kkiapay.me; base-uri 'none'; object-src 'none'; form-action 'self'; frame-ancestors 'none'"
    }
}

internal object ApiBoundaryErrors {
    private val mapper = ObjectMapper()
    private val preservedHeaders = setOf(
        "allow", "retry-after", "vary", "www-authenticate", "content-security-policy",
        "strict-transport-security", "x-content-type-options", "x-frame-options", "x-xss-protection",
        "referrer-policy", "permissions-policy",
    )

    fun respond(
        response: HttpServletResponse,
        status: Int,
        code: String? = null,
        message: String? = null,
        extra: Map<String, Any> = emptyMap(),
    ) {
        if (response.isCommitted) return
        val headers = response.headerNames.filter {
            val name = it.lowercase()
            name.startsWith("access-control-") || name in preservedHeaders
        }.associateWith { response.getHeaders(it).toList() }
        response.reset()
        for ((name, values) in headers) values.forEach { response.addHeader(name, it) }
        val requestId = ApiRequestContext.currentId()
        if (requestId != null) response.setHeader(ApiRequestContext.HEADER, requestId)
        response.setHeader("Cache-Control", "no-store")
        response.status = status
        response.contentType = "application/json"
        response.characterEncoding = "UTF-8"
        val fallback = when (status) {
            400 -> "invalid_request" to "Check the information you entered and try again."
            401 -> "unauthenticated" to "Sign in again to continue."
            403 -> "forbidden" to "You do not have permission to do this."
            404 -> "not_found" to "The requested information could not be found."
            405 -> "method_not_allowed" to "This action is unavailable here."
            413 -> "upload_too_large" to "The upload exceeds the size limit."
            415 -> "unsupported_media_type" to "This request uses an unsupported format."
            429 -> "rate_limited" to "Too many requests. Please wait before trying again."
            in 500..599 -> "internal_error" to "The service could not complete this request. Try again later."
            else -> "request_failed" to "The request could not be completed."
        }
        val body = linkedMapOf<String, Any>("code" to (code ?: fallback.first), "message" to (message ?: fallback.second))
        if (requestId != null) body["requestId"] = requestId
        body.putAll(extra)
        response.writer.write(mapper.writeValueAsString(body))
    }
}
