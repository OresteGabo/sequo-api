package dev.orestegabo.sequo_api.domain.delivery

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.FetchType
import jakarta.persistence.ForeignKey
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.JoinColumn
import jakarta.persistence.ManyToOne
import jakarta.persistence.Table
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

@Entity
@Table(name = "delivery_pins")
class DeliveryPin(
    @Id @GeneratedValue(strategy = GenerationType.UUID) val id: String? = null,
    @Column(name = "delivery_mission_id", nullable = false) val deliveryMissionId: String,
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "delivery_mission_id", insertable = false, updatable = false, foreignKey = ForeignKey(name = "fk_delivery_pins_mission"))
    val deliveryMission: DeliveryMission? = null,
    @Column(name = "pin_hash", nullable = false, length = 255) val pinHash: String,
    @Column(name = "expires_at", nullable = false) val expiresAt: Instant,
    @Column(name = "used_at") var usedAt: Instant? = null,
    @Column(name = "attempt_count", nullable = false) var attemptCount: Int = 0,
    @Column(name = "created_at", nullable = false) val createdAt: Instant = Instant.now(),
    @Column(name = "recipient_nonce", length = 36) val recipientNonce: String? = null,
)

interface DeliveryPinRepository : JpaRepository<DeliveryPin, String> {
    fun findFirstByDeliveryMissionIdAndUsedAtIsNullOrderByCreatedAtDesc(deliveryMissionId: String): DeliveryPin?
    fun findFirstByDeliveryMissionIdOrderByCreatedAtDesc(deliveryMissionId: String): DeliveryPin?
    fun findFirstByDeliveryMissionIdAndUsedAtLessThanEqualOrderByUsedAtDesc(deliveryMissionId: String, deliveredAt: Instant): DeliveryPin?
    fun existsByDeliveryMissionId(deliveryMissionId: String): Boolean
}

data class CreateDeliveryPinCommand(
    val deliveryMissionId: String,
    val rawPin: String,
    val expiresAt: Instant,
    val createdAt: Instant = Instant.now(),
) {
    init {
        require(deliveryMissionId.isNotBlank()) { "deliveryMissionId cannot be blank." }
        require(rawPin.matches(Regex("\\d{6}"))) { "Delivery PIN must contain exactly 6 digits." }
        require(expiresAt.isAfter(createdAt)) { "PIN expiry must be after creation." }
    }
}

data class DeliveryPinSnapshot(val id: String, val deliveryMissionId: String, val expiresAt: Instant, val usedAt: Instant?, val attemptCount: Int)

sealed class DeliveryPinResult {
    data class Accepted(val pin: DeliveryPinSnapshot) : DeliveryPinResult()
    data class Rejected(val code: String, val message: String, val pin: DeliveryPinSnapshot? = null) : DeliveryPinResult()
}

@Service
class DeliveryPinService(
    private val repository: DeliveryPinRepository,
    private val maxAttempts: Int = 5,
    @Value("\${sequo.notifications.token-encryption-secret:}")
    private val secret: String = "",
) {
    init { require(maxAttempts > 0) { "maxAttempts must be positive." } }

    @Transactional
    fun create(command: CreateDeliveryPinCommand): DeliveryPinSnapshot {
        val latest = repository.findFirstByDeliveryMissionIdOrderByCreatedAtDesc(command.deliveryMissionId)
        require(latest?.let { it.recipientNonce != null && it.usedAt == null && command.createdAt.isBefore(it.expiresAt) } != true) {
            "The recipient already has an active delivery PIN."
        }
        return repository.save(
            DeliveryPin(
                deliveryMissionId = command.deliveryMissionId,
                pinHash = legacyHash(command.rawPin),
                expiresAt = command.expiresAt,
                createdAt = command.createdAt,
            ),
        ).toSnapshot()
    }

    @Transactional(readOnly = true)
    fun isRequiredForMission(missionId: String): Boolean = repository.existsByDeliveryMissionId(missionId)

    @Transactional(readOnly = true)
    fun matchesCompletionReplay(missionId: String, deliveredAt: Instant, rawPin: String?): Boolean {
        val consumed = repository.findFirstByDeliveryMissionIdAndUsedAtLessThanEqualOrderByUsedAtDesc(missionId, deliveredAt)
            ?: return rawPin.isNullOrBlank()
        return rawPin != null && matches(consumed, rawPin)
    }

    /** The caller locks the paid order and its scoped mission before opening a credential. */
    @Transactional
    internal fun issueForRecipient(missionId: String, now: Instant = Instant.now()): RecipientDeliveryPin {
        val at = now.truncatedTo(ChronoUnit.MICROS)
        val latest = repository.findFirstByDeliveryMissionIdOrderByCreatedAtDesc(missionId)
        if (latest?.usedAt != null) {
            recipientPinConflict("delivery_pin_unavailable", "This delivery PIN has already been used. Contact SEQUO if the delivery is still open.")
        }
        if (latest != null && at.isBefore(latest.expiresAt)) {
            if (latest.attemptCount >= maxAttempts) {
                recipientPinConflict("delivery_pin_attempts_exhausted", "Delivery PIN attempts are exhausted. Contact SEQUO for help.")
            }
            val nonce = latest.recipientNonce
                ?: recipientPinConflict("delivery_pin_managed_by_support", "SEQUO has already issued a delivery PIN. Contact SEQUO if you cannot find it.")
            val rawPin = derivePin(missionId, nonce)
            if (!matches(latest, rawPin)) {
                recipientPinConflict("delivery_pin_unavailable", "The current delivery PIN is unavailable. Contact SEQUO for help.")
            }
            return RecipientDeliveryPin(rawPin, latest.expiresAt)
        }
        var nonce: String
        var rawPin: String
        do {
            nonce = UUID.randomUUID().toString()
            rawPin = derivePin(missionId, nonce)
        } while (latest != null && matches(latest, rawPin))
        val expiresAt = at.plus(recipientPinLifetime)
        repository.save(
            DeliveryPin(
                deliveryMissionId = missionId,
                pinHash = recipientHash(missionId, nonce, rawPin),
                expiresAt = expiresAt,
                createdAt = at,
                recipientNonce = nonce,
            ),
        )
        return RecipientDeliveryPin(rawPin, expiresAt)
    }

    @Transactional
    fun verify(deliveryMissionId: String, rawPin: String, at: Instant = Instant.now()): DeliveryPinResult {
        if (deliveryMissionId.isBlank()) return DeliveryPinResult.Rejected("missing_mission_id", "Delivery mission id is required.")
        val pin = repository.findFirstByDeliveryMissionIdOrderByCreatedAtDesc(deliveryMissionId)?.takeIf { it.usedAt == null }
            ?: return DeliveryPinResult.Rejected("delivery_pin_not_found", "No active delivery PIN was found.")
        if (!at.isBefore(pin.expiresAt)) return DeliveryPinResult.Rejected("delivery_pin_expired", "Delivery PIN is expired.", pin.toSnapshot())
        if (pin.attemptCount >= maxAttempts) return DeliveryPinResult.Rejected("delivery_pin_attempts_exhausted", "Delivery PIN attempts are exhausted.", pin.toSnapshot())
        if (!matches(pin, rawPin)) {
            pin.attemptCount += 1
            repository.save(pin)
            return DeliveryPinResult.Rejected("invalid_delivery_pin", "Delivery PIN is invalid.", pin.toSnapshot())
        }
        pin.usedAt = at
        pin.attemptCount += 1
        return DeliveryPinResult.Accepted(repository.save(pin).toSnapshot())
    }

    private fun matches(pin: DeliveryPin, rawPin: String): Boolean {
        if (!rawPin.matches(sixDigits)) return false
        val expected = pin.recipientNonce?.let { recipientHash(pin.deliveryMissionId, it, rawPin) } ?: legacyHash(rawPin)
        return MessageDigest.isEqual(expected.encodeToByteArray(), pin.pinHash.encodeToByteArray())
    }

    private fun legacyHash(rawPin: String): String =
        "sha256:" + MessageDigest.getInstance("SHA-256").digest(rawPin.encodeToByteArray()).toHexString()

    private fun derivePin(missionId: String, nonce: String): String {
        val bits = ByteBuffer.wrap(sign("display", missionId, nonce)).long and Long.MAX_VALUE
        return (bits % 1_000_000L).toString().padStart(6, '0')
    }

    private fun recipientHash(missionId: String, nonce: String, rawPin: String): String =
        "hmac-sha256:" + sign("verify", missionId, nonce, rawPin).toHexString()

    private fun sign(purpose: String, missionId: String, nonce: String, rawPin: String = ""): ByteArray {
        check(secret.length >= 32) { "A protected server secret is required for recipient delivery PINs." }
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.encodeToByteArray(), "HmacSHA256"))
        return mac.doFinal("sequo-recipient-delivery-pin:v1:$purpose:$missionId:$nonce:$rawPin".encodeToByteArray())
    }

    private companion object {
        val sixDigits = Regex("[0-9]{6}")
        val recipientPinLifetime = Duration.ofHours(12)
    }
}

private fun DeliveryPin.toSnapshot() = DeliveryPinSnapshot(requireNotNull(id), deliveryMissionId, expiresAt, usedAt, attemptCount)
