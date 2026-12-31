package dev.orestegabo.sequo_api.domain.auth

import java.time.Instant

enum class AuthProvider {
    EMAIL, GOOGLE, FACEBOOK, APPLE, PASSKEY
}

enum class UserStatus {
    PENDING,
    ACTIVE,
    LOCKED,
    SUSPENDED,
    DELETED;

    fun canAuthenticate(): Boolean = this == ACTIVE
}

enum class RoleCode {
    CUSTOMER,
    MERCHANT_OWNER,
    MERCHANT_STAFF,
    COURIER,
    RELAY_PARTNER,
    SUPPORT_AGENT,
    ADMIN,
    STAFF_MANAGER,
    SUPER_ADMIN
}

enum class TokenUse {
    ACCESS,
    REFRESH
}

data class SocialUser(
    val providerId: String,
    val provider: AuthProvider,
    val email: String?,
    val name: String?,
    val pictureUrl: String?,
    val emailVerified: Boolean = false,
    val appleClientId: String? = null,
)

data class VerifiedGoogleAccount(
    val subject: String,
    val email: String,
    val emailVerified: Boolean,
    val name: String?,
    val pictureUrl: String?,
    val audience: String,
)

data class GoogleTokenRejection(
    val reason: String,
    val audience: String? = null,
    val issuer: String? = null,
    val emailVerified: Boolean? = null,
    val subPresent: Boolean? = null,
)

data class AuthTokens(
    val accessToken: String,
    val refreshToken: String,
    val expiresIn: Long
)

data class UserSession(
    val userId: String,
    val email: String?,
    val provider: AuthProvider,
    val roles: Set<RoleCode> = setOf(RoleCode.CUSTOMER),
    val merchantScopeIds: Set<String> = emptySet(),
    val sessionId: String? = null,
    val authorizationVersion: String? = null,
    val accessTokenExpiresAt: Instant? = null,
)

enum class AppSource {
    SEQUO_APP,
    SEQUO_HUB,
    SEQUO_RIDER,
    SEQUO_ADMIN
}

enum class AuthChallengePurpose {
    APPLE_SIGN_IN,
    WHATSAPP_OTP,
    PASSKEY_REGISTRATION,
    PASSKEY_AUTHENTICATION,
    CROSS_DEVICE_LOGIN
}

enum class AdminLoginRequestStatus {
    PENDING,
    APPROVED,
    REJECTED,
    EXPIRED,
    CONSUMED
}

data class AuthErrorResponse(
    val code: String,
    val message: String,
    val requiredProvider: AuthProvider? = null,
    val attemptedProvider: AuthProvider? = null
)

class EmailAlreadyRegisteredException : RuntimeException()

class DeviceSessionConflict : RuntimeException()

class AuthProviderRequiredException(
    val requiredProvider: AuthProvider
) : RuntimeException()

internal class AccountSuspendedSignInException : RuntimeException()

class AccountLinkRequiredException(
    val existingProvider: AuthProvider,
    val attemptedProvider: AuthProvider
) : RuntimeException()

class InvalidGoogleTokenException(
    val rejection: GoogleTokenRejection
) : RuntimeException("Google sign-in token was rejected.")
