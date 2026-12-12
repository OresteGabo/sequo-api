package dev.orestegabo.sequo_api.domain.auth

import jakarta.servlet.http.HttpServletRequest
import org.springframework.stereotype.Component
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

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

/**
 * An in-memory rate limiter utilizing a token/leaky-bucket algorithm backed by a [ConcurrentHashMap].
 *
 * **warning** **Horizontal Scaling Limitation:** Because state is stored entirely in local JVM memory,
 * rate limits are scoped strictly to a single instance. If your application runs behind a load balancer
 * with multiple replicas (e.g., Kubernetes pods), users can bypass limits by hitting different instances.
 * For distributed setups, consider backing this implementation with Redis.
 */
@Component
class InMemoryRateLimiter {
    private val counters = ConcurrentHashMap<String, WindowCounter>()
    private val consumeCalls = AtomicInteger(0)

    fun consume(
        scope: String,
        subject: String,
        rule: RateLimitRule,
        occurredAt: Instant = Instant.now(),
    ): RateLimitDecision {
        require(scope.isNotBlank()) { "scope cannot be blank." }
        require(subject.isNotBlank()) { "subject cannot be blank." }
        cleanupIfNeeded(occurredAt)

        val key = "$scope:$subject"
        val counter = counters.computeIfAbsent(key) { WindowCounter(occurredAt, 0) }

        synchronized(counter) {
            val elapsed = Duration.between(counter.lastLeakAt, occurredAt)
            if (elapsed.isNegative) {
                counter.lastLeakAt = occurredAt
                counter.level = 0
            }
            val leakIntervalMillis = (rule.window.toMillis().coerceAtLeast(1) / rule.maxAttempts).coerceAtLeast(1)
            val leaked = if (elapsed.isNegative) 0 else elapsed.toMillis() / leakIntervalMillis
            if (leaked > 0) {
                counter.level = (counter.level - leaked.toInt()).coerceAtLeast(0)
                counter.lastLeakAt = counter.lastLeakAt.plusMillis(leaked * leakIntervalMillis)
            }

            if (counter.level >= rule.maxAttempts) {
                val retryAfterSeconds = ((leakIntervalMillis + 999) / 1000).coerceAtLeast(1)
                return RateLimitDecision(
                    allowed = false,
                    retryAfterSeconds = retryAfterSeconds,
                    remainingAttempts = 0,
                )
            }

            counter.level += 1
            return RateLimitDecision(
                allowed = true,
                retryAfterSeconds = 0,
                remainingAttempts = (rule.maxAttempts - counter.level).coerceAtLeast(0),
            )
        }
    }

    fun resetForTests() {
        counters.clear()
        consumeCalls.set(0)
    }

    /**
     * Periodically removes stale counters to prevent unbounded memory growth.
     *
     * **warning** **Memory Vulnerability:** If an attacker floods the endpoint with thousands of unique
     * randomized identifiers (such as randomized fake emails or spoofed keys), the map can reach
     * [MAX_COUNTERS] before cleanup triggers, potentially causing high memory consumption or forcing
     * out legitimate rate-limit counters prematurely.
     */
    private fun cleanupIfNeeded(occurredAt: Instant) {
        if (counters.size < MAX_COUNTERS && consumeCalls.incrementAndGet() % CLEANUP_INTERVAL != 0) {
            return
        }

        counters.entries.removeIf { (_, counter) ->
            Duration.between(counter.lastLeakAt, occurredAt) > MAX_COUNTER_AGE
        }
    }

    private data class WindowCounter(
        var lastLeakAt: Instant,
        var level: Int,
    )

    private companion object {
        private const val MAX_COUNTERS = 50_000
        private const val CLEANUP_INTERVAL = 250
        private val MAX_COUNTER_AGE: Duration = Duration.ofHours(2)
    }
}

@Component
class AuthRateLimiter(
    private val rateLimiter: InMemoryRateLimiter,
) {
    fun checkSignUp(email: String) {
        enforce(
            rateLimiter.consume("auth.signup.ip", clientSubject(), SIGNUP_BY_IP),
            rateLimiter.consume("auth.signup.email", normalizedSubject(email), SIGNUP_BY_EMAIL),
        )
    }

    fun checkEmailLogin(email: String) {
        enforce(
            rateLimiter.consume("auth.login.ip", clientSubject(), LOGIN_BY_IP),
            rateLimiter.consume("auth.login.email", normalizedSubject(email), LOGIN_BY_EMAIL),
        )
    }

    fun checkSocialLogin(provider: AuthProvider) {
        enforce(
            rateLimiter.consume("auth.social.ip", clientSubject(), SOCIAL_LOGIN_BY_IP),
            rateLimiter.consume("auth.social.provider", "${clientSubject()}:${provider.name}", SOCIAL_LOGIN_BY_PROVIDER),
        )
    }

    fun checkOtpRequest(phoneNumber: String) {
        enforce(
            rateLimiter.consume("auth.otp.request.ip", clientSubject(), OTP_REQUEST_BY_IP),
            rateLimiter.consume("auth.otp.request.phone", normalizedSubject(phoneNumber), OTP_REQUEST_BY_PHONE),
        )
    }

    fun checkOtpVerify(phoneNumber: String) {
        enforce(
            rateLimiter.consume("auth.otp.verify.ip", clientSubject(), OTP_VERIFY_BY_IP),
            rateLimiter.consume("auth.otp.verify.phone", normalizedSubject(phoneNumber), OTP_VERIFY_BY_PHONE),
        )
    }

    fun checkPasskey(subject: String) {
        enforce(
            rateLimiter.consume("auth.passkey.ip", clientSubject(), PASSKEY_BY_IP),
            rateLimiter.consume("auth.passkey.subject", normalizedSubject(subject), PASSKEY_BY_SUBJECT),
        )
    }

    fun checkCrossDevice(phoneNumber: String) {
        enforce(
            rateLimiter.consume("auth.cross-device.ip", clientSubject(), CROSS_DEVICE_BY_IP),
            rateLimiter.consume("auth.cross-device.phone", normalizedSubject(phoneNumber), CROSS_DEVICE_BY_PHONE),
        )
    }

    fun checkAdminLoginRequest(email: String) {
        enforce(
            rateLimiter.consume("auth.admin-login.request.ip", clientSubject(), ADMIN_LOGIN_REQUEST_BY_IP),
            rateLimiter.consume("auth.admin-login.request.email", normalizedSubject(email), ADMIN_LOGIN_REQUEST_BY_EMAIL),
        )
    }

    fun checkAdminDevelopmentSession() {
        enforce(rateLimiter.consume("auth.admin-development.ip", clientSubject(), ADMIN_LOGIN_REQUEST_BY_IP))
    }

    fun checkAdminLoginExchange(requestId: String) {
        enforce(
            rateLimiter.consume("auth.admin-login.exchange.ip", clientSubject(), ADMIN_LOGIN_EXCHANGE_BY_IP),
            rateLimiter.consume("auth.admin-login.exchange.request", normalizedSubject(requestId), ADMIN_LOGIN_EXCHANGE_BY_REQUEST),
        )
    }

    fun checkAdminLoginApproval(userId: String, requestId: String) {
        enforce(
            rateLimiter.consume("auth.admin-login.approval.ip", clientSubject(), ADMIN_LOGIN_EXCHANGE_BY_IP),
            rateLimiter.consume("auth.admin-login.approval.user", normalizedSubject(userId), ADMIN_LOGIN_APPROVAL_BY_USER),
            rateLimiter.consume("auth.admin-login.approval.request", normalizedSubject("$userId:$requestId"), ADMIN_LOGIN_EXCHANGE_BY_REQUEST),
        )
    }

    fun checkAppleOwnerLinkStart(userId: String) {
        enforce(
            rateLimiter.consume("auth.apple-owner-link.start.ip", clientSubject(), ADMIN_LOGIN_REQUEST_BY_IP),
            rateLimiter.consume("auth.apple-owner-link.start.owner", normalizedSubject(userId), ADMIN_LOGIN_REQUEST_BY_EMAIL),
        )
    }

    fun checkAppleOwnerLinkComplete(linkToken: String) {
        enforce(
            rateLimiter.consume("auth.apple-owner-link.complete.ip", clientSubject(), ADMIN_LOGIN_EXCHANGE_BY_IP),
            rateLimiter.consume("auth.apple-owner-link.complete.token", stableHash(linkToken), ADMIN_LOGIN_EXCHANGE_BY_REQUEST),
        )
    }

    fun checkAdminEmailCodeRequest(email: String) {
        enforce(
            rateLimiter.consume("auth.admin-email-code.request.ip", clientSubject(), ADMIN_EMAIL_CODE_REQUEST_BY_IP),
            rateLimiter.consume("auth.admin-email-code.request.email", normalizedSubject(email), ADMIN_EMAIL_CODE_REQUEST_BY_EMAIL),
        )
    }

    fun checkAdminEmailCodeVerify(email: String) {
        enforce(
            rateLimiter.consume("auth.admin-email-code.verify.ip", clientSubject(), ADMIN_EMAIL_CODE_VERIFY_BY_IP),
            rateLimiter.consume("auth.admin-email-code.verify.email", normalizedSubject(email), ADMIN_EMAIL_CODE_VERIFY_BY_EMAIL),
        )
    }

    fun checkRefresh(refreshToken: String) {
        enforce(
            rateLimiter.consume("auth.refresh.ip", clientSubject(), REFRESH_BY_IP),
            rateLimiter.consume("auth.refresh.token", stableHash(refreshToken), REFRESH_BY_TOKEN),
        )
    }

    fun checkForgotPassword(email: String) {
        enforce(
            rateLimiter.consume("auth.forgot-password.ip", clientSubject(), FORGOT_PASSWORD_BY_IP),
            rateLimiter.consume("auth.forgot-password.email", normalizedSubject(email), FORGOT_PASSWORD_BY_EMAIL),
        )
    }

    fun checkResetPassword(token: String) {
        enforce(
            rateLimiter.consume("auth.reset-password.ip", clientSubject(), RESET_PASSWORD_BY_IP),
            rateLimiter.consume("auth.reset-password.token", stableHash(token), RESET_PASSWORD_BY_TOKEN),
        )
    }

    fun resetForTests() {
        rateLimiter.resetForTests()
    }

    private fun enforce(vararg decisions: RateLimitDecision) {
        val blocked = decisions.filter { !it.allowed }
        if (blocked.isNotEmpty()) {
            throw RateLimitExceededException(
                retryAfterSeconds = blocked.maxOf { it.retryAfterSeconds }.coerceAtLeast(1),
            )
        }
    }

    /**
     * Retrieves and hashes the client's IP address from the current servlet request.
     *
     * **warning** **Reverse Proxy Consideration:** `request.remoteAddr` returns the direct TCP peer address.
     * If your service sits behind a reverse proxy, CDN, or load balancer (e.g., Cloudflare, Nginx, AWS ALB),
     * this will resolve to the internal proxy IP rather than the true client IP unless your servlet container
     * or Spring security layer is configured to parse proxy headers (such as `X-Forwarded-For`).
     */
    private fun clientSubject(): String {
        val request = currentRequest() ?: return "direct-test"
        return stableHash(request.remoteAddr ?: "unknown")
    }

    private fun currentRequest(): HttpServletRequest? =
        (RequestContextHolder.getRequestAttributes() as? ServletRequestAttributes)?.request

    private fun normalizedSubject(value: String): String =
        stableHash(value.trim().lowercase())

    private fun stableHash(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(StandardCharsets.UTF_8))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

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
