package dev.orestegabo.sequo_api.domain.auth

import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.domain.notification.DeviceTokenService
import dev.orestegabo.sequo_api.domain.notification.NotificationAppFamily
import dev.orestegabo.sequo_api.domain.reference.MerchantSupportReferences
import dev.orestegabo.sequo_api.domain.referral.CustomerCreditService
import org.hibernate.exception.ConstraintViolationException
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64

data class DeviceBinding(
    val deviceId: String,
    val appSource: AppSource,
    val fcmToken: String?,
    val deviceLabel: String? = null,
    val browserInfo: String? = null,
    val previousRefreshToken: String? = null,
) {
    init {
        require(deviceId.isNotBlank()) { "deviceId is required." }
    }
}

data class PasskeyRegistrationChallenge(
    val challengeId: String,
    val challenge: String,
    val userId: String,
    val relyingPartyId: String,
    val expiresAt: Instant,
)

data class PasskeyAuthenticationChallenge(
    val challengeId: String,
    val challenge: String,
    val relyingPartyId: String,
    val expiresAt: Instant,
)

data class CrossDeviceChallenge(
    val challengeId: String,
    val expiresAt: Instant,
)

data class PasskeyAssertion(
    val credentialId: String,
    val clientDataJson: String,
    val authenticatorData: String,
    val signature: String,
    val userHandle: String? = null,
    val signCount: Long,
)

interface WhatsAppOtpSender {
    fun sendAuthenticationCode(phoneNumber: String, code: String)
}

@Service
class LoggingWhatsAppOtpSender : WhatsAppOtpSender {
    private val logger = LoggerFactory.getLogger(LoggingWhatsAppOtpSender::class.java)

    override fun sendAuthenticationCode(phoneNumber: String, code: String) {
        logger.info("WhatsApp OTP queued for phone={} via Meta Cloud API template.", phoneNumber)
    }
}

interface CrossDevicePushSender {
    fun sendLoginApproval(device: UserDevice, challengeId: String, requestingAppSource: AppSource)
}

@Service
class LoggingCrossDevicePushSender : CrossDevicePushSender {
    private val logger = LoggerFactory.getLogger(LoggingCrossDevicePushSender::class.java)

    override fun sendLoginApproval(device: UserDevice, challengeId: String, requestingAppSource: AppSource) {
        logger.info(
            "Cross-device login approval queued for device={} app={} challenge={}.",
            device.deviceId,
            requestingAppSource,
            challengeId,
        )
    }
}

interface PasskeyVerifier {
    val configured: Boolean get() = true
    fun verifyRegistration(challenge: String, credentialPublicKey: String): Boolean
    fun verifyAssertion(challenge: String, identity: UserIdentity, assertion: PasskeyAssertion): Boolean
}

@Service
class ExtensionPointPasskeyVerifier : PasskeyVerifier {
    // The extension point cannot establish a WebAuthn credential or verify a signature.
    override val configured = false
    override fun verifyRegistration(challenge: String, credentialPublicKey: String): Boolean = false
    override fun verifyAssertion(challenge: String, identity: UserIdentity, assertion: PasskeyAssertion): Boolean = false
}

@Service
class AuthService(
    private val userRepository: UserRepository,
    private val userIdentityRepository: UserIdentityRepository,
    private val userDeviceRepository: UserDeviceRepository,
    private val authChallengeRepository: AuthChallengeRepository,
    private val googleVerifier: GoogleTokenVerifier,
    private val facebookVerifier: FacebookTokenVerifier,
    private val appleVerifier: AppleTokenVerifier,
    private val jwtService: JwtService,
    private val tokenService: PasswordResetTokenService,
    private val merchantMembershipRepository: MerchantMembershipRepository,
    private val whatsAppOtpSender: WhatsAppOtpSender,
    private val crossDevicePushSender: CrossDevicePushSender,
    private val passkeyVerifier: PasskeyVerifier,
    @Value("\${sequo.auth.passkey.relying-party-id:api.sequo.local}")
    private val relyingPartyId: String,
    private val entityManager: jakarta.persistence.EntityManager,
    private val customerCredits: CustomerCreditService,
    private val accountAccess: AccountAccessPolicy,
    private val pushDevices: DeviceTokenService,
    private val merchantSupportReferences: MerchantSupportReferences,
    private val appleAuthorizations: AppleAccountAuthorizations,
) {
    private val logger = LoggerFactory.getLogger(AuthService::class.java)
    private val secureRandom = SecureRandom()
    private val codeRandom = SecureRandom()

    data class AppleChallengeResponse(val challengeId: String, val nonce: String)

    @Transactional
    fun createAppleChallenge(device: DeviceBinding): AppleChallengeResponse {
        val nonce = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(secureRandom::nextBytes))
        val challenge = authChallengeRepository.save(AuthChallenge(
            purpose = AuthChallengePurpose.APPLE_SIGN_IN,
            subject = "apple-sign-in",
            challengeHash = tokenService.hash(nonce),
            requestingDeviceId = device.deviceId,
            requestingAppSource = device.appSource,
            expiresAt = Instant.now().plusSeconds(300),
        ))
        // Apple receives this digest as its nonce; no raw challenge is persisted.
        return AppleChallengeResponse(requireNotNull(challenge.id), challenge.challengeHash)
    }

    @Transactional(noRollbackFor = [AccountSuspendedSignInException::class])
    fun loginWithSocialToken(
        provider: AuthProvider,
        token: String,
        device: DeviceBinding,
        challengeId: String? = null,
        referralCode: String? = null,
        appleAuthorizationCode: String? = null,
    ): AuthTokens? {
        val verifier = when (provider) {
            AuthProvider.GOOGLE -> googleVerifier
            AuthProvider.FACEBOOK -> facebookVerifier
            AuthProvider.APPLE -> appleVerifier
            else -> return null
        }
        val appleChallenge = if (provider == AuthProvider.APPLE) {
            val id = challengeId?.takeIf { it.length in 1..255 } ?: return null
            authChallengeRepository.lockCurrentAppleChallenge(id, device) ?: return null
        } else null
        val socialUser = if (appleChallenge != null) {
            appleVerifier.verify(token, appleChallenge.challengeHash)
        } else verifier.verify(token)
        socialUser ?: return null
        appleChallenge?.consumedAt = Instant.now()
        if (socialUser.provider != provider) return null
        if (socialUser.email != null && !socialUser.emailVerified) return null

        val identity = userIdentityRepository.findByProviderAndProviderUserId(provider, socialUser.providerId)
        val user = if (identity != null) {
            val linkedUser = lockAuthenticationUser(identity.userId) ?: return null
            if (linkedUser.status == UserStatus.SUSPENDED && device.appSource == AppSource.SEQUO_HUB) {
                throw AccountSuspendedSignInException()
            }
            linkedUser
        } else {
            val normalizedEmail = socialUser.email?.let(::normalizeEmail)
            val existing = normalizedEmail?.let { userRepository.findByEmail(it) }
            val provisioned = if (existing != null) {
                val current = lockAuthenticationUser(requireNotNull(existing.id)) ?: return null
                if (!current.canAuthenticate()) return null
                if (provider == AuthProvider.APPLE) throw AccountLinkRequiredException(current.provider, provider)
                current
            } else userRepository.save(
                User(
                    email = normalizedEmail,
                    name = socialUser.name,
                    avatarUrl = socialUser.pictureUrl,
                    provider = provider,
                    roles = mutableSetOf(RoleCode.CUSTOMER),
                )
            )
            if (existing == null && referralCode != null)
                customerCredits.recordSignupReferral(requireNotNull(provisioned.id), referralCode)
            userIdentityRepository.save(
                UserIdentity(
                    userId = requireNotNull(provisioned.id),
                    provider = provider,
                    providerUserId = socialUser.providerId,
                    lastLoginAt = Instant.now(),
                )
            )
            provisioned
        }

        if (!user.canAuthenticate()) return null
        val tokens = issueTokensForUser(user, provider, device) ?: return null
        // Token issuance refreshes and locks this account before accepting the device sign-in.
        if (provider == AuthProvider.GOOGLE && socialUser.emailVerified && user.displayEmail == null) {
            user.displayEmail = DisplayEmailPolicy.fromVerifiedGoogleClaim(user.email, socialUser.email)
        }
        if (appleChallenge != null) {
            appleAuthorizations.remember(requireNotNull(user.id), socialUser, appleChallenge.challengeHash, appleAuthorizationCode)
        }
        return tokens
    }

    @Transactional
    fun requestWhatsAppOtp(phoneNumber: String): String {
        val normalizedPhone = normalizePhone(phoneNumber)
        val rawCode = "%06d".format(codeRandom.nextInt(1_000_000))
        val challenge = authChallengeRepository.save(
            AuthChallenge(
                purpose = AuthChallengePurpose.WHATSAPP_OTP,
                subject = normalizedPhone,
                challengeHash = tokenService.hash(rawCode),
                expiresAt = Instant.now().plus(5, ChronoUnit.MINUTES),
            )
        )
        whatsAppOtpSender.sendAuthenticationCode(normalizedPhone, rawCode)
        return requireNotNull(challenge.id)
    }

    @Transactional
    fun verifyWhatsAppOtp(phoneNumber: String, code: String, device: DeviceBinding, referralCode: String? = null): AuthTokens? {
        val normalizedPhone = normalizePhone(phoneNumber)
        val challenge = authChallengeRepository.findFirstByPurposeAndSubjectAndConsumedAtIsNullAndExpiresAtAfterOrderByCreatedAtDesc(
            AuthChallengePurpose.WHATSAPP_OTP, normalizedPhone, Instant.now(),
        ) ?: return null
        val now = Instant.now()
        if (challenge.consumedAt != null || !challenge.expiresAt.isAfter(now)) return null
        if (!tokenService.matches(code.trim(), challenge.challengeHash)) return null
        challenge.consumedAt = now
        authChallengeRepository.save(challenge)

        val user = userRepository.findByPhoneNumber(normalizedPhone) ?: userRepository.save(
            User(
                phoneNumber = normalizedPhone,
                name = normalizedPhone,
                provider = AuthProvider.EMAIL,
                roles = mutableSetOf(RoleCode.CUSTOMER),
            )
        ).also { if (referralCode != null) customerCredits.recordSignupReferral(requireNotNull(it.id), referralCode) }
        if (!user.canAuthenticate()) return null
        return issueTokensForUser(user, AuthProvider.EMAIL, device)
    }

    @Transactional
    fun createPasskeyRegistrationChallenge(userId: String): PasskeyRegistrationChallenge? {
        if (!passkeyVerifier.configured) return null
        val user = userRepository.findById(userId).orElse(null) ?: return null
        if (!user.canAuthenticate()) return null
        val raw = randomChallenge()
        val challenge = authChallengeRepository.save(
            AuthChallenge(
                purpose = AuthChallengePurpose.PASSKEY_REGISTRATION,
                subject = userId,
                challengeHash = tokenService.hash(raw),
                expiresAt = Instant.now().plus(5, ChronoUnit.MINUTES),
            )
        )
        return PasskeyRegistrationChallenge(
            challengeId = requireNotNull(challenge.id),
            challenge = raw,
            userId = userId,
            relyingPartyId = relyingPartyId,
            expiresAt = challenge.expiresAt,
        )
    }

    @Transactional
    fun finishPasskeyRegistration(userId: String, challengeId: String, credentialId: String, credentialPublicKey: String): Boolean {
        if (!passkeyVerifier.configured) return false
        val user = lockAuthenticationUser(userId) ?: return false
        if (!user.canAuthenticate()) return false
        val challenge = authChallengeRepository.findByIdAndPurpose(challengeId, AuthChallengePurpose.PASSKEY_REGISTRATION)
            ?: return false
        if (challenge.subject != userId || challenge.consumedAt != null || challenge.expiresAt.isBefore(Instant.now())) return false
        val rawChallenge = challenge.challengeHash
        if (!passkeyVerifier.verifyRegistration(rawChallenge, credentialPublicKey)) return false
        userIdentityRepository.save(
            UserIdentity(
                userId = userId,
                provider = AuthProvider.PASSKEY,
                providerUserId = credentialId,
                credentialPublicKey = credentialPublicKey,
            )
        )
        challenge.consumedAt = Instant.now()
        authChallengeRepository.save(challenge)
        return true
    }

    @Transactional
    fun createPasskeyAuthenticationChallenge(credentialId: String): PasskeyAuthenticationChallenge? {
        if (!passkeyVerifier.configured) return null
        val identity = userIdentityRepository.findByProviderAndProviderUserId(AuthProvider.PASSKEY, credentialId) ?: return null
        val raw = randomChallenge()
        val challenge = authChallengeRepository.save(
            AuthChallenge(
                purpose = AuthChallengePurpose.PASSKEY_AUTHENTICATION,
                subject = identity.providerUserId,
                challengeHash = tokenService.hash(raw),
                expiresAt = Instant.now().plus(5, ChronoUnit.MINUTES),
            )
        )
        return PasskeyAuthenticationChallenge(
            challengeId = requireNotNull(challenge.id),
            challenge = raw,
            relyingPartyId = relyingPartyId,
            expiresAt = challenge.expiresAt,
        )
    }

    @Transactional
    fun finishPasskeyAuthentication(challengeId: String, assertion: PasskeyAssertion, device: DeviceBinding): AuthTokens? {
        if (!passkeyVerifier.configured) return null
        val challenge = authChallengeRepository.lockForAuthentication(challengeId, AuthChallengePurpose.PASSKEY_AUTHENTICATION)
            ?: return null
        if (challenge.subject != assertion.credentialId || challenge.consumedAt != null || challenge.expiresAt.isBefore(Instant.now())) return null
        val identity = userIdentityRepository.findByProviderAndProviderUserId(AuthProvider.PASSKEY, assertion.credentialId) ?: return null
        if (!passkeyVerifier.verifyAssertion(challenge.challengeHash, identity, assertion)) return null
        val user = userRepository.findById(identity.userId).orElse(null) ?: return null
        if (!user.canAuthenticate()) return null
        identity.signCount = assertion.signCount
        identity.lastLoginAt = Instant.now()
        userIdentityRepository.save(identity)
        challenge.consumedAt = Instant.now()
        authChallengeRepository.save(challenge)
        return issueTokensForUser(user, AuthProvider.PASSKEY, device)
    }

    @Transactional
    fun initiateCrossDeviceLogin(phoneNumber: String, requestingDevice: DeviceBinding): CrossDeviceChallenge? {
        val user = userRepository.findByPhoneNumber(normalizePhone(phoneNumber)) ?: return null
        if (!user.canAuthenticate()) return null
        val userId = requireNotNull(user.id)
        val now = Instant.now()
        val activeDevices = userDeviceRepository.findAllByUserIdAndRevokedAtIsNullAndExpiresAtAfter(userId, now)
            .filter { it.isAuthenticationSessionActive(now) }
            .filter { it.fcmToken?.isNotBlank() == true && it.deviceId != requestingDevice.deviceId }
        if (activeDevices.isEmpty()) return null

        val raw = randomChallenge()
        val challenge = authChallengeRepository.save(
            AuthChallenge(
                purpose = AuthChallengePurpose.CROSS_DEVICE_LOGIN,
                subject = userId,
                challengeHash = tokenService.hash(raw),
                requestingDeviceId = requestingDevice.deviceId,
                requestingAppSource = requestingDevice.appSource,
                expiresAt = now.plus(3, ChronoUnit.MINUTES),
            )
        )
        activeDevices.forEach {
            crossDevicePushSender.sendLoginApproval(it, requireNotNull(challenge.id), requestingDevice.appSource)
        }
        return CrossDeviceChallenge(requireNotNull(challenge.id), challenge.expiresAt)
    }

    @Transactional
    fun resolveCrossDeviceLogin(challengeId: String, approvingUserId: String, localBiometricVerified: Boolean, targetDevice: DeviceBinding): AuthTokens? {
        if (!localBiometricVerified) return null
        val challenge = authChallengeRepository.lockForAuthentication(challengeId, AuthChallengePurpose.CROSS_DEVICE_LOGIN)
            ?: return null
        val now = Instant.now()
        if (challenge.subject != approvingUserId || challenge.consumedAt != null || !challenge.expiresAt.isAfter(now) ||
            challenge.requestingDeviceId != targetDevice.deviceId || challenge.requestingAppSource != targetDevice.appSource) return null
        val user = userRepository.findById(approvingUserId).orElse(null) ?: return null
        if (!user.canAuthenticate()) return null
        val tokens = issueTokensForUser(user, AuthProvider.EMAIL, targetDevice) ?: return null
        challenge.approvedUserId = approvingUserId
        challenge.consumedAt = now
        return tokens
    }

    @Transactional
    fun refreshTokens(refreshToken: String, deviceId: String): AuthTokens? {
        if (!RefreshTokenPolicy.isPlausible(refreshToken)) return null
        val hash = tokenService.hash(refreshToken)
        val userId = userDeviceRepository.findOwnerByRefreshTokenHash(hash) ?: return null
        val user = lockAuthenticationUser(userId) ?: return null
        if (!user.canAuthenticate()) return null
        val device = userDeviceRepository.lockByRefreshTokenHashAndUserId(hash, userId) ?: return null
        val now = Instant.now()
        if (device.deviceId != deviceId || device.refreshTokenHash != hash || !device.isAuthenticationSessionActive(now)) return null
        val refresh = tokenService.generate()
        device.rotate(refresh.tokenHash, now)
        return tokensForSession(user, user.provider, device, refresh.rawToken)
    }

    @Transactional
    fun logout(refreshToken: String) {
        if (!RefreshTokenPolicy.isPlausible(refreshToken)) return
        val hash = tokenService.hash(refreshToken)
        val userId = userDeviceRepository.findOwnerByRefreshTokenHash(hash) ?: return
        lockAuthenticationUser(userId) ?: return
        val device = userDeviceRepository.lockByRefreshTokenHashAndUserId(hash, userId) ?: return
        if (device.refreshTokenHash != hash || device.revokedAt != null) return
        revokeDeviceSession(device, Instant.now())
    }

    @Transactional
    fun logoutAll(userId: String): Int {
        lockAuthenticationUser(userId) ?: return 0
        val now = Instant.now()
        val revoked = userDeviceRepository.revokeActiveForUser(userId, now)
        userRepository.rotateAuthorizationVersion(userId, java.util.UUID.randomUUID().toString())
        pushDevices.revokeMerchantDevices(userId, now)
        return revoked
    }

    fun listSessions(userId: String): List<RefreshSessionSnapshot> =
        userDeviceRepository.findTop100ByUserIdOrderByCreatedAtDesc(userId).map {
            RefreshSessionSnapshot(
                id = requireNotNull(it.id),
                appSource = it.appSource,
                deviceLabel = it.deviceLabel,
                browserInfo = it.browserInfo,
                createdAt = it.createdAt,
                lastUsedAt = it.lastActiveAt,
                expiresAt = it.authenticationExpiresAt(),
                revokedAt = it.revokedAt,
            )
        }

    @Transactional
    fun issueTokensForExistingUser(userId: String, provider: AuthProvider, device: DeviceBinding): AuthTokens? =
        issueExistingUserSession(userId, provider, device, adminWebAuthenticated = false)

    @Transactional
    internal fun issueAdminWebTokensForExistingUser(userId: String, provider: AuthProvider, device: DeviceBinding): AuthTokens? {
        require(device.appSource == AppSource.SEQUO_ADMIN)
        return issueExistingUserSession(userId, provider, device, adminWebAuthenticated = true)
    }

    private fun issueExistingUserSession(userId: String, provider: AuthProvider, device: DeviceBinding, adminWebAuthenticated: Boolean): AuthTokens? {
        val user = userRepository.findById(userId).orElse(null) ?: return null
        if (!user.canAuthenticate()) return null
        return issueTokensForUser(user, provider, device, adminWebAuthenticated)
    }

    fun currentUser(userId: String): User? = userRepository.findById(userId).orElse(null)

    @Transactional
    fun updateDisplayEmail(userId: String, candidate: String?): User? {
        val user = lockAuthenticationUser(userId)?.takeIf { it.canAuthenticate() } ?: return null
        user.displayEmail = DisplayEmailPolicy.requireEquivalentSpelling(user.email, candidate)
        return user
    }

    @Transactional
    fun revokeSession(sessionId: String, userId: String): Boolean {
        lockAuthenticationUser(userId) ?: return false
        val device = userDeviceRepository.lockByIdAndUserId(sessionId, userId) ?: return false
        if (device.revokedAt == null) revokeDeviceSession(device, Instant.now())
        return true
    }

    private fun revokeDeviceSession(device: UserDevice, at: Instant) {
        device.revokedAt = at
        userDeviceRepository.save(device)
        // The installed Vendor app shares a historical login source with other apps.
        pushDevices.revokeDevice(device.userId, device.deviceId, NotificationAppFamily.SEQUO_MERCHANT, at)
    }

    private fun issueTokensForUser(
        user: User, provider: AuthProvider, device: DeviceBinding, adminWebAuthenticated: Boolean = false,
    ): AuthTokens? {
        val userId = requireNotNull(user.id)
        val currentUser = lockAuthenticationUser(userId) ?: return null
        if (!currentUser.canAuthenticate()) return null
        // A waiting locking query can lose its original row when a switch replaces it.
        val existing = userDeviceRepository.lockByDeviceId(device.deviceId)
            ?: userDeviceRepository.lockByDeviceId(device.deviceId)
        existing?.let(entityManager::refresh)
        val now = Instant.now()
        val active = existing?.takeIf { it.isAuthenticationSessionActive(now) }
        if (existing != null && existing.appSource != device.appSource) rejectDeviceSwitch("different_app_source")
        val proof = device.previousRefreshToken
        if (proof != null && (active == null || !RefreshTokenPolicy.isPlausible(proof) ||
                !tokenService.matches(proof, active.refreshTokenHash))) rejectDeviceSwitch("invalid_previous_session")
        if (active != null && active.userId != userId && proof == null) rejectDeviceSwitch("previous_session_required")

        val refresh = tokenService.generate()
        // A bearer issued before Admin web authentication must never inherit the new proof.
        val persistedDevice = if (active != null && active.userId == userId &&
            active.adminWebAuthenticated == adminWebAuthenticated && device.appSource != AppSource.SEQUO_ADMIN) {
            active.rotate(refresh.tokenHash, now)
            active.fcmToken = device.fcmToken ?: active.fcmToken
            active.deviceLabel = device.deviceLabel ?: active.deviceLabel
            active.browserInfo = device.browserInfo ?: active.browserInfo
            active
        } else {
            if (existing != null) {
                // A new session ID prevents old access JWTs becoming valid again after switching back.
                pushDevices.detachInstallation(existing.userId, existing.deviceId, existing.appSource, now)
                userDeviceRepository.delete(existing)
                userDeviceRepository.flush()
            }
            createDeviceSession(userId, device, refresh.tokenHash, now, adminWebAuthenticated)
        }
        return tokensForSession(currentUser, provider, persistedDevice, refresh.rawToken)
    }

    private fun createDeviceSession(
        userId: String, device: DeviceBinding, hash: String, now: Instant, adminWebAuthenticated: Boolean,
    ): UserDevice = try {
        userDeviceRepository.saveAndFlush(UserDevice(
            userId = userId,
            deviceId = device.deviceId,
            appSource = device.appSource,
            fcmToken = device.fcmToken,
            deviceLabel = device.deviceLabel,
            browserInfo = device.browserInfo,
            refreshTokenHash = hash,
            expiresAt = now.plus(if (device.appSource == AppSource.SEQUO_ADMIN) ADMIN_WEB_SESSION_LIFETIME else DeviceRefreshLifetime),
            createdAt = now,
            lastActiveAt = now,
            adminWebAuthenticated = adminWebAuthenticated,
        ))
    } catch (error: DataIntegrityViolationException) {
        val constraint = generateSequence(error.cause) { it.cause }
            .filterIsInstance<ConstraintViolationException>()
            .firstOrNull()?.constraintName
        if (constraint?.contains("uk_user_devices_device_id", ignoreCase = true) == true) {
            rejectDeviceSwitch("concurrent_binding")
        }
        throw error
    }

    private fun rejectDeviceSwitch(reason: String): Nothing {
        logger.info("Device account switch denied: reason={}", reason)
        throw DeviceSessionConflict()
    }

    private fun UserDevice.rotate(hash: String, now: Instant) {
        refreshTokenHash = hash
        expiresAt = if (appSource == AppSource.SEQUO_ADMIN) {
            authenticationExpiresAt()
        } else now.plus(DeviceRefreshLifetime)
        lastActiveAt = now
    }

    private fun tokensForSession(user: User, provider: AuthProvider, device: UserDevice, rawRefreshToken: String): AuthTokens {
        val session = accountSession(user, provider, requireNotNull(device.id))
        return AuthTokens(
            accessToken = jwtService.generateAccessToken(session),
            refreshToken = rawRefreshToken,
            expiresIn = jwtService.accessExpiresInSeconds(),
        )
    }

    private fun lockAuthenticationUser(id: String): User? = userRepository.lockCheckoutOwner(id)?.also {
        // A login/refresh may have loaded an earlier managed instance before waiting on the lock.
        entityManager.refresh(it)
    }

    internal data class WorkspaceAccess(val roles: Set<RoleCode>, val memberships: List<MerchantWorkspace>)

    internal fun workspaceAccess(user: User): WorkspaceAccess {
        val memberships = if (user.active && user.status.canAuthenticate()) {
            merchantMembershipRepository.findWorkspaceMemberships(requireNotNull(user.id))
        } else emptyList()
        val workspaces = memberships.groupBy { it.merchantId }.map { (id, roles) ->
            val merchant = requireNotNull(roles.first().merchant)
            MerchantWorkspace(id, merchant.name, roles.map { it.role }.toSet(), merchantSupportReferences.reference(merchant))
        }.sortedBy { it.merchantId }
        return WorkspaceAccess(accountRoles(user, memberships), workspaces)
    }

    fun accountSession(user: User, provider: AuthProvider = user.provider, sessionId: String? = null): UserSession {
        val userId = requireNotNull(user.id)
        val memberships = merchantMembershipRepository.findAllByUserIdAndActiveTrue(userId)
        return UserSession(
            userId = userId,
            email = user.email,
            provider = provider,
            roles = accountRoles(user, memberships),
            merchantScopeIds = memberships.map { it.merchantId }.toSet(),
            sessionId = sessionId,
            authorizationVersion = user.authorizationVersion,
        )
    }

    private fun accountRoles(user: User, memberships: List<MerchantMembership>): Set<RoleCode> =
        (user.roles + memberships.map { it.role }).ifEmpty { setOf(RoleCode.CUSTOMER) }

    private fun User.canAuthenticate(): Boolean = accountAccess.canAuthenticate(this)

    private fun normalizeEmail(email: String): String =
        ApiInputPolicy.normalizedIdentityEmail(email)

    fun normalizePhone(phoneNumber: String): String {
        val normalized = phoneNumber.trim().replace(" ", "").replace("-", "")
        require(normalized.matches(PhonePattern)) { "phoneNumber must be an E.164 number." }
        return normalized
    }

    private fun randomChallenge(): String {
        val bytes = ByteArray(32)
        secureRandom.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private companion object {
        private val DeviceRefreshLifetime: Duration = Duration.ofDays(730)
        private val PhonePattern = Regex("^\\+[1-9][0-9]{7,14}$")
    }
}
