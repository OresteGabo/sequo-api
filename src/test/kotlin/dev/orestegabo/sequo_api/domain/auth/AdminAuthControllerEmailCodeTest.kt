package dev.orestegabo.sequo_api.domain.auth

import org.junit.jupiter.api.BeforeEach
import org.mockito.ArgumentCaptor
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@SpringBootTest(properties = ["spring.datasource.url=jdbc:h2:mem:admin_email_otp;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE"])
class AdminAuthControllerEmailCodeTest @Autowired constructor(
    private val controller: AdminAuthController,
    private val emailCodeRepository: AdminEmailCodeRepository,
    private val userRepository: UserRepository,
    private val userDeviceRepository: UserDeviceRepository,
    private val authRateLimiter: AuthRateLimiter,
    private val codeService: AdminLoginCodeService,
    private val jwtService: JwtService,
) {
    @MockitoBean
    private lateinit var emailCodeSender: AdminEmailCodeSender

    @BeforeEach
    fun cleanDatabase() {
        authRateLimiter.resetForTests()
        Mockito.reset(emailCodeSender)
        userDeviceRepository.deleteAll()
        emailCodeRepository.deleteAll()
        userRepository.deleteAll()
    }

    @Test
    fun staffManagerReceivesAnEmailCodeAndCanUseTheNormalAdminLogin() {
        val user = userRepository.saveAndFlush(User(email = "staff-manager@sequo.test", roles = mutableSetOf(RoleCode.STAFF_MANAGER)))
        val response = controller.requestEmailCode(AdminAuthController.EmailCodeRequest(user.email!!))
        assertEquals(200, response.statusCode.value())
        assertEquals(1L, emailCodeRepository.count())
        val delivery = Mockito.mockingDetails(emailCodeSender).invocations.single { it.method.name == "send" }
        assertEquals(user.email, delivery.arguments[0])
        val verified = controller.verifyEmailCode(AdminAuthController.EmailCodeVerifyRequest(user.email!!, delivery.arguments[1] as String, "staff-manager-browser"))
        assertEquals(200, verified.statusCode.value())
        val session = verified.body as AdminAuthController.ExchangeLoginResponse
        assertEquals(setOf(RoleCode.STAFF_MANAGER), jwtService.parseAccessToken(session.accessToken)!!.roles)
    }

    @Test
    fun eligibleAdminReceivesCodeAndCanVerifyForTokens() {
        userRepository.save(User(email = "admin-email@sequo.test", provider = AuthProvider.GOOGLE, roles = mutableSetOf(RoleCode.ADMIN)))

        val requestResponse = controller.requestEmailCode(AdminAuthController.EmailCodeRequest("admin-email@sequo.test"))
        val requestBody = requestResponse.body as AdminAuthController.EmailCodeRequestResponse
        val code = capturedSentCode()

        val verifyResponse = controller.verifyEmailCode(
            AdminAuthController.EmailCodeVerifyRequest(
                email = "admin-email@sequo.test",
                code = code,
                deviceId = "admin-email-browser",
            )
        )
        val verifyBody = verifyResponse.body as AdminAuthController.ExchangeLoginResponse
        val access = requireNotNull(jwtService.parseAccessToken(verifyBody.accessToken))
        val savedCode = emailCodeRepository.findAll().single()

        assertEquals(200, requestResponse.statusCode.value())
        assertEquals("SENT_IF_ELIGIBLE", requestBody.status)
        assertEquals(300, requestBody.expiresInSeconds)
        assertEquals(60, requestBody.retryAfterSeconds)
        assertEquals(200, verifyResponse.statusCode.value())
        assertEquals(setOf(RoleCode.ADMIN), access.roles)
        assertEquals(AppSource.SEQUO_ADMIN, requireNotNull(userDeviceRepository.findByDeviceId("admin-email-browser")).appSource)
        assertEquals(AdminEmailCodeStatus.CONSUMED, savedCode.status)
        assertNotNull(savedCode.consumedAt)
    }

    @Test
    fun nonExistingEmailReturnsGenericSuccessButSendsNothing() {
        val response = controller.requestEmailCode(AdminAuthController.EmailCodeRequest("missing-admin@sequo.test"))
        val body = response.body as AdminAuthController.EmailCodeRequestResponse

        assertEquals(200, response.statusCode.value())
        assertEquals("SENT_IF_ELIGIBLE", body.status)
        assertEquals(0, emailCodeRepository.count())
        Mockito.verify(emailCodeSender).checkAvailability()
        Mockito.verifyNoMoreInteractions(emailCodeSender)
    }

    @Test
    fun repeatedEmailCodeRequestsAndWrongVerificationsAreRateLimited() {
        userRepository.save(User(email = "otp-limit@sequo.test", provider = AuthProvider.GOOGLE, roles = mutableSetOf(RoleCode.ADMIN)))
        val request = AdminAuthController.EmailCodeRequest("otp-limit@sequo.test")

        repeat(5) {
            assertEquals(200, controller.requestEmailCode(request).statusCode.value())
        }
        val blockedRequest = controller.requestEmailCode(request)

        assertEquals(429, blockedRequest.statusCode.value())
        assertNotNull(blockedRequest.headers["Retry-After"])

        authRateLimiter.resetForTests()
        repeat(8) {
            assertEquals(
                401,
                controller.verifyEmailCode(
                    AdminAuthController.EmailCodeVerifyRequest("otp-limit@sequo.test", "ABC-DEF", "otp-limit-wrong-$it")
                ).statusCode.value(),
            )
        }
        val blockedVerify = controller.verifyEmailCode(
            AdminAuthController.EmailCodeVerifyRequest("otp-limit@sequo.test", "ABC-DEF", "otp-limit-blocked")
        )

        assertEquals(429, blockedVerify.statusCode.value())
        assertNotNull(blockedVerify.headers["Retry-After"])
        assertNull(userDeviceRepository.findByDeviceId("otp-limit-blocked"))
    }

    @Test
    fun wrongExpiredAndReusedCodesDoNotIssueTokens() {
        val admin = userRepository.save(User(email = "otp-cases@sequo.test", provider = AuthProvider.GOOGLE, roles = mutableSetOf(RoleCode.ADMIN)))
        controller.requestEmailCode(AdminAuthController.EmailCodeRequest("otp-cases@sequo.test"))
        val validCode = capturedSentCode()

        val wrong = controller.verifyEmailCode(AdminAuthController.EmailCodeVerifyRequest("otp-cases@sequo.test", "ABC-DEF", "wrong-device"))
        assertEquals(401, wrong.statusCode.value())
        assertNull(userDeviceRepository.findByDeviceId("wrong-device"))

        val success = controller.verifyEmailCode(AdminAuthController.EmailCodeVerifyRequest("otp-cases@sequo.test", validCode, "first-device"))
        val reused = controller.verifyEmailCode(AdminAuthController.EmailCodeVerifyRequest("otp-cases@sequo.test", validCode, "reuse-device"))
        assertEquals(200, success.statusCode.value())
        assertEquals(401, reused.statusCode.value())
        assertNull(userDeviceRepository.findByDeviceId("reuse-device"))

        val generated = codeService.generate(now = Instant.parse("2026-10-12T10:00:00Z"))
        emailCodeRepository.save(
            AdminEmailCode(
                emailNormalized = "otp-cases@sequo.test",
                codeHash = generated.codeHash,
                requestedAt = Instant.now().minus(Duration.ofMinutes(10)),
                expiresAt = Instant.now().minus(Duration.ofMinutes(5)),
                userId = requireNotNull(admin.id),
            )
        )
        val expired = controller.verifyEmailCode(AdminAuthController.EmailCodeVerifyRequest("otp-cases@sequo.test", generated.code, "expired-device"))
        assertEquals(401, expired.statusCode.value())
        assertNull(userDeviceRepository.findByDeviceId("expired-device"))
    }

    @Test
    fun nonAdminCannotReceiveUsableCode() {
        userRepository.save(User(email = "customer-only@sequo.test", provider = AuthProvider.GOOGLE, roles = mutableSetOf(RoleCode.CUSTOMER)))

        val response = controller.requestEmailCode(AdminAuthController.EmailCodeRequest("customer-only@sequo.test"))

        assertEquals(200, response.statusCode.value())
        assertEquals(0, emailCodeRepository.count())
        Mockito.verify(emailCodeSender).checkAvailability()
        Mockito.verifyNoMoreInteractions(emailCodeSender)
    }

    @Test
    fun disabledDeliveryReturnsSameUnavailableResponseForEveryAccount() {
        userRepository.save(User(email = "unavailable-admin@sequo.test", roles = mutableSetOf(RoleCode.ADMIN)))
        Mockito.doThrow(AdminEmailDeliveryUnavailableException()).`when`(emailCodeSender).checkAvailability()
        for (email in listOf("unavailable-admin@sequo.test", "unknown@sequo.test")) {
            val response = controller.requestEmailCode(AdminAuthController.EmailCodeRequest(email))
            assertEquals(503, response.statusCode.value())
            assertEquals("admin_email_unavailable", (response.body as AdminAuthController.AdminAuthErrorResponse).code)
        }
        assertEquals(0, emailCodeRepository.count())
    }

    @Test
    fun rejectedProviderDeliveryPersistsNoCodeAndDoesNotRevealAccountEligibility() {
        userRepository.save(User(email = "provider-fail@sequo.test", roles = mutableSetOf(RoleCode.ADMIN)))
        Mockito.doThrow(AdminEmailDeliveryException()).`when`(emailCodeSender).send(
            Mockito.anyString(), Mockito.anyString(), Mockito.any(Instant::class.java) ?: Instant.EPOCH,
        )
        val eligible = controller.requestEmailCode(AdminAuthController.EmailCodeRequest("provider-fail@sequo.test"))
        val unknown = controller.requestEmailCode(AdminAuthController.EmailCodeRequest("unknown@sequo.test"))
        assertEquals(200, eligible.statusCode.value())
        assertEquals(eligible.body, unknown.body)
        assertEquals(0, emailCodeRepository.count())
        assertEquals(401, controller.verifyEmailCode(AdminAuthController.EmailCodeVerifyRequest("provider-fail@sequo.test", "ABC-DEF", "failed-email-device")).statusCode.value())
    }

    @Test
    fun codeIsUsableWhileTheProviderIsStillAcknowledgingDelivery() {
        val email = "receive-before-ack@sequo.test"
        userRepository.save(User(email = email, roles = mutableSetOf(RoleCode.ADMIN)))
        Mockito.doAnswer { invocation ->
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive())
            val code = invocation.getArgument<String>(1)
            val verification = controller.verifyEmailCode(AdminAuthController.EmailCodeVerifyRequest(email, code, "before-ack-browser"))
            assertEquals(200, verification.statusCode.value())
            null
        }.`when`(emailCodeSender).send(Mockito.eq(email) ?: email, Mockito.anyString(), Mockito.any(Instant::class.java) ?: Instant.EPOCH)

        assertEquals(200, controller.requestEmailCode(AdminAuthController.EmailCodeRequest(email)).statusCode.value())
        assertEquals(AdminEmailCodeStatus.CONSUMED, emailCodeRepository.findAll().single().status)
    }

    @Test
    fun unconfirmedDeliveryKeepsTheCommittedCodeUsableWithoutRevealingEligibility() {
        val email = "unconfirmed-delivery@sequo.test"
        userRepository.save(User(email = email, roles = mutableSetOf(RoleCode.ADMIN)))
        Mockito.doThrow(AdminEmailDeliveryException(deliveryUncertain = true)).`when`(emailCodeSender).send(
            Mockito.anyString(), Mockito.anyString(), Mockito.any(Instant::class.java) ?: Instant.EPOCH,
        )
        val eligible = controller.requestEmailCode(AdminAuthController.EmailCodeRequest(email))
        val unknown = controller.requestEmailCode(AdminAuthController.EmailCodeRequest("unconfirmed-unknown@sequo.test"))

        assertEquals(200, eligible.statusCode.value())
        assertEquals(eligible.body, unknown.body)
        assertEquals(AdminEmailCodeStatus.PENDING, emailCodeRepository.findAll().single().status)
        val verified = controller.verifyEmailCode(AdminAuthController.EmailCodeVerifyRequest(email, capturedSentCode(), "unconfirmed-browser"))
        assertEquals(200, verified.statusCode.value())
    }

    private fun capturedSentCode(): String {
        val codeCaptor = ArgumentCaptor.forClass(String::class.java)
        Mockito.verify(emailCodeSender).send(
            Mockito.anyString(),
            codeCaptor.capture() ?: "",
            Mockito.any(Instant::class.java) ?: Instant.EPOCH,
        )
        return codeCaptor.value
    }
}
