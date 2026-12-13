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
        if (sessionId != null) {
            val now = Instant.now()
            if (!devices.existsActiveSession(
                    sessionId, session.userId, now, AppSource.SEQUO_ADMIN, now.minus(ADMIN_WEB_SESSION_LIFETIME),
                )) return false
        }

        val user = users.findById(session.userId).orElse(null) ?: return false
        return session.authorizationVersion == user.authorizationVersion && canAuthenticate(user)
    }
}
