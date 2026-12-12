package dev.orestegabo.sequo_api.domain.auth

import dev.orestegabo.sequo_api.api.ApiInputPolicy
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EntityManager
import jakarta.persistence.Id
import jakarta.persistence.LockModeType
import jakarta.persistence.Table
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.hibernate.exception.ConstraintViolationException
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController

@Entity
@Table(name = "apple_owner_links")
class AppleOwnerLink(
    @Id val id: String = UUID.randomUUID().toString(),
    @Column(name = "token_hash", length = 96, nullable = false, unique = true) val tokenHash: String,
    @Column(name = "owner_user_id", nullable = false) val ownerUserId: String,
    @Column(name = "owner_email_normalized", length = 254, nullable = false) val ownerEmailNormalized: String,
    @Column(name = "admin_session_id", nullable = false) val adminSessionId: String,
    @Column(name = "authorization_version", length = 64) val authorizationVersion: String?,
    @Column(name = "created_at", nullable = false) val createdAt: Instant,
    @Column(name = "expires_at", nullable = false) val expiresAt: Instant,
    @Column(name = "consumed_at") var consumedAt: Instant? = null,
    @Column(name = "invalidated_at") var invalidatedAt: Instant? = null,
) {
    fun isPending(now: Instant): Boolean = consumedAt == null && invalidatedAt == null && expiresAt.isAfter(now)
}

interface AppleOwnerLinkRepository : JpaRepository<AppleOwnerLink, String> {
    @Query("""
        select l.ownerUserId from AppleOwnerLink l
        where l.tokenHash = :tokenHash and l.consumedAt is null and l.invalidatedAt is null and l.expiresAt > :now
    """)
    fun findPendingOwner(tokenHash: String, now: Instant): String?

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select l from AppleOwnerLink l where l.tokenHash = :tokenHash")
    fun lockByTokenHash(tokenHash: String): AppleOwnerLink?

    @Modifying
    @Query("""
        update AppleOwnerLink l set l.invalidatedAt = :now
        where l.ownerUserId = :ownerUserId and l.consumedAt is null and l.invalidatedAt is null and l.expiresAt > :now
    """)
    fun invalidatePending(ownerUserId: String, now: Instant)
}

class CreatedAppleOwnerLink(val linkToken: String, val expiresAt: Instant)

enum class AppleOwnerLinkFailure(val status: HttpStatus, val code: String, val publicMessage: String) {
    ADMIN_SESSION_REQUIRED(HttpStatus.FORBIDDEN, "apple_link_admin_session_required", "Sign in as an Owner in Sequo Admin to start Apple linking."),
    INVALID(HttpStatus.UNAUTHORIZED, "apple_link_invalid", "Start a new Apple link from Sequo Admin."),
    DENIED(HttpStatus.UNAUTHORIZED, "apple_link_denied", "This Apple link could not be verified."),
    EMAIL_MISMATCH(HttpStatus.CONFLICT, "apple_link_email_mismatch", "Share the email address used by your Sequo Owner account."),
    ALREADY_LINKED(HttpStatus.CONFLICT, "apple_link_already_linked", "This Apple sign-in cannot be linked to the account."),
}

class AppleOwnerLinkException(val failure: AppleOwnerLinkFailure) : RuntimeException(failure.publicMessage)

@Service
class AppleOwnerLinkService(
    private val links: AppleOwnerLinkRepository,
    private val users: UserRepository,
    private val identities: UserIdentityRepository,
    private val devices: UserDeviceRepository,
    private val challenges: AuthChallengeRepository,
    private val appleVerifier: AppleTokenVerifier,
    private val tokenService: PasswordResetTokenService,
    private val accountAccess: AccountAccessPolicy,
    private val auth: AuthService,
    private val audit: AdminAuthAuditService,
    private val entityManager: EntityManager,
) {
    @Transactional
    fun start(ownerId: String, adminSessionId: String, authorizationVersion: String?): CreatedAppleOwnerLink {
        val owner = lockEligibleOwner(ownerId) ?: fail(AppleOwnerLinkFailure.ADMIN_SESSION_REQUIRED)
        val email = normalizedShareableEmail(owner.email) ?: fail(AppleOwnerLinkFailure.ADMIN_SESSION_REQUIRED)
        val session = lockAdminSession(ownerId, adminSessionId)
            ?: fail(AppleOwnerLinkFailure.ADMIN_SESSION_REQUIRED)
        val now = Instant.now()
        if (!session.isLiveAt(now) || owner.authorizationVersion != authorizationVersion)
            fail(AppleOwnerLinkFailure.ADMIN_SESSION_REQUIRED)

        links.invalidatePending(ownerId, now)
        val token = tokenService.generate()
        val expiresAt = now.plus(Duration.ofMinutes(5))
        val record = links.saveAndFlush(AppleOwnerLink(
            tokenHash = token.tokenHash,
            ownerUserId = ownerId,
            ownerEmailNormalized = email,
            adminSessionId = adminSessionId,
            authorizationVersion = owner.authorizationVersion,
            createdAt = now,
            expiresAt = expiresAt,
        ))
        audit.record(AdminAuthAuditEvent(
            AdminAuthAuditEventType.APPLE_OWNER_LINK_STARTED,
            occurredAt = now,
            userId = ownerId,
            requestId = record.id,
            provider = AuthProvider.APPLE,
        ))
        return CreatedAppleOwnerLink(token.rawToken, expiresAt)
    }

    @Transactional
    fun complete(linkToken: String, appleToken: String, challengeId: String, device: DeviceBinding): AuthTokens {
        val hash = tokenService.hash(linkToken)
        val ownerId = links.findPendingOwner(hash, Instant.now()) ?: fail(AppleOwnerLinkFailure.INVALID)
        if (device.appSource != AppSource.SEQUO_APP) fail(AppleOwnerLinkFailure.DENIED)
        // Apple sign-in locks the native challenge before acquiring an account row.
        val challenge = challenges.lockCurrentAppleChallenge(challengeId, device) ?: fail(AppleOwnerLinkFailure.DENIED)
        val apple = appleVerifier.verify(appleToken, challenge.challengeHash)
            ?.takeIf { it.provider == AuthProvider.APPLE } ?: fail(AppleOwnerLinkFailure.DENIED)

        val owner = lockEligibleOwner(ownerId) ?: fail(AppleOwnerLinkFailure.DENIED)
        val link = links.lockByTokenHash(hash) ?: fail(AppleOwnerLinkFailure.INVALID)
        val session = lockAdminSession(ownerId, link.adminSessionId) ?: fail(AppleOwnerLinkFailure.DENIED)
        val now = Instant.now()
        if (!link.isPending(now)) fail(AppleOwnerLinkFailure.INVALID)
        if (!challenge.expiresAt.isAfter(now) || !session.isLiveAt(now) ||
            owner.authorizationVersion != link.authorizationVersion ||
            normalizedShareableEmail(owner.email) != link.ownerEmailNormalized
        ) fail(AppleOwnerLinkFailure.DENIED)
        if (!apple.emailVerified || normalizedShareableEmail(apple.email) != link.ownerEmailNormalized)
            fail(AppleOwnerLinkFailure.EMAIL_MISMATCH)

        linkIdentity(ownerId, apple.providerId, now)
        val tokens = auth.issueTokensForExistingUser(ownerId, AuthProvider.APPLE, device) ?: fail(AppleOwnerLinkFailure.DENIED)
        challenge.consumedAt = now
        link.consumedAt = now
        entityManager.flush()
        audit.record(AdminAuthAuditEvent(
            AdminAuthAuditEventType.APPLE_OWNER_LINK_COMPLETED,
            occurredAt = now,
            userId = ownerId,
            requestId = link.id,
            clientType = device.appSource,
            provider = AuthProvider.APPLE,
        ))
        return tokens
    }

    private fun linkIdentity(ownerId: String, subject: String, now: Instant) {
        val existing = identities.findByProviderAndProviderUserId(AuthProvider.APPLE, subject)
        if ((existing != null && existing.userId != ownerId) ||
            identities.findAllByUserIdAndProvider(ownerId, AuthProvider.APPLE).any { it.providerUserId != subject }
        ) fail(AppleOwnerLinkFailure.ALREADY_LINKED)
        if (existing != null) {
            existing.lastLoginAt = now
            return
        }
        try {
            identities.saveAndFlush(UserIdentity(
                userId = ownerId,
                provider = AuthProvider.APPLE,
                providerUserId = subject,
                lastLoginAt = now,
            ))
        } catch (error: DataIntegrityViolationException) {
            val constraint = generateSequence(error.cause) { it.cause }
                .filterIsInstance<ConstraintViolationException>().firstOrNull()?.constraintName
            if (constraint?.contains("uk_user_identities_provider_user", ignoreCase = true) == true)
                fail(AppleOwnerLinkFailure.ALREADY_LINKED)
            throw error
        }
    }

    private fun lockEligibleOwner(id: String): User? {
        val user = users.lockCheckoutOwner(id) ?: return null
        entityManager.refresh(user)
        return user.takeIf { RoleCode.SUPER_ADMIN in it.roles && accountAccess.canAuthenticate(it) }
    }

    private fun lockAdminSession(ownerId: String, sessionId: String): UserDevice? {
        val session = devices.lockByIdAndUserId(sessionId, ownerId) ?: return null
        entityManager.refresh(session)
        return session.takeIf { it.appSource == AppSource.SEQUO_ADMIN && it.adminWebAuthenticated }
    }

    private fun UserDevice.isLiveAt(now: Instant): Boolean = revokedAt == null && expiresAt.isAfter(now)

    private fun normalizedShareableEmail(value: String?): String? =
        value?.let { runCatching { ApiInputPolicy.normalizedIdentityEmail(it) }.getOrNull() }
            ?.takeUnless { it.endsWith("@privaterelay.appleid.com") }

    private fun fail(failure: AppleOwnerLinkFailure): Nothing = throw AppleOwnerLinkException(failure)
}

@RestController
class AppleOwnerLinkController(
    private val links: AppleOwnerLinkService,
    private val rateLimiter: AuthRateLimiter,
) {
    class CompleteRequest(
        val linkToken: String? = null,
        val token: String? = null,
        val challengeId: String? = null,
        val device: AuthController.DeviceRequest? = null,
    )

    @PostMapping("/api/admin-auth/apple-link")
    fun start(authentication: Authentication?): ResponseEntity<Any> {
        authentication ?: return ResponseEntity.status(401).build()
        val ownerId = authentication.principal as? String ?: return ResponseEntity.status(401).build()
        if (!authentication.hasRole(RoleCode.SUPER_ADMIN))
            throw AppleOwnerLinkException(AppleOwnerLinkFailure.ADMIN_SESSION_REQUIRED)
        rateLimiter.checkAppleOwnerLinkStart(ownerId)
        val details = authentication.details as? JwtAuthenticationDetails
        val sessionId = details?.sessionId ?: throw AppleOwnerLinkException(AppleOwnerLinkFailure.ADMIN_SESSION_REQUIRED)
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(links.start(ownerId, sessionId, details.authorizationVersion))
    }

    @PostMapping("/api/auth/apple/link", "/api/v1/auth/apple/link")
    fun complete(@RequestBody(required = false) request: CompleteRequest?): ResponseEntity<Any> {
        val linkToken = request?.linkToken.orEmpty().trim()
        require(linkToken.matches(Regex("^[A-Za-z0-9_-]{43}$"))) { "Enter a valid Apple link token." }
        val appleToken = ApiInputPolicy.requiredToken(request?.token.orEmpty(), "token")
        val challengeId = ApiInputPolicy.requiredIdentifier(request?.challengeId.orEmpty(), "challengeId")
        val device = requireNotNull(request?.device) { "A Customer app device is required." }.toBinding()
        rateLimiter.checkAppleOwnerLinkComplete(linkToken)
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(links.complete(linkToken, appleToken, challengeId, device))
    }

    @ExceptionHandler(AppleOwnerLinkException::class)
    fun rejected(error: AppleOwnerLinkException): ResponseEntity<AuthErrorResponse> =
        ResponseEntity.status(error.failure.status).cacheControl(CacheControl.noStore())
            .body(AuthErrorResponse(error.failure.code, error.failure.publicMessage))
}
