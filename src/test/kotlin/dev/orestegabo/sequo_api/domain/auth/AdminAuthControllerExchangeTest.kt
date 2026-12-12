package dev.orestegabo.sequo_api.domain.auth

import org.junit.jupiter.api.BeforeEach
import org.mockito.ArgumentCaptor
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.annotation.Transactional
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@SpringBootTest
@Transactional
class AdminAuthControllerExchangeTest @Autowired constructor(
    private val controller: AdminAuthController,
    private val requestRepository: AdminLoginRequestRepository,
    private val userRepository: UserRepository,
    private val userDeviceRepository: UserDeviceRepository,
    private val authRateLimiter: AuthRateLimiter,
    private val jwtService: JwtService,
) {
    @MockitoBean
    private lateinit var auditService: AdminAuthAuditService

    @BeforeEach
    fun cleanDatabase() {
        Mockito.reset(auditService)
        authRateLimiter.resetForTests()
        userDeviceRepository.deleteAll()
        requestRepository.deleteAll()
        userRepository.deleteAll()
    }

    @Test
    fun approvedRequestExchangesOnceForAdminWebTokens() {
        val admin = userRepository.save(User(email = "exchange@sequo.test", provider = AuthProvider.GOOGLE, roles = mutableSetOf(RoleCode.ADMIN)))
        val start = controller.startLoginRequest(AdminAuthController.LoginRequestStartRequest("exchange@sequo.test")).body as AdminAuthController.LoginRequestStartResponse
        assertEquals(200, approve(admin, start).statusCode.value())

        val response = controller.exchangeLoginRequest(start.requestId, AdminAuthController.ExchangeLoginRequest(start.code, "admin-browser-1"))
        val body = response.body as AdminAuthController.ExchangeLoginResponse
        val access = requireNotNull(jwtService.parseAccessToken(body.accessToken))
        val saved = requestRepository.findById(start.requestId).orElseThrow()

        assertEquals(200, response.statusCode.value())
        assertNotNull(body.refreshToken)
        assertEquals(setOf(RoleCode.ADMIN), access.roles)
        assertEquals(AppSource.SEQUO_ADMIN, requireNotNull(userDeviceRepository.findByDeviceId("admin-browser-1")).appSource)
        assertEquals(AdminLoginRequestStatus.CONSUMED, saved.status)
        assertNotNull(saved.consumedAt)
        assertEquals(401, controller.exchangeLoginRequest(start.requestId, AdminAuthController.ExchangeLoginRequest(start.code, "admin-browser-2")).statusCode.value())

        val auditEvents = capturedAuditEvents()
        assertEquals(
            listOf(
                AdminAuthAuditEventType.LOGIN_REQUEST_CREATED,
                AdminAuthAuditEventType.LOGIN_REQUEST_APPROVED,
                AdminAuthAuditEventType.LOGIN_REQUEST_EXCHANGED,
            ),
            auditEvents.map { it.type },
        )
        assertEquals(listOf(start.requestId, start.requestId, start.requestId), auditEvents.map { it.requestId })
        assertNull(auditEvents.first().userId)
        assertEquals(requireNotNull(admin.id), auditEvents[1].userId)
        assertEquals(requireNotNull(admin.id), auditEvents[2].userId)
    }

    @Test
    fun wrongCodeCannotExchange() {
        val admin = userRepository.save(User(email = "wrong-code@sequo.test", provider = AuthProvider.GOOGLE, roles = mutableSetOf(RoleCode.ADMIN)))
        val start = controller.startLoginRequest(AdminAuthController.LoginRequestStartRequest("wrong-code@sequo.test")).body as AdminAuthController.LoginRequestStartResponse
        assertEquals(200, approve(admin, start).statusCode.value())

        val response = controller.exchangeLoginRequest(start.requestId, AdminAuthController.ExchangeLoginRequest(wrongCode(start.code), "admin-browser-wrong"))

        assertEquals(401, response.statusCode.value())
        assertNull(userDeviceRepository.findByDeviceId("admin-browser-wrong"))
    }

    @Test
    fun repeatedWrongExchangeAttemptsAreRateLimited() {
        val admin = userRepository.save(User(email = "exchange-limit@sequo.test", provider = AuthProvider.GOOGLE, roles = mutableSetOf(RoleCode.ADMIN)))
        val start = controller.startLoginRequest(AdminAuthController.LoginRequestStartRequest("exchange-limit@sequo.test")).body as AdminAuthController.LoginRequestStartResponse
        assertEquals(200, approve(admin, start).statusCode.value())

        repeat(8) {
            assertEquals(
                401,
                controller.exchangeLoginRequest(
                    start.requestId,
                    AdminAuthController.ExchangeLoginRequest(wrongCode(start.code), "wrong-exchange-$it"),
                ).statusCode.value(),
            )
        }
        val blocked = controller.exchangeLoginRequest(
            start.requestId,
            AdminAuthController.ExchangeLoginRequest(wrongCode(start.code), "wrong-exchange-blocked"),
        )

        assertEquals(429, blocked.statusCode.value())
        assertNotNull(blocked.headers["Retry-After"])
        assertNull(userDeviceRepository.findByDeviceId("wrong-exchange-blocked"))
    }

    @Test
    fun pendingAndRejectedRequestsCannotExchange() {
        val pending = controller.startLoginRequest(AdminAuthController.LoginRequestStartRequest("pending-exchange@sequo.test")).body as AdminAuthController.LoginRequestStartResponse
        val admin = userRepository.save(User(email = "rejected-exchange@sequo.test", provider = AuthProvider.GOOGLE, roles = mutableSetOf(RoleCode.ADMIN)))
        val rejected = controller.startLoginRequest(AdminAuthController.LoginRequestStartRequest("rejected-exchange@sequo.test")).body as AdminAuthController.LoginRequestStartResponse
        assertEquals(200, controller.rejectMobileLoginRequest(requireNotNull(admin.id), rejected.requestId, AdminAuthController.RejectLoginRequest("not_me")).statusCode.value())

        assertEquals(401, controller.exchangeLoginRequest(pending.requestId, AdminAuthController.ExchangeLoginRequest(pending.code)).statusCode.value())
        assertEquals(401, controller.exchangeLoginRequest(rejected.requestId, AdminAuthController.ExchangeLoginRequest(rejected.code)).statusCode.value())
    }

    @Test
    fun browserCannotExchangeAfterTheApproverEmailChanges() {
        val email = "exchange-email-change@sequo.test"
        val admin = userRepository.save(User(email = email, roles = mutableSetOf(RoleCode.ADMIN)))
        val start = controller.startLoginRequest(AdminAuthController.LoginRequestStartRequest(email)).body as AdminAuthController.LoginRequestStartResponse
        assertEquals(200, approve(admin, start).statusCode.value())
        admin.email = "changed-exchange-email@sequo.test"
        userRepository.saveAndFlush(admin)

        assertEquals(401, controller.exchangeLoginRequest(start.requestId, AdminAuthController.ExchangeLoginRequest(start.code)).statusCode.value())
        assertEquals(AdminLoginRequestStatus.APPROVED, requestRepository.findById(start.requestId).orElseThrow().status)
    }

    private fun approve(user: User, start: AdminAuthController.LoginRequestStartResponse) =
        controller.approveMobileLoginRequest(requireNotNull(user.id), start.requestId, AdminAuthController.ApproveLoginRequest(start.code))

    private fun wrongCode(code: String): String = (if (code.first() == 'A') 'B' else 'A') + code.drop(1)

    private fun capturedAuditEvents(): List<AdminAuthAuditEvent> {
        val captor = ArgumentCaptor.forClass(AdminAuthAuditEvent::class.java)
        Mockito.verify(auditService, Mockito.atLeastOnce()).record(
            captor.capture() ?: AdminAuthAuditEvent(AdminAuthAuditEventType.LOGIN_REQUEST_CREATED)
        )
        return captor.allValues
    }
}
