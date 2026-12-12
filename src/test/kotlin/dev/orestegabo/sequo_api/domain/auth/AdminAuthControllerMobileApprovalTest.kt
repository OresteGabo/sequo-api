package dev.orestegabo.sequo_api.domain.auth

import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@SpringBootTest
@Transactional
class AdminAuthControllerMobileApprovalTest @Autowired constructor(
    private val controller: AdminAuthController,
    private val requestRepository: AdminLoginRequestRepository,
    private val userRepository: UserRepository,
    private val authRateLimiter: AuthRateLimiter,
    private val tokenService: PasswordResetTokenService,
) {
    @BeforeEach
    fun cleanDatabase() {
        authRateLimiter.resetForTests()
        requestRepository.deleteAll()
        userRepository.deleteAll()
    }

    @Test
    fun adminCanApproveMatchingPendingRequest() {
        val admin = admin("approve@sequo.test")
        val request = pendingRequest(admin)

        val response = approve(admin, request, "abc-def")
        val body = response.body as AdminAuthController.MobileLoginApprovalResponse
        val saved = requestRepository.findById(requireNotNull(request.id)).orElseThrow()

        assertEquals(200, response.statusCode.value())
        assertEquals(AdminLoginRequestStatus.APPROVED, body.status)
        assertNotNull(body.approvedAt)
        assertEquals(requireNotNull(admin.id), saved.approvedByUserId)
    }

    @Test
    fun adminCanRejectMatchingPendingRequestWithSanitizedReason() {
        val admin = admin("reject@sequo.test")
        val request = pendingRequest(admin)

        val response = controller.rejectMobileLoginRequest(
            requireNotNull(admin.id),
            requireNotNull(request.id),
            AdminAuthController.RejectLoginRequest("not_me"),
        )
        val body = response.body as AdminAuthController.MobileLoginApprovalResponse
        val saved = requestRepository.findById(requireNotNull(request.id)).orElseThrow()

        assertEquals(200, response.statusCode.value())
        assertEquals(AdminLoginRequestStatus.REJECTED, body.status)
        assertNotNull(body.rejectedAt)
        assertEquals("not_me", saved.rejectionReason)
    }

    @Test
    fun normalUserCannotApproveAdminLoginRequest() {
        val customer = userRepository.save(
            User(
                email = "approve-customer@sequo.test",
                provider = AuthProvider.GOOGLE,
                roles = mutableSetOf(RoleCode.CUSTOMER),
            )
        )
        val request = pendingRequest(customer)

        val response = approve(customer, request)
        val body = response.body as AdminAuthController.AdminAuthErrorResponse

        assertEquals(403, response.statusCode.value())
        assertEquals("admin_login_approval_denied", body.code)
        assertEquals(AdminLoginRequestStatus.PENDING, requestRepository.findById(requireNotNull(request.id)).orElseThrow().status)
    }

    @Test
    fun adminCannotApproveDifferentEmailRequest() {
        val admin = admin("admin-one@sequo.test")
        val request = pendingRequest(admin("admin-two@sequo.test"))

        val denied = approve(admin, request)

        assertEquals(403, denied.statusCode.value())
        assertEquals(AdminLoginRequestStatus.PENDING, requestRepository.findById(requireNotNull(request.id)).orElseThrow().status)
    }

    @Test
    fun ownerCannotApproveOrRejectDifferentEmailRequest() {
        val superAdmin = userRepository.save(
            User(
                email = "super-approver@sequo.test",
                provider = AuthProvider.APPLE,
                roles = mutableSetOf(RoleCode.SUPER_ADMIN),
            )
        )
        val request = pendingRequest(admin("target-admin@sequo.test"))

        val response = approve(superAdmin, request)

        assertEquals(403, response.statusCode.value())
        assertEquals("admin_login_approval_denied", (response.body as AdminAuthController.AdminAuthErrorResponse).code)
        assertEquals(403, controller.rejectMobileLoginRequest(requireNotNull(superAdmin.id), requireNotNull(request.id)).statusCode.value())
        assertEquals(AdminLoginRequestStatus.PENDING, requestRepository.findById(requireNotNull(request.id)).orElseThrow().status)
    }

    @Test
    fun wrongAndMissingCodesRemainPendingAndAreRateLimited() {
        val admin = admin("approval-limit@sequo.test")
        val request = pendingRequest(admin)
        listOf(null, "", "AAA-AAA").forEach { invalidCode ->
            val response = approve(admin, request, invalidCode)
            assertEquals(400, response.statusCode.value())
            assertEquals("admin_login_code_incorrect", (response.body as AdminAuthController.AdminAuthErrorResponse).code)
        }
        repeat(5) { assertEquals(400, approve(admin, request, "AAA-AAA").statusCode.value()) }
        val limited = approve(admin, request)
        assertEquals(429, limited.statusCode.value())
        assertEquals("rate_limited", (limited.body as AuthController.RateLimitErrorResponse).code)
        assertNotNull(limited.headers["Retry-After"])
        val saved = requestRepository.findById(requireNotNull(request.id)).orElseThrow()
        assertEquals(AdminLoginRequestStatus.PENDING, saved.status)
        assertNull(saved.approvedByUserId)
    }

    @Test
    fun expiredRequestCannotBeApproved() {
        val admin = admin("expired-approval@sequo.test")
        val now = Instant.now().minusSeconds(300)
        val request = requestRepository.save(
            AdminLoginRequest(
                emailNormalized = "expired-approval@sequo.test",
                targetUserId = admin.id,
                codeHash = "e".repeat(64),
                requestedAt = now,
                expiresAt = now.plusSeconds(1),
            )
        )

        val response = approve(admin, request)

        assertEquals(410, response.statusCode.value())
        assertEquals("admin_login_request_expired", (response.body as AdminAuthController.AdminAuthErrorResponse).code)
    }

    @Test
    fun approvedRequestCannotBeRejectedAgain() {
        val admin = admin("already@sequo.test")
        val request = pendingRequest(admin).apply {
            status = AdminLoginRequestStatus.APPROVED
        }
        requestRepository.saveAndFlush(request)

        val response = controller.rejectMobileLoginRequest(
            requireNotNull(admin.id),
            requireNotNull(request.id),
            AdminAuthController.RejectLoginRequest("not_me"),
        )

        assertEquals(403, response.statusCode.value())
    }

    @Test
    fun legacyPendingRequestRequiresTheBrowserToStartAgain() {
        val admin = admin("legacy-approval@sequo.test")
        val request = pendingRequest(admin, targetUserId = null)
        val response = approve(admin, request)
        assertEquals(403, response.statusCode.value())
        assertEquals("admin_login_approval_denied", (response.body as AdminAuthController.AdminAuthErrorResponse).code)
        assertEquals(AdminLoginRequestStatus.PENDING, requestRepository.findById(requireNotNull(request.id)).orElseThrow().status)
    }

    private fun approve(user: User, request: AdminLoginRequest, code: String? = "ABC-DEF") =
        controller.approveMobileLoginRequest(requireNotNull(user.id), requireNotNull(request.id), AdminAuthController.ApproveLoginRequest(code))

    private fun admin(email: String): User = userRepository.save(
        User(
            email = email,
            provider = AuthProvider.GOOGLE,
            roles = mutableSetOf(RoleCode.ADMIN),
        )
    )

    private fun pendingRequest(user: User, targetUserId: String? = user.id): AdminLoginRequest {
        val now = Instant.now()
        return requestRepository.save(
            AdminLoginRequest(
                emailNormalized = requireNotNull(user.email),
                targetUserId = targetUserId,
                codeHash = tokenService.hash("ABCDEF"),
                requestedAt = now,
                expiresAt = now.plusSeconds(180),
            )
        )
    }
}
