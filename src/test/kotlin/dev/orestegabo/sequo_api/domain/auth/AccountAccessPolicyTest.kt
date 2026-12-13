package dev.orestegabo.sequo_api.domain.auth

import dev.orestegabo.sequo_api.domain.hub.AccountDeletionRequestRepository
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.util.Optional
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AccountAccessPolicyTest {
    private val users = mock(UserRepository::class.java)
    private val policy = AccountAccessPolicy(
        users, mock(AccountDeletionRequestRepository::class.java), mock(UserDeviceRepository::class.java),
    )
    private val userId = "fixture-user"
    private val legacy = UserSession(userId, null, AuthProvider.EMAIL)

    @Test
    fun unversionedTokensRequireAnExistingActiveAccount() {
        `when`(users.findById(userId)).thenReturn(Optional.empty())
        assertFalse(policy.allows(legacy))

        val account = User(id = userId)
        `when`(users.findById(userId)).thenReturn(Optional.of(account))
        assertTrue(policy.allows(legacy))
        account.active = false
        assertFalse(policy.allows(legacy))
        account.active = true
        account.status = UserStatus.SUSPENDED
        assertFalse(policy.allows(legacy))
    }

    @Test
    fun legacyAndVersionedTokensCannotRideThroughAnAuthorizationChange() {
        val account = User(id = userId, authorizationVersion = "latest")
        `when`(users.findById(userId)).thenReturn(Optional.of(account))
        assertFalse(policy.allows(legacy))
        assertFalse(policy.allows(legacy.copy(authorizationVersion = "prior")))
        assertTrue(policy.allows(legacy.copy(authorizationVersion = "latest")))
    }
}
