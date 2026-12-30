package dev.orestegabo.sequo_api.domain.admin

import dev.orestegabo.sequo_api.domain.notification.AdminPartnerApplicationStatusChanged
import org.springframework.context.ApplicationEventPublisher
import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.domain.auth.AdminEmailTransport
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

enum class PartnerRejectionEmailStatus { QUEUED, SENT, FAILED, NO_EMAIL, NOT_QUEUED }

@Entity
@Table(name = "partner_rejection_emails")
class PartnerRejectionEmail(
    @Id @Column(name = "operation_id") val operationId: String,
    @Column(name = "application_id", nullable = false, unique = true) val applicationId: String,
    @Column(name = "created_at", nullable = false) val createdAt: Instant,
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 16)
    var status: PartnerRejectionEmailStatus = PartnerRejectionEmailStatus.QUEUED,
    @Column(name = "attempt_count", nullable = false) var attemptCount: Int = 0,
    @Column(name = "first_attempt_at") var firstAttemptAt: Instant? = null,
    @Column(name = "next_attempt_at") var nextAttemptAt: Instant? = createdAt,
    @Column(name = "lease_token", length = 36) var leaseToken: String? = null,
    @Column(name = "provider_payload", columnDefinition = "text") var providerPayload: String? = null,
    @Column(name = "completed_at") var completedAt: Instant? = null,
) {
    fun mayRetryAt(at: Instant): Boolean = attemptCount < MaxAttempts &&
        (firstAttemptAt?.plus(RetryWindow)?.isAfter(at) != false)

    fun complete(result: PartnerRejectionEmailStatus, now: Instant) {
        status = result
        leaseToken = null
        providerPayload = null
        nextAttemptAt = null
        completedAt = now
    }

    private companion object {
        const val MaxAttempts = 5
        // Resend retains an idempotency key for 24 hours. Never retry outside that window.
        val RetryWindow: Duration = Duration.ofHours(23)
    }
}

interface PartnerRejectionEmailRepository : JpaRepository<PartnerRejectionEmail, String> {
    @Query("select e.operationId from PartnerRejectionEmail e where e.status = :status and e.nextAttemptAt <= :now order by e.nextAttemptAt, e.operationId")
    fun findDue(status: PartnerRejectionEmailStatus, now: Instant, page: Pageable): List<String>

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select e from PartnerRejectionEmail e where e.operationId = :operationId")
    fun lockEmail(operationId: String): PartnerRejectionEmail?
}

class ClaimedPartnerRejectionEmail(val operationId: String, val leaseToken: String, val payload: String)

@Service
class PartnerRejectionEmailOutbox(
    private val emails: PartnerRejectionEmailRepository,
    private val operations: PartnerOnboardingRepository,
    private val applications: PartnerApplicationRepository,
    private val mailer: PartnerRejectionMailer,
    private val events: ApplicationEventPublisher,
) {
    @Transactional(propagation = Propagation.MANDATORY)
    fun enqueue(operation: PartnerOnboardingOperation) {
        require(operation.action == "REJECT")
        emails.save(PartnerRejectionEmail(operation.id, requireNotNull(operation.applicationId), operation.createdAt))
    }

    @Transactional(readOnly = true)
    fun status(operationId: String): PartnerRejectionEmailStatus? =
        emails.findById(operationId).orElse(null)?.status

    @Transactional(readOnly = true)
    fun due(now: Instant, limit: Int): List<String> =
        emails.findDue(PartnerRejectionEmailStatus.QUEUED, now, PageRequest.of(0, limit))

    @Transactional
    fun claim(operationId: String, now: Instant): ClaimedPartnerRejectionEmail? {
        val email = emails.lockEmail(operationId) ?: return null
        if (email.status != PartnerRejectionEmailStatus.QUEUED || email.nextAttemptAt?.isAfter(now) != false) return null
        if (!email.mayRetryAt(now)) {
            complete(email, PartnerRejectionEmailStatus.FAILED, now)
            return null
        }
        val payload = email.providerPayload ?: operations.findById(operationId).orElse(null)?.let { operation ->
            try {
                val signedRider = operation.kind == PartnerKind.RIDER &&
                    applications.findById(email.applicationId).orElse(null)?.applicantUserId != null
                mailer.prepare(operation, signedRider)
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: JsonProcessingException) {
                null
            }
        }
        if (payload == null) {
            complete(email, PartnerRejectionEmailStatus.FAILED, now)
            return null
        }

        val lease = UUID.randomUUID().toString()
        email.providerPayload = payload
        email.leaseToken = lease
        email.attemptCount++
        if (email.firstAttemptAt == null) email.firstAttemptAt = now
        email.nextAttemptAt = now.plus(Duration.ofMinutes(2))
        return ClaimedPartnerRejectionEmail(operationId, lease, payload)
    }

    @Transactional
    fun recordResult(claim: ClaimedPartnerRejectionEmail, sent: Boolean, now: Instant) {
        val email = emails.lockEmail(claim.operationId) ?: return
        if (email.status != PartnerRejectionEmailStatus.QUEUED || email.leaseToken != claim.leaseToken) return
        if (sent) {
            complete(email, PartnerRejectionEmailStatus.SENT, now)
            return
        }
        val retryAt = now.plus(Duration.ofMinutes(email.attemptCount.toLong()))
        if (!email.mayRetryAt(retryAt)) {
            complete(email, PartnerRejectionEmailStatus.FAILED, now)
            return
        }
        email.leaseToken = null
        email.nextAttemptAt = retryAt
    }

    private fun complete(email: PartnerRejectionEmail, status: PartnerRejectionEmailStatus, now: Instant) {
        email.complete(status, now)
        operations.findById(email.operationId).orElse(null)?.let {
            events.publishEvent(AdminPartnerApplicationStatusChanged(it.kind))
        }
    }
}

@Service
class PartnerRejectionMailer(
    @Value("\${sequo.admin-auth.email.enabled:false}") val enabled: Boolean,
    @Value("\${sequo.admin-auth.email.api-key:}") private val apiKey: String,
    @Value("\${sequo.admin-auth.email.from:}") private val from: String,
    private val transport: AdminEmailTransport,
) {
    private val json = ObjectMapper()

    fun prepare(operation: PartnerOnboardingOperation, signedRider: Boolean = false): String {
        require(operation.action == "REJECT")
        val recipient = requireNotNull(json.readValue(operation.detailsJson, PartnerDetails::class.java).email)
        val explanation = if (signedRider) {
            "Consultez votre candidature dans Sequo Rider.\nOpen your application in Sequo Rider for updates."
        } else operation.reason
        val textExplanation = if (signedRider) explanation else "Motif / Reason:\n$explanation"
        return json.writeValueAsString(mapOf(
            "from" to "SEQUO <${ApiInputPolicy.normalizedIdentityEmail(from)}>",
            "to" to listOf(ApiInputPolicy.normalizedIdentityEmail(recipient)),
            "subject" to "SEQUO — Décision sur votre candidature / Application decision",
            "html" to SequoEmail.html(SequoEmail.Template.PARTNER_DECISION, mapOf("REASON" to explanation)),
            "attachments" to SequoEmail.attachments(),
            "text" to "Bonjour,\n\nAprès examen, votre candidature de partenaire SEQUO n’a pas été retenue.\n" +
                "After review, your SEQUO partner application was declined.\n\n" +
                "$textExplanation\n\nL’équipe SEQUO / The SEQUO team",
        ))
    }

    fun send(claim: ClaimedPartnerRejectionEmail): Boolean =
        enabled && transport.send(apiKey, claim.payload, "sequo-partner-rejection-${claim.operationId}")
}

@Service
class PartnerRejectionEmailWorker(
    private val outbox: PartnerRejectionEmailOutbox,
    private val mailer: PartnerRejectionMailer,
) {
    private val running = AtomicBoolean()
    private val scheduledJob = ScheduledJob("partner-rejection-email")
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "partner-rejection-email").apply { isDaemon = true }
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
            // The context can close between the earlier shutdown check and submission.
            running.set(false)
        }
    }

    @PreDestroy
    fun stop() {
        executor.shutdownNow()
    }

    fun deliverReady(clock: () -> Instant = Instant::now) {
        if (!mailer.enabled) return
        for (operationId in outbox.due(clock(), limit = 10)) {
            if (Thread.currentThread().isInterrupted) break
            val claim = outbox.claim(operationId, clock()) ?: continue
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
