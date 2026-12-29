package dev.orestegabo.sequo_api.domain.auth

import jakarta.persistence.LockModeType
import java.time.Instant
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.JpaSpecificationExecutor
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import java.util.*

interface UserRepository : JpaRepository<User, String>, JpaSpecificationExecutor<User> {
    @org.springframework.data.jpa.repository.Modifying(flushAutomatically = true)
    @Query("update User u set u.authorizationVersion = :version, u.recordVersion = u.recordVersion + 1 where u.id = :id")
    fun rotateAuthorizationVersion(id: String, version: String): Int

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from User u where u.id = :id")
    fun lockCheckoutOwner(id: String): User?

    fun findByEmail(email: String): User?
    fun findByEmailIgnoreCase(email: String): User?
    fun findByPhoneNumber(phoneNumber: String): User?
    fun findByDeliveryShareId(deliveryShareId: String): User?
}

interface UserIdentityRepository : JpaRepository<UserIdentity, String> {
    fun findByProviderAndProviderUserId(provider: AuthProvider, providerUserId: String): UserIdentity?
    fun existsByUserIdAndProvider(userId: String, provider: AuthProvider): Boolean
    fun findAllByUserIdAndProvider(userId: String, provider: AuthProvider): List<UserIdentity>
}

interface MerchantMembershipRepository : JpaRepository<MerchantMembership, String> {
    fun findAllByUserIdAndActiveTrue(userId: String): List<MerchantMembership>

    @Query("select m from MerchantMembership m join fetch m.merchant where m.userId = :userId and m.active = true")
    fun findWorkspaceMemberships(userId: String): List<MerchantMembership>

    fun existsByUserIdAndMerchantIdAndActiveTrue(userId: String, merchantId: String): Boolean
}

interface UserDeviceRepository : JpaRepository<UserDevice, String> {
    @Modifying(flushAutomatically = true)
    @Query("update UserDevice d set d.revokedAt = :at where d.userId = :userId and d.revokedAt is null and d.expiresAt > :at")
    fun revokeActiveForUser(userId: String, at: Instant): Int

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select d from UserDevice d where d.deviceId = :deviceId")
    fun lockByDeviceId(deviceId: String): UserDevice?

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select d from UserDevice d where d.id = :id and d.userId = :userId")
    fun lockByIdAndUserId(id: String, userId: String): UserDevice?

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select d from UserDevice d where d.refreshTokenHash = :refreshTokenHash and d.userId = :userId and d.revokedAt is null")
    fun lockByRefreshTokenHashAndUserId(refreshTokenHash: String, userId: String): UserDevice?

    @Query("select d.userId from UserDevice d where d.refreshTokenHash = :refreshTokenHash")
    fun findOwnerByRefreshTokenHash(refreshTokenHash: String): String?

    fun findByDeviceId(deviceId: String): UserDevice?
    fun findAllByUserIdAndRevokedAtIsNullAndExpiresAtAfter(userId: String, expiresAt: java.time.Instant): List<UserDevice>
    fun findTop100ByUserIdOrderByCreatedAtDesc(userId: String): List<UserDevice>
    @Query("""
        select case when count(d) > 0 then true else false end
        from UserDevice d
        where d.id = :id and d.userId = :userId and d.revokedAt is null and d.expiresAt > :now
          and (d.appSource <> :adminSource or d.createdAt > :oldestAdminSession)
    """)
    fun existsActiveSession(id: String, userId: String, now: Instant, adminSource: AppSource, oldestAdminSession: Instant): Boolean
}

interface AuthChallengeRepository : JpaRepository<AuthChallenge, String> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from AuthChallenge c where c.id = :id and c.purpose = :purpose")
    fun lockForAuthentication(id: String, purpose: AuthChallengePurpose): AuthChallenge?

    fun findByIdAndPurpose(id: String, purpose: AuthChallengePurpose): AuthChallenge?

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    fun findFirstByPurposeAndSubjectAndConsumedAtIsNullAndExpiresAtAfterOrderByCreatedAtDesc(
        purpose: AuthChallengePurpose,
        subject: String,
        expiresAt: java.time.Instant,
    ): AuthChallenge?
}

internal fun AuthChallengeRepository.lockCurrentAppleChallenge(id: String, device: DeviceBinding): AuthChallenge? =
    lockForAuthentication(id, AuthChallengePurpose.APPLE_SIGN_IN)?.takeIf {
        it.consumedAt == null && it.expiresAt.isAfter(Instant.now()) &&
            it.requestingDeviceId == device.deviceId && it.requestingAppSource == device.appSource
    }


interface AdminLoginRequestRepository : JpaRepository<AdminLoginRequest, String> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from AdminLoginRequest r where r.id = :id")
    fun lockLoginRequest(id: String): AdminLoginRequest?

    fun findByQrApprovalTokenHashAndTargetUserId(tokenHash: String, targetUserId: String): AdminLoginRequest?

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from AdminLoginRequest r where r.qrApprovalTokenHash = :tokenHash and r.targetUserId = :targetUserId")
    fun lockByQrApprovalTokenHashAndTargetUserId(tokenHash: String, targetUserId: String): AdminLoginRequest?

    fun findByIdAndStatus(id: String, status: AdminLoginRequestStatus): AdminLoginRequest?
    fun findAllByTargetUserIdAndEmailNormalizedAndStatusAndExpiresAtAfterOrderByRequestedAtDesc(
        targetUserId: String,
        emailNormalized: String,
        status: AdminLoginRequestStatus,
        expiresAt: java.time.Instant,
    ): List<AdminLoginRequest>
}

interface AdminEmailCodeRepository : JpaRepository<AdminEmailCode, String> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    fun findFirstByEmailNormalizedAndStatusOrderByRequestedAtDesc(
        emailNormalized: String,
        status: AdminEmailCodeStatus,
    ): AdminEmailCode?

    @Modifying
    @Query("delete from AdminEmailCode code where code.id = :id and code.status = :status")
    fun deleteWithStatus(id: String, status: AdminEmailCodeStatus): Int
}
