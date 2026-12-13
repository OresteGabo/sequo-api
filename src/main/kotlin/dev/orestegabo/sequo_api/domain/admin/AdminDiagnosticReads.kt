package dev.orestegabo.sequo_api.domain.admin

import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.api.ApiErrorResponse
import dev.orestegabo.sequo_api.api.requireApiInput
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.hasRole
import dev.orestegabo.sequo_api.domain.hub.AccountDeletionRequestRepository
import dev.orestegabo.sequo_api.domain.hub.AccountDeletionRequestStatus
import dev.orestegabo.sequo_api.domain.hub.AccountDeletionRequestRecord
import dev.orestegabo.sequo_api.domain.hub.AccountDeletionReview
import dev.orestegabo.sequo_api.domain.hub.AccountDeletionReviewRequest
import dev.orestegabo.sequo_api.domain.hub.AccountDeletionReviewResult
import dev.orestegabo.sequo_api.domain.hub.AccountDeletionService
import dev.orestegabo.sequo_api.domain.notification.NotificationOutbox
import dev.orestegabo.sequo_api.domain.notification.NotificationOutboxRepository
import dev.orestegabo.sequo_api.domain.notification.NotificationOutboxStatus
import dev.orestegabo.sequo_api.domain.notification.NotificationEventType
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Sort
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.*
import java.time.Instant

data class AdminNotificationDiagnosticDto(
    val id: String, val eventId: String, val eventType: NotificationEventType, val aggregateType: String,
    val aggregateId: String, val status: NotificationOutboxStatus, val attemptCount: Int,
    val nextAttemptAt: Instant?, val createdAt: Instant, val updatedAt: Instant, val processedAt: Instant?,
)
data class AdminDeletionRequestDto(val id: String, val userId: String, val status: AccountDeletionRequestStatus,
    val requestedAt: Instant, val reviewedAt: Instant?, val accessRevocationDeferred: Boolean,
    val reviewHistory: List<AdminDeletionReviewDto> = emptyList())
data class AdminDeletionReviewDto(val actorUserId: String, val previousStatus: AccountDeletionRequestStatus,
    val status: AccountDeletionRequestStatus, val reason: String, val completionEvidence: String?, val occurredAt: Instant)

/** The queue omits notification payloads and private applicant text. Review history is restricted to Owners. */
@RestController
@RequestMapping("/api/admin/web")
class AdminDiagnosticReadController(
    private val outbox: NotificationOutboxRepository,
    private val deletionRequests: AccountDeletionRequestRepository,
    private val accountDeletion: AccountDeletionService,
) {
    @GetMapping("/notification-outbox")
    fun notifications(authentication: Authentication?, @RequestParam(defaultValue = "50") limit: Int): ResponseEntity<Any> =
        adminControlRead(authentication) {
            ok(outbox.findAll(page(limit, "updatedAt")).content.map { it.dto() })
        }

    @GetMapping("/notification-outbox/{id}")
    fun notification(authentication: Authentication?, @PathVariable id: String): ResponseEntity<Any> =
        adminControlRead(authentication) { found(outbox.findById(identifier(id)).orElse(null)?.dto()) }

    @GetMapping("/account-deletion-requests")
    fun deletions(
        authentication: Authentication?,
        @RequestParam(defaultValue = "50") limit: Int,
        @RequestParam(name = "page", defaultValue = "0") pageNumber: Int,
        @RequestParam(required = false) status: AccountDeletionRequestStatus?,
    ): ResponseEntity<Any> =
        adminControlRead(authentication) {
            val pageable = page(limit, "requestedAt", pageNumber)
            val records = if (status == null) deletionRequests.findAll(pageable).content else deletionRequests.findByStatus(status, pageable)
            ok(records.map { it.dto() })
        }

    @GetMapping("/account-deletion-requests/{id}")
    fun deletion(authentication: Authentication?, @PathVariable id: String): ResponseEntity<Any> =
        adminControlRead(authentication) {
            found(accountDeletion.detail(identifier(id), authentication?.hasRole(RoleCode.SUPER_ADMIN) == true)?.dto())
        }

    @PostMapping("/account-deletion-requests/{id}/review")
    fun review(authentication: Authentication?, @PathVariable id: String, @RequestBody request: AccountDeletionReviewRequest): ResponseEntity<Any> =
        adminControlRead(authentication) {
            if (authentication?.hasRole(RoleCode.SUPER_ADMIN) != true) ResponseEntity.status(403).cacheControl(CacheControl.noStore()).build()
            else ok(accountDeletion.review(identifier(id), authentication.name, request).dto())
        }

    @ExceptionHandler(AdminPartyConflict::class)
    fun conflict(error: AdminPartyConflict): ResponseEntity<ApiErrorResponse> =
        ResponseEntity.status(409).cacheControl(CacheControl.noStore()).body(ApiErrorResponse(error.code, error.message))

    private fun page(limit: Int, property: String, number: Int = 0): PageRequest {
        requireApiInput(number in 0..100_000) { "page must be between 0 and 100000." }
        return PageRequest.of(number, limit.coerceIn(1, 200), Sort.by(Sort.Direction.DESC, property, "id"))
    }
    private fun identifier(value: String) = ApiInputPolicy.requiredIdentifier(value, "id")
    private fun ok(value: Any): ResponseEntity<Any> = ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value)
    private fun found(value: Any?): ResponseEntity<Any> = value?.let(::ok) ?: ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build()
}

private fun NotificationOutbox.dto() = AdminNotificationDiagnosticDto(requireNotNull(id), eventId, eventType, aggregateType,
    aggregateId, status, attemptCount, nextAttemptAt, createdAt, updatedAt, processedAt)
private fun AccountDeletionRequestRecord.dto(history: List<AdminDeletionReviewDto> = emptyList()) =
    AdminDeletionRequestDto(requireNotNull(id), userId, status, requestedAt, reviewedAt, accessRevocationDeferred, history)
private fun AccountDeletionReviewResult.dto() = request.dto(history.map(AccountDeletionReview::dto))
private fun AccountDeletionReview.dto() =
    AdminDeletionReviewDto(actorUserId, previousStatus, status, reason, completionEvidence, occurredAt)
