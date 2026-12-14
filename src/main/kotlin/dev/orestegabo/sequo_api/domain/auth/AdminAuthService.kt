package dev.orestegabo.sequo_api.domain.auth

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import dev.orestegabo.sequo_api.api.ApiInputPolicy
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.Instant

internal val AdminLoginQrTokenPattern = Regex("[A-Za-z0-9_-]{43}")

data class CreatedAdminLoginRequest(
    val requestId: String,
    val code: String,
    val expiresAt: Instant,
    val pollingIntervalSeconds: Int,
    val exchangeToken: String? = null,
    val qrMatrix: List<String>? = null,
)

data class AdminLoginRequestStatusSnapshot(
    val status: AdminLoginRequestStatus,
    val expiresAt: Instant,
    val approvedAt: Instant?,
    val rejectedAt: Instant?,
)

data class MobileAdminLoginRequestSummary(
    val requestId: String,
    val deviceLabel: String?,
    val browserInfo: String?,
    val requestedAt: Instant,
    val expiresAt: Instant,
    val keypadKeys: String? = null,
    val qrAvailable: Boolean = false,
)

sealed interface AdminLoginApprovalResult

data class AdminLoginApprovalStatus(
    val status: AdminLoginRequestStatus,
    val approvedAt: Instant?,
    val rejectedAt: Instant?,
) : AdminLoginApprovalResult

enum class AdminLoginApprovalFailure : AdminLoginApprovalResult {
    DENIED,
    EXPIRED,
    RESOLVED,
    INCORRECT_CODE,
}

data class AdminLoginExchangeResult(
    val tokens: AuthTokens,
    val user: User,
)

data class AdminEmailCodeRequestResult(
    val expiresInSeconds: Long,
    val retryAfterSeconds: Long,
)

@Service
class AdminAuthService(
    private val adminLoginRequestRepository: AdminLoginRequestRepository,
    private val adminEmailCodeRepository: AdminEmailCodeRepository,
    private val codeService: AdminLoginCodeService,
    private val emailCodeSender: AdminEmailCodeSender,
    private val userRepository: UserRepository,
    private val authService: AuthService,
    private val auditService: AdminAuthAuditService,
    private val accountAccess: AccountAccessPolicy,
    private val tokenService: PasswordResetTokenService,
    private val userDeviceRepository: UserDeviceRepository,
    transactionManager: PlatformTransactionManager,
) {
    private val emailCodeTransaction = TransactionTemplate(transactionManager)

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    fun requestEmailCode(email: String, now: Instant = Instant.now()): AdminEmailCodeRequestResult {
        emailCodeSender.checkAvailability()
        val normalizedEmail = ApiInputPolicy.normalizedIdentityEmail(email)
        val pending = emailCodeTransaction.execute {
            val userId = eligibleAdminByEmail(normalizedEmail)?.id ?: return@execute null
            val generated = codeService.generate(now = now, ttl = EmailCodeTtl)
            val saved = adminEmailCodeRepository.save(AdminEmailCode(
                emailNormalized = normalizedEmail,
                codeHash = generated.codeHash,
                requestedAt = now,
                expiresAt = generated.expiresAt,
                userId = userId,
            ))
            PendingEmailDelivery(requireNotNull(saved.id), userId, generated.code, generated.expiresAt)
        }
        auditService.record(AdminAuthAuditEvent(
            type = AdminAuthAuditEventType.EMAIL_OTP_REQUESTED, occurredAt = now, userId = pending?.userId, requestId = pending?.id,
        ))
        if (pending != null) {
            try {
                emailCodeSender.send(normalizedEmail, pending.code, pending.expiresAt)
            } catch (failure: AdminEmailDeliveryException) {
                // A timed-out send might have delivered the code. Remove only definitively rejected pending codes.
                if (!failure.deliveryUncertain) {
                    emailCodeTransaction.executeWithoutResult {
                        adminEmailCodeRepository.deleteWithStatus(pending.id, AdminEmailCodeStatus.PENDING)
                    }
                }
                auditService.record(AdminAuthAuditEvent(
                    type = AdminAuthAuditEventType.EMAIL_OTP_DELIVERY_FAILED, userId = pending.userId, requestId = pending.id,
                ))
            }
        }
        return AdminEmailCodeRequestResult(
            expiresInSeconds = EmailCodeTtl.seconds,
            retryAfterSeconds = EmailCodeRetryDelay.seconds,
        )
    }

    private class PendingEmailDelivery(val id: String, val userId: String, val code: String, val expiresAt: Instant)

    @Transactional
    fun verifyEmailCode(
        email: String,
        code: String,
        deviceId: String?,
        deviceLabel: String? = null,
        browserInfo: String? = null,
        now: Instant = Instant.now(),
    ): AdminLoginExchangeResult? {
        val normalizedEmail = ApiInputPolicy.normalizedIdentityEmail(email)
        val emailCode = adminEmailCodeRepository.findFirstByEmailNormalizedAndStatusOrderByRequestedAtDesc(
            normalizedEmail,
            AdminEmailCodeStatus.PENDING,
        ) ?: return null
        if (codeService.expired(emailCode.expiresAt, now)) return null
        if (!codeService.verify(code, emailCode.codeHash)) return null
        val user = emailCode.userId
            ?.let { eligibleApprover(it) }
            ?.takeIf { ApiInputPolicy.normalizedIdentityEmail(it.email ?: return null) == normalizedEmail }
            ?: return null
        val safeDeviceId = deviceId?.let { ApiInputPolicy.requiredIdentifier(it, "deviceId") }
            ?: "sequo-admin-email-${requireNotNull(emailCode.id)}"
        val tokens = authService.issueAdminWebTokensForExistingUser(
            userId = requireNotNull(user.id),
            provider = user.provider,
            device = DeviceBinding(
                deviceId = safeDeviceId,
                appSource = AppSource.SEQUO_ADMIN,
                fcmToken = null,
                deviceLabel = ApiInputPolicy.optionalShortText(deviceLabel, "deviceLabel", 255),
                browserInfo = ApiInputPolicy.optionalShortText(browserInfo, "browserInfo", 255),
            ),
        ) ?: return null
        emailCode.status = AdminEmailCodeStatus.CONSUMED
        emailCode.consumedAt = now
        adminEmailCodeRepository.save(emailCode)
        auditService.record(
            AdminAuthAuditEvent(
                type = AdminAuthAuditEventType.EMAIL_OTP_VERIFIED,
                occurredAt = now,
                userId = requireNotNull(user.id),
                requestId = emailCode.id,
            )
        )
        return AdminLoginExchangeResult(tokens, user)
    }

    @Transactional
    fun exchangeLoginRequest(
        requestId: String,
        code: String,
        deviceId: String?,
        deviceLabel: String? = null,
        browserInfo: String? = null,
        exchangeToken: String? = null,
    ): AdminLoginExchangeResult? {
        val request = adminLoginRequestRepository.lockLoginRequest(requestId) ?: return null
        if (request.status != AdminLoginRequestStatus.APPROVED) return null
        if (request.consumedAt != null) return null
        if (!request.hasValidKeypadProof()) return null
        val proofHash = request.browserExchangeTokenHash
        if (proofHash != null && (exchangeToken == null || !BrowserExchangeTokenPattern.matches(exchangeToken) ||
                !tokenService.matches(exchangeToken, proofHash))) return null
        if (!codeService.verify(code, request.codeHash, compactKeypad = request.keypadKeys != null)) return null
        val approvedUserId = request.approvedByUserId ?: return null
        val user = lockMatchingApprover(request, approvedUserId) ?: return null
        val now = Instant.now()
        if (codeService.expired(request.expiresAt, now)) return null
        val safeDeviceId = deviceId?.let { ApiInputPolicy.requiredIdentifier(it, "deviceId") } ?: "sequo-admin-web-$requestId"
        val tokens = authService.issueAdminWebTokensForExistingUser(
            userId = requireNotNull(user.id),
            provider = user.provider,
            device = DeviceBinding(
                deviceId = safeDeviceId,
                appSource = AppSource.SEQUO_ADMIN,
                fcmToken = null,
                deviceLabel = ApiInputPolicy.optionalShortText(deviceLabel, "deviceLabel", 255) ?: request.deviceLabel,
                browserInfo = ApiInputPolicy.optionalShortText(browserInfo, "browserInfo", 255) ?: request.browserInfo,
            ),
        ) ?: return null
        request.status = AdminLoginRequestStatus.CONSUMED
        request.consumedAt = now
        adminLoginRequestRepository.save(request)
        auditService.record(
            AdminAuthAuditEvent(
                type = AdminAuthAuditEventType.LOGIN_REQUEST_EXCHANGED,
                occurredAt = now,
                userId = requireNotNull(user.id),
                requestId = requestId,
            )
        )
        return AdminLoginExchangeResult(tokens, user)
    }

    @Transactional
    fun approveLoginRequest(requestId: String, userId: String, code: String?): AdminLoginApprovalResult {
        val request = adminLoginRequestRepository.lockLoginRequest(requestId) ?: return AdminLoginApprovalFailure.DENIED
        val user = lockMatchingApprover(request, userId) ?: return AdminLoginApprovalFailure.DENIED
        val now = Instant.now()
        pendingRequestFailure(request, now)?.let { return it }
        if (!request.hasValidKeypadProof()) return AdminLoginApprovalFailure.DENIED
        if (code == null || code.length > 16 ||
            !codeService.verify(code, request.codeHash, compactKeypad = request.keypadKeys != null)
        ) {
            auditService.record(
                AdminAuthAuditEvent(
                    type = AdminAuthAuditEventType.LOGIN_REQUEST_APPROVAL_CODE_REJECTED,
                    occurredAt = now,
                    userId = user.id,
                    requestId = requestId,
                )
            )
            return AdminLoginApprovalFailure.INCORRECT_CODE
        }
        return approve(request, user, now)
    }

    @Transactional(readOnly = true)
    fun previewQrLoginRequest(token: String, userId: String, details: JwtAuthenticationDetails): MobileAdminLoginRequestSummary? {
        val sessionId = details.sessionId ?: return null
        if (!AdminLoginQrTokenPattern.matches(token)) return null
        val user = userRepository.findById(userId).orElse(null) ?: return null
        val device = userDeviceRepository.findById(sessionId).orElse(null) ?: return null
        val request = adminLoginRequestRepository.findByQrApprovalTokenHashAndTargetUserId(tokenService.hash(token), userId)
            ?: return null
        val now = Instant.now()
        if (!device.canApproveQr(user, details, now) || !request.matchesApprover(user) || !request.isPendingQr(now)) return null
        return request.mobileSummary(includeKeypad = false)
    }

    @Transactional
    fun approveQrLoginRequest(token: String, userId: String, details: JwtAuthenticationDetails): AdminLoginApprovalStatus? {
        val sessionId = details.sessionId ?: return null
        if (!AdminLoginQrTokenPattern.matches(token)) return null
        val request = adminLoginRequestRepository.lockByQrApprovalTokenHashAndTargetUserId(tokenService.hash(token), userId)
            ?: return null
        val user = lockMatchingApprover(request, userId) ?: return null
        val device = userDeviceRepository.lockByIdAndUserId(sessionId, userId) ?: return null
        val now = Instant.now()
        if (!device.canApproveQr(user, details, now) || !request.isPendingQr(now)) return null
        return approve(request, user, now)
    }

    private fun approve(request: AdminLoginRequest, user: User, now: Instant): AdminLoginApprovalStatus {
        request.status = AdminLoginRequestStatus.APPROVED
        request.approvedAt = now
        request.approvedByUserId = requireNotNull(user.id)
        request.qrApprovalTokenHash = null
        adminLoginRequestRepository.save(request)
        auditService.record(
            AdminAuthAuditEvent(
                type = AdminAuthAuditEventType.LOGIN_REQUEST_APPROVED,
                occurredAt = now,
                userId = requireNotNull(user.id),
                requestId = requireNotNull(request.id),
            )
        )
        return AdminLoginApprovalStatus(
            status = request.status,
            approvedAt = request.approvedAt,
            rejectedAt = request.rejectedAt,
        )
    }

    @Transactional
    fun rejectLoginRequest(requestId: String, userId: String, reason: String?): AdminLoginApprovalStatus? {
        val request = adminLoginRequestRepository.lockLoginRequest(requestId) ?: return null
        val user = lockMatchingApprover(request, userId) ?: return null
        val now = Instant.now()
        if (pendingRequestFailure(request, now) != null) return null
        request.status = AdminLoginRequestStatus.REJECTED
        request.rejectedAt = now
        request.rejectionReason = ApiInputPolicy.optionalShortText(reason, "reason", 100)
        request.qrApprovalTokenHash = null
        adminLoginRequestRepository.save(request)
        auditService.record(
            AdminAuthAuditEvent(
                type = AdminAuthAuditEventType.LOGIN_REQUEST_REJECTED,
                occurredAt = now,
                userId = requireNotNull(user.id),
                requestId = requestId,
            )
        )
        return AdminLoginApprovalStatus(
            status = request.status,
            approvedAt = request.approvedAt,
            rejectedAt = request.rejectedAt,
        )
    }

    @Transactional(readOnly = true)
    fun pendingMobileLoginRequests(userId: String, now: Instant = Instant.now()): List<MobileAdminLoginRequestSummary>? {
        val user = userRepository.findById(userId).orElse(null) ?: return null
        if (!accountAccess.canAuthenticate(user)) return null
        if (user.roles.none { it in AdminApproverRoles }) return null
        val email = user.email ?: return emptyList()
        val normalizedEmail = ApiInputPolicy.normalizedIdentityEmail(email)
        return adminLoginRequestRepository
            .findAllByTargetUserIdAndEmailNormalizedAndStatusAndExpiresAtAfterOrderByRequestedAtDesc(
                userId,
                normalizedEmail,
                AdminLoginRequestStatus.PENDING,
                now,
            )
            .filter { it.hasValidKeypadProof() }
            .map { it.mobileSummary(includeKeypad = true) }
    }

    @Transactional(readOnly = true)
    fun loginRequestStatus(requestId: String, now: Instant = Instant.now()): AdminLoginRequestStatusSnapshot? {
        val request = adminLoginRequestRepository.findById(requestId).orElse(null) ?: return null
        val status = if (request.status == AdminLoginRequestStatus.PENDING && codeService.expired(request.expiresAt, now)) {
            AdminLoginRequestStatus.EXPIRED
        } else {
            request.status
        }
        if (status == AdminLoginRequestStatus.EXPIRED) {
            auditService.record(
                AdminAuthAuditEvent(
                    type = AdminAuthAuditEventType.LOGIN_REQUEST_EXPIRED,
                    occurredAt = now,
                    requestId = requestId,
                )
            )
        }
        return AdminLoginRequestStatusSnapshot(
            status = status,
            expiresAt = request.expiresAt,
            approvedAt = request.approvedAt,
            rejectedAt = request.rejectedAt,
        )
    }

    @Transactional
    fun createLoginRequest(
        email: String,
        deviceLabel: String?,
        browserInfo: String?,
        now: Instant = Instant.now(),
        compactKeypad: Boolean = false,
        qrApproval: Boolean = false,
    ): CreatedAdminLoginRequest {
        val normalizedEmail = ApiInputPolicy.normalizedIdentityEmail(email)
        val targetUserId = eligibleAdminByEmail(normalizedEmail)?.id
        val generatedCode = codeService.generate(now = now, compactKeypad = compactKeypad)
        val exchangeToken = if (compactKeypad) tokenService.generate() else null
        val qrToken = if (compactKeypad && qrApproval) tokenService.generate() else null
        val request = adminLoginRequestRepository.save(
            AdminLoginRequest(
                emailNormalized = normalizedEmail,
                targetUserId = targetUserId,
                codeHash = generatedCode.codeHash,
                deviceLabel = ApiInputPolicy.optionalShortText(deviceLabel, "deviceLabel"),
                browserInfo = ApiInputPolicy.optionalShortText(browserInfo, "browserInfo"),
                requestedAt = now,
                expiresAt = generatedCode.expiresAt,
                keypadKeys = generatedCode.keypadKeys,
                browserExchangeTokenHash = exchangeToken?.tokenHash,
                qrApprovalTokenHash = qrToken?.tokenHash,
            )
        )
        auditService.record(
            AdminAuthAuditEvent(
                type = AdminAuthAuditEventType.LOGIN_REQUEST_CREATED,
                occurredAt = now,
                requestId = requireNotNull(request.id),
            )
        )
        return CreatedAdminLoginRequest(
            requestId = requireNotNull(request.id),
            code = generatedCode.code,
            expiresAt = request.expiresAt,
            pollingIntervalSeconds = PollingIntervalSeconds,
            exchangeToken = exchangeToken?.rawToken,
            qrMatrix = qrToken?.let { qrMatrix(it.rawToken) },
        )
    }

    private fun qrMatrix(token: String): List<String> {
        val matrix = QRCodeWriter().encode("SQ1.$token", BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 4))
        return List(matrix.height) { y ->
            buildString(matrix.width) {
                repeat(matrix.width) { x -> append(if (matrix[x, y]) '1' else '0') }
            }
        }
    }

    private fun AdminLoginRequest.mobileSummary(includeKeypad: Boolean) = MobileAdminLoginRequestSummary(
        requestId = requireNotNull(id), deviceLabel = deviceLabel, browserInfo = browserInfo,
        requestedAt = requestedAt, expiresAt = expiresAt, keypadKeys = keypadKeys.takeIf { includeKeypad },
        qrAvailable = qrApprovalTokenHash != null,
    )

    private fun AdminLoginRequest.isPendingQr(now: Instant): Boolean =
        qrApprovalTokenHash != null && keypadKeys != null && hasValidKeypadProof() && pendingRequestFailure(this, now) == null

    private fun UserDevice.canApproveQr(user: User, details: JwtAuthenticationDetails, now: Instant): Boolean =
        userId == user.id && appSource == AppSource.SEQUO_APP && isAuthenticationSessionActive(now) &&
            details.authorizationVersion == user.authorizationVersion

    private fun AdminLoginRequest.hasValidKeypadProof(): Boolean {
        if (!codeHash.startsWith(CompactCodeHashPrefix)) return keypadKeys == null && browserExchangeTokenHash == null
        val keys = keypadKeys ?: return false
        val proofHash = browserExchangeTokenHash ?: return false
        return codeService.isValidCompactKeypad(keys) && BrowserExchangeTokenPattern.matches(proofHash)
    }

    private fun pendingRequestFailure(request: AdminLoginRequest, now: Instant): AdminLoginApprovalFailure? = when {
        request.status == AdminLoginRequestStatus.EXPIRED -> AdminLoginApprovalFailure.EXPIRED
        request.status != AdminLoginRequestStatus.PENDING -> AdminLoginApprovalFailure.RESOLVED
        codeService.expired(request.expiresAt, now) -> AdminLoginApprovalFailure.EXPIRED
        else -> null
    }

    private fun lockMatchingApprover(request: AdminLoginRequest, userId: String): User? {
        if (request.targetUserId != userId) return null
        val user = userRepository.lockCheckoutOwner(userId) ?: return null
        return user.takeIf { request.matchesApprover(it) }
    }

    private fun AdminLoginRequest.matchesApprover(user: User): Boolean {
        if (targetUserId != user.id || !isEligibleApprover(user)) return false
        val email = user.email ?: return false
        return try {
            ApiInputPolicy.normalizedIdentityEmail(email) == emailNormalized
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    private fun eligibleApprover(userId: String): User? =
        userRepository.findById(userId).orElse(null)?.takeIf(::isEligibleApprover)

    private fun eligibleAdminByEmail(email: String): User? =
        userRepository.findByEmail(email)?.takeIf(::isEligibleApprover)

    private fun isEligibleApprover(user: User): Boolean =
        accountAccess.canAuthenticate(user) && user.roles.any { it in AdminApproverRoles }

    private companion object {
        private const val PollingIntervalSeconds = 2
        private val BrowserExchangeTokenPattern = Regex("[A-Za-z0-9_-]{43}")
        private val EmailCodeTtl = Duration.ofMinutes(5)
        private val EmailCodeRetryDelay = Duration.ofSeconds(60)
        private val AdminApproverRoles = RoleGroups.AdminOnly
    }
}
