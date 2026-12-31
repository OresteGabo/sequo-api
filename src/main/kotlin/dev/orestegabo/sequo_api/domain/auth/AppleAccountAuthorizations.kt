package dev.orestegabo.sequo_api.domain.auth

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.IdClass
import jakarta.persistence.Table
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.io.Serializable
import java.security.SecureRandom
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal data class AppleAccountAuthorizationId(
    val userId: String = "",
    val clientId: String = "",
) : Serializable

@Entity
@Table(name = "apple_account_authorizations")
@IdClass(AppleAccountAuthorizationId::class)
internal class AppleAccountAuthorizationRecord(
    @Id @Column(name = "user_id", nullable = false) val userId: String,
    @Id @Column(name = "client_id", nullable = false) val clientId: String,
    @Column(name = "encrypted_refresh_token", nullable = false, columnDefinition = "text") val encryptedRefreshToken: String,
    @Column(name = "revoke_after") val revokeAfter: Instant? = null,
)

@Service
class AppleAccountAuthorizations(
    private val jdbc: JdbcTemplate,
    transactionManager: PlatformTransactionManager,
    private val client: AppleAuthorizationClient,
    private val verifier: AppleTokenVerifier,
    @Value("\${sequo.auth.apple.revocation.token-encryption-key-base64:}")
    tokenEncryptionKey: String,
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val random = SecureRandom()
    private val transactions = TransactionTemplate(transactionManager)
    private val key = tokenEncryptionKey.trim().takeIf(String::isNotEmpty)?.let {
        val bytes = runCatching { Base64.getDecoder().decode(it) }.getOrNull()
        require(bytes?.size == 32) { "Apple revocation token encryption key must be 32 bytes encoded as Base64." }
        SecretKeySpec(bytes, "AES")
    }

    init {
        require(client.clientId == null || key != null) { "Apple token encryption must be configured for revocation." }
    }

    /** Called with the user row already locked by the successful Apple sign-in. */
    fun remember(userId: String, appleIdentity: SocialUser, nonce: String, authorizationCode: String?) {
        val clientId = client.clientId ?: return
        if (appleIdentity.appleClientId != clientId || authorizationCode == null) return
        val grant = client.exchange(authorizationCode) ?: return
        val exchangedIdentity = verifier.verify(grant.identityToken, nonce)
        if (exchangedIdentity?.providerId != appleIdentity.providerId || exchangedIdentity.appleClientId != clientId) {
            logger.warn("Apple token exchange returned an identity that did not match sign-in")
            return
        }

        val refreshToken = encrypt(userId, clientId, grant.refreshToken)
        val existing = jdbc.update(
            """update apple_account_authorizations set encrypted_refresh_token = ?
               where user_id = ? and client_id = ? and revoke_after is null""",
            refreshToken, userId, clientId,
        )
        if (existing == 0) {
            jdbc.update(
                """insert into apple_account_authorizations (user_id, client_id, encrypted_refresh_token)
                   select ?, ?, ? where not exists (
                       select 1 from apple_account_authorizations where user_id = ? and client_id = ?
                   )""",
                userId, clientId, refreshToken, userId, clientId,
            )
        }
    }

    fun queueRevocation(userId: String, at: Instant) {
        jdbc.update(
            "update apple_account_authorizations set revoke_after = ? where user_id = ? and revoke_after is null",
            at.atOffset(ZoneOffset.UTC), userId,
        )
    }

    fun hasPendingRevocation(userId: String): Boolean =
        jdbc.queryForObject(
            "select count(*) from apple_account_authorizations where user_id = ?",
            Long::class.java, userId,
        ) != 0L

    @Scheduled(fixedDelayString = "\${sequo.auth.apple.revocation.poll-ms:30000}")
    fun revokeDueAuthorizations() {
        val clientId = client.clientId ?: return
        repeat(4) {
            if (transactions.execute { revokeOne(clientId) } != true) return
        }
    }

    private fun revokeOne(clientId: String): Boolean {
        val grant = jdbc.query(
            """select user_id, encrypted_refresh_token from apple_account_authorizations
               where client_id = ? and revoke_after <= ?
               order by revoke_after, user_id limit 1 for update skip locked""",
            { row, _ -> row.getString("user_id") to row.getString("encrypted_refresh_token") },
            clientId, OffsetDateTime.now(ZoneOffset.UTC),
        ).firstOrNull() ?: return false
        val (userId, encryptedToken) = grant
        val refreshToken = try {
            decrypt(userId, clientId, encryptedToken)
        } catch (_: Exception) {
            logger.error("Stored Apple refresh token could not be decrypted")
            null
        }
        if (refreshToken != null && client.revoke(refreshToken)) {
            jdbc.update("delete from apple_account_authorizations where user_id = ? and client_id = ?", userId, clientId)
        } else {
            jdbc.update(
                "update apple_account_authorizations set revoke_after = ? where user_id = ? and client_id = ?",
                OffsetDateTime.now(ZoneOffset.UTC).plusMinutes(5), userId, clientId,
            )
        }
        return true
    }

    private fun encrypt(userId: String, clientId: String, refreshToken: String): String {
        val nonce = ByteArray(12).also(random::nextBytes)
        val encrypted = cipher(Cipher.ENCRYPT_MODE, nonce, userId, clientId).doFinal(refreshToken.toByteArray())
        return Base64.getEncoder().encodeToString(nonce + encrypted)
    }

    private fun decrypt(userId: String, clientId: String, value: String): String {
        val bytes = Base64.getDecoder().decode(value)
        require(bytes.size > 28)
        val nonce = bytes.copyOfRange(0, 12)
        return cipher(Cipher.DECRYPT_MODE, nonce, userId, clientId).doFinal(bytes, 12, bytes.size - 12).decodeToString()
    }

    private fun cipher(mode: Int, nonce: ByteArray, userId: String, clientId: String): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, checkNotNull(key), GCMParameterSpec(128, nonce))
            updateAAD("$userId\u0000$clientId".toByteArray())
        }
}
