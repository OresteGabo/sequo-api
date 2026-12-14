package dev.orestegabo.sequo_api.domain.auth

import com.fasterxml.jackson.annotation.JsonInclude
import dev.orestegabo.sequo_api.api.ApiInputPolicy
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.time.Instant

@RestController
@RequestMapping("/api/admin-auth")
class AdminAuthController(
    private val adminAuthService: AdminAuthService,
    private val authRateLimiter: AuthRateLimiter,
) {
    data class LoginRequestStartRequest(
        val email: String,
        val deviceLabel: String? = null,
        val browserInfo: String? = null,
        val compactKeypad: Boolean? = null,
        val qrApproval: Boolean? = null,
    )

    data class LoginRequestStartResponse(
        val requestId: String,
        val code: String,
        val expiresAt: Instant,
        val pollingIntervalSeconds: Int,
        @get:JsonInclude(JsonInclude.Include.NON_NULL)
        val exchangeToken: String? = null,
        @get:JsonInclude(JsonInclude.Include.NON_NULL)
        val qrMatrix: List<String>? = null,
    )

    data class LoginRequestStatusResponse(
        val status: AdminLoginRequestStatus,
        val expiresAt: Instant,
        val approvedAt: Instant?,
        val rejectedAt: Instant?,
    )

    data class MobileLoginRequestSummaryResponse(
        val requestId: String,
        val deviceLabel: String?,
        val browserInfo: String?,
        val requestedAt: Instant,
        val expiresAt: Instant,
        @get:JsonInclude(JsonInclude.Include.NON_NULL)
        val keypadKeys: String? = null,
        @get:JsonInclude(JsonInclude.Include.NON_DEFAULT)
        val qrAvailable: Boolean = false,
    )

    data class ApproveLoginRequest(val code: String? = null)

    class QrLoginRequest(val token: String? = null)

    data class RejectLoginRequest(
        val reason: String? = null,
    )

    data class MobileLoginApprovalResponse(
        val status: AdminLoginRequestStatus,
        val approvedAt: Instant?,
        val rejectedAt: Instant?,
    )

    data class ExchangeLoginRequest(
        val code: String,
        val deviceId: String? = null,
        val deviceLabel: String? = null,
        val browserInfo: String? = null,
        val exchangeToken: String? = null,
    )

    data class ExchangeLoginResponse(
        val accessToken: String,
        val refreshToken: String,
        val expiresIn: Long,
        val user: AuthController.CurrentUserResponse,
    )

    data class EmailCodeRequest(
        val email: String,
    )

    data class EmailCodeRequestResponse(
        val status: String,
        val expiresInSeconds: Long,
        val retryAfterSeconds: Long,
    )

    data class EmailCodeVerifyRequest(
        val email: String,
        val code: String,
        val deviceId: String? = null,
        val deviceLabel: String? = null,
        val browserInfo: String? = null,
    )

    data class AdminAuthErrorResponse(
        val code: String,
        val message: String,
    )

    @PostMapping("/email-codes/verify")
    fun verifyEmailCode(@RequestBody request: EmailCodeVerifyRequest): ResponseEntity<Any> {
        return try {
            val email = ApiInputPolicy.normalizedIdentityEmail(request.email)
            val code = ApiInputPolicy.requiredShortText(request.code, "code", 16)
            authRateLimiter.checkAdminEmailCodeVerify(email)
            val result = adminAuthService.verifyEmailCode(email, code, request.deviceId, request.deviceLabel, request.browserInfo)
                ?: return ResponseEntity.status(401).body(
                    AdminAuthErrorResponse(
                        code = "admin_email_code_denied",
                        message = "This code could not be verified.",
                    )
                )
            ResponseEntity.ok(
                ExchangeLoginResponse(
                    accessToken = result.tokens.accessToken,
                    refreshToken = result.tokens.refreshToken,
                    expiresIn = result.tokens.expiresIn,
                    user = result.user.toCurrentUserResponse(),
                )
            )
        } catch (e: RateLimitExceededException) {
            rateLimitedResponse(e)
        } catch (e: IllegalArgumentException) {
            invalidEmailCodeRequest()
        }
    }

    @PostMapping("/email-codes")
    fun requestEmailCode(@RequestBody request: EmailCodeRequest): ResponseEntity<Any> {
        return try {
            val email = ApiInputPolicy.normalizedIdentityEmail(request.email)
            authRateLimiter.checkAdminEmailCodeRequest(email)
            val result = adminAuthService.requestEmailCode(email)
            ResponseEntity.ok(
                EmailCodeRequestResponse(
                    status = "SENT_IF_ELIGIBLE",
                    expiresInSeconds = result.expiresInSeconds,
                    retryAfterSeconds = result.retryAfterSeconds,
                )
            )
        } catch (_: AdminEmailDeliveryUnavailableException) {
            ResponseEntity.status(503).body(AdminAuthErrorResponse("admin_email_unavailable", "Email sign-in is temporarily unavailable. Please contact SEQUO support."))
        } catch (e: RateLimitExceededException) {
            rateLimitedResponse(e)
        } catch (e: IllegalArgumentException) {
            invalidEmailCodeRequest()
        }
    }

    @PostMapping("/login-requests/{requestId}/exchange")
    fun exchangeLoginRequest(
        @PathVariable requestId: String,
        @RequestBody request: ExchangeLoginRequest,
    ): ResponseEntity<Any> {
        return try {
            val safeRequestId = ApiInputPolicy.requiredIdentifier(requestId, "requestId")
            val code = ApiInputPolicy.requiredShortText(request.code, "code", 16)
            authRateLimiter.checkAdminLoginExchange(safeRequestId)
            val result = adminAuthService.exchangeLoginRequest(
                requestId = safeRequestId,
                code = code,
                deviceId = request.deviceId,
                deviceLabel = request.deviceLabel,
                browserInfo = request.browserInfo,
                exchangeToken = request.exchangeToken,
            )
                ?: return ResponseEntity.status(401).body(
                    AdminAuthErrorResponse(
                        code = "admin_login_exchange_denied",
                        message = "This login request could not be completed.",
                    )
                )
            ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
                ExchangeLoginResponse(
                    accessToken = result.tokens.accessToken,
                    refreshToken = result.tokens.refreshToken,
                    expiresIn = result.tokens.expiresIn,
                    user = result.user.toCurrentUserResponse(),
                )
            )
        } catch (e: RateLimitExceededException) {
            rateLimitedResponse(e)
        } catch (e: IllegalArgumentException) {
            invalidRequest()
        }
    }

    @PostMapping("/mobile/login-requests/qr/preview")
    fun previewQrLoginRequest(
        authentication: Authentication?,
        @RequestBody(required = false) request: QrLoginRequest?,
    ): ResponseEntity<Any> = withQrRequest(authentication, request) { token, userId, details ->
        adminAuthService.previewQrLoginRequest(token, userId, details)?.toResponse()
    }

    @PostMapping("/mobile/login-requests/qr/approve")
    fun approveQrLoginRequest(
        authentication: Authentication?,
        @RequestBody(required = false) request: QrLoginRequest?,
    ): ResponseEntity<Any> = withQrRequest(authentication, request) { token, userId, details ->
        adminAuthService.approveQrLoginRequest(token, userId, details)?.let {
            MobileLoginApprovalResponse(it.status, it.approvedAt, it.rejectedAt)
        }
    }

    private fun withQrRequest(
        authentication: Authentication?,
        request: QrLoginRequest?,
        action: (String, String, JwtAuthenticationDetails) -> Any?,
    ): ResponseEntity<Any> {
        if (authentication == null || !authentication.isAuthenticated)
            return ResponseEntity.status(401).cacheControl(CacheControl.noStore()).build()
        val userId = authentication.principal as? String
            ?: return ResponseEntity.status(401).cacheControl(CacheControl.noStore()).build()
        val token = request?.token?.takeIf(AdminLoginQrTokenPattern::matches)
        return try {
            authRateLimiter.checkAdminLoginQrApproval(userId, token)
            val details = authentication.details as? JwtAuthenticationDetails ?: return qrDenied()
            val result = token?.let { action(it, userId, details) } ?: return qrDenied()
            ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result)
        } catch (e: RateLimitExceededException) {
            rateLimitedResponse(e)
        }
    }

    private fun qrDenied(): ResponseEntity<Any> = ResponseEntity.status(403).cacheControl(CacheControl.noStore())
        .body(AdminAuthErrorResponse("admin_login_qr_denied", "This sign-in QR code could not be used. Scan a new code or use the browser code."))

    @PostMapping("/mobile/login-requests/{requestId}/approve")
    fun approveMobileLoginRequest(
        @AuthenticationPrincipal userId: String?,
        @PathVariable requestId: String,
        @RequestBody(required = false) request: ApproveLoginRequest?,
    ): ResponseEntity<Any> {
        userId ?: return ResponseEntity.status(401).build()
        return try {
            val safeRequestId = ApiInputPolicy.requiredIdentifier(requestId, "requestId")
            authRateLimiter.checkAdminLoginApproval(userId, safeRequestId)
            when (val result = adminAuthService.approveLoginRequest(safeRequestId, userId, request?.code)) {
                is AdminLoginApprovalStatus -> ResponseEntity.ok().cacheControl(CacheControl.noStore())
                    .body(MobileLoginApprovalResponse(result.status, result.approvedAt, result.rejectedAt))
                is AdminLoginApprovalFailure -> approvalFailure(result)
            }
        } catch (e: RateLimitExceededException) {
            rateLimitedResponse(e)
        } catch (e: IllegalArgumentException) {
            invalidRequest()
        }
    }

    @PostMapping("/mobile/login-requests/{requestId}/reject")
    fun rejectMobileLoginRequest(
        @AuthenticationPrincipal userId: String?,
        @PathVariable requestId: String,
        @RequestBody request: RejectLoginRequest = RejectLoginRequest(),
    ): ResponseEntity<Any> {
        userId ?: return ResponseEntity.status(401).build()
        return try {
            val safeRequestId = ApiInputPolicy.requiredIdentifier(requestId, "requestId")
            val result = adminAuthService.rejectLoginRequest(safeRequestId, userId, request.reason)
                ?: return ResponseEntity.status(403).body(
                    AdminAuthErrorResponse(
                        code = "admin_login_rejection_denied",
                        message = "This login request could not be rejected.",
                    )
                )
            ResponseEntity.ok(MobileLoginApprovalResponse(result.status, result.approvedAt, result.rejectedAt))
        } catch (e: IllegalArgumentException) {
            invalidRequest()
        }
    }

    @GetMapping("/mobile/login-requests")
    fun mobileLoginRequests(@AuthenticationPrincipal userId: String?): ResponseEntity<Any> {
        userId ?: return ResponseEntity.status(401).build()
        val summaries = adminAuthService.pendingMobileLoginRequests(userId)
            ?: return ResponseEntity.status(403).body(
                AdminAuthErrorResponse(
                    code = "admin_login_approval_forbidden",
                    message = "This account cannot approve admin login requests.",
                )
            )
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
            summaries.map { it.toResponse() }
        )
    }

    private fun MobileAdminLoginRequestSummary.toResponse() = MobileLoginRequestSummaryResponse(
        requestId = requestId, deviceLabel = deviceLabel, browserInfo = browserInfo,
        requestedAt = requestedAt, expiresAt = expiresAt, keypadKeys = keypadKeys, qrAvailable = qrAvailable,
    )

    private fun approvalFailure(failure: AdminLoginApprovalFailure): ResponseEntity<Any> {
        val (status, error) = when (failure) {
            AdminLoginApprovalFailure.DENIED -> HttpStatus.FORBIDDEN to
                AdminAuthErrorResponse("admin_login_approval_denied", "This login request could not be approved.")
            AdminLoginApprovalFailure.INCORRECT_CODE -> HttpStatus.BAD_REQUEST to
                AdminAuthErrorResponse("admin_login_code_incorrect", "Enter the code shown in your admin browser.")
            AdminLoginApprovalFailure.EXPIRED -> HttpStatus.GONE to
                AdminAuthErrorResponse("admin_login_request_expired", "This login request has expired.")
            AdminLoginApprovalFailure.RESOLVED -> HttpStatus.CONFLICT to
                AdminAuthErrorResponse("admin_login_request_resolved", "This login request has already been resolved.")
        }
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(error)
    }

    @GetMapping("/login-requests/{requestId}")
    fun loginRequestStatus(@PathVariable requestId: String): ResponseEntity<Any> {
        return try {
            val safeRequestId = ApiInputPolicy.requiredIdentifier(requestId, "requestId")
            val snapshot = adminAuthService.loginRequestStatus(safeRequestId)
                ?: return ResponseEntity.notFound().build()
            ResponseEntity.ok(
                LoginRequestStatusResponse(
                    status = snapshot.status,
                    expiresAt = snapshot.expiresAt,
                    approvedAt = snapshot.approvedAt,
                    rejectedAt = snapshot.rejectedAt,
                )
            )
        } catch (e: IllegalArgumentException) {
            invalidRequest()
        }
    }

    @PostMapping("/login-requests")
    fun startLoginRequest(@RequestBody request: LoginRequestStartRequest): ResponseEntity<Any> {
        return try {
            val email = ApiInputPolicy.normalizedIdentityEmail(request.email)
            authRateLimiter.checkAdminLoginRequest(email)
            val created = adminAuthService.createLoginRequest(
                email = email,
                deviceLabel = request.deviceLabel,
                browserInfo = request.browserInfo,
                compactKeypad = request.compactKeypad == true,
                qrApproval = request.qrApproval == true,
            )
            ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
                LoginRequestStartResponse(
                    requestId = created.requestId,
                    code = created.code,
                    expiresAt = created.expiresAt,
                    pollingIntervalSeconds = created.pollingIntervalSeconds,
                    exchangeToken = created.exchangeToken,
                    qrMatrix = created.qrMatrix,
                )
            )
        } catch (e: RateLimitExceededException) {
            rateLimitedResponse(e)
        } catch (e: IllegalArgumentException) {
            invalidRequest()
        }
    }

    private fun rateLimitedResponse(e: RateLimitExceededException): ResponseEntity<Any> =
        ResponseEntity.status(429)
            .cacheControl(CacheControl.noStore())
            .header("Retry-After", e.retryAfterSeconds.toString())
            .body(
                AuthController.RateLimitErrorResponse(
                    code = "rate_limited",
                    message = "Too many attempts. Please wait before trying again.",
                    retryAfterSeconds = e.retryAfterSeconds,
                )
            )

    private fun invalidRequest(): ResponseEntity<Any> =
        ResponseEntity.badRequest().body(
            AdminAuthErrorResponse(
                code = "invalid_admin_login_request",
                message = "We could not create this login request.",
            )
        )

    private fun invalidEmailCodeRequest(): ResponseEntity<Any> =
        ResponseEntity.badRequest().body(
            AdminAuthErrorResponse(
                code = "invalid_admin_email_code_request",
                message = "We could not complete this request.",
            )
        )

    private fun User.toCurrentUserResponse(): AuthController.CurrentUserResponse =
        AuthController.CurrentUserResponse(
            id = requireNotNull(id),
            phoneNumber = phoneNumber,
            email = email,
            displayName = displayName,
            avatarUrl = avatarUrl,
            provider = provider,
            status = status,
            active = active,
            roles = roles,
            displayEmail = profileDisplayEmail,
            canEditDisplayEmail = canEditDisplayEmail,
        )
}
