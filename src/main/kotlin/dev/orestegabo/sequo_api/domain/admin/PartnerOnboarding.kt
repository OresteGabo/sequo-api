package dev.orestegabo.sequo_api.domain.admin

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo.reference.PublicReferenceKind
import dev.orestegabo.sequo_api.api.ApiInputException
import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.api.requireApiInput
import dev.orestegabo.sequo_api.domain.auth.*
import dev.orestegabo.sequo_api.domain.commerce.MerchantStorefrontRecord
import dev.orestegabo.sequo_api.domain.delivery.CourierAvailabilityService
import dev.orestegabo.sequo_api.domain.delivery.DeliveryVehicleType
import dev.orestegabo.sequo_api.domain.delivery.DeliveryWorkforceType
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import dev.orestegabo.sequo_api.domain.reference.PublicReferenceRegistry
import dev.orestegabo.sequo_api.domain.settlement.SettlementCourierRecordRepository
import jakarta.persistence.*
import jakarta.servlet.http.HttpServletRequest
import org.springframework.data.domain.PageRequest
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import org.springframework.http.*
import org.springframework.security.core.Authentication
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.*
import org.springframework.web.multipart.MultipartFile
import org.springframework.web.server.ResponseStatusException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.UUID

enum class PartnerKind { VENDOR, RIDER, HUB }
enum class PartnerApplicationState { PENDING, APPROVED, REJECTED }
enum class VendorApplicantState { NEW, PENDING, APPROVED, REJECTED, ALREADY_PROVISIONED }
enum class RiderApplicantState { NEW, PENDING, APPROVED, REJECTED, ALREADY_PROVISIONED }
data class PartnerDetails(val displayName: String = "", val email: String? = null, val phoneNumber: String? = null,
    val businessName: String? = null, val city: String? = "", val neighborhood: String? = "", val landmark: String? = null,
    val latitude: Double? = null, val longitude: Double? = null, val vehicleType: DeliveryVehicleType? = null)
data class PartnerSubmission(val kind: PartnerKind?, val details: PartnerDetails, val acknowledged: Boolean = false,
    val idempotencyKey: String?, val documentAccessKey: String? = null)
data class PartnerPreviewRequest(val kind: PartnerKind?, val details: PartnerDetails, val applicationId: String? = null)
data class PartnerRegisterRequest(val details: PartnerDetails, val reason: String?, val idempotencyKey: String?,
    val expectedUserUpdatedAt: Instant? = null, val workforceType: DeliveryWorkforceType? = null,
    val expectedApplicationUpdatedAt: Instant? = null)
data class PartnerRejectRequest(val reason: String?, val idempotencyKey: String?, val expectedApplicationUpdatedAt: Instant?,
    val decisionMessage: String? = null)
data class RiderInformationRequest(val message: String?, val attachmentRequired: Boolean = false,
    val expectedApplicationUpdatedAt: Instant?, val idempotencyKey: String?)
data class RiderVerificationMethodRequest(val method: RiderVerificationMethod?, val siteId: String? = null,
    val expectedApplicationUpdatedAt: Instant?, val idempotencyKey: String?)
data class RiderInPersonVerificationRequest(val visitReference: String?, val checkedPhotoKinds: List<String> = emptyList(),
    val expectedApplicationUpdatedAt: Instant?, val idempotencyKey: String?)
data class PartnerMatchedUser(val id: String, val publicReference: String, val displayName: String?, val email: String?, val phoneNumber: String?, val roles: List<RoleCode>, val updatedAt: Instant)
data class PartnerPreview(val details: PartnerDetails, val existingAccount: PartnerMatchedUser?)
data class PartnerReceipt(val id: String, val state: String = "RECEIVED",
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val documentReview: PartnerDocumentReview? = null)
data class VendorApplicationSubmission(
    val displayName: String = "",
    val businessName: String = "",
    val city: String = "",
    val neighborhood: String = "",
    val landmark: String? = null,
    val acknowledged: Boolean = false,
    val documentsRequired: Boolean? = null,
)
data class VendorApplicantStatus(
    val state: VendorApplicantState,
    val contactAvailable: Boolean,
    val applicationId: String? = null,
    val submittedAt: Instant? = null,
    val updatedAt: Instant? = null,
    val approvedMerchantId: String? = null,
    val businessName: String? = null,
    val area: String? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val documentReview: PartnerDocumentReview? = null,
)
data class RiderApplicationSubmission(
    val displayName: String = "",
    val city: String? = null,
    val neighborhood: String? = null,
    val landmark: String? = null,
    val vehicleType: DeliveryVehicleType? = null,
    val acknowledged: Boolean = false,
)
data class RiderApplicantStatus(
    val state: RiderApplicantState,
    val contactAvailable: Boolean,
    val canAccessRiderWorkspace: Boolean,
    val applicationId: String? = null,
    val submittedAt: Instant? = null,
    val updatedAt: Instant? = null,
    val vehicleType: DeliveryVehicleType? = null,
    val reviewRequests: List<RiderApplicationReviewRequestDto> = emptyList(),
    val decisionMessage: String? = null,
    val dispatchPaused: Boolean = false,
    val verification: RiderVerificationDto? = null,
    val verificationSites: List<RiderVerificationSite> = emptyList(),
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val displayName: String? = null,
)

@Entity
@Table(name = "partner_applications", uniqueConstraints = [
    UniqueConstraint(name = "uk_partner_application_applicant", columnNames = ["kind", "applicant_user_id"]),
])
class PartnerApplicationRecord(@Id val id: String = UUID.randomUUID().toString(),
    @Enumerated(EnumType.STRING) @Column(nullable = false) val kind: PartnerKind,
    @Column(name = "submitted_json", nullable = false, columnDefinition = "text") val submittedJson: String,
    @Column(name = "applicant_user_id", updatable = false) val applicantUserId: String? = null,
    @Enumerated(EnumType.STRING) @Column(nullable = false) var state: PartnerApplicationState = PartnerApplicationState.PENDING,
    @Column(name = "submitted_at", nullable = false) val submittedAt: Instant = Instant.now().truncatedTo(ChronoUnit.MICROS),
    @Column(name = "updated_at", nullable = false) var updatedAt: Instant = submittedAt,
    @Column(name = "reviewer_user_id") var reviewerUserId: String? = null,
    @Column(name = "review_reason", length = 1000) var reviewReason: String? = null,
    @Column(name = "applicant_decision_message", length = 1000) var applicantDecisionMessage: String? = null,
    @Column(name = "operation_id") var operationId: String? = null,
    @Column(name = "document_review_required", nullable = false, updatable = false) val documentReviewRequired: Boolean = false,
    @Column(name = "document_access_key_hash", updatable = false, length = 64) val documentAccessKeyHash: String? = null,
    @Version @Column(nullable = false) var version: Long = 0)
interface PartnerApplicationRepository : JpaRepository<PartnerApplicationRecord, String> {
    @Lock(LockModeType.PESSIMISTIC_WRITE) @Query("select a from PartnerApplicationRecord a where a.id = :id")
    fun lockForReview(id: String): PartnerApplicationRecord?
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from PartnerApplicationRecord a where a.kind = :kind and a.applicantUserId = :applicantUserId")
    fun lockByApplicant(kind: PartnerKind, applicantUserId: String): PartnerApplicationRecord?
    fun findByKindAndApplicantUserId(kind: PartnerKind, applicantUserId: String): PartnerApplicationRecord?
    fun existsByIdAndApplicantUserId(id: String, applicantUserId: String): Boolean
    fun existsByIdAndKindAndApplicantUserIdIsNotNull(id: String, kind: PartnerKind): Boolean
    fun findByKindAndStateOrderBySubmittedAtAsc(kind: PartnerKind, state: PartnerApplicationState, page: org.springframework.data.domain.Pageable): List<PartnerApplicationRecord>

    @Query("select a.kind as kind, count(a) as total from PartnerApplicationRecord a where a.state = :state group by a.kind")
    fun countByStateGroupedByKind(state: PartnerApplicationState): List<PartnerApplicationCount>
}

interface PartnerApplicationCount {
    val kind: PartnerKind
    val total: Long
}
@Entity @Table(name = "partner_onboarding_operations")
class PartnerOnboardingOperation(@Id val id: String = UUID.randomUUID().toString(),
    @Column(name = "actor_user_id") val actorUserId: String?, @Column(name = "application_id") val applicationId: String?,
    @Enumerated(EnumType.STRING) @Column(nullable = false) val kind: PartnerKind,
    @Column(nullable = false) val action: String,
    @Column(name = "user_id") val userId: String?, @Column(name = "entity_id") val entityId: String?,
    @Column(name = "details_json", nullable = false, columnDefinition = "text") val detailsJson: String,
    @Column(nullable = false, length = 1000) val reason: String,
    @Column(name = "idempotency_key", nullable = false, unique = true, length = 160) val idempotencyKey: String,
    @Column(name = "intent_hash", nullable = false, length = 64) val intentHash: String,
    @Column(name = "created_at", nullable = false) val createdAt: Instant = Instant.now().truncatedTo(ChronoUnit.MICROS))
interface PartnerOnboardingRepository : JpaRepository<PartnerOnboardingOperation, String> {
    fun findByIdempotencyKey(idempotencyKey: String): PartnerOnboardingOperation?
    fun findTop50ByApplicationIdOrderByCreatedAtAsc(applicationId: String): List<PartnerOnboardingOperation>
}
data class PartnerOperationDto(val id: String, val kind: PartnerKind, val action: String, val actorUserId: String?, val actorReference: String?,
    val applicationId: String?, val userId: String?, val userReference: String?, val entityId: String?, val entityReference: String?,
    val details: PartnerDetails, val reason: String, val createdAt: Instant,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val rejectionEmailStatus: PartnerRejectionEmailStatus? = null)
data class PartnerApplicationDto(val id: String, val kind: PartnerKind, val state: PartnerApplicationState, val details: PartnerDetails,
    val submittedAt: Instant, val updatedAt: Instant, val reviewReason: String?, val reviewerUserId: String?, val operation: PartnerOperationDto?,
    val history: List<PartnerOperationDto>, val reviewRequests: List<RiderApplicationReviewRequestDto> = emptyList(),
    val canRequestInformation: Boolean = false, val decisionMessage: String? = null, val signedInRiderApplicant: Boolean = false,
    val verification: RiderVerificationDto? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val documentReview: PartnerDocumentReview? = null)

private const val MaxRiderReviewRounds = 10
private const val InitialRiderVerificationRequest = "rider-initial-verification"

@Service
class PartnerOnboardingService(private val applications: PartnerApplicationRepository, private val operations: PartnerOnboardingRepository,
    private val users: UserRepository, private val auth: AuthService, private val scopes: AdminAccessScopeRepository,
    private val enrollment: AdminEnrollmentService, private val relaySetup: AdminRelayAdministrationService,
    private val parties: AdminPartyControlService, private val accessChanges: AdminAccessChangeRepository,
    private val references: PublicReferenceRegistry, private val em: EntityManager,
    private val rejectionEmails: PartnerRejectionEmailOutbox, private val couriers: SettlementCourierRecordRepository,
    private val courierAvailability: CourierAvailabilityService, private val riderReview: RiderApplicationReviewEvidence,
    private val riderVerificationSites: RiderVerificationSites, private val riderVerificationVisits: RiderVerificationVisitRepository,
    private val partnerDocuments: PartnerApplicationDocuments) {
    private val json = ObjectMapper()
    private fun hash(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
    private fun key(value: String?) = ApiInputPolicy.requiredIdempotencyKey(value.orEmpty())
    private fun why(value: String?) = ApiInputPolicy.requiredLongText(value.orEmpty(), "reason", 1000)
    private fun role(kind: PartnerKind) = when(kind) { PartnerKind.VENDOR -> RoleCode.MERCHANT_OWNER; PartnerKind.RIDER -> RoleCode.COURIER; PartnerKind.HUB -> RoleCode.RELAY_PARTNER }
    private fun clean(kind: PartnerKind, r: PartnerDetails, signedInRiderApplication: Boolean = false): PartnerDetails {
        val email = r.email?.takeIf(String::isNotBlank)?.let { ApiInputPolicy.normalizedIdentityEmail(it) }
        val phone = r.phoneNumber?.takeIf(String::isNotBlank)?.let(auth::normalizePhone)
        require(email != null || phone != null) { "Provide an email or international phone number." }
        require((r.latitude == null) == (r.longitude == null)) { "Provide both coordinates or neither." }
        require(r.latitude == null || r.latitude.isFinite() && r.latitude in -90.0..90.0) { "Invalid latitude." }
        require(r.longitude == null || r.longitude.isFinite() && r.longitude in -180.0..180.0) { "Invalid longitude." }
        if (kind == PartnerKind.RIDER) requireNotNull(r.vehicleType) { "Select the rider vehicle." }
        val city = if (signedInRiderApplication) {
            ApiInputPolicy.optionalShortText(r.city, "city", 128) ?: "Lomé"
        } else ApiInputPolicy.requiredShortText(r.city.orEmpty(), "city", 128)
        val neighborhood = if (signedInRiderApplication) {
            ApiInputPolicy.optionalShortText(r.neighborhood, "neighborhood", 128).orEmpty()
        } else ApiInputPolicy.requiredShortText(r.neighborhood.orEmpty(), "neighborhood", 128)
        return PartnerDetails(ApiInputPolicy.requiredShortText(r.displayName, "displayName", 160), email, phone,
            if (kind == PartnerKind.RIDER) null else ApiInputPolicy.requiredShortText(r.businessName.orEmpty(), "businessName", if (kind == PartnerKind.HUB) 120 else 160),
            city, neighborhood,
            ApiInputPolicy.optionalShortText(r.landmark, "landmark", 500), r.latitude, r.longitude,
            if (kind == PartnerKind.RIDER) r.vehicleType else null)
    }

    private fun isSignedInRiderApplication(kind: PartnerKind, applicationId: String?): Boolean =
        kind == PartnerKind.RIDER && applicationId != null && applications.existsByIdAndKindAndApplicantUserIdIsNotNull(applicationId, kind)

    private fun actor(id: String): User {
        scopes.lockScope("GLOBAL") ?: conflict("partner_guard_unavailable", "Personnel management is unavailable.")
        val user = users.lockCheckoutOwner(id) ?: throw ResponseStatusException(HttpStatus.FORBIDDEN)
        em.refresh(user)
        if (!user.active || !user.status.canAuthenticate() || user.roles.none { it in RoleGroups.StaffManagers }) throw ResponseStatusException(HttpStatus.FORBIDDEN)
        return user
    }
    private fun match(details: PartnerDetails, actor: User): User? {
        val candidates = listOfNotNull(details.email?.let(users::findByEmailIgnoreCase), details.phoneNumber?.let(users::findByPhoneNumber)).distinctBy { it.id }
        if (candidates.size > 1) conflict("partner_identity_conflict", "These contacts belong to different accounts. They cannot be merged here.")
        return candidates.singleOrNull()?.also { candidate ->
            if (!matchesContact(details, candidate)) conflict("partner_contact_change_requires_verification", "Use the existing account's verified contact details. A new login contact must be verified through the identity flow.")
            requireReviewableAccount(candidate, actor)
        }
    }
    private fun matchesContact(details: PartnerDetails, account: User): Boolean =
        (details.email == null || account.email?.let(ApiInputPolicy::normalizedIdentityEmail) == details.email) &&
            (details.phoneNumber == null || account.phoneNumber == details.phoneNumber)

    private fun requireReviewableAccount(account: User, actor: User) {
        if (account.id == actor.id) conflict("partner_self_approval_denied", "Another authorized reviewer must register your own partner profile.")
        if (!account.active || account.status != UserStatus.ACTIVE) conflict("partner_account_unavailable", "This account needs an access or identity review before partner onboarding.")
        if (RoleCode.SUPER_ADMIN !in actor.roles && account.roles.any { it in RoleGroups.ProtectedAdministrators }) {
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "An Owner must review this administrator account.")
        }
    }
    @Transactional(readOnly = true) fun canReview(id: String): Boolean = users.findById(id).orElse(null)?.let { it.active && it.status.canAuthenticate() && it.roles.any { role -> role in RoleGroups.StaffManagers } } == true
    @Transactional fun preview(actorId: String, kind: PartnerKind, details: PartnerDetails, applicationId: String?): PartnerPreview {
        val actor = actor(actorId)
        val id = applicationId?.let { ApiInputPolicy.requiredIdentifier(it, "applicationId") }
        val signedInRiderApplication = isSignedInRiderApplication(kind, id)
        requireApiInput(id == null || signedInRiderApplication) { "Select a signed-in Rider application for this preview." }
        val clean = clean(kind, details, signedInRiderApplication)
        return PartnerPreview(clean, match(clean, actor)?.let { PartnerMatchedUser(it.id!!, references.reference(PublicReferenceKind.USER, requireNotNull(it.id)), it.name, it.email, it.phoneNumber, it.roles.sortedBy(RoleCode::name), it.updatedAt) })
    }
    @Transactional fun submit(r: PartnerSubmission): PartnerReceipt {
        require(r.acknowledged) { "Confirm that SEQUO may review and contact you about your application." }
        val kind = requireNotNull(r.kind) { "Choose a partner type." }; val details = clean(kind, r.details)
        val accessKey = r.documentAccessKey
        requireApiInput(accessKey == null || (kind != PartnerKind.RIDER && PartnerDocumentAccessKey.matches(accessKey))) {
            "Use a valid private document access code for this application."
        }
        val accessHash = accessKey?.let(::hash)
        val retry = "public:" + key(r.idempotencyKey)
        val digest = hash(kind.name + json.writeValueAsString(details) + accessHash.orEmpty())
        operations.findByIdempotencyKey(retry)?.let {
            if (it.action != "SUBMIT" || it.intentHash != digest) conflict("partner_retry_conflict", "This saved submission differs. Use the original details for a retry.")
            val id = requireNotNull(it.applicationId)
            val review = if (accessHash != null) applications.findById(id).orElseThrow().let { application -> partnerDocuments.status(application) } else null
            return PartnerReceipt(id, documentReview = review)
        }
        val application = createApplication(kind, details, retry, digest,
            documentsRequired = accessHash != null, documentAccessKeyHash = accessHash)
        return PartnerReceipt(application.id, documentReview = partnerDocuments.status(application))
    }

    @Transactional(readOnly = true)
    fun portalDocuments(id: String, authorization: String?): PartnerPortalDocumentStatus =
        portalDocumentStatus(portalApplication(id, authorization))

    @Transactional
    fun uploadPortalDocument(id: String, authorization: String?, kind: PartnerDocumentKind,
        expectedRevision: String, file: MultipartFile): PartnerPortalDocumentStatus {
        val authorized = portalApplication(id, authorization)
        val application = applications.lockForReview(authorized.id)?.also(em::refresh)
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
        if (partnerDocuments.receive(application, kind, expectedRevision, file)) application.updatedAt = next(application.updatedAt)
        return portalDocumentStatus(application)
    }

    private fun portalApplication(id: String, authorization: String?): PartnerApplicationRecord {
        val prefix = "Application "
        val accessKey = authorization?.takeIf { it.startsWith(prefix) }?.removePrefix(prefix)
        val denied = ResponseStatusException(HttpStatus.NOT_FOUND)
        if (accessKey == null || !PartnerDocumentAccessKey.matches(accessKey) || !PartnerDocumentRevision.matches(id)) throw denied
        val application = applications.findById(id).orElseThrow { denied }
        val stored = application.documentAccessKeyHash ?: throw denied
        if (!MessageDigest.isEqual(stored.toByteArray(StandardCharsets.US_ASCII),
                hash(accessKey).toByteArray(StandardCharsets.US_ASCII))) throw denied
        return application
    }

    private fun portalDocumentStatus(application: PartnerApplicationRecord) =
        PartnerPortalDocumentStatus(application.state, checkNotNull(partnerDocuments.status(application)))

    @Transactional(readOnly = true)
    fun vendorStatus(userId: String): VendorApplicantStatus {
        val applicant = requireApplicant(users.findById(userId).orElse(null))
        return vendorStatus(applicant, applications.findByKindAndApplicantUserId(PartnerKind.VENDOR, userId))
    }

    @Transactional
    fun submitVendor(userId: String, submission: VendorApplicationSubmission): VendorApplicantStatus {
        // A single locked account serializes repeated requests and concurrent merchant enrollment.
        val applicant = requireApplicant(users.lockCheckoutOwner(userId)?.also(em::refresh))
        val existing = applications.findByKindAndApplicantUserId(PartnerKind.VENDOR, userId)
        val current = vendorStatus(applicant, existing)
        if (current.state != VendorApplicantState.NEW) return current

        require(submission.acknowledged) { "Confirm that SEQUO may review and contact you about your application." }
        if (!current.contactAvailable) conflict("partner_applicant_contact_required", "This account needs a contact before applying.")
        val details = clean(PartnerKind.VENDOR, PartnerDetails(
            displayName = submission.displayName,
            email = applicant.email,
            phoneNumber = applicant.phoneNumber,
            businessName = submission.businessName,
            city = submission.city,
            neighborhood = submission.neighborhood,
            landmark = submission.landmark,
        ))
        val application = createApplication(
            PartnerKind.VENDOR,
            details,
            "vendor-applicant:" + hash(userId),
            hash(PartnerKind.VENDOR.name + json.writeValueAsString(details)),
            userId,
            documentsRequired = submission.documentsRequired == true,
        )
        return vendorStatus(applicant, application)
    }

    @Transactional
    fun uploadVendorDocument(userId: String, kind: PartnerDocumentKind,
        expectedRevision: String, file: MultipartFile): VendorApplicantStatus {
        val application = applications.lockByApplicant(PartnerKind.VENDOR, userId)
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
        val applicant = requireApplicant(users.lockCheckoutOwner(userId)?.also(em::refresh))
        if (partnerDocuments.receive(application, kind, expectedRevision, file)) application.updatedAt = next(application.updatedAt)
        return vendorStatus(applicant, application)
    }

    @Transactional(readOnly = true)
    fun riderStatus(userId: String): RiderApplicantStatus {
        val applicant = requireApplicant(users.findById(userId).orElse(null))
        return riderStatus(applicant, applications.findByKindAndApplicantUserId(PartnerKind.RIDER, userId))
    }

    @Transactional
    fun submitRider(userId: String, submission: RiderApplicationSubmission): RiderApplicantStatus {
        val applicant = requireApplicant(users.lockCheckoutOwner(userId)?.also(em::refresh))
        val existing = applications.findByKindAndApplicantUserId(PartnerKind.RIDER, userId)
        val current = riderStatus(applicant, existing)
        if (current.state != RiderApplicantState.NEW) return current

        requireApiInput(submission.acknowledged) { "Confirm that SEQUO may review and contact you about your application." }
        requireApiInput(submission.vehicleType != null) { "Select the rider vehicle." }
        if (!current.contactAvailable) conflict("partner_applicant_contact_required", "This account needs a contact before applying.")
        val details = clean(PartnerKind.RIDER, PartnerDetails(
            displayName = submission.displayName,
            email = applicant.email,
            phoneNumber = applicant.phoneNumber,
            city = submission.city,
            neighborhood = submission.neighborhood,
            landmark = submission.landmark,
            vehicleType = submission.vehicleType,
        ), signedInRiderApplication = true)
        val application = createApplication(
            PartnerKind.RIDER,
            details,
            "rider-applicant:" + hash(userId),
            hash(PartnerKind.RIDER.name + json.writeValueAsString(details)),
            userId,
        )
        val requiredPhotos = requiredRiderVerificationPhotos(requireNotNull(details.vehicleType))
        riderReview.createRequest(
            applicationId = application.id,
            requestedByUserId = userId,
            message = "Take the required photos so SEQUO can review your Rider application.",
            attachmentRequired = true,
            idempotencyKey = InitialRiderVerificationRequest,
            intentHash = hash(json.writeValueAsString(requiredPhotos)),
            requestedAt = application.submittedAt,
            requiredPhotoKinds = requiredPhotos,
        )
        return riderStatus(applicant, application)
    }

    @Transactional
    fun selectRiderVerification(userId: String, input: RiderVerificationMethodRequest): RiderApplicantStatus {
        val application = applications.lockByApplicant(PartnerKind.RIDER, userId)
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
        val applicant = requireApplicant(users.lockCheckoutOwner(userId)?.also(em::refresh))
        val method = input.method ?: throw ApiInputException("Choose a Rider verification method.")
        val siteId = input.siteId?.trim()?.takeIf(String::isNotEmpty)
        requireApiInput(method == RiderVerificationMethod.IN_PERSON || siteId == null) {
            "A verification site is only used for an in-person visit."
        }
        val retry = key(input.idempotencyKey)
        val digest = hash(json.writeValueAsString(listOf(method.name, siteId, input.expectedApplicationUpdatedAt?.toString())))
        val visit = riderVerificationVisits.findById(application.id).orElse(null)
        if (visit?.selectionKey == retry) {
            if (visit.selectionHash != digest) conflict("partner_retry_conflict", "This retry belongs to another verification choice.")
            return riderStatus(applicant, application)
        }
        requirePending(application, input.expectedApplicationUpdatedAt)
        val initial = riderReview.findByRequestKey(application.id, InitialRiderVerificationRequest)
            ?.takeIf { it.requiredPhotoKinds.isNotEmpty() && it.respondedAt == null }
            ?: conflict("rider_verification_unavailable", "The initial verification is no longer open. Refresh the application.")
        val now = next(application.updatedAt)
        if (method == RiderVerificationMethod.IN_PERSON) {
            val site = siteId?.let(riderVerificationSites::find)
                ?: conflict("rider_verification_site_unavailable", "This verification site is unavailable. Choose a listed site or take photos in the app.")
            if (visit?.active == true && riderVerificationSites.currentSite(visit.site) == site) return riderStatus(applicant, application)
            if (visit == null) {
                riderVerificationVisits.save(RiderVerificationVisitRecord.create(application.id, initial.id, site, now, retry, digest))
            } else {
                visit.select(site, now, retry, digest)
            }
        } else {
            if (visit?.active != true) return riderStatus(applicant, application)
            visit.cancel(now, retry, digest)
        }
        application.updatedAt = now
        return riderStatus(applicant, application)
    }

    @Transactional
    fun respondToRiderReview(userId: String, requestId: String, responseNote: String?, idempotencyKey: String?,
        files: List<MultipartFile>, evidenceSource: String?): RiderApplicantStatus {
        val application = applications.lockByApplicant(PartnerKind.RIDER, userId)
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
        val applicant = requireApplicant(users.lockCheckoutOwner(userId)?.also(em::refresh))
        val request = riderReview.findRequest(application.id, requestId) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
        if (request.requiredPhotoKinds.isNotEmpty() && request.respondedAt == null &&
            riderVerificationVisits.findById(application.id).orElse(null)?.active == true
        ) {
            conflict("rider_verification_in_person_selected", "Switch to in-app verification before submitting photos.")
        }
        val retry = key(idempotencyKey)
        val note = ApiInputPolicy.optionalLongText(reviewText(responseNote), "responseNote", 2000)
        val attachments = riderReview.prepareAttachments(request, files, evidenceSource)
        requireApiInput(note != null || attachments.isNotEmpty()) { "Add a response or take a photo." }
        requireApiInput(!request.attachmentRequired || attachments.isNotEmpty()) { "Take a photo to respond to this request." }
        val digest = hash(json.writeValueAsString(listOf(note, attachments.map { listOf(it.fileName, it.contentType, it.sha256) })))
        if (request.respondedAt != null) {
            if (request.responseIdempotencyKey == retry && request.responseIntentHash == digest) return riderStatus(applicant, application)
            conflict("rider_review_already_answered", "This request already has a response. Refresh the application.")
        }
        requirePending(application)
        val now = next(application.updatedAt)
        riderReview.saveResponse(request, note, retry, digest, attachments, now)
        application.updatedAt = now
        return riderStatus(applicant, application)
    }

    private fun riderStatus(applicant: User, application: PartnerApplicationRecord?): RiderApplicantStatus {
        val courier = couriers.findByUserId(requireNotNull(applicant.id))
        val state = when {
            application?.state == PartnerApplicationState.APPROVED -> RiderApplicantState.APPROVED
            courier != null -> RiderApplicantState.ALREADY_PROVISIONED
            application?.state == PartnerApplicationState.PENDING -> RiderApplicantState.PENDING
            application?.state == PartnerApplicationState.REJECTED -> RiderApplicantState.REJECTED
            else -> RiderApplicantState.NEW
        }
        val vehicle = courier?.vehicleType?.let { type -> DeliveryVehicleType.entries.firstOrNull { it.name.equals(type, ignoreCase = true) } }
        val submittedDetails = application?.let { details(it.submittedJson) }
        val requests = application?.let { riderReview.list(it.id) }.orEmpty()
        val initial = requests.firstOrNull { it.requiredPhotoKinds.isNotEmpty() }
        return RiderApplicantStatus(
            state = state,
            contactAvailable = !applicant.email.isNullOrBlank() || !applicant.phoneNumber.isNullOrBlank(),
            canAccessRiderWorkspace = courier?.status == "ACTIVE" && RoleCode.COURIER in applicant.roles,
            applicationId = application?.id,
            submittedAt = application?.submittedAt,
            updatedAt = application?.updatedAt,
            vehicleType = vehicle ?: submittedDetails?.vehicleType,
            reviewRequests = requests,
            decisionMessage = application?.applicantDecisionMessage,
            dispatchPaused = courier?.let { courierAvailability.isPaused(it.id) } == true,
            verification = initial?.let { verification(requireNotNull(application), it, applicantView = true) },
            verificationSites = if (state == RiderApplicantState.PENDING && initial != null && initial.respondedAt == null) {
                riderVerificationSites.all()
            } else emptyList(),
            displayName = submittedDetails?.displayName?.takeIf(String::isNotBlank),
        )
    }

    private fun verification(application: PartnerApplicationRecord, initial: RiderApplicationReviewRequestDto,
        applicantView: Boolean): RiderVerificationDto {
        val visit = riderVerificationVisits.findById(application.id).orElse(null)?.takeIf { it.active && it.reviewRequestId == initial.id }
            ?: return RiderVerificationDto(RiderVerificationMethod.IN_APP)
        val current = riderVerificationSites.currentSite(visit.site)
        val qr = if (applicantView && application.state == PartnerApplicationState.PENDING && visit.verifiedAt == null && current != null) {
            riderVerificationQrRows(visit.reference)
        } else emptyList()
        val reference = visit.reference.takeIf { applicantView || visit.verifiedAt != null }
        return RiderVerificationDto(RiderVerificationMethod.IN_PERSON, RiderVerificationVisitDto(
            reference, current ?: visit.site, visit.selectedAt, visit.verifiedAt, current != null,
            initial.requiredPhotoKinds, qr,
        ))
    }

    private fun requireApplicant(user: User?): User = user?.takeIf { it.active && it.status.canAuthenticate() }
        ?: throw ResponseStatusException(HttpStatus.FORBIDDEN)

    private fun vendorStatus(applicant: User, application: PartnerApplicationRecord?): VendorApplicantStatus {
        val scope = auth.accountSession(applicant).merchantScopeIds
        val state = when {
            application?.state == PartnerApplicationState.APPROVED -> VendorApplicantState.APPROVED
            scope.isNotEmpty() -> VendorApplicantState.ALREADY_PROVISIONED
            application?.state == PartnerApplicationState.PENDING -> VendorApplicantState.PENDING
            application?.state == PartnerApplicationState.REJECTED -> VendorApplicantState.REJECTED
            else -> VendorApplicantState.NEW
        }
        val merchant = application?.takeIf { it.state == PartnerApplicationState.APPROVED }?.operationId
            ?.let { operations.findById(it).orElse(null) }
            ?.takeIf { it.action == "APPROVE" && it.userId == applicant.id && it.entityId in scope }
            ?.entityId?.let { em.find(MerchantRecord::class.java, it) }
        return VendorApplicantStatus(
            state = state,
            contactAvailable = !applicant.email.isNullOrBlank() || !applicant.phoneNumber.isNullOrBlank(),
            applicationId = application?.id,
            submittedAt = application?.submittedAt,
            updatedAt = application?.updatedAt,
            approvedMerchantId = merchant?.id,
            businessName = merchant?.name,
            area = merchant?.let { em.find(MerchantStorefrontRecord::class.java, it.id)?.area },
            documentReview = application?.let { partnerDocuments.status(it) },
        )
    }

    private fun createApplication(kind: PartnerKind, details: PartnerDetails, retry: String, digest: String,
        applicantId: String? = null, documentsRequired: Boolean = false, documentAccessKeyHash: String? = null): PartnerApplicationRecord {
        val application = applications.saveAndFlush(PartnerApplicationRecord(
            kind = kind, submittedJson = json.writeValueAsString(details), applicantUserId = applicantId,
            documentReviewRequired = documentsRequired, documentAccessKeyHash = documentAccessKeyHash,
        ))
        operations.saveAndFlush(PartnerOnboardingOperation(actorUserId = applicantId, applicationId = application.id, kind = kind, action = "SUBMIT", userId = applicantId, entityId = null,
            detailsJson = application.submittedJson, reason = "Applicant submitted details for review; no account authority granted. Privacy notice 2026-11-09 acknowledged.", idempotencyKey = retry, intentHash = digest))
        if (documentsRequired) partnerDocuments.start(application)
        return application
    }
    @Transactional(readOnly = true) fun list(kind: PartnerKind, state: PartnerApplicationState, limit: Int) = applications.findByKindAndStateOrderBySubmittedAtAsc(kind, state, PageRequest.of(0, limit.coerceIn(1, 100))).map(::dto)
    @Transactional(readOnly = true)
    fun pendingCounts(): Map<PartnerKind, Long> {
        val counts = applications.countByStateGroupedByKind(PartnerApplicationState.PENDING).associate { it.kind to it.total }
        return PartnerKind.entries.associateWith { counts[it] ?: 0L }
    }

    @Transactional(readOnly = true) fun application(id: String) = detailedDto(applications.findById(id).orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND) })
    @Transactional(readOnly = true) fun operation(retry: String) = operations.findByIdempotencyKey("staff:" + key(retry))?.let(::dto)

    @Transactional(readOnly = true)
    fun findRiderVerification(input: RiderVerificationLookupRequest): RiderVerificationLookup? {
        val reference = ApiInputPolicy.requiredShortText(input.visitReference.orEmpty(), "visitReference", 17).uppercase(Locale.ROOT)
        requireApiInput(RiderVerificationReferenceFormat.matches(reference)) { "Enter the visit reference shown by the applicant." }
        val visit = riderVerificationVisits.findByReferenceAndCancelledAtIsNullAndVerifiedAtIsNull(reference) ?: return null
        val application = applications.findById(visit.applicationId).orElse(null) ?: return null
        if (application.kind != PartnerKind.RIDER || application.state != PartnerApplicationState.PENDING ||
            application.applicantUserId == null || riderVerificationSites.currentSite(visit.site) == null
        ) return null
        val initial = riderReview.findRequest(application.id, visit.reviewRequestId) ?: return null
        if (initial.requiredPhotoKinds.isEmpty() || initial.respondedAt != null) return null
        return RiderVerificationLookup(application.id)
    }

    @Transactional
    fun requestRiderInformation(actorId: String, id: String, input: RiderInformationRequest): PartnerApplicationDto {
        val reviewer = actor(actorId)
        requireAnotherReviewer(id, actorId)
        val message = ApiInputPolicy.requiredLongText(reviewText(input.message).orEmpty(), "message", 1000)
        val retry = key(input.idempotencyKey)
        val application = applications.lockForReview(id) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
        val applicantId = application.applicantUserId?.takeIf { application.kind == PartnerKind.RIDER }
            ?: conflict("rider_review_unavailable", "Only signed-in Rider applicants can receive an information request here.")
        val applicant = users.findById(applicantId).orElse(null)
            ?: conflict("partner_account_unavailable", "The applicant account is unavailable.")
        requireReviewableAccount(applicant, reviewer)
        val digest = hash(json.writeValueAsString(listOf(actorId, message, input.attachmentRequired, input.expectedApplicationUpdatedAt?.toString())))
        riderReview.findByRequestKey(id, retry)?.let { request ->
            if (request.requestIntentHash == digest) return detailedDto(application)
            conflict("partner_retry_conflict", "This retry belongs to another reviewed action.")
        }
        requirePending(application, input.expectedApplicationUpdatedAt)
        val requests = riderReview.list(id)
        if (requests.any { it.respondedAt == null }) conflict("rider_review_request_open", "The previous information request is still open.")
        if (requests.count { it.requiredPhotoKinds.isEmpty() } >= MaxRiderReviewRounds) {
            conflict("rider_review_limit", "This application has reached its information request limit.")
        }
        val now = next(application.updatedAt)
        riderReview.createRequest(id, actorId, message, input.attachmentRequired, retry, digest, now)
        application.updatedAt = now
        return detailedDto(application)
    }

    @Transactional
    fun recordRiderInPersonVerification(actorId: String, id: String, input: RiderInPersonVerificationRequest): PartnerApplicationDto {
        val reviewer = actor(actorId)
        requireAnotherReviewer(id, actorId)
        val application = applications.lockForReview(id)?.also(em::refresh) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
        val applicantId = application.applicantUserId?.takeIf { application.kind == PartnerKind.RIDER }
            ?: conflict("rider_verification_unavailable", "In-person verification is available for signed-in Rider applicants.")
        val applicant = users.lockCheckoutOwner(applicantId)?.also(em::refresh)
            ?: conflict("partner_account_unavailable", "The applicant account is unavailable.")
        requireReviewableAccount(applicant, reviewer)
        val reference = ApiInputPolicy.requiredShortText(input.visitReference.orEmpty(), "visitReference", 40).uppercase(Locale.ROOT)
        val checkedKinds = input.checkedPhotoKinds.sorted()
        val retry = "staff:" + key(input.idempotencyKey)
        val digest = hash(json.writeValueAsString(listOf(actorId, id, "VERIFY_IN_PERSON", reference, checkedKinds,
            input.expectedApplicationUpdatedAt?.toString())))
        operations.findByIdempotencyKey(retry)?.let {
            if (it.actorUserId != actorId || it.intentHash != digest) {
                conflict("partner_retry_conflict", "This retry belongs to another reviewed action.")
            }
            return detailedDto(application)
        }
        requirePending(application, input.expectedApplicationUpdatedAt)
        val visit = riderVerificationVisits.findById(id).orElse(null)?.takeIf { it.active && it.verifiedAt == null }
            ?: conflict("rider_verification_unavailable", "There is no current in-person visit to verify.")
        if (visit.reference != reference) conflict("rider_verification_reference_changed", "Enter the current visit reference shown by the applicant.")
        if (riderVerificationSites.currentSite(visit.site) == null) {
            conflict("rider_verification_site_unavailable", "The selected verification site is no longer available. Ask the applicant to choose again.")
        }
        val initial = riderReview.findRequest(id, visit.reviewRequestId)
            ?.takeIf { it.requiredPhotoKinds.isNotEmpty() && it.respondedAt == null }
            ?: conflict("rider_verification_unavailable", "The initial verification is no longer open. Refresh the application.")
        requireApiInput(checkedKinds == initial.requiredPhotoKinds.sorted()) {
            "Check every required original and confirm the applicant's identity in person."
        }
        val now = next(application.updatedAt)
        visit.verify(actorId, now)
        riderReview.saveResponse(initial, null, "staff-verified:${hash(retry)}", digest, emptyList(), now)
        operations.saveAndFlush(PartnerOnboardingOperation(actorUserId = actorId, applicationId = id,
            kind = PartnerKind.RIDER, action = "VERIFY_IN_PERSON", userId = applicantId, entityId = null,
            detailsJson = json.writeValueAsString(PartnerDetails()), reason = "Reviewer recorded a physical originals and identity check.",
            idempotencyKey = retry, intentHash = digest, createdAt = now))
        application.updatedAt = now
        return detailedDto(application)
    }

    @Transactional
    fun requestPartnerDocumentReplacement(actorId: String, id: String, kind: PartnerDocumentKind,
        input: PartnerDocumentReplacementRequest): PartnerApplicationDto {
        val reviewer = actor(actorId)
        requireAnotherReviewer(id, actorId)
        val reason = why(reviewText(input.message))
        val retry = "partner-document:" + key(input.idempotencyKey)
        val digest = hash(json.writeValueAsString(listOf(actorId, id, kind.name, reason, input.expectedApplicationUpdatedAt?.toString())))
        val application = applications.lockForReview(id)?.also(em::refresh) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
        application.applicantUserId?.let { userId ->
            val applicant = users.findById(userId).orElse(null)
                ?: conflict("partner_account_unavailable", "The applicant account is unavailable.")
            requireReviewableAccount(applicant, reviewer)
        }
        operations.findByIdempotencyKey(retry)?.let {
            if (it.intentHash != digest || it.action != "REQUEST_DOCUMENT_REPLACEMENT") {
                conflict("partner_retry_conflict", "This retry belongs to another reviewed action.")
            }
            return detailedDto(application)
        }
        requirePending(application, input.expectedApplicationUpdatedAt)
        partnerDocuments.requestReplacement(application, kind, reason)
        val now = next(application.updatedAt)
        operations.saveAndFlush(PartnerOnboardingOperation(actorUserId = actorId, applicationId = id,
            kind = application.kind, action = "REQUEST_DOCUMENT_REPLACEMENT", userId = application.applicantUserId,
            entityId = null, detailsJson = json.writeValueAsString(PartnerDetails()),
            reason = reason, idempotencyKey = retry, intentHash = digest, createdAt = now))
        application.updatedAt = now
        return detailedDto(application)
    }

    @Transactional(readOnly = true)
    fun reviewAttachment(id: String, fileId: String): RiderApplicationReviewDownload =
        partnerDocuments.attachment(id, fileId) ?: riderReview.findAttachment(id, fileId)
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)

    private fun requirePending(application: PartnerApplicationRecord, expectedUpdatedAt: Instant? = application.updatedAt) {
        if (application.state != PartnerApplicationState.PENDING || application.updatedAt != expectedUpdatedAt) {
            conflict("partner_application_changed", "This application has already changed. Refresh its current review.")
        }
    }

    private fun reviewText(text: String?): String? = text?.replace("\r\n", "\n")?.replace(Regex("[\\r\\n\\t]+"), " ")

    private fun requireAnotherReviewer(applicationId: String, actorId: String) {
        if (applications.existsByIdAndApplicantUserId(applicationId, actorId)) {
            conflict("partner_self_approval_denied", "Another authorized reviewer must review your application.")
        }
    }

    @Transactional fun register(actorId: String, kind: PartnerKind, r: PartnerRegisterRequest, applicationId: String? = null): PartnerOperationDto {
        val actor = actor(actorId)
        val details = clean(kind, r.details, isSignedInRiderApplication(kind, applicationId))
        val reason = why(r.reason); val retry = "staff:" + key(r.idempotencyKey)
        val workforce = r.workforceType ?: DeliveryWorkforceType.Freelancer
        val digest = hash(json.writeValueAsString(listOf(actorId, kind.name, details, reason, r.expectedUserUpdatedAt?.toString(), workforce.name, applicationId, r.expectedApplicationUpdatedAt?.toString())))
        operations.findByIdempotencyKey(retry)?.let { if (it.actorUserId != actorId || it.intentHash != digest) conflict("partner_retry_conflict", "This retry belongs to another reviewed action."); return dto(it) }
        val application = applicationId?.let {
            requireAnotherReviewer(it, actorId)
            applications.lockForReview(it)?.also(em::refresh) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
        }
        if (application != null) {
            require(application.kind == kind) { "Application type cannot be changed." }
            requirePending(application, r.expectedApplicationUpdatedAt)
            if (!partnerDocuments.readyToApprove(application)) {
                conflict("partner_documents_incomplete", "Wait for all required documents and requested replacements before approving.")
            }
            if (kind == PartnerKind.RIDER && riderReview.hasOpenRequest(application.id)) {
                conflict("rider_review_request_open", "Wait for the applicant to respond before approving this application.")
            }
            if (kind == PartnerKind.RIDER && riderVerificationVisits.findById(application.id).orElse(null)
                    ?.let { it.active && it.verifiedAt == null } == true
            ) {
                conflict("rider_verification_unavailable", "Record the in-person verification before approving this application.")
            }
            if (kind == PartnerKind.RIDER && riderReview.hasInitialVerification(application.id) &&
                details.vehicleType != details(application.submittedJson).vehicleType
            ) {
                conflict("rider_verification_vehicle_changed", "Review the application using the vehicle covered by the submitted photos.")
            }
        }
        val boundRider = application?.applicantUserId?.takeIf { kind == PartnerKind.RIDER }?.let { applicantId ->
            val applicant = users.lockCheckoutOwner(applicantId)?.also(em::refresh)
                ?: conflict("partner_account_unavailable", "This account needs an access or identity review before partner onboarding.")
            if (!matchesContact(details, applicant)) {
                conflict("partner_applicant_mismatch", "Approve this application using the authenticated applicant's current account contact.")
            }
            requireReviewableAccount(applicant, actor)
            applicant
        }
        val matched = boundRider ?: match(details, actor)
        if (application?.applicantUserId != null && application.applicantUserId != matched?.id) {
            conflict("partner_applicant_mismatch", "Approve this application using the authenticated applicant's current account contact.")
        }
        if (matched?.updatedAt != r.expectedUserUpdatedAt) conflict("partner_account_changed", "The account match changed. Review the current preview before confirming.")
        val target = boundRider ?: if (matched != null) users.lockCheckoutOwner(matched.id!!)!!.also { em.refresh(it); if (it.updatedAt != r.expectedUserUpdatedAt) conflict("partner_account_changed", "The account changed. Refresh the preview.") }
            else users.saveAndFlush(User(email = details.email, phoneNumber = details.phoneNumber, name = details.displayName, authorizationVersion = UUID.randomUUID().toString()))
        if (application?.applicantUserId != null) {
            if (kind == PartnerKind.VENDOR && auth.accountSession(target).merchantScopeIds.isNotEmpty()) {
                conflict("partner_applicant_already_provisioned", "This applicant already has merchant access. Review the existing shop before closing the application.")
            }
            if (kind == PartnerKind.RIDER && couriers.findByUserId(requireNotNull(target.id)) != null) {
                conflict("partner_applicant_already_provisioned", "This applicant already has a courier profile. Review the existing profile before closing the application.")
            }
        }
        val uid = target.id!!; val neededRole = role(kind)
        if (neededRole !in target.roles) {
            val before = target.roles.map { it.name }.sorted().joinToString(",")
            target.roles.add(neededRole); users.saveAndFlush(target)
            users.rotateAuthorizationVersion(uid, UUID.randomUUID().toString()); em.refresh(target)
            em.createQuery("update UserDevice d set d.revokedAt = :at where d.userId = :id and d.revokedAt is null").setParameter("at", Instant.now()).setParameter("id", uid).executeUpdate()
            em.createQuery("update RefreshSession s set s.revokedAt = :at where s.userId = :id and s.revokedAt is null").setParameter("at", Instant.now()).setParameter("id", uid).executeUpdate()
            accessChanges.saveAndFlush(AdminAccessChangeRecord(UUID.randomUUID().toString(), "USER_ACCESS", uid, null, "GRANT_ROLE", actorId, before,
                target.roles.map { it.name }.sorted().joinToString(","), reason, "partner-role-" + hash(retry), digest, Instant.now()))
        }
        val subkey = "partner-" + hash(retry)
        val entityId = when(kind) {
            PartnerKind.VENDOR -> {
                val result = enrollment.merchant(actorId, AdminMerchantEnrollmentRequest(uid, details.businessName, target.updatedAt, reason, subkey))
                em.createQuery("update MerchantStorefrontRecord s set s.area = :area where s.merchantId = :id").setParameter("area", "${details.city} · ${details.neighborhood}".take(255)).setParameter("id", result.operation.entityId).executeUpdate()
                result.operation.entityId
            }
            PartnerKind.RIDER -> enrollment.courier(actorId, AdminCourierEnrollmentRequest(uid, workforce, details.vehicleType, target.updatedAt, reason, subkey)).operation.entityId
            PartnerKind.HUB -> {
                require(details.latitude != null && details.longitude != null) { "Confirm the hub coordinates before approval." }
                val site = relaySetup.create(actorId, RelaySiteDetailsRequest(details.businessName, details.latitude, details.longitude, details.city, details.neighborhood, details.landmark, reason = reason, idempotencyKey = subkey)).record.site
                parties.operator(site.id, actorId, AdminRelayOperatorRequest(uid, reason, site.updatedAt, subkey + "-operator"))
                site.id
            }
        }
        val operation = operations.saveAndFlush(PartnerOnboardingOperation(actorUserId = actorId, applicationId = applicationId, kind = kind, action = if (applicationId == null) "REGISTER" else "APPROVE", userId = uid, entityId = entityId,
            detailsJson = json.writeValueAsString(details), reason = reason, idempotencyKey = retry, intentHash = digest))
        application?.apply { state = PartnerApplicationState.APPROVED; reviewerUserId = actorId; reviewReason = reason; operationId = operation.id; updatedAt = next(updatedAt) }
        return dto(operation)
    }
    @Transactional fun approve(actor: String, id: String, r: PartnerRegisterRequest): PartnerOperationDto {
        actor(actor)
        val kind = applications.findById(id).orElse(null)?.kind ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
        return register(actor, kind, r, id)
    }
    @Transactional fun reject(actorId: String, id: String, r: PartnerRejectRequest): PartnerOperationDto {
        actor(actorId); val reason = why(r.reason); val retry = "staff:" + key(r.idempotencyKey)
        requireAnotherReviewer(id, actorId)
        val decisionMessage = ApiInputPolicy.optionalLongText(reviewText(r.decisionMessage), "decisionMessage", 1000)
        val intent = listOf(actorId, id, "REJECT", reason, r.expectedApplicationUpdatedAt?.toString())
        val digest = hash(json.writeValueAsString(if (decisionMessage == null) intent else intent + decisionMessage))
        operations.findByIdempotencyKey(retry)?.let { if (it.actorUserId != actorId || it.intentHash != digest) conflict("partner_retry_conflict", "This retry belongs to another review."); return dto(it) }
        val application = applications.lockForReview(id) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
        requirePending(application, r.expectedApplicationUpdatedAt)
        requireApiInput(decisionMessage == null || application.kind == PartnerKind.RIDER && application.applicantUserId != null) {
            "An in-app decision message is only available for signed-in Rider applications."
        }
        val result = operations.saveAndFlush(PartnerOnboardingOperation(actorUserId = actorId, applicationId = id, kind = application.kind, action = "REJECT", userId = null, entityId = null, detailsJson = application.submittedJson, reason = reason, idempotencyKey = retry, intentHash = digest))
        application.apply {
            state = PartnerApplicationState.REJECTED
            reviewerUserId = actorId
            reviewReason = reason
            applicantDecisionMessage = decisionMessage
            operationId = result.id
            updatedAt = next(updatedAt)
        }
        if (!details(application.submittedJson).email.isNullOrBlank()) rejectionEmails.enqueue(result)
        return dto(result)
    }
    private fun next(at: Instant) = maxOf(Instant.now().truncatedTo(ChronoUnit.MICROS), at.plusNanos(1000))
    private fun details(raw: String) = json.readValue(raw, PartnerDetails::class.java)
    private fun dto(o: PartnerOnboardingOperation): PartnerOperationDto {
        val operationDetails = details(o.detailsJson)
        val emailStatus = when {
            o.action != "REJECT" -> null
            operationDetails.email.isNullOrBlank() -> PartnerRejectionEmailStatus.NO_EMAIL
            else -> rejectionEmails.status(o.id) ?: PartnerRejectionEmailStatus.NOT_QUEUED
        }
        return PartnerOperationDto(o.id, o.kind, o.action, o.actorUserId, o.actorUserId?.let { references.reference(PublicReferenceKind.USER, it) }, o.applicationId, o.userId,
            o.userId?.let { references.reference(PublicReferenceKind.USER, it) }, o.entityId, o.entityId?.let { references.reference(when(o.kind) { PartnerKind.VENDOR -> PublicReferenceKind.MERCHANT; PartnerKind.RIDER -> PublicReferenceKind.COURIER; PartnerKind.HUB -> PublicReferenceKind.RELAY }, it) }, operationDetails, o.reason, o.createdAt, emailStatus)
    }
    private fun dto(a: PartnerApplicationRecord) = PartnerApplicationDto(a.id, a.kind, a.state, details(a.submittedJson), a.submittedAt, a.updatedAt, a.reviewReason, a.reviewerUserId,
        a.operationId?.let { operations.findById(it).orElse(null)?.let(::dto) }, operations.findTop50ByApplicationIdOrderByCreatedAtAsc(a.id).map(::dto))
    private fun detailedDto(a: PartnerApplicationRecord): PartnerApplicationDto {
        val summary = dto(a)
        if (a.kind != PartnerKind.RIDER) return summary.copy(documentReview = partnerDocuments.status(a, reviewer = true))
        if (a.applicantUserId == null) return summary
        val requests = riderReview.list(a.id)
        return summary.copy(reviewRequests = requests, decisionMessage = a.applicantDecisionMessage, signedInRiderApplicant = true,
            canRequestInformation = a.state == PartnerApplicationState.PENDING && requests.none { it.respondedAt == null } &&
                requests.count { it.requiredPhotoKinds.isEmpty() } < MaxRiderReviewRounds,
            verification = requests.firstOrNull { it.requiredPhotoKinds.isNotEmpty() }?.let { verification(a, it, applicantView = false) })
    }
    private fun conflict(code: String, message: String): Nothing = throw AdminPartyConflict(code, message)
}

@RestController
class PartnerOnboardingController(
    private val service: PartnerOnboardingService,
    private val limiter: InMemoryRateLimiter,
    private val subjects: RateLimitClientSubjects,
) {
    @PostMapping("/api/partner-applications") fun submit(@RequestBody r: PartnerSubmission, request: HttpServletRequest): ResponseEntity<Any> {
        val decision = limiter.consume("partner.application.ip", subjects.httpSubject(request), RateLimitRule(30, Duration.ofHours(1)))
        if (!decision.allowed) return ResponseEntity.status(429).header("Retry-After", decision.retryAfterSeconds.toString()).body(mapOf("code" to "rate_limited", "message" to "Please wait before submitting another application."))
        return ok(service.submit(r))
    }
    @GetMapping("/api/partner-applications/{id}/documents")
    fun portalDocuments(@PathVariable id: String,
        @RequestHeader(HttpHeaders.AUTHORIZATION, required = false) authorization: String?): ResponseEntity<Any> =
        ok(service.portalDocuments(id, authorization))

    @PostMapping("/api/partner-applications/{id}/documents/{kind}", consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    fun uploadPortalDocument(@PathVariable id: String, @PathVariable kind: PartnerDocumentKind,
        @RequestHeader(HttpHeaders.AUTHORIZATION, required = false) authorization: String?,
        @RequestParam expectedDocumentRevision: String,
        @RequestParam("attachment") attachments: List<MultipartFile>,
        request: HttpServletRequest): ResponseEntity<Any> =
        ok(service.uploadPortalDocument(id, authorization, kind, expectedDocumentRevision, documentFile(attachments, request)))

    @GetMapping("/api/partner-applications/vendor/me")
    fun vendorStatus(@AuthenticationPrincipal userId: String?): ResponseEntity<Any> =
        userId?.let { ok(service.vendorStatus(it)) } ?: ResponseEntity.status(401).build()

    @PostMapping("/api/partner-applications/vendor/me")
    fun submitVendor(@AuthenticationPrincipal userId: String?, @RequestBody submission: VendorApplicationSubmission): ResponseEntity<Any> =
        userId?.let { ok(service.submitVendor(it, submission)) } ?: ResponseEntity.status(401).build()

    @PostMapping("/api/partner-applications/vendor/me/documents/{kind}", consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    fun uploadVendorDocument(@AuthenticationPrincipal userId: String?, @PathVariable kind: PartnerDocumentKind,
        @RequestParam expectedDocumentRevision: String,
        @RequestParam("attachment") attachments: List<MultipartFile>,
        request: HttpServletRequest): ResponseEntity<Any> =
        userId?.let { ok(service.uploadVendorDocument(it, kind, expectedDocumentRevision, documentFile(attachments, request))) }
            ?: ResponseEntity.status(401).cacheControl(CacheControl.noStore()).build()

    private fun documentFile(attachments: List<MultipartFile>, request: HttpServletRequest): MultipartFile {
        val parts = request.parts
        requireApiInput(attachments.size == 1 && parts.size == 2 &&
            parts.any { it.name == "expectedDocumentRevision" && it.submittedFileName == null }) {
            "Upload one document photo with its current revision."
        }
        return attachments.single()
    }

    @GetMapping("/api/partner-applications/rider/me")
    fun riderStatus(@AuthenticationPrincipal userId: String?): ResponseEntity<Any> =
        userId?.let { ok(service.riderStatus(it)) } ?: ResponseEntity.status(401).build()

    @PostMapping("/api/partner-applications/rider/me")
    fun submitRider(@AuthenticationPrincipal userId: String?, @RequestBody submission: RiderApplicationSubmission): ResponseEntity<Any> =
        userId?.let { ok(service.submitRider(it, submission)) } ?: ResponseEntity.status(401).build()

    @PostMapping("/api/partner-applications/rider/me/verification-method")
    fun selectRiderVerification(@AuthenticationPrincipal userId: String?, @RequestBody input: RiderVerificationMethodRequest): ResponseEntity<Any> {
        if (userId == null) return ResponseEntity.status(401).build()
        val decision = limiter.consume("partner.rider.verification.method", userId, RateLimitRule(20, Duration.ofHours(1)))
        if (!decision.allowed) return ResponseEntity.status(429).header("Retry-After", decision.retryAfterSeconds.toString())
            .body(dev.orestegabo.sequo_api.api.ApiErrorResponse("rate_limited", "Please wait before changing the verification method again."))
        return ok(service.selectRiderVerification(userId, input))
    }

    @PostMapping("/api/partner-applications/rider/me/review-requests/{requestId}/respond", consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    fun respondToRiderReview(@AuthenticationPrincipal userId: String?, @PathVariable requestId: String,
        @RequestParam(required = false) responseNote: String?, @RequestParam idempotencyKey: String,
        @RequestParam(required = false) evidenceSource: String?,
        @RequestParam("files", required = false) files: List<MultipartFile>?): ResponseEntity<Any> {
        if (userId == null) return ResponseEntity.status(401).build()
        val decision = limiter.consume("partner.rider.review.response", userId, RateLimitRule(20, Duration.ofHours(1)))
        if (!decision.allowed) return ResponseEntity.status(429).header("Retry-After", decision.retryAfterSeconds.toString())
            .body(dev.orestegabo.sequo_api.api.ApiErrorResponse("rate_limited", "Please wait before retrying your response."))
        return ok(service.respondToRiderReview(userId, requestId, responseNote, idempotencyKey, files.orEmpty(), evidenceSource))
    }

    @PostMapping("/api/admin/web/onboarding/preview") fun preview(a: Authentication?, @RequestBody r: PartnerPreviewRequest) = staff(a) { service.preview(a!!.name, requireNotNull(r.kind), r.details, r.applicationId) }
    @PostMapping("/api/admin/web/onboarding/{kind}") fun register(a: Authentication?, @PathVariable kind: PartnerKind, @RequestBody r: PartnerRegisterRequest) = staff(a) { service.register(a!!.name, kind, r) }
    @GetMapping("/api/admin/web/onboarding/operations/{key}") fun operation(a: Authentication?, @PathVariable key: String) = staff(a) { mapOf("operation" to service.operation(key)) }
    @GetMapping("/api/admin/web/partner-applications") fun list(a: Authentication?, @RequestParam kind: PartnerKind, @RequestParam(defaultValue = "PENDING") state: PartnerApplicationState, @RequestParam(defaultValue = "50") limit: Int) = staff(a) { service.list(kind, state, limit) }
    @GetMapping("/api/admin/web/partner-applications/pending-counts")
    fun pendingCounts(a: Authentication?) = staff(a) {
        service.pendingCounts().mapKeys { it.key.name } + ("changesAvailable" to true)
    }

    @GetMapping("/api/admin/web/partner-applications/{id}") fun detail(a: Authentication?, @PathVariable id: String) = staff(a) { service.application(id) }
    @PostMapping("/api/admin/web/partner-applications/verification-lookup")
    fun findRiderVerification(a: Authentication?, @RequestBody request: RiderVerificationLookupRequest): ResponseEntity<Any> {
        staffDenial(a)?.let { return ResponseEntity.status(it).cacheControl(CacheControl.noStore()).build() }
        return service.findRiderVerification(request)?.let(::ok)
            ?: ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build()
    }

    @PostMapping("/api/admin/web/partner-applications/{id}/request-information")
    fun requestRiderInformation(a: Authentication?, @PathVariable id: String, @RequestBody request: RiderInformationRequest) =
        staff(a) { service.requestRiderInformation(a!!.name, id, request) }

    @PostMapping("/api/admin/web/partner-applications/{id}/rider-in-person-verification")
    fun recordRiderInPersonVerification(a: Authentication?, @PathVariable id: String, @RequestBody request: RiderInPersonVerificationRequest) =
        staff(a) { service.recordRiderInPersonVerification(a!!.name, id, request) }

    @PostMapping("/api/admin/web/partner-applications/{id}/documents/{kind}/request-replacement")
    fun requestDocumentReplacement(a: Authentication?, @PathVariable id: String, @PathVariable kind: PartnerDocumentKind,
        @RequestBody request: PartnerDocumentReplacementRequest) =
        staff(a) { service.requestPartnerDocumentReplacement(a!!.name, id, kind, request) }

    @GetMapping("/api/admin/web/partner-applications/{id}/review-attachments/{fileId}")
    fun reviewAttachment(a: Authentication?, @PathVariable id: String, @PathVariable fileId: String): ResponseEntity<ByteArray> {
        staffDenial(a)?.let { return ResponseEntity.status(it).cacheControl(CacheControl.noStore()).build() }
        val file = service.reviewAttachment(id, fileId)
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .contentType(MediaType.parseMediaType(file.contentType)).contentLength(file.byteSize.toLong())
            .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(file.fileName, StandardCharsets.UTF_8).build().toString())
            .header("X-Content-Type-Options", "nosniff").body(file.bytes)
    }
    @PostMapping("/api/admin/web/partner-applications/{id}/approve") fun approve(a: Authentication?, @PathVariable id: String, @RequestBody r: PartnerRegisterRequest) = staff(a) { service.approve(a!!.name, id, r) }
    @PostMapping("/api/admin/web/partner-applications/{id}/reject") fun reject(a: Authentication?, @PathVariable id: String, @RequestBody r: PartnerRejectRequest) = staff(a) { service.reject(a!!.name, id, r) }
    private fun ok(value: Any): ResponseEntity<Any> = ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value)
    private fun staffDenial(a: Authentication?): HttpStatus? = when {
        a == null -> HttpStatus.UNAUTHORIZED
        !a.hasAnyRole(RoleGroups.StaffManagers) || !service.canReview(a.name) -> HttpStatus.FORBIDDEN
        else -> null
    }
    private fun staff(a: Authentication?, action: () -> Any): ResponseEntity<Any> =
        staffDenial(a)?.let { ResponseEntity.status(it).build() } ?: ok(action())
    @ExceptionHandler(AdminPartyConflict::class) fun conflict(e: AdminPartyConflict) = ResponseEntity.status(409).body(dev.orestegabo.sequo_api.api.ApiErrorResponse(e.code, e.message))
    @ExceptionHandler(org.springframework.dao.DataIntegrityViolationException::class, org.springframework.orm.ObjectOptimisticLockingFailureException::class) fun race() = ResponseEntity.status(409).body(dev.orestegabo.sequo_api.api.ApiErrorResponse("partner_write_conflict", "A concurrent submission won. Review the current account and application before retrying."))
}
