package dev.orestegabo.sequo_api.domain.auth

import jakarta.servlet.http.HttpServletRequest
import org.springframework.stereotype.Component
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import java.time.Clock
import java.time.Duration
import java.time.Instant

data class RateLimitRule(
    val maxAttempts: Int,
    val window: Duration,
) {
    init {
        require(maxAttempts > 0) { "maxAttempts must be positive." }
        require(!window.isNegative && !window.isZero) { "window must be positive." }
    }
}

data class RateLimitDecision(
    val allowed: Boolean,
    val retryAfterSeconds: Long,
    val remainingAttempts: Int,
)

class RateLimitExceededException(
    val retryAfterSeconds: Long,
) : RuntimeException("Too many attempts. Please wait before trying again.")

/** Leaky buckets with bounded state per JVM. All bucket updates and reclamation are atomic. */
@Component
class InMemoryRateLimiter internal constructor(private val maxCounters: Int, private val clock: Clock = Clock.systemUTC()) {
    constructor() : this(MAX_COUNTERS)

    private val counters = HashMap<Pair<String, String>, WindowCounter>()
    private var nextCleanupAt: Instant = Instant.MIN

    @Synchronized
    fun consume(
        scope: String,
        subject: String,
        rule: RateLimitRule,
        occurredAt: Instant = clock.instant(),
    ): RateLimitDecision {
        require(scope.isNotBlank()) { "scope cannot be blank." }
        require(subject.isNotBlank()) { "subject cannot be blank." }
        if (!occurredAt.isBefore(nextCleanupAt)) {
            counters.values.removeIf { !it.expiresAt.isAfter(occurredAt) }
            nextCleanupAt = occurredAt.plusSeconds(CLEANUP_SECONDS)
        }

        val key = scope to subject
        val counter = counters[key] ?: run {
            // Refuse new keys at capacity while honoring already established budgets.
            if (counters.size >= maxCounters) return rejected(Duration.between(occurredAt, nextCleanupAt).toMillis())
            WindowCounter(occurredAt).also { counters[key] = it }
        }
        val intervalMillis = (rule.window.toMillis() / rule.maxAttempts).coerceAtLeast(1)
        val now = maxOf(occurredAt, counter.lastLeakAt)
        val elapsedMillis = Duration.between(counter.lastLeakAt, now).toMillis()
        val leaked = (elapsedMillis / intervalMillis).coerceAtMost(counter.level.toLong())
        counter.level -= leaked.toInt()
        counter.lastLeakAt = if (counter.level == 0) now else counter.lastLeakAt.plusMillis(leaked * intervalMillis)
        if (counter.level >= rule.maxAttempts) {
            val remainingMillis = intervalMillis - Duration.between(counter.lastLeakAt, now).toMillis()
            return rejected(remainingMillis)
        }

        counter.level += 1
        counter.expiresAt = counter.lastLeakAt.plusMillis(intervalMillis * counter.level)
        return RateLimitDecision(allowed = true, retryAfterSeconds = 0, remainingAttempts = rule.maxAttempts - counter.level)
    }

    @Synchronized
    fun resetForTests() {
        counters.clear()
        nextCleanupAt = Instant.MIN
    }

    private fun rejected(waitMillis: Long) = RateLimitDecision(
        allowed = false,
        retryAfterSeconds = ((waitMillis + 999) / 1000).coerceAtLeast(1),
        remainingAttempts = 0,
    )

    private class WindowCounter(var lastLeakAt: Instant) {
        var level = 0
        var expiresAt = lastLeakAt
    }

    private companion object {
        const val MAX_COUNTERS = 50_000
        const val CLEANUP_SECONDS = 15L
    }
}

@Component
class AuthRateLimiter(
    private val rateLimiter: InMemoryRateLimiter,
    private val subjects: RateLimitClientSubjects,
) {
    fun checkSignUp(email: String) {
        enforce("auth.signup.ip", clientSubject(), SIGNUP_BY_IP)
        enforce("auth.signup.email", normalizedSubject(email), SIGNUP_BY_EMAIL)
    }

    fun checkEmailLogin(email: String) {
        enforce("auth.login.ip", clientSubject(), LOGIN_BY_IP)
        enforce("auth.login.email", normalizedSubject(email), LOGIN_BY_EMAIL)
    }

    fun checkSocialLogin(provider: AuthProvider) {
        enforce("auth.social.ip", clientSubject(), SOCIAL_LOGIN_BY_IP)
        enforce("auth.social.provider", "${clientSubject()}:${provider.name}", SOCIAL_LOGIN_BY_PROVIDER)
    }

    fun checkOtpRequest(phoneNumber: String) {
        enforce("auth.otp.request.ip", clientSubject(), OTP_REQUEST_BY_IP)
        enforce("auth.otp.request.phone", normalizedSubject(phoneNumber), OTP_REQUEST_BY_PHONE)
    }

    fun checkOtpVerify(phoneNumber: String) {
        enforce("auth.otp.verify.ip", clientSubject(), OTP_VERIFY_BY_IP)
        enforce("auth.otp.verify.phone", normalizedSubject(phoneNumber), OTP_VERIFY_BY_PHONE)
    }

    fun checkPasskey(subject: String) {
        enforce("auth.passkey.ip", clientSubject(), PASSKEY_BY_IP)
        enforce("auth.passkey.subject", normalizedSubject(subject), PASSKEY_BY_SUBJECT)
    }

    fun checkCrossDevice(phoneNumber: String) {
        enforce("auth.cross-device.ip", clientSubject(), CROSS_DEVICE_BY_IP)
        enforce("auth.cross-device.phone", normalizedSubject(phoneNumber), CROSS_DEVICE_BY_PHONE)
    }

    fun checkAdminLoginRequest(email: String) {
        enforce("auth.admin-login.request.ip", clientSubject(), ADMIN_LOGIN_REQUEST_BY_IP)
        enforce("auth.admin-login.request.email", normalizedSubject(email), ADMIN_LOGIN_REQUEST_BY_EMAIL)
    }

    fun checkAdminDevelopmentSession() {
        enforce("auth.admin-development.ip", clientSubject(), ADMIN_LOGIN_REQUEST_BY_IP)
    }

    fun checkAdminLoginExchange(requestId: String) {
        enforce("auth.admin-login.exchange.ip", clientSubject(), ADMIN_LOGIN_EXCHANGE_BY_IP)
        enforce("auth.admin-login.exchange.request", normalizedSubject(requestId), ADMIN_LOGIN_EXCHANGE_BY_REQUEST)
    }

    fun checkAdminLoginApproval(userId: String, requestId: String) {
        checkAdminLoginApprovalActor(userId)
        enforce("auth.admin-login.approval.request", normalizedSubject("$userId:$requestId"), ADMIN_LOGIN_EXCHANGE_BY_REQUEST)
    }

    fun checkAdminLoginQrApproval(userId: String, token: String?) {
        checkAdminLoginApprovalActor(userId)
        if (token != null) {
            enforce("auth.admin-login.approval.qr", rateLimitSubjectHash("$userId:$token"), ADMIN_LOGIN_EXCHANGE_BY_REQUEST)
        }
    }

    private fun checkAdminLoginApprovalActor(userId: String) {
        enforce("auth.admin-login.approval.ip", clientSubject(), ADMIN_LOGIN_EXCHANGE_BY_IP)
        enforce("auth.admin-login.approval.user", normalizedSubject(userId), ADMIN_LOGIN_APPROVAL_BY_USER)
    }

    fun checkAppleOwnerLinkStart(userId: String) {
        enforce("auth.apple-owner-link.start.ip", clientSubject(), ADMIN_LOGIN_REQUEST_BY_IP)
        enforce("auth.apple-owner-link.start.owner", normalizedSubject(userId), ADMIN_LOGIN_REQUEST_BY_EMAIL)
    }

    fun checkAppleOwnerLinkComplete(linkToken: String) {
        enforce("auth.apple-owner-link.complete.ip", clientSubject(), ADMIN_LOGIN_EXCHANGE_BY_IP)
        enforce("auth.apple-owner-link.complete.token", rateLimitSubjectHash(linkToken), ADMIN_LOGIN_EXCHANGE_BY_REQUEST)
    }

    fun checkAdminEmailCodeRequest(email: String) {
        enforce("auth.admin-email-code.request.ip", clientSubject(), ADMIN_EMAIL_CODE_REQUEST_BY_IP)
        enforce("auth.admin-email-code.request.email", normalizedSubject(email), ADMIN_EMAIL_CODE_REQUEST_BY_EMAIL)
    }

    fun checkAdminEmailCodeVerify(email: String) {
        enforce("auth.admin-email-code.verify.ip", clientSubject(), ADMIN_EMAIL_CODE_VERIFY_BY_IP)
        enforce("auth.admin-email-code.verify.email", normalizedSubject(email), ADMIN_EMAIL_CODE_VERIFY_BY_EMAIL)
    }

    fun checkRefresh(refreshToken: String) {
        enforce("auth.refresh.ip", clientSubject(), REFRESH_BY_IP)
        enforce("auth.refresh.token", rateLimitSubjectHash(refreshToken), REFRESH_BY_TOKEN)
    }

    fun checkForgotPassword(email: String) {
        enforce("auth.forgot-password.ip", clientSubject(), FORGOT_PASSWORD_BY_IP)
        enforce("auth.forgot-password.email", normalizedSubject(email), FORGOT_PASSWORD_BY_EMAIL)
    }

    fun checkResetPassword(token: String) {
        enforce("auth.reset-password.ip", clientSubject(), RESET_PASSWORD_BY_IP)
        enforce("auth.reset-password.token", rateLimitSubjectHash(token), RESET_PASSWORD_BY_TOKEN)
    }

    fun resetForTests() {
        rateLimiter.resetForTests()
    }

    private fun enforce(scope: String, subject: String, rule: RateLimitRule) {
        val decision = rateLimiter.consume(scope, subject, rule)
        if (!decision.allowed) throw RateLimitExceededException(decision.retryAfterSeconds)
    }

    private fun clientSubject(): String = currentRequest()?.let(subjects::httpSubject) ?: "direct-test"

    private fun currentRequest(): HttpServletRequest? =
        (RequestContextHolder.getRequestAttributes() as? ServletRequestAttributes)?.request

    private fun normalizedSubject(value: String): String =
        rateLimitSubjectHash(value.trim().lowercase())

    private companion object {
        private val SIGNUP_BY_IP = RateLimitRule(maxAttempts = 10, window = Duration.ofHours(1))
        private val SIGNUP_BY_EMAIL = RateLimitRule(maxAttempts = 3, window = Duration.ofHours(1))
        private val LOGIN_BY_IP = RateLimitRule(maxAttempts = 60, window = Duration.ofMinutes(15))
        private val LOGIN_BY_EMAIL = RateLimitRule(maxAttempts = 10, window = Duration.ofMinutes(15))
        private val SOCIAL_LOGIN_BY_IP = RateLimitRule(maxAttempts = 30, window = Duration.ofMinutes(15))
        private val SOCIAL_LOGIN_BY_PROVIDER = RateLimitRule(maxAttempts = 20, window = Duration.ofMinutes(15))
        private val OTP_REQUEST_BY_IP = RateLimitRule(maxAttempts = 12, window = Duration.ofHours(1))
        private val OTP_REQUEST_BY_PHONE = RateLimitRule(maxAttempts = 3, window = Duration.ofMinutes(15))
        private val OTP_VERIFY_BY_IP = RateLimitRule(maxAttempts = 30, window = Duration.ofMinutes(15))
        private val OTP_VERIFY_BY_PHONE = RateLimitRule(maxAttempts = 8, window = Duration.ofMinutes(15))
        private val PASSKEY_BY_IP = RateLimitRule(maxAttempts = 60, window = Duration.ofMinutes(15))
        private val PASSKEY_BY_SUBJECT = RateLimitRule(maxAttempts = 20, window = Duration.ofMinutes(15))
        private val CROSS_DEVICE_BY_IP = RateLimitRule(maxAttempts = 20, window = Duration.ofMinutes(15))
        private val CROSS_DEVICE_BY_PHONE = RateLimitRule(maxAttempts = 5, window = Duration.ofMinutes(15))
        private val ADMIN_LOGIN_REQUEST_BY_IP = RateLimitRule(maxAttempts = 20, window = Duration.ofMinutes(15))
        private val ADMIN_LOGIN_REQUEST_BY_EMAIL = RateLimitRule(maxAttempts = 5, window = Duration.ofMinutes(15))
        private val ADMIN_LOGIN_EXCHANGE_BY_IP = RateLimitRule(maxAttempts = 30, window = Duration.ofMinutes(15))
        private val ADMIN_LOGIN_EXCHANGE_BY_REQUEST = RateLimitRule(maxAttempts = 8, window = Duration.ofMinutes(15))
        private val ADMIN_LOGIN_APPROVAL_BY_USER = RateLimitRule(maxAttempts = 15, window = Duration.ofMinutes(15))
        private val ADMIN_EMAIL_CODE_REQUEST_BY_IP = RateLimitRule(maxAttempts = 20, window = Duration.ofMinutes(15))
        private val ADMIN_EMAIL_CODE_REQUEST_BY_EMAIL = RateLimitRule(maxAttempts = 5, window = Duration.ofMinutes(15))
        private val ADMIN_EMAIL_CODE_VERIFY_BY_IP = RateLimitRule(maxAttempts = 30, window = Duration.ofMinutes(15))
        private val ADMIN_EMAIL_CODE_VERIFY_BY_EMAIL = RateLimitRule(maxAttempts = 8, window = Duration.ofMinutes(15))
        private val REFRESH_BY_IP = RateLimitRule(maxAttempts = 120, window = Duration.ofMinutes(15))
        private val REFRESH_BY_TOKEN = RateLimitRule(maxAttempts = 30, window = Duration.ofMinutes(15))
        private val FORGOT_PASSWORD_BY_IP = RateLimitRule(maxAttempts = 10, window = Duration.ofHours(1))
        private val FORGOT_PASSWORD_BY_EMAIL = RateLimitRule(maxAttempts = 3, window = Duration.ofHours(1))
        private val RESET_PASSWORD_BY_IP = RateLimitRule(maxAttempts = 20, window = Duration.ofMinutes(15))
        private val RESET_PASSWORD_BY_TOKEN = RateLimitRule(maxAttempts = 5, window = Duration.ofMinutes(15))
    }
}
