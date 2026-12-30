package dev.orestegabo.sequo_api.domain.admin

import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.api.requireApiInput
import dev.orestegabo.sequo_api.domain.auth.RoleGroups
import dev.orestegabo.sequo_api.domain.auth.hasAnyRole
import jakarta.persistence.QueryHint
import org.springframework.data.domain.Page
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.Query
import org.springframework.data.jpa.repository.QueryHints
import org.springframework.data.repository.Repository
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.text.Normalizer
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import java.util.stream.Stream

enum class AdminKycMode { IN_PERSON, IN_APP, APPLICATION_ONLY }
enum class AdminKycStage { AWAITING_VISIT, AWAITING_DOCUMENTS, AWAITING_INFORMATION, VERIFIED_IN_PERSON, READY_FOR_REVIEW }

data class AdminKycSite(val id: String, val name: String, val available: Boolean)

data class AdminKycApplication(
    val id: String,
    val kind: PartnerKind,
    val state: PartnerApplicationState,
    val mode: AdminKycMode,
    val stage: AdminKycStage?,
    val displayName: String,
    val businessName: String?,
    val phoneNumber: String?,
    val submittedAt: Instant,
    val updatedAt: Instant,
    val site: AdminKycSite?,
    val verifiedAt: Instant?,
)

data class AdminKycCounts(
    val pending: Long,
    val byKind: Map<PartnerKind, Long>,
    val inPerson: Long,
    val inApp: Long,
    val approvedToday: Long,
)

data class AdminKycQueue(
    val updatedAt: Instant,
    val page: Int,
    val limit: Int,
    val total: Long,
    val counts: AdminKycCounts,
    val sites: List<AdminKycSite>,
    val applications: List<AdminKycApplication>,
)

internal data class AdminKycRecord(
    val id: String,
    val kind: PartnerKind,
    val state: PartnerApplicationState,
    val submittedJson: String,
    val submittedAt: Instant,
    val updatedAt: Instant,
    val initialId: String?,
    val initialResponseAt: Instant?,
    val openRequestId: String?,
    val siteId: String?,
    val siteName: String?,
    val siteAddress: String?,
    val siteLatitude: Double?,
    val siteLongitude: Double?,
    val verifiedAt: Instant?,
    val documentReviewRequired: Boolean,
    val missingDocument: Boolean,
    val requestedReplacement: Boolean,
)

internal interface AdminKycPendingCount {
    val kind: PartnerKind
    val total: Long
    val inPerson: Long
    val inApp: Long
}

// Rider photo requests and required Vendor/Hub documents share the online document filter.
private const val KycJoins = """
    from PartnerApplicationRecord a
    left join RiderApplicationReviewRequestRecord initial
        on initial.applicationId = a.id and initial.requestIdempotencyKey = 'rider-initial-verification'
            and initial.requiredPhotoKindCodes <> ''
    left join RiderVerificationVisitRecord visit
        on visit.applicationId = a.id and visit.reviewRequestId = initial.id and visit.cancelledAt is null
"""
private const val KycOpenRequestJoin = """
    left join RiderApplicationReviewRequestRecord pendingRequest
        on pendingRequest.applicationId = a.id and pendingRequest.openSlot = true
"""
private const val KycFilters = """
    where (:kind is null or a.kind = :kind) and (:state is null or a.state = :state)
        and (:siteId is null or visit.siteId = :siteId)
        and (:mode is null or :mode = case when visit.applicationId is not null then 'IN_PERSON'
            when initial.id is not null or a.documentReviewRequired then 'IN_APP' else 'APPLICATION_ONLY' end)
"""
private const val KycColumns = """
    select new dev.orestegabo.sequo_api.domain.admin.AdminKycRecord(
        a.id, a.kind, a.state, a.submittedJson, a.submittedAt, a.updatedAt,
        initial.id, initial.respondedAt, pendingRequest.id,
        visit.siteId, visit.siteName, visit.siteAddress, visit.siteLatitude, visit.siteLongitude, visit.verifiedAt,
        a.documentReviewRequired,
        case when exists (select d.id from PartnerApplicationDocumentRecord d
            where d.applicationId = a.id and d.fileId is null) then true else false end,
        case when exists (select d.id from PartnerApplicationDocumentRecord d
            where d.applicationId = a.id and d.replacementReason is not null) then true else false end
    )
"""
private const val KycOrder = """
    order by case when a.state = dev.orestegabo.sequo_api.domain.admin.PartnerApplicationState.PENDING then 0 else 1 end,
        case when a.state = dev.orestegabo.sequo_api.domain.admin.PartnerApplicationState.PENDING then a.submittedAt else null end,
        a.updatedAt desc, a.id
"""

internal interface AdminKycQueueRepository : Repository<PartnerApplicationRecord, String> {
    @Query(
        value = KycColumns + KycJoins + KycOpenRequestJoin + KycFilters + KycOrder,
        countQuery = "select count(a.id) " + KycJoins + KycFilters,
    )
    fun page(
        kind: PartnerKind?,
        state: PartnerApplicationState?,
        mode: String?,
        siteId: String?,
        pageable: Pageable,
    ): Page<AdminKycRecord>

    @Query(KycColumns + KycJoins + KycOpenRequestJoin + KycFilters + KycOrder)
    @QueryHints(QueryHint(name = "org.hibernate.fetchSize", value = "100"))
    fun searchCandidates(
        kind: PartnerKind?,
        state: PartnerApplicationState?,
        mode: String?,
        siteId: String?,
    ): Stream<AdminKycRecord>

    @Query("""
        select a.kind as kind, count(a.id) as total,
            sum(case when visit.applicationId is not null then 1 else 0 end) as inPerson,
            sum(case when (initial.id is not null or a.documentReviewRequired) and visit.applicationId is null then 1 else 0 end) as inApp
    """ + KycJoins + """
        where a.state = dev.orestegabo.sequo_api.domain.admin.PartnerApplicationState.PENDING
        group by a.kind
    """)
    fun pendingCounts(): List<AdminKycPendingCount>

    fun countByStateAndUpdatedAtGreaterThanEqualAndUpdatedAtLessThanEqual(
        state: PartnerApplicationState,
        start: Instant,
        end: Instant,
    ): Long
}

@Service
class AdminKycQueueService internal constructor(
    private val applications: AdminKycQueueRepository,
    private val sites: RiderVerificationSites,
) {
    private val json = ObjectMapper()
    private val lome = ZoneId.of("Africa/Lome")

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun queue(
        kind: PartnerKind?,
        state: PartnerApplicationState?,
        mode: AdminKycMode?,
        siteId: String?,
        search: String?,
        page: Int,
        limit: Int,
    ): AdminKycQueue {
        requireApiInput(page in 0..10_000 && limit in 1..100) { "Choose a valid verification queue page and size." }
        val site = siteId?.let { ApiInputPolicy.requiredIdentifier(it, "siteId") }
        val query = ApiInputPolicy.optionalShortText(search, "search", 160)
        val rows: List<AdminKycApplication>
        val total: Long
        if (query == null) {
            val result = applications.page(kind, state, mode?.name, site, PageRequest.of(page, limit))
            total = result.totalElements
            rows = result.content.map(::project)
        } else {
            // Existing applications store their submitted form as JSON. Match only its display fields,
            // stream candidates in database order and retain only the requested page.
            val results = ArrayList<AdminKycApplication>(limit)
            var found = 0L
            val offset = page.toLong() * limit
            val text = searchKey(query)
            val phone = query.takeIf { it.all { char -> char in "+()- " || char.isDigit() } }
                ?.filter(Char::isDigit)?.takeIf(String::isNotEmpty)
            applications.searchCandidates(kind, state, mode?.name, site).use { candidates ->
                candidates.forEach { record ->
                    val entry = project(record)
                    if (matches(entry, text, phone)) {
                        if (found >= offset && results.size < limit) results += entry
                        found++
                    }
                }
            }
            rows = results
            total = found
        }
        val now = Instant.now()
        val today = now.atZone(lome).toLocalDate().atStartOfDay(lome).toInstant()
        val pendingCounts = applications.pendingCounts().associateBy(AdminKycPendingCount::kind)
        return AdminKycQueue(
            now,
            page,
            limit,
            total,
            AdminKycCounts(
                pendingCounts.values.sumOf(AdminKycPendingCount::total),
                PartnerKind.entries.associateWith { pendingCounts[it]?.total ?: 0L },
                pendingCounts.values.sumOf(AdminKycPendingCount::inPerson),
                pendingCounts.values.sumOf(AdminKycPendingCount::inApp),
                applications.countByStateAndUpdatedAtGreaterThanEqualAndUpdatedAtLessThanEqual(
                    PartnerApplicationState.APPROVED, today, now,
                ),
            ),
            sites.all().map { AdminKycSite(it.id, it.name, true) },
            rows,
        )
    }

    private fun searchKey(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFD)
        .replace(CombiningMarks, "").lowercase(Locale.ROOT)

    private fun matches(application: AdminKycApplication, search: String, phone: String?): Boolean =
        listOfNotNull(application.id, application.displayName, application.businessName, application.phoneNumber, application.site?.name)
            .any { searchKey(it).contains(search) } ||
            (phone != null && application.phoneNumber?.filter(Char::isDigit)?.contains(phone) == true)

    private fun project(row: AdminKycRecord): AdminKycApplication {
        val details = json.readValue(row.submittedJson, PartnerDetails::class.java)
        val site = if (row.siteId != null && row.siteName != null && row.siteAddress != null) {
            val recorded = RiderVerificationSite(
                row.siteId, row.siteName, row.siteAddress, latitude = row.siteLatitude, longitude = row.siteLongitude,
            )
            val current = sites.currentSite(recorded)
            AdminKycSite(recorded.id, current?.name ?: recorded.name, current != null)
        } else null
        val mode = when {
            site != null -> AdminKycMode.IN_PERSON
            row.initialId != null || row.documentReviewRequired -> AdminKycMode.IN_APP
            else -> AdminKycMode.APPLICATION_ONLY
        }
        val stage = if (row.state != PartnerApplicationState.PENDING) null else when {
            row.openRequestId != null && row.openRequestId != row.initialId -> AdminKycStage.AWAITING_INFORMATION
            mode == AdminKycMode.IN_PERSON && row.verifiedAt == null -> AdminKycStage.AWAITING_VISIT
            row.requestedReplacement -> AdminKycStage.AWAITING_INFORMATION
            row.missingDocument || (row.initialId != null && mode == AdminKycMode.IN_APP && row.initialResponseAt == null) ->
                AdminKycStage.AWAITING_DOCUMENTS
            mode == AdminKycMode.IN_PERSON -> AdminKycStage.VERIFIED_IN_PERSON
            else -> AdminKycStage.READY_FOR_REVIEW
        }
        return AdminKycApplication(
            row.id, row.kind, row.state, mode, stage, details.displayName, details.businessName, details.phoneNumber,
            row.submittedAt, row.updatedAt, site, row.verifiedAt,
        )
    }

    private companion object {
        val CombiningMarks = Regex("\\p{M}+")
    }
}

@RestController
class AdminKycQueueController(
    private val queue: AdminKycQueueService,
    private val onboarding: PartnerOnboardingService,
) {
    @GetMapping("/api/admin/web/kyc-verification")
    fun queue(
        authentication: Authentication?,
        @RequestParam(required = false) kind: PartnerKind?,
        @RequestParam(required = false) state: PartnerApplicationState?,
        @RequestParam(required = false) mode: AdminKycMode?,
        @RequestParam(required = false) siteId: String?,
        @RequestParam(required = false) search: String?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "30") limit: Int,
    ): ResponseEntity<Any> {
        val denial = when {
            authentication == null || !authentication.isAuthenticated -> HttpStatus.UNAUTHORIZED
            !authentication.hasAnyRole(RoleGroups.StaffManagers) || !onboarding.canReview(authentication.name) -> HttpStatus.FORBIDDEN
            else -> null
        }
        if (denial != null) return ResponseEntity.status(denial).cacheControl(CacheControl.noStore()).build()
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(queue.queue(kind, state, mode, siteId, search, page, limit))
    }
}
