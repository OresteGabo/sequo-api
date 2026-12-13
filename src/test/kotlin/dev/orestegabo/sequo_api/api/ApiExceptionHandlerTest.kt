package dev.orestegabo.sequo_api.api

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import dev.orestegabo.sequo_api.config.ApiRequestContext
import dev.orestegabo.sequo_api.domain.admin.AdminCatalogMediaController
import dev.orestegabo.sequo_api.domain.admin.AdminCatalogMediaService
import dev.orestegabo.sequo_api.domain.auth.AuthProvider
import dev.orestegabo.sequo_api.domain.auth.AuthProviderRequiredException
import dev.orestegabo.sequo_api.domain.auth.RateLimitExceededException
import dev.orestegabo.sequo_api.domain.payment.KkiapayCheckoutService
import dev.orestegabo.sequo_api.domain.payment.KkiapayPaymentController
import org.mockito.Mockito.mock
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.springframework.http.HttpStatus
import org.springframework.web.bind.MissingServletRequestParameterException
import org.springframework.web.server.ResponseStatusException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ApiExceptionHandlerTest {
    private val handler = ApiExceptionHandler()

    @Test
    fun arbitraryExceptionDetailsAreLoggedWithTheRequestIdAndExcludedFromTheResponse() {
        val requestId = "fixture-request-id"
        val privateMessage = "Unexpected JDBC query error near driver configuration: /private/test/connection.cfg"
        val logger = LoggerFactory.getLogger(ApiExceptionHandler::class.java) as Logger
        val report = ListAppender<ILoggingEvent>().apply { start() }
        MDC.put(ApiRequestContext.MDC_KEY, requestId)
        logger.addAppender(report)
        try {
            val response = handler.illegalArgument(IllegalArgumentException(privateMessage))

            assertEquals(400, response.statusCode.value())
            assertEquals("invalid_request", response.body?.code)
            assertEquals("Check the information you entered and try again.", response.body?.message)
            assertEquals(emptyMap(), response.body?.details)
            assertEquals("no-store", response.headers.cacheControl)
            val logged = report.list.single()
            assertTrue(logged.formattedMessage.contains(requestId))
            assertEquals(privateMessage, logged.throwableProxy.message)
            assertTrue(logged.throwableProxy.stackTraceElementProxyArray.isNotEmpty())
        } finally {
            logger.detachAppender(report)
            report.stop()
            MDC.remove(ApiRequestContext.MDC_KEY)
        }
    }

    @Test
    fun deliberateValidationMessagesStayActionableWithoutEchoingTheInput() {
        val error = assertFailsWith<IllegalArgumentException> { ApiInputPolicy.normalizedEmail("invalid-address") }
        assertEquals("email must be a valid email address.", handler.illegalArgument(error).body?.message)
    }

    @Test
    fun controllerSpecificHandlersUsePublicMessagesOnly() {
        val diagnostic = "Unexpected provider result at /private/test/payment.properties"
        val media = AdminCatalogMediaController(mock(AdminCatalogMediaService::class.java))
        val response = media.rejected(ResponseStatusException(HttpStatus.BAD_GATEWAY, diagnostic))
        assertEquals(502, response.statusCode.value())
        assertEquals("catalog_media_rejected", response.body?.get("code"))
        assertFalse(response.body.toString().contains(diagnostic))

        val payments = KkiapayPaymentController(mock(KkiapayCheckoutService::class.java))
        assertFalse(payments.invalidRequest(IllegalArgumentException(diagnostic)).body.toString().contains(diagnostic))
        val expected = "Payment link expired. Open Orders in Sequo to continue."
        val expired = payments.providerFailure(ApiStatusException(HttpStatus.UNAUTHORIZED, expected))
        assertEquals(401, expired.statusCode.value())
        assertEquals(expected, expired.body?.get("message"))
    }

    @Test
    fun rateLimitsExposeRetryAfterThroughTheSharedContract() {
        val response = handler.rateLimited(RateLimitExceededException(12))

        assertEquals(429, response.statusCode.value())
        assertEquals("12", response.headers.getFirst("Retry-After"))
        assertEquals("rate_limited", response.body?.code)
        assertEquals(12L, response.body?.details?.get("retryAfterSeconds"))
    }

    @Test
    fun providerConflictsExposeAStableMachineReadableCode() {
        val response = handler.authProviderRequired(AuthProviderRequiredException(AuthProvider.GOOGLE))

        assertEquals(409, response.statusCode.value())
        assertEquals("auth_provider_required", response.body?.code)
        assertEquals(AuthProvider.GOOGLE, response.body?.details?.get("requiredProvider"))
    }

    @Test
    fun invalidGoogleTokensDoNotExposeProviderRejectionReason() {
        val response = handler.invalidGoogleToken()

        assertEquals(401, response.statusCode.value())
        assertEquals("invalid_google_token", response.body?.code)
        assertEquals("Google sign-in could not be completed with the provided token.", response.body?.message)
        assertEquals(emptyMap(), response.body?.details)
    }

    @Test
    fun malformedAndMissingParametersUseBadRequestResponses() {
        assertEquals("malformed_json", handler.malformedBody().body?.code)
        assertEquals(
            "missing_parameter",
            handler.missingParameter(MissingServletRequestParameterException("limit", "int")).body?.code,
        )
    }
}
