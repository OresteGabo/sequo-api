package dev.orestegabo.sequo_api.domain.admin

import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.domain.auth.RoleGroups
import dev.orestegabo.sequo_api.domain.auth.hasAnyRole
import dev.orestegabo.sequo_api.domain.settlement.RiderPayoutAccountAdminOverview
import dev.orestegabo.sequo_api.domain.settlement.RiderPayoutAccountRequestView
import dev.orestegabo.sequo_api.domain.settlement.RiderPayoutAccountReviewRequest
import dev.orestegabo.sequo_api.domain.settlement.RiderPayoutAccountService
import dev.orestegabo.sequo_api.domain.settlement.SettlementCourierRecordRepository
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.time.Instant

data class AdminRiderPayoutIdentity(
    val profileName: String? = null,
    val reviewedName: String? = null,
    val approvedApplicationId: String? = null,
    val reviewedAt: Instant? = null,
)

data class AdminRiderPayoutOverview(
    val courierId: String,
    val identity: AdminRiderPayoutIdentity,
    val verifiedAccount: RiderPayoutAccountRequestView?,
    val requests: List<RiderPayoutAccountRequestView>,
)

data class AdminRiderPayoutPendingRequest(val courierId: String, val request: RiderPayoutAccountRequestView)

@Service
class AdminRiderPayoutIdentityService(
    private val couriers: SettlementCourierRecordRepository,
    private val applications: PartnerApplicationRepository,
    private val operations: PartnerOnboardingRepository,
) {
    private val json = ObjectMapper()

    @Transactional(readOnly = true)
    fun identity(courierId: String): AdminRiderPayoutIdentity {
        val courier = couriers.findById(courierId).orElse(null) ?: return AdminRiderPayoutIdentity()
        val userId = courier.userId ?: return AdminRiderPayoutIdentity()
        val profileName = courier.user?.name
        val application = applications.findByKindAndApplicantUserId(PartnerKind.RIDER, userId)
            ?.takeIf { it.state == PartnerApplicationState.APPROVED }
            ?: return AdminRiderPayoutIdentity(profileName = profileName)
        val approved = application.operationId?.let { operations.findById(it).orElse(null) }
            ?.takeIf {
                it.kind == PartnerKind.RIDER && it.action == "APPROVE" && it.applicationId == application.id &&
                    it.userId == userId && it.entityId == courier.id
            } ?: return AdminRiderPayoutIdentity(profileName = profileName)
        val reviewedName = json.readTree(approved.detailsJson).get("displayName")
            ?.takeIf { it.isTextual }?.asText()?.takeIf(String::isNotBlank)
        return AdminRiderPayoutIdentity(profileName, reviewedName, approved.applicationId, approved.createdAt)
    }
}

@RestController
@RequestMapping("/api/admin/web/couriers/{id}/payout-account")
class AdminRiderPayoutAccountController(
    private val accounts: RiderPayoutAccountService,
    private val identities: AdminRiderPayoutIdentityService,
    private val onboarding: PartnerOnboardingService,
) {
    @GetMapping
    fun overview(a: Authentication?, @PathVariable id: String): ResponseEntity<Any> = staff(a) {
        val courierId = ApiInputPolicy.requiredIdentifier(id, "courierId")
        accounts.adminOverview(courierId)?.let { overview(courierId, it) }
    }

    @GetMapping("/requests/{requestId}")
    fun pending(a: Authentication?, @PathVariable id: String, @PathVariable requestId: String): ResponseEntity<Any> = staff(a) {
        val courierId = ApiInputPolicy.requiredIdentifier(id, "courierId")
        accounts.adminPendingRequest(courierId, ApiInputPolicy.requiredIdentifier(requestId, "requestId"))
            ?.let { AdminRiderPayoutPendingRequest(courierId, it) }
    }

    @PostMapping("/requests/{requestId}/decision")
    fun decide(
        a: Authentication?,
        @PathVariable id: String,
        @PathVariable requestId: String,
        @RequestBody request: RiderPayoutAccountReviewRequest,
    ): ResponseEntity<Any> = staff(a) { reviewerId ->
        val courierId = ApiInputPolicy.requiredIdentifier(id, "courierId")
        val result = accounts.decide(courierId, ApiInputPolicy.requiredIdentifier(requestId, "requestId"), reviewerId, request)
        overview(courierId, result)
    }

    private fun overview(courierId: String, accounts: RiderPayoutAccountAdminOverview) =
        AdminRiderPayoutOverview(courierId, identities.identity(courierId), accounts.verifiedAccount, accounts.requests)

    private fun staff(a: Authentication?, action: (String) -> Any?): ResponseEntity<Any> {
        if (a == null || !a.isAuthenticated) return noStore(HttpStatus.UNAUTHORIZED)
        if (!a.hasAnyRole(RoleGroups.StaffManagers) || !onboarding.canReview(a.name)) return noStore(HttpStatus.FORBIDDEN)
        return action(a.name)?.let { ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(it) }
            ?: noStore(HttpStatus.NOT_FOUND)
    }

    private fun noStore(status: HttpStatus): ResponseEntity<Any> =
        ResponseEntity.status(status).cacheControl(CacheControl.noStore()).build()
}
