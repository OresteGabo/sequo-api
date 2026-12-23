package dev.orestegabo.sequo_api.api

import dev.orestegabo.sequo_api.config.ApiRequestContext
import dev.orestegabo.sequo_api.domain.auth.AccountLinkRequiredException
import dev.orestegabo.sequo_api.domain.auth.AuthProvider
import dev.orestegabo.sequo_api.domain.auth.AuthProviderRequiredException
import dev.orestegabo.sequo_api.domain.auth.DeviceSessionConflict
import dev.orestegabo.sequo_api.domain.auth.EmailAlreadyRegisteredException
import dev.orestegabo.sequo_api.domain.auth.InvalidGoogleTokenException
import dev.orestegabo.sequo_api.domain.auth.RateLimitExceededException
import dev.orestegabo.sequo_api.domain.catalog.CatalogCameraConflict
import dev.orestegabo.sequo_api.domain.catalog.CatalogCameraRejected
import dev.orestegabo.sequo_api.domain.catalog.CatalogCameraStorageUnavailable
import dev.orestegabo.sequo_api.domain.catalog.CatalogGalleryError
import dev.orestegabo.sequo_api.domain.catalog.CatalogPurchaseUnavailable
import dev.orestegabo.sequo_api.domain.catalog.ProductLibraryProblem
import dev.orestegabo.sequo_api.domain.commerce.BargainingInvalidOffer
import dev.orestegabo.sequo_api.domain.commerce.BargainingOfferStale
import dev.orestegabo.sequo_api.domain.commerce.BargainingUnavailable
import dev.orestegabo.sequo_api.domain.commerce.MerchantCatalogStaleProduct
import dev.orestegabo.sequo_api.domain.delivery.MerchantCancellationFailure
import dev.orestegabo.sequo_api.domain.store.MerchantNotAcceptingOrders
import org.slf4j.LoggerFactory
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.web.bind.MissingServletRequestParameterException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException
import org.springframework.web.multipart.MaxUploadSizeExceededException
import org.springframework.web.server.ResponseStatusException

data class ApiErrorResponse(
    val code: String,
    val message: String,
    val details: Map<String, Any?> = emptyMap(),
)

/** An intentionally public message authored by our request validation, rather than exception diagnostics. */
internal class ApiInputException(val publicMessage: String) : IllegalArgumentException(publicMessage)

internal inline fun requireApiInput(condition: Boolean, message: () -> String) {
    if (!condition) throw ApiInputException(message())
}

internal class ApiStatusException(status: HttpStatusCode, val publicMessage: String) :
    ResponseStatusException(status, publicMessage)

private val responseLogger = LoggerFactory.getLogger(ApiExceptionHandler::class.java)

internal fun safeRequestMessage(error: Exception, fallback: String): String = when (error) {
    is ApiInputException -> error.publicMessage
    is ApiStatusException -> error.publicMessage
    else -> {
        responseLogger.warn("Request rejected requestId={}", ApiRequestContext.currentId(), error)
        fallback
    }
}

@RestControllerAdvice
class ApiExceptionHandler {
    @ExceptionHandler(CatalogPurchaseUnavailable::class)
    internal fun purchaseUnavailable(error: CatalogPurchaseUnavailable): ResponseEntity<ApiErrorResponse> =
        errorResponse(HttpStatus.BAD_REQUEST, error.reason.apiCode, error.publicMessage,
            mapOf("productId" to error.productId, "optionIds" to error.optionIds))

    @ExceptionHandler(MerchantNotAcceptingOrders::class)
    internal fun storePaused(error: MerchantNotAcceptingOrders): ResponseEntity<ApiErrorResponse> =
        errorResponse(HttpStatus.BAD_REQUEST, "merchant_not_accepting_orders", requireNotNull(error.message))

    @ExceptionHandler(MerchantCancellationFailure::class)
    fun merchantCancellation(error: MerchantCancellationFailure): ResponseEntity<ApiErrorResponse> =
        ResponseEntity.status(error.status).cacheControl(CacheControl.noStore())
            .body(ApiErrorResponse(error.code, requireNotNull(error.message)))

    @ExceptionHandler(MerchantCatalogStaleProduct::class)
    fun staleProduct(): ResponseEntity<ApiErrorResponse> =
        errorResponse(HttpStatus.CONFLICT, "catalog_product_stale", "This product changed after you opened the editor.")

    @ExceptionHandler(CatalogGalleryError::class)
    fun catalogGallery(error: CatalogGalleryError): ResponseEntity<ApiErrorResponse> =
        errorResponse(error.status, error.code, requireNotNull(error.message))

    @ExceptionHandler(ProductLibraryProblem::class)
    fun productLibrary(error: ProductLibraryProblem): ResponseEntity<ApiErrorResponse> =
        errorResponse(error.status, error.code, requireNotNull(error.message))

    @ExceptionHandler(dev.orestegabo.sequo_api.domain.commerce.MerchantCatalogCreateConflict::class)
    fun catalogCreateConflict(): ResponseEntity<ApiErrorResponse> =
        errorResponse(HttpStatus.CONFLICT, "catalog_create_conflict",
            "This catalog create was already used for a different product state.")

    @ExceptionHandler(CatalogCameraRejected::class)
    fun cameraRejected(error: CatalogCameraRejected): ResponseEntity<ApiErrorResponse> =
        errorResponse(HttpStatus.BAD_REQUEST, error.code, requireNotNull(error.message))

    @ExceptionHandler(CatalogCameraConflict::class)
    fun cameraConflict(): ResponseEntity<ApiErrorResponse> =
        errorResponse(HttpStatus.CONFLICT, "camera_photo_conflict", "This photo changed before the upload could be saved.")

    @ExceptionHandler(CatalogCameraStorageUnavailable::class)
    internal fun cameraStorageUnavailable(error: CatalogCameraStorageUnavailable): ResponseEntity<ApiErrorResponse> {
        responseLogger.error("Photo storage request failed requestId={}", ApiRequestContext.currentId(), error)
        return errorResponse(HttpStatus.SERVICE_UNAVAILABLE, "camera_storage_unavailable", "Photo storage is temporarily unavailable.")
    }

    @ExceptionHandler(dev.orestegabo.sequo_api.domain.payment.PaymentWebhookReceiptConflict::class)
    fun paymentWebhookConflict(error: dev.orestegabo.sequo_api.domain.payment.PaymentWebhookReceiptConflict): ResponseEntity<ApiErrorResponse> =
        errorResponse(HttpStatus.CONFLICT, "payment_webhook_conflict", requireNotNull(error.message))

    @ExceptionHandler(dev.orestegabo.sequo_api.domain.returns.ReturnWriteConflict::class)
    fun returnConflict(error: dev.orestegabo.sequo_api.domain.returns.ReturnWriteConflict): ResponseEntity<ApiErrorResponse> =
        errorResponse(HttpStatus.CONFLICT, "return_conflict", requireNotNull(error.message))

    @ExceptionHandler(dev.orestegabo.sequo_api.domain.commerce.BargainingRetryConflict::class)
    fun bargainingConflict(error: dev.orestegabo.sequo_api.domain.commerce.BargainingRetryConflict): ResponseEntity<ApiErrorResponse> =
        errorResponse(HttpStatus.CONFLICT, "bargaining_conflict", requireNotNull(error.message))

    @ExceptionHandler(BargainingOfferStale::class)
    internal fun bargainingOfferStale(error: BargainingOfferStale): ResponseEntity<ApiErrorResponse> =
        errorResponse(HttpStatus.CONFLICT, "bargaining_offer_stale", requireNotNull(error.message))

    @ExceptionHandler(BargainingUnavailable::class)
    internal fun bargainingUnavailable(error: BargainingUnavailable): ResponseEntity<ApiErrorResponse> =
        errorResponse(HttpStatus.BAD_REQUEST, "bargaining_unavailable", requireNotNull(error.message))

    @ExceptionHandler(BargainingInvalidOffer::class)
    internal fun bargainingInvalidOffer(error: BargainingInvalidOffer): ResponseEntity<ApiErrorResponse> =
        errorResponse(HttpStatus.BAD_REQUEST, "bargaining_offer_invalid", requireNotNull(error.message))

    @ExceptionHandler(IllegalArgumentException::class)
    fun illegalArgument(error: IllegalArgumentException): ResponseEntity<ApiErrorResponse> =
        errorResponse(HttpStatus.BAD_REQUEST, "invalid_request",
            safeRequestMessage(error, "Check the information you entered and try again."))

    @ExceptionHandler(MaxUploadSizeExceededException::class)
    fun uploadTooLarge(): ResponseEntity<ApiErrorResponse> =
        errorResponse(HttpStatus.CONTENT_TOO_LARGE, "upload_too_large", "The upload exceeds the size limit.")

    @ExceptionHandler(HttpMessageNotReadableException::class)
    fun malformedBody(): ResponseEntity<ApiErrorResponse> =
        errorResponse(HttpStatus.BAD_REQUEST, "malformed_json", "The request body is not valid JSON for this endpoint.")

    @ExceptionHandler(MethodArgumentTypeMismatchException::class)
    fun invalidParameter(error: MethodArgumentTypeMismatchException): ResponseEntity<ApiErrorResponse> =
        errorResponse(HttpStatus.BAD_REQUEST, "invalid_parameter", "Parameter '${error.name}' has an invalid value.")

    @ExceptionHandler(MissingServletRequestParameterException::class)
    fun missingParameter(error: MissingServletRequestParameterException): ResponseEntity<ApiErrorResponse> =
        errorResponse(HttpStatus.BAD_REQUEST, "missing_parameter", "Parameter '${error.parameterName}' is required.")

    @ExceptionHandler(RateLimitExceededException::class)
    fun rateLimited(error: RateLimitExceededException): ResponseEntity<ApiErrorResponse> =
        ResponseEntity
            .status(HttpStatus.TOO_MANY_REQUESTS)
            .cacheControl(CacheControl.noStore())
            .header(HttpHeaders.RETRY_AFTER, error.retryAfterSeconds.toString())
            .body(
                ApiErrorResponse(
                    code = "rate_limited",
                    message = "Too many attempts. Please wait before trying again.",
                    details = mapOf("retryAfterSeconds" to error.retryAfterSeconds),
                )
            )

    @ExceptionHandler(AuthProviderRequiredException::class)
    fun authProviderRequired(error: AuthProviderRequiredException): ResponseEntity<ApiErrorResponse> =
        errorResponse(
            HttpStatus.CONFLICT,
            "auth_provider_required",
            "This account uses ${providerLabel(error.requiredProvider)} sign-in. Continue with ${providerLabel(error.requiredProvider)} to access it.",
            mapOf("requiredProvider" to error.requiredProvider),
        )

    @ExceptionHandler(EmailAlreadyRegisteredException::class)
    fun emailAlreadyRegistered(): ResponseEntity<ApiErrorResponse> =
        errorResponse(HttpStatus.CONFLICT, "email_already_registered", "An account already exists for this email.")

    @ExceptionHandler(DeviceSessionConflict::class)
    fun deviceSessionConflict(): ResponseEntity<ApiErrorResponse> =
        ResponseEntity.status(HttpStatus.CONFLICT).cacheControl(CacheControl.noStore()).body(
            ApiErrorResponse("device_session_conflict", "Confirm the account switch to continue on this device."),
        )

    @ExceptionHandler(AccountLinkRequiredException::class)
    fun accountLinkRequired(error: AccountLinkRequiredException): ResponseEntity<ApiErrorResponse> =
        errorResponse(
            HttpStatus.CONFLICT,
            "account_link_required",
            "This email already belongs to an existing ${providerLabel(error.existingProvider)} account. Sign in with that method before linking ${providerLabel(error.attemptedProvider)}.",
            mapOf(
                "requiredProvider" to error.existingProvider,
                "attemptedProvider" to error.attemptedProvider,
            ),
        )

    @ExceptionHandler(InvalidGoogleTokenException::class)
    fun invalidGoogleToken(): ResponseEntity<ApiErrorResponse> =
        errorResponse(
            HttpStatus.UNAUTHORIZED,
            "invalid_google_token",
            "Google sign-in could not be completed with the provided token.",
        )

    private fun errorResponse(
        status: HttpStatus,
        code: String,
        message: String,
        details: Map<String, Any?> = emptyMap(),
    ): ResponseEntity<ApiErrorResponse> =
        ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(ApiErrorResponse(code, message, details))

    private fun providerLabel(provider: AuthProvider): String =
        when (provider) {
            AuthProvider.EMAIL -> "email/password"
            AuthProvider.GOOGLE -> "Google"
            AuthProvider.FACEBOOK -> "Facebook"
            AuthProvider.APPLE -> "Apple"
            AuthProvider.PASSKEY -> "Passkey"
        }
}
