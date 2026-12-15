package dev.orestegabo.sequo_api.domain.platform

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.api.ApiInputException
import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.domain.admin.AdminMembershipRepository
import dev.orestegabo.sequo_api.domain.auth.AccountAccessPolicy
import dev.orestegabo.sequo_api.domain.auth.AdminEmailTransport
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.commerce.CommerceMerchantRepository
import dev.orestegabo.sequo_api.domain.notification.SequoEmail
import dev.orestegabo.sequo_api.domain.operations.ScheduledJob
import jakarta.annotation.PreDestroy
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.LockModeType
import jakarta.persistence.Table
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

enum class CooperativeMembershipEmailStatus { QUEUED, SENT, SKIPPED, FAILED }

@Entity
@Table(name = "cooperative_membership_emails")
class CooperativeMembershipEmail(
    @Id @Column(name = "membership_id", length = 128) val membershipId: String,
    @Column(name = "created_at", nullable = false) val createdAt: Instant,
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 16)
    var status: CooperativeMembershipEmailStatus = CooperativeMembershipEmailStatus.QUEUED,
    @Column(name = "attempt_count", nullable = false) var attemptCount: Int = 0,
    @Column(name = "first_attempt_at") var firstAttemptAt: Instant? = null,
    @Column(name = "next_attempt_at") var nextAttemptAt: Instant? = createdAt,
    @Column(name = "lease_token", length = 36) var leaseToken: String? = null,
    @Column(name = "provider_payload", columnDefinition = "text") var providerPayload: String? = null,
    @Column(name = "completed_at") var completedAt: Instant? = null,
) {
    // The Resend idempotency key is valid for 24 hours after the first attempt.
    fun mayRetryAt(at: Instant): Boolean = attemptCount < 5 &&
        (firstAttemptAt?.plus(Duration.ofHours(23))?.isAfter(at) != false)

    fun complete(result: CooperativeMembershipEmailStatus, now: Instant) {
        status = result
        leaseToken = null
        providerPayload = null
        nextAttemptAt = null
        completedAt = now
    }
}

interface CooperativeMembershipEmailRepository : JpaRepository<CooperativeMembershipEmail, String> {
    @Query("select e.membershipId from CooperativeMembershipEmail e where e.status = :status and e.nextAttemptAt <= :now order by e.nextAttemptAt, e.membershipId")
    fun findDue(status: CooperativeMembershipEmailStatus, now: Instant, page: Pageable): List<String>

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select e from CooperativeMembershipEmail e where e.membershipId = :membershipId")
    fun lockEmail(membershipId: String): CooperativeMembershipEmail?
}

data class ClaimedCooperativeMembershipEmail(val membershipId: String, val leaseToken: String, val payload: String)

@Service
class CooperativeMembershipEmailOutbox(
    private val emails: CooperativeMembershipEmailRepository,
    private val members: MerchantCooperativeMemberRepository,
    private val merchants: CommerceMerchantRepository,
    private val memberships: AdminMembershipRepository,
    private val access: AccountAccessPolicy,
    private val mailer: CooperativeMembershipMailer,
) {
    @Transactional(propagation = Propagation.MANDATORY)
    fun enqueue(added: List<MerchantCooperativeMemberRecord>) {
        emails.saveAll(added.map { CooperativeMembershipEmail(it.id, it.createdAt) })
    }

    @Transactional(readOnly = true)
    fun due(now: Instant): List<String> =
        emails.findDue(CooperativeMembershipEmailStatus.QUEUED, now, PageRequest.of(0, 10))

    @Transactional
    fun claim(membershipId: String, now: Instant): ClaimedCooperativeMembershipEmail? {
        val email = emails.lockEmail(membershipId) ?: return null
        if (email.status != CooperativeMembershipEmailStatus.QUEUED || email.nextAttemptAt?.isAfter(now) != false) return null
        if (!email.mayRetryAt(now)) {
            email.complete(CooperativeMembershipEmailStatus.FAILED, now)
            return null
        }
        val member = members.findById(membershipId).orElseThrow()
        val merchant = merchants.findById(member.merchantId).orElseThrow()
        val recipient = memberships.findByMerchantIdOrderByCreatedAtAsc(member.merchantId).asSequence()
            .filter { it.active && it.role == RoleCode.MERCHANT_OWNER }
            .sortedWith(compareBy({ it.userId != merchant.ownerUserId }, { it.createdAt }, { it.userId }))
            .mapNotNull { it.user }
            .filter { RoleCode.MERCHANT_OWNER in it.roles && access.canAuthenticate(it) }
            .firstNotNullOfOrNull { it.email?.let(::validEmail) }
        val previousPayload = email.providerPayload
        val payload = try {
            when {
                recipient == null -> null
                previousPayload == null -> mailer.prepare(requireNotNull(member.cooperative), merchant.name, recipient)
                mailer.addressedTo(previousPayload, recipient) -> previousPayload
                else -> null
            }
        } catch (_: JsonProcessingException) {
            email.complete(CooperativeMembershipEmailStatus.FAILED, now)
            return null
        }
        if (payload == null) {
            email.complete(CooperativeMembershipEmailStatus.SKIPPED, now)
            return null
        }
        val lease = UUID.randomUUID().toString()
        email.providerPayload = payload
        email.leaseToken = lease
        email.attemptCount++
        if (email.firstAttemptAt == null) email.firstAttemptAt = now
        email.nextAttemptAt = now.plus(Duration.ofMinutes(2))
        return ClaimedCooperativeMembershipEmail(membershipId, lease, payload)
    }

    @Transactional
    fun recordResult(claim: ClaimedCooperativeMembershipEmail, sent: Boolean, now: Instant) {
        val email = emails.lockEmail(claim.membershipId) ?: return
        if (email.status != CooperativeMembershipEmailStatus.QUEUED || email.leaseToken != claim.leaseToken) return
        if (sent) {
            email.complete(CooperativeMembershipEmailStatus.SENT, now)
            return
        }
        val retryAt = now.plus(Duration.ofMinutes(email.attemptCount.toLong()))
        if (!email.mayRetryAt(retryAt)) {
            email.complete(CooperativeMembershipEmailStatus.FAILED, now)
            return
        }
        email.leaseToken = null
        email.nextAttemptAt = retryAt
    }

    private fun validEmail(value: String): String? =
        try {
            ApiInputPolicy.normalizedIdentityEmail(value)
        } catch (_: ApiInputException) {
            null
        }
}

@Service
class CooperativeMembershipMailer(
    @Value("\${sequo.admin-auth.email.enabled:false}") val enabled: Boolean,
    @Value("\${sequo.admin-auth.email.api-key:}") private val apiKey: String,
    @Value("\${sequo.admin-auth.email.from:}") private val from: String,
    private val transport: AdminEmailTransport,
) {
    private val json = ObjectMapper()

    fun prepare(cooperative: MerchantCooperativeRecord, merchantName: String, recipient: String): String =
        json.writeValueAsString(mapOf(
            "from" to "SEQUO <${ApiInputPolicy.normalizedIdentityEmail(from)}>",
            "to" to listOf(recipient),
            "subject" to "SEQUO — Adhésion à une coopérative / Cooperative membership",
            "html" to SequoEmail.html(SequoEmail.Template.COOPERATIVE_MEMBERSHIP, mapOf(
                "MERCHANT" to merchantName,
                "COOPERATIVE" to cooperative.name,
                "CODE" to cooperative.code,
            )),
            "attachments" to SequoEmail.attachments(),
            "text" to """
                Bonjour,

                Votre boutique « $merchantName » a été ajoutée à la coopérative « ${cooperative.name} » (${cooperative.code}).
                Cette adhésion a été soumise à SEQUO pour validation. Les commandes groupées nécessitent son approbation.

                Hello,

                Your shop “$merchantName” was added to the cooperative “${cooperative.name}” (${cooperative.code}).
                The membership change was submitted to SEQUO for review. Grouped orders require SEQUO approval.

                L’équipe SEQUO / The SEQUO team
            """.trimIndent(),
        ))

    fun addressedTo(payload: String, recipient: String): Boolean =
        json.readTree(payload).path("to").path(0).asText() == recipient

    fun send(claim: ClaimedCooperativeMembershipEmail): Boolean =
        enabled && transport.send(apiKey, claim.payload, "sequo-cooperative-membership-${claim.membershipId}")
}

@Service
class CooperativeMembershipEmailWorker(
    private val outbox: CooperativeMembershipEmailOutbox,
    private val mailer: CooperativeMembershipMailer,
) {
    private val running = AtomicBoolean()
    private val scheduledJob = ScheduledJob("cooperative-membership-email")
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "cooperative-membership-email").apply { isDaemon = true }
    }

    @Scheduled(fixedDelay = 30_000)
    fun scheduledDelivery() {
        if (!mailer.enabled || executor.isShutdown || !running.compareAndSet(false, true)) return
        try {
            executor.execute {
                try {
                    scheduledJob.run { deliverReady() }
                } finally {
                    running.set(false)
                }
            }
        } catch (_: RejectedExecutionException) {
            running.set(false)
        }
    }

    @PreDestroy
    fun stop() {
        executor.shutdownNow()
    }

    fun deliverReady(clock: () -> Instant = Instant::now) {
        if (!mailer.enabled) return
        for (membershipId in outbox.due(clock())) {
            if (Thread.currentThread().isInterrupted) break
            val claim = outbox.claim(membershipId, clock()) ?: continue
            val sent = try {
                mailer.send(claim)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            } catch (_: Exception) {
                false
            }
            outbox.recordResult(claim, sent, clock())
        }
    }
}
