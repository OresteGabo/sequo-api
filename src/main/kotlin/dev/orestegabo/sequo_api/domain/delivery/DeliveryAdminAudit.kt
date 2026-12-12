package dev.orestegabo.sequo_api.domain.delivery

import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.domain.admin.AdminPartyChangeDto
import dev.orestegabo.sequo_api.domain.admin.AdminPartyChangeRecord
import dev.orestegabo.sequo_api.domain.admin.AdminPartyChangeRepository
import dev.orestegabo.sequo_api.domain.admin.AdminPartyConflict
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.security.MessageDigest
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

data class DeliveryAdminReasonRequest(val reason: String? = null, val idempotencyKey: String? = null)

private const val DELIVERY_MISSION_DOMAIN = "DELIVERY_MISSION"
private const val RIDER_RELEASE_ACTION = "RIDER_RELEASE_ASSIGNMENT"

@Service
class DeliveryAdminAudit(private val changes: AdminPartyChangeRepository) {
    data class Intent(val domain: String, val target: String, val action: String, val actor: String,
        val reason: String, val key: String, val hash: String)

    fun intent(domain: String, target: String, action: String, actor: String, desired: String?, reason: String?, key: String?): Intent {
        val safeReason = ApiInputPolicy.optionalShortText(reason, "reason", 1000).orEmpty()
        val retry = ApiInputPolicy.optionalIdempotencyKey(key) ?: UUID.randomUUID().toString()
        return createIntent(domain, target, action, actor, desired.orEmpty(), safeReason, retry)
    }

    fun replay(intent: Intent): Boolean = changes.findByIdempotencyKey(intent.key)?.let {
        if (it.actorUserId != intent.actor || it.intentHash != intent.hash) {
            throw AdminPartyConflict("delivery_admin_retry_conflict", "This retry key belongs to another actor, target, action or intent.")
        }
        true
    } ?: false

    fun record(intent: Intent, before: String?, after: String?, at: Instant = Instant.now()) {
        changes.save(AdminPartyChangeRecord(UUID.randomUUID().toString(), intent.domain, intent.target, intent.action,
            intent.actor, before, after, intent.reason, intent.key, intent.hash, at.truncatedTo(ChronoUnit.MICROS)))
    }

    fun recordRiderRelease(missionId: String, actorId: String, assignmentAttempt: Long, reason: String, at: Instant) {
        val before = DeliveryMissionRecordStatus.ACCEPTED_BY_COURIER.name
        val after = DeliveryMissionRecordStatus.CREATED.name
        val intent = createIntent(
            DELIVERY_MISSION_DOMAIN, missionId, RIDER_RELEASE_ACTION, actorId, after, reason,
            riderReleaseKey(missionId, actorId, assignmentAttempt),
        )
        record(intent, before, after, at)
    }

    fun riderReleaseReason(missionId: String, actorId: String, assignmentAttempt: Long): String? =
        changes.findByIdempotencyKey(riderReleaseKey(missionId, actorId, assignmentAttempt))
            ?.takeIf { it.domain == DELIVERY_MISSION_DOMAIN && it.entityId == missionId &&
                it.action == RIDER_RELEASE_ACTION && it.actorUserId == actorId }
            ?.reason

    fun hasRiderRelease(missionId: String): Boolean =
        changes.existsByDomainAndEntityIdAndAction(DELIVERY_MISSION_DOMAIN, missionId, RIDER_RELEASE_ACTION)

    @Transactional(readOnly = true)
    fun history(domain: String, id: String): List<AdminPartyChangeDto> = changes.findTop50ByDomainAndEntityIdOrderByCreatedAtDesc(domain, id)
        .map { AdminPartyChangeDto(it.id, it.action, it.actorUserId, it.beforeValue, it.afterValue, it.reason, it.idempotencyKey, it.createdAt) }

    private fun createIntent(domain: String, target: String, action: String, actor: String, desired: String,
        reason: String, key: String): Intent =
        Intent(domain, target, action, actor, reason, key, digest(domain, target, action, actor, desired, reason))

    // The reserved prefix cannot be supplied as an operations idempotency key.
    private fun riderReleaseKey(missionId: String, actorId: String, assignmentAttempt: Long): String =
        "rider-release!${digest(missionId, actorId, assignmentAttempt.toString())}"

    private fun digest(vararg values: String): String =
        MessageDigest.getInstance("SHA-256").digest(values.joinToString("\u0000").toByteArray())
            .joinToString("") { "%02x".format(it) }
}
