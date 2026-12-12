package dev.orestegabo.sequo_api.domain.auth

import dev.orestegabo.sequo_api.domain.hub.AccountDeletionRequestRepository
import dev.orestegabo.sequo_api.domain.hub.blocksAccountAccess
import org.springframework.stereotype.Component
import java.time.Instant

@Component
class AccountAccessPolicy(
    private val users: UserRepository,
    private val deletionRequests: AccountDeletionRequestRepository,
    private val devices: UserDeviceRepository,
) {
    fun canAuthenticate(user: User): Boolean =
        user.active && user.status.canAuthenticate() && !deletionRequests.blocksAccountAccess(requireNotNull(user.id))

    fun canAuthenticate(userId: String): Boolean =
        users.findById(userId).orElse(null)?.let(::canAuthenticate) == true

    fun allows(session: UserSession): Boolean {
        val sessionId = session.sessionId
        if (sessionId != null && !devices.existsByIdAndUserIdAndRevokedAtIsNullAndExpiresAtAfter(
                sessionId, session.userId, Instant.now(),
            )) return false

        val user = users.findById(session.userId).orElse(null)
        // Untouched legacy credentials have no version. Check pending requests for them as well.
        if (session.authorizationVersion != null || user?.authorizationVersion != null) {
            if (user == null || !user.active || !user.status.canAuthenticate() ||
                session.authorizationVersion != user.authorizationVersion) return false
        }
        return !deletionRequests.blocksAccountAccess(session.userId)
    }
}
