package dev.orestegabo.sequo_api.domain.auth

import jakarta.persistence.EntityManager
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

@Service
class AccountAccessRevocation(
    private val users: UserRepository,
    private val sessions: RefreshSessionService,
    private val entityManager: EntityManager,
) {
    /** Call while holding the user row lock so token issuance and access changes serialize. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun invalidate(user: User, now: Instant = Instant.now()) {
        user.updatedAt = maxOf(now.truncatedTo(ChronoUnit.MICROS), user.updatedAt.plusNanos(1000))
        users.saveAndFlush(user)
        val id = requireNotNull(user.id)
        // Rotation invalidates access tokens with and without a session ID.
        check(users.rotateAuthorizationVersion(id, UUID.randomUUID().toString()) == 1)
        entityManager.refresh(user)
        entityManager.createQuery("update UserDevice d set d.revokedAt = :at where d.userId = :userId and d.revokedAt is null")
            .setParameter("at", now).setParameter("userId", id).executeUpdate()
        sessions.revokeAllForUser(id, now)
    }
}
