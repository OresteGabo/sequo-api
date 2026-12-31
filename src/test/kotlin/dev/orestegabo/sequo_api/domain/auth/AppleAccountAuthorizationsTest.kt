package dev.orestegabo.sequo_api.domain.auth

import dev.orestegabo.sequo_api.domain.hub.AccountDeletionRequestCommand
import dev.orestegabo.sequo_api.domain.hub.AccountDeletionService
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@SpringBootTest(properties = [
    "spring.datasource.url=jdbc:h2:mem:apple_account_revocation;DB_CLOSE_DELAY=-1",
    "sequo.auth.apple.revocation.token-encryption-key-base64=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
])
@Transactional
class AppleAccountAuthorizationsTest {
    @Autowired private lateinit var auth: AuthService
    @Autowired private lateinit var users: UserRepository
    @Autowired private lateinit var deletion: AccountDeletionService
    @Autowired private lateinit var authorizations: AppleAccountAuthorizations
    @Autowired private lateinit var jdbc: JdbcTemplate
    @MockitoBean private lateinit var apple: AppleTokenVerifier
    @MockitoBean private lateinit var oauth: AppleAuthorizationClient

    @Test
    fun verifiedGrantIsEncryptedAndRetriedUntilAppleConfirmsRevocation() {
        val userId = signIn()
        val encrypted = jdbc.queryForObject(
            "select encrypted_refresh_token from apple_account_authorizations where user_id = ?",
            String::class.java, userId,
        )
        assertNotNull(encrypted)
        assertFalse(encrypted.contains(RefreshToken))
        authorizations.revokeDueAuthorizations()
        Mockito.verify(oauth, Mockito.never()).revoke(RefreshToken)

        assertFalse(requestDeletion(userId))
        Mockito.verify(oauth, Mockito.never()).revoke(RefreshToken)
        Mockito.`when`(oauth.revoke(RefreshToken)).thenReturn(false, true)
        authorizations.revokeDueAuthorizations()
        assertTrue(authorizations.hasPendingRevocation(userId))
        authorizations.revokeDueAuthorizations()
        Mockito.verify(oauth, Mockito.times(1)).revoke(RefreshToken)

        jdbc.update(
            "update apple_account_authorizations set revoke_after = ? where user_id = ?",
            OffsetDateTime.now(ZoneOffset.UTC).minusSeconds(1), userId,
        )
        authorizations.revokeDueAuthorizations()
        Mockito.verify(oauth, Mockito.times(2)).revoke(RefreshToken)
        assertFalse(authorizations.hasPendingRevocation(userId))
    }

    @Test
    fun legacyLoginAndMismatchedExchangeStillAllowSequoDeletion() {
        val legacyUser = signIn(authorizationCode = null)
        val differentSubject = signIn(exchangeSubject = "unrelated-subject")
        val differentAudience = signIn(exchangeAudience = "dev.fixture.some-other-app")

        for (userId in listOf(legacyUser, differentSubject, differentAudience)) {
            assertFalse(requestDeletion(userId))
            assertFalse(authorizations.hasPendingRevocation(userId))
        }
        authorizations.revokeDueAuthorizations()
        Mockito.verify(oauth, Mockito.never()).revoke(RefreshToken)
    }

    @Test
    fun activeHandoverDoesNotQueueAppleRevocationBeforeApproval() {
        val userId = signIn()
        val user = users.findById(userId).orElseThrow()
        user.roles.add(RoleCode.SUPER_ADMIN)
        users.saveAndFlush(user)

        assertTrue(requestDeletion(userId))
        assertEquals(0, jdbc.queryForObject(
            "select count(*) from apple_account_authorizations where user_id = ? and revoke_after is not null",
            Int::class.java, userId,
        ))
        authorizations.revokeDueAuthorizations()
        Mockito.verify(oauth, Mockito.never()).revoke(RefreshToken)
    }

    private fun requestDeletion(userId: String): Boolean =
        deletion.request(AccountDeletionRequestCommand(userId, "DELETE_MY_ACCOUNT"), Instant.now())
            .accessRevocationDeferred

    private fun signIn(
        authorizationCode: String? = "vendor-authorization-code",
        exchangeSubject: String? = null,
        exchangeAudience: String = ClientId,
    ): String {
        val device = DeviceBinding("vendor-apple-${UUID.randomUUID()}", AppSource.SEQUO_HUB, null)
        val challenge = auth.createAppleChallenge(device)
        val subject = UUID.randomUUID().toString()
        val email = "$subject@privaterelay.appleid.com"
        val identity = SocialUser(subject, AuthProvider.APPLE, email, null, null, true, appleClientId = ClientId)
        Mockito.`when`(oauth.clientId).thenReturn(ClientId)
        Mockito.`when`(apple.verify("native-id-token", challenge.nonce)).thenReturn(identity)
        if (authorizationCode != null) {
            Mockito.`when`(oauth.exchange(authorizationCode)).thenReturn(AppleAuthorizationGrant(RefreshToken, "grant-id-token"))
            Mockito.`when`(apple.verify("grant-id-token", challenge.nonce)).thenReturn(
                identity.copy(providerId = exchangeSubject ?: subject, appleClientId = exchangeAudience),
            )
        }
        assertNotNull(auth.loginWithSocialToken(
            AuthProvider.APPLE, "native-id-token", device, challenge.challengeId,
            appleAuthorizationCode = authorizationCode,
        ))
        return requireNotNull(users.findByEmail(email)?.id)
    }

    companion object {
        private const val ClientId = "dev.orestegabo.sequovendor.SequoVendor"
        private const val RefreshToken = "fixture-refresh-token"
    }
}
