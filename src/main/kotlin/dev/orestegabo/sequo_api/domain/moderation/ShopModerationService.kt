package dev.orestegabo.sequo_api.domain.moderation

import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.api.ApiStatusException
import dev.orestegabo.sequo_api.api.requireApiInput
import dev.orestegabo.sequo_api.domain.auth.MerchantMembershipRepository
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.RoleGroups
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import dev.orestegabo.sequo_api.domain.auth.hasAnyRole
import dev.orestegabo.sequo_api.domain.auth.hasMerchantScope
import dev.orestegabo.sequo_api.domain.auth.hasRole
import dev.orestegabo.sequo_api.domain.commerce.CommerceMerchantRepository
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import org.springframework.data.domain.PageRequest
import org.springframework.http.HttpStatus
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit

data class CreateShopReport(val merchantId: String, val reason: ShopReportReason, val details: String?, val requestId: String)
data class ShopReportReceipt(val id: String, val createdAt: Instant)
data class ShopReportDecision(
    val action: ShopReportAction,
    val message: String,
    val expectedVersion: Long?,
    val requestId: String,
    val durationHours: Int? = null,
)
data class ShopReportReply(val message: String, val expectedVersion: Long?, val requestId: String)
data class ShopSuspension(val caseId: String, val reason: String, val endsAt: Instant)
data class ShopReportEntry(val kind: ShopReportEntryKind, val message: String, val createdAt: Instant, val endsAt: Instant?)
data class VendorModerationCase(
    val id: String,
    val status: ShopReportStatus,
    val version: Long,
    val canReply: Boolean,
    val entries: List<ShopReportEntry>,
)
data class VendorModeration(val suspension: ShopSuspension?, val cases: List<VendorModerationCase>)
data class AdminShopReport(
    val id: String,
    val merchantId: String,
    val merchantName: String,
    val reason: ShopReportReason,
    val details: String?,
    val createdAt: Instant,
    val status: ShopReportStatus,
    val version: Long,
    val entries: List<ShopReportEntry>,
    val suspension: ShopSuspension?,
    val canCommunicate: Boolean,
    val canSuspend: Boolean,
)

@Service
class ShopModerationService(
    private val reports: ShopReportRepository,
    private val entries: ShopReportEntryRepository,
    private val merchants: CommerceMerchantRepository,
    private val users: UserRepository,
    private val memberships: MerchantMembershipRepository,
) {
    @Transactional
    fun report(actor: Authentication, request: CreateShopReport): ShopReportReceipt {
        if (!actor.hasRole(RoleCode.CUSTOMER)) forbidden()
        val merchantId = ApiInputPolicy.requiredIdentifier(request.merchantId, "merchantId")
        val key = ApiInputPolicy.requiredIdempotencyKey(request.requestId, "requestId")
        val details = message(request.details, required = request.reason == ShopReportReason.OTHER, field = "details")
        // Serialize the per-account limit and duplicate check with the same user row.
        val reporter = users.lockCheckoutOwner(actor.name) ?: forbidden()
        if (!reporter.active || !reporter.status.canAuthenticate() || RoleCode.CUSTOMER !in reporter.roles) forbidden()
        reports.findByReporterUserIdAndRequestId(actor.name, key)?.let {
            if (it.merchantId != merchantId || it.reason != request.reason || it.details != details) {
                conflict("This retry belongs to another report.")
            }
            return ShopReportReceipt(it.id, it.createdAt)
        }
        val merchant = merchants.findById(merchantId).orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND) }
        if (merchant.ownerUserId == actor.name || memberships.existsByUserIdAndMerchantIdAndActiveTrue(actor.name, merchantId)) forbidden()
        val now = moderationTime()
        if (reports.countByReporterUserIdAndCreatedAtAfter(actor.name, now.minus(Duration.ofDays(1))) >= 5) {
            throw ApiStatusException(HttpStatus.TOO_MANY_REQUESTS, "Please wait before submitting another report.")
        }
        val saved = reports.save(ShopReportRecord(
            merchantId = merchantId,
            reporterUserId = actor.name,
            requestId = key,
            reason = request.reason,
            details = details,
            createdAt = now,
        ))
        return ShopReportReceipt(saved.id, saved.createdAt)
    }

    @Transactional(readOnly = true)
    fun adminQueue(actor: Authentication, status: ShopReportStatus?, limit: Int, page: Int): List<AdminShopReport> {
        requireReviewer(actor)
        requireApiInput(page in 0..10_000) { "page is out of range." }
        val slice = PageRequest.of(page, limit.coerceIn(1, 100))
        val queue = if (status == null) reports.findAllByOrderByUpdatedAtDescIdAsc(slice)
            else reports.findByStatusOrderByUpdatedAtDescIdAsc(status, slice)
        val shops = merchants.findAllById(queue.map { it.merchantId }.distinct()).associateBy { it.id }
        val histories = histories(queue)
        val now = moderationTime()
        return queue.map { report ->
            adminDto(report, shops.getValue(report.merchantId), histories[report.id].orEmpty(), actor, now)
        }
    }

    @Transactional
    fun decide(actor: Authentication, caseId: String, request: ShopReportDecision): AdminShopReport {
        val roles = if (request.action in suspensionActions) RoleGroups.StaffManagers else RoleGroups.AdminOnly
        if (!actor.hasAnyRole(roles)) forbidden()
        val reviewer = users.lockCheckoutOwner(actor.name) ?: forbidden()
        if (!reviewer.active || !reviewer.status.canAuthenticate() || reviewer.roles.none { it in roles }) forbidden()
        val safeCaseId = ApiInputPolicy.requiredIdentifier(caseId, "id")
        val key = ApiInputPolicy.requiredIdempotencyKey(request.requestId, "requestId")
        val text = requireNotNull(message(request.message, required = true, field = "message"))
        val duration = request.durationHours
        requireApiInput(if (request.action == ShopReportAction.SUSPEND) duration != null && duration in 1..720 else duration == null) {
            "Suspensions require a duration of 1 to 720 hours."
        }
        val expectedVersion = request.expectedVersion
        requireApiInput(expectedVersion != null && expectedVersion >= 0) { "A valid expectedVersion is required." }
        val merchantId = reports.findMerchantId(safeCaseId) ?: notFound()
        // Serialize trading, competing case decisions and responses on the shop, then on the case.
        val shop = merchants.lockForCatalogCreate(merchantId) ?: notFound()
        val report = reports.lockCase(safeCaseId) ?: notFound()
        val now = moderationTime()
        val kind = ShopReportEntryKind.valueOf(request.action.name)
        if (!isReplay(report, actor.name, key, kind, text, duration)) {
            requireCurrentRevision(report, requireNotNull(expectedVersion))
            if (report.status == ShopReportStatus.RESOLVED && request.action != ShopReportAction.LIFT_SUSPENSION) {
                conflict("This case is already resolved.")
            }
            val endsAt = when (request.action) {
                ShopReportAction.REQUEST_EXPLANATION -> {
                    report.status = ShopReportStatus.AWAITING_VENDOR
                    null
                }
                ShopReportAction.WARN -> null
                ShopReportAction.SUSPEND -> {
                    if (shop.hasActiveModerationSuspension(now)) conflict("This shop already has an active suspension.")
                    val until = now.plus(requireNotNull(duration).toLong(), ChronoUnit.HOURS)
                    shop.moderationSuspendedUntil = until
                    shop.moderationSuspensionCaseId = report.id
                    shop.moderationSuspensionReason = text
                    until
                }
                ShopReportAction.LIFT_SUSPENSION -> {
                    if (!shop.hasActiveModerationSuspension(now) || shop.moderationSuspensionCaseId != report.id) {
                        conflict("There is no active suspension to lift for this case.")
                    }
                    shop.moderationSuspendedUntil = null
                    shop.moderationSuspensionCaseId = null
                    shop.moderationSuspensionReason = null
                    null
                }
                ShopReportAction.RESOLVE -> {
                    report.status = ShopReportStatus.RESOLVED
                    null
                }
            }
            if (request.action != ShopReportAction.RESOLVE) report.sharedWithVendor = true
            append(report, actor.name, key, kind, text, now, endsAt)
        }
        return adminDto(report, shop, histories(listOf(report))[report.id].orEmpty(), actor, now)
    }

    @Transactional(readOnly = true)
    fun vendorStatus(actor: Authentication, merchantId: String): VendorModeration {
        val scope = ApiInputPolicy.requiredIdentifier(merchantId, "merchantId")
        val owner = merchantOwner(actor, scope)
        val shop = merchants.findById(scope).orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND) }
        val cases = reports.findByMerchantIdAndSharedWithVendorTrueOrderByUpdatedAtDescIdAsc(scope, PageRequest.of(0, 100))
        val history = histories(cases)
        return VendorModeration(shop.suspension(moderationTime()), cases.map { vendorDto(it, owner, history[it.id].orEmpty()) })
    }

    @Transactional
    fun reply(actor: Authentication, merchantId: String, caseId: String, request: ShopReportReply): VendorModerationCase {
        val scope = ApiInputPolicy.requiredIdentifier(merchantId, "merchantId")
        val safeCaseId = ApiInputPolicy.requiredIdentifier(caseId, "id")
        val key = ApiInputPolicy.requiredIdempotencyKey(request.requestId, "requestId")
        val text = requireNotNull(message(request.message, required = true, field = "message"))
        val expectedVersion = request.expectedVersion
        requireApiInput(expectedVersion != null && expectedVersion >= 0) { "A valid expectedVersion is required." }
        val member = users.lockCheckoutOwner(actor.name) ?: forbidden()
        if (!member.active || !member.status.canAuthenticate() || !merchantOwner(actor, scope)) forbidden()
        if (reports.findMerchantId(safeCaseId) != scope) notFound()
        merchants.lockForCatalogCreate(scope) ?: notFound()
        val report = reports.lockCase(safeCaseId)?.takeIf { it.sharedWithVendor } ?: notFound()
        val kind = ShopReportEntryKind.VENDOR_REPLY
        if (!isReplay(report, actor.name, key, kind, text, null)) {
            requireCurrentRevision(report, requireNotNull(expectedVersion))
            if (report.status != ShopReportStatus.AWAITING_VENDOR) conflict("This case is not waiting for a reply.")
            report.status = ShopReportStatus.OPEN
            append(report, actor.name, key, kind, text, moderationTime(), null)
        }
        return vendorDto(report, owner = true, histories(listOf(report))[report.id].orEmpty())
    }

    private fun merchantOwner(actor: Authentication, merchantId: String): Boolean {
        if (!actor.hasMerchantScope(merchantId)) forbidden()
        val role = memberships.findAllByUserIdAndActiveTrue(actor.name).asSequence()
            .filter { it.merchantId == merchantId && actor.hasRole(it.role) }
            .map { it.role }
            .toSet()
        if (role.isEmpty()) forbidden()
        return RoleCode.MERCHANT_OWNER in role
    }

    private fun isReplay(
        report: ShopReportRecord, actor: String, key: String, kind: ShopReportEntryKind, text: String, duration: Int?,
    ): Boolean {
        val prior = entries.findByReportIdAndActorUserIdAndRequestId(report.id, actor, key) ?: return false
        val priorDuration = prior.endsAt?.let { Duration.between(prior.createdAt, it).toHours().toInt() }
        if (prior.kind != kind || prior.message != text || priorDuration != duration) conflict("This retry belongs to another action.")
        return true
    }

    private fun append(
        report: ShopReportRecord, actor: String, key: String, kind: ShopReportEntryKind, text: String, now: Instant, endsAt: Instant?,
    ) {
        report.revision += 1
        report.updatedAt = now
        entries.save(ShopReportEntryRecord(
            reportId = report.id, actorUserId = actor, requestId = key, caseRevision = report.revision,
            kind = kind, message = text, createdAt = now, endsAt = endsAt,
        ))
    }

    private fun histories(cases: List<ShopReportRecord>): Map<String, List<ShopReportEntry>> {
        if (cases.isEmpty()) return emptyMap()
        return entries.findByReportIdInOrderByCaseRevisionAsc(cases.map { it.id })
            .groupBy({ it.reportId }, { ShopReportEntry(it.kind, it.message, it.createdAt, it.endsAt) })
    }

    private fun vendorDto(report: ShopReportRecord, owner: Boolean, entries: List<ShopReportEntry>) =
        VendorModerationCase(
            report.id, report.status, report.revision, owner && report.status == ShopReportStatus.AWAITING_VENDOR, entries,
        )

    private fun adminDto(
        report: ShopReportRecord, shop: MerchantRecord, entries: List<ShopReportEntry>, actor: Authentication, now: Instant,
    ) = AdminShopReport(
        report.id, shop.id, shop.name, report.reason, report.details, report.createdAt, report.status, report.revision, entries,
        shop.suspension(now), report.status != ShopReportStatus.RESOLVED, actor.hasAnyRole(RoleGroups.StaffManagers),
    )

    private fun MerchantRecord.suspension(now: Instant): ShopSuspension? {
        if (!hasActiveModerationSuspension(now)) return null
        return ShopSuspension(
            requireNotNull(moderationSuspensionCaseId), requireNotNull(moderationSuspensionReason), requireNotNull(moderationSuspendedUntil),
        )
    }

    private fun requireReviewer(actor: Authentication) {
        if (!actor.hasAnyRole(RoleGroups.AdminOnly)) forbidden()
    }

    private fun requireCurrentRevision(report: ShopReportRecord, version: Long) {
        if (report.revision != version) conflict("The case has changed. Refresh and review it.")
    }

    private fun message(value: String?, required: Boolean, field: String): String? {
        val normalized = value?.replace("\r\n", "\n")?.replace('\r', '\n')?.trim()?.takeIf(String::isNotEmpty)
        requireApiInput(!required || normalized != null) { "$field is required." }
        requireApiInput(normalized == null || normalized.length <= 1000) { "$field cannot exceed 1000 characters." }
        normalized?.lines()?.forEach { ApiInputPolicy.optionalShortText(it, field, 1000) }
        return normalized
    }

    private fun moderationTime(): Instant = Instant.now().truncatedTo(ChronoUnit.MICROS)
    private fun forbidden(): Nothing = throw ResponseStatusException(HttpStatus.FORBIDDEN)
    private fun notFound(): Nothing = throw ResponseStatusException(HttpStatus.NOT_FOUND)
    private fun conflict(message: String): Nothing = throw ApiStatusException(HttpStatus.CONFLICT, message)

    private companion object {
        val suspensionActions = setOf(ShopReportAction.SUSPEND, ShopReportAction.LIFT_SUSPENSION)
    }
}
