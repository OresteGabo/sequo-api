package dev.orestegabo.sequo_api.domain.relay

import dev.orestegabo.sequo.reference.PublicReferenceKind
import dev.orestegabo.sequo_api.domain.reference.PublicReferenceRegistry
import dev.orestegabo.sequo_api.domain.reference.referenceOrNull

import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.RoleGroups
import dev.orestegabo.sequo_api.domain.auth.hasAnyRole
import dev.orestegabo.sequo_api.domain.auth.hasRole
import java.time.Instant
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/api/relay/parcels")
class RelayParcelController(
    private val service: RelayParcelApplicationService,
    private val access: RelayOperatorAccess,
    private val operations: RelayPickupOperations,
    private val riderPickup: RelayRiderPickupService,
    private val references: PublicReferenceRegistry? = null,
) {
    data class ReserveRiderPickupRequest(val customerApproved: Boolean, val reason: String)
    data class ReleaseToRiderRequest(
        val missionId: String,
        val courierId: String,
        val assignmentAttempt: Long,
        val proofMetadata: String,
        val idempotencyKey: String,
    )
    data class PickupCodeRequest(
        val codeId: String,
        val rawNumericCode: String,
        val rawQrNonce: String? = null,
        val identityCheckRequired: Boolean = true,
        val expiresAt: Instant,
    )
    data class ReleaseRequest(
        val relayPointId: String,
        val rawNumericCode: String? = null,
        val rawQrNonce: String? = null,
        val identityDocumentMatched: Boolean,
        val eventId: String,
        val idempotencyKey: String,
    )
    data class ProblemRequest(val eventId: String, val idempotencyKey: String, val metadata: String)
    data class ReturnToSellerRequest(val eventId: String, val idempotencyKey: String, val metadata: String, val returnedAt: Instant? = null)
    data class StorageFeeAssessmentRequest(val relayPointId: String, val dailyFeeCfa: Int, val evaluatedAt: Instant = Instant.now())
    data class ParcelResponse(
        val id: String,
        val relayPointId: String,
        val lockerId: String?,
        val orderId: String?,
        val deliveryMissionId: String?,
        val returnId: String?,
        val category: RelayParcelCategory,
        val status: RelayParcelStatus,
        val depositedAt: Instant?,
        val pickedUpAt: Instant?,
        val collectedAt: Instant?,
        val createdAt: Instant,
        val updatedAt: Instant,
        val history: List<CustodyHistoryEntry> = emptyList(),
        val custody: RelayDeadlines? = null,
    val publicReference: String? = null,
    val orderReference: String? = null,
    val deliveryReference: String? = null,
    val returnReference: String? = null,
    val relayReference: String? = null,
    val lockerReference: String? = null,
    val riderPickup: RelayRiderPickupView? = null,
)
    data class CustodyHistoryEntry(val type: RelayCustodyEventType, val createdAt: Instant, val message: String? = null,
        val id: String? = null, val actorUserId: String? = null,
    val actorReference: String? = null,
)
    data class PickupCredentialResponse(val id: String, val parcelId: String, val identityCheckRequired: Boolean, val expiresAt: Instant, val usedAt: Instant?, val attemptCount: Int)
    data class OperationResponse(val parcel: ParcelResponse, val pickupCode: PickupCredentialResponse?, val eventId: String?)

    @PostMapping
    fun create(authentication: Authentication?, @RequestBody command: RelayParcelCreateCommand): ResponseEntity<Any> =
        roleRequired(authentication, RoleGroups.RelayParcelCreators) { actor ->
            // Linked delivery custody must be created atomically by the mission deposit action.
            require(command.deliveryMissionId == null) { "Use the mission relay-deposit action with its persisted destination and storage slot." }
            if (!access.permits(actor, command.relayPointId)) return@roleRequired ResponseEntity.status(403).build()
            // Raw client locker lists, timestamps and source references are not evidence of custody.
            // Supported legacy records remain readable; new custody uses an authorized mission.
            ResponseEntity.badRequest().body(dev.orestegabo.sequo_api.api.ApiErrorResponse(
                "relay_guided_deposit_required", "Use the assigned rider relay-deposit action or the SEQUO physical receipt workflow after recorded pickup."))
        }

    @GetMapping
    fun list(
        authentication: Authentication?,
        @RequestParam relayPointId: String,
        @RequestParam(required = false) status: RelayParcelStatus?,
    ): ResponseEntity<Any> = roleRequired(authentication, RoleGroups.RelayOperators) { actor ->
        if (!access.permits(actor, relayPointId)) return@roleRequired ResponseEntity.status(403).build()
        ResponseEntity.ok(
            service.listParcels(ApiInputPolicy.requiredIdentifier(relayPointId, "relayPointId"), status)
                .map { toResponse(it, references, riderPickup.view(it, actor)) }
        )
    }

    @GetMapping("/{parcelId}")
    fun get(authentication: Authentication?, @PathVariable parcelId: String, @RequestParam(required = false) relayPointId: String?): ResponseEntity<Any> =
        roleRequired(authentication, RoleGroups.RelayOperators) { authenticated ->
            val safeParcelId = ApiInputPolicy.requiredIdentifier(parcelId, "parcelId")
            val safeRelayPointId = ApiInputPolicy.optionalIdentifier(relayPointId, "relayPointId")
            val parcel = service.getParcel(safeParcelId)
                ?: return@roleRequired ResponseEntity.notFound().build()
            if (!access.permits(authenticated, parcel.relayPointId) || (safeRelayPointId != null && parcel.relayPointId != safeRelayPointId)) {
                return@roleRequired ResponseEntity.status(403).build()
            }
            ResponseEntity.ok(toResponse(parcel, references, riderPickup.view(parcel, authenticated)))
        }

    @PostMapping("/{parcelId}/rider-pickup-mission")
    fun reserveRiderPickup(
        authentication: Authentication?,
        @PathVariable parcelId: String,
        @RequestBody request: ReserveRiderPickupRequest,
    ): ResponseEntity<Any> = roleRequired(authentication, RoleGroups.AdminOnly) { actor ->
        riderPickupResponse {
            riderPickup.reserve(
                ApiInputPolicy.requiredIdentifier(parcelId, "parcelId"),
                actor.name,
                request.customerApproved,
                ApiInputPolicy.requiredLongText(request.reason, "reason", 1000),
            )
        }
    }

    @PostMapping("/{parcelId}/release-to-rider")
    fun releaseToRider(
        authentication: Authentication?,
        @PathVariable parcelId: String,
        @RequestBody request: ReleaseToRiderRequest,
    ): ResponseEntity<Any> = roleRequired(authentication, setOf(RoleCode.RELAY_PARTNER)) { actor ->
        parcelRequired(actor, parcelId) {
            riderPickupResponse {
                require(request.assignmentAttempt > 0) { "assignmentAttempt is required." }
                val receipt = riderPickup.handoff(
                    ApiInputPolicy.requiredIdentifier(parcelId, "parcelId"),
                    ApiInputPolicy.requiredIdentifier(request.missionId, "missionId"),
                    ApiInputPolicy.requiredIdentifier(request.courierId, "courierId"),
                    request.assignmentAttempt,
                    actor.name,
                    ApiInputPolicy.requiredLongText(request.proofMetadata, "proofMetadata", 1000),
                    ApiInputPolicy.requiredIdempotencyKey(request.idempotencyKey),
                )
                OperationResponse(
                    toResponse(receipt.parcel, references, riderPickup.view(receipt.parcel, actor)),
                    pickupCode = null,
                    eventId = receipt.event?.id,
                )
            }
        }
    }

    @PostMapping("/{parcelId}/pickup-code")
    fun createPickupCode(
        authentication: Authentication?,
        @PathVariable parcelId: String,
        @RequestBody request: PickupCodeRequest,
    ): ResponseEntity<Any> = parcelRequired(authentication, parcelId) { actor ->
        require(request.identityCheckRequired) { "Identity validation is required for relay pickup." }
        operations.mutateAsCurrentOperator(ApiInputPolicy.requiredIdentifier(parcelId, "parcelId"), actor) { parcel ->
            service.createPickupCode(
                parcelId = parcel.id,
                codeId = ApiInputPolicy.requiredIdentifier(request.codeId, "codeId"),
                rawNumericCode = ApiInputPolicy.requiredShortText(request.rawNumericCode, "rawNumericCode", 32),
                rawQrNonce = ApiInputPolicy.optionalShortText(request.rawQrNonce, "rawQrNonce", 256),
                identityCheckRequired = request.identityCheckRequired,
                expiresAt = request.expiresAt,
            ).toResponse(references)
        }
    }

    @PostMapping("/{parcelId}/release")
    fun release(
        authentication: Authentication?,
        @PathVariable parcelId: String,
        @RequestBody request: ReleaseRequest,
    ): ResponseEntity<Any> = parcelRequired(authentication, parcelId) { authenticated ->
        operations.release(
            parcelId = ApiInputPolicy.requiredIdentifier(parcelId, "parcelId"),
            relayPointId = ApiInputPolicy.requiredIdentifier(request.relayPointId, "relayPointId"),
            actor = authenticated,
            rawNumericCode = ApiInputPolicy.optionalShortText(request.rawNumericCode, "rawNumericCode", 32),
            rawQrNonce = ApiInputPolicy.optionalShortText(request.rawQrNonce, "rawQrNonce", 256),
            identityDocumentMatched = request.identityDocumentMatched,
            eventId = ApiInputPolicy.requiredIdentifier(request.eventId, "eventId"),
            idempotencyKey = ApiInputPolicy.requiredIdempotencyKey(request.idempotencyKey),
        ).toResponse(references)
    }

    @PostMapping("/{parcelId}/problem")
    fun reportProblem(
        authentication: Authentication?,
        @PathVariable parcelId: String,
        @RequestBody request: ProblemRequest,
    ): ResponseEntity<Any> = parcelRequired(authentication, parcelId) { authenticated ->
        operations.mutateAsCurrentOperator(ApiInputPolicy.requiredIdentifier(parcelId, "parcelId"), authenticated) { parcel ->
            service.reportProblem(
                parcel.id,
                authenticated.name,
                ApiInputPolicy.requiredIdentifier(request.eventId, "eventId"),
                ApiInputPolicy.requiredIdempotencyKey(request.idempotencyKey),
                ApiInputPolicy.requiredLongText(request.metadata, "metadata"),
            ).toResponse(references)
        }
    }

    @PostMapping("/{parcelId}/return-to-seller")
    fun returnToSeller(
        authentication: Authentication?,
        @PathVariable parcelId: String,
        @RequestBody request: ReturnToSellerRequest,
    ): ResponseEntity<Any> = roleRequired(authentication, RoleGroups.AdminOnly) { authenticated ->
        require(request.returnedAt?.isAfter(Instant.now()) != true) { "returnedAt cannot be in the future." }
        operations.returnToSeller(
            parcelId = ApiInputPolicy.requiredIdentifier(parcelId, "parcelId"),
            actorUserId = authenticated.name,
            eventId = ApiInputPolicy.requiredIdentifier(request.eventId, "eventId"),
            idempotencyKey = ApiInputPolicy.requiredIdempotencyKey(request.idempotencyKey),
            metadata = ApiInputPolicy.requiredLongText(request.metadata, "metadata"),
            returnedAt = request.returnedAt,
        ).toResponse(references)
    }

    @PostMapping("/storage-fees/assess")
    fun assessStorageFees(
        authentication: Authentication?,
        @RequestBody request: StorageFeeAssessmentRequest,
    ): ResponseEntity<Any> = roleRequired(authentication, RoleGroups.AdminOnly) {
        require(!request.evaluatedAt.isAfter(Instant.now())) { "evaluatedAt cannot be in the future." }
        require(request.dailyFeeCfa in 0..100_000) { "dailyFeeCfa must be between 0 and 100000." }
        ResponseEntity.ok(service.assessStorageFees(ApiInputPolicy.requiredIdentifier(request.relayPointId, "relayPointId"), request.dailyFeeCfa, request.evaluatedAt))
    }

    @GetMapping("/storage-fees")
    fun listStorageFees(
        authentication: Authentication?,
        @RequestParam relayPointId: String,
    ): ResponseEntity<Any> = roleRequired(authentication, RoleGroups.AdminReaders) {
        ResponseEntity.ok(service.listStorageFeeAssessments(ApiInputPolicy.requiredIdentifier(relayPointId, "relayPointId")))
    }

    data class AssignedRelay(val id: String, val name: String, val canReturnToSeller: Boolean)
    data class OverdueQueueResponse(val parcels: List<ParcelResponse>, val nextDeadlineAt: Instant?, val evaluatedAt: Instant)

    @GetMapping("/sites")
    fun sites(authentication: Authentication?): ResponseEntity<Any> =
        roleRequired(authentication, RoleGroups.RelayOperators) { actor ->
            ResponseEntity.ok(access.assignedPoints(actor).map { AssignedRelay(it.id, it.name, actor.hasAnyRole(RoleGroups.AdminOnly)) })
        }

    @GetMapping("/overdue")
    fun overdue(
        authentication: Authentication?,
        @RequestParam relayPointId: String,
        @RequestParam(defaultValue = "false") includeNextDeadline: Boolean,
    ): ResponseEntity<Any> =
        roleRequired(authentication, RoleGroups.RelayOperators) { actor ->
            if (!access.permits(actor, relayPointId)) return@roleRequired ResponseEntity.status(403).build()
            if (includeNextDeadline && !actor.hasAnyRole(RoleGroups.AdminOnly)) {
                return@roleRequired ResponseEntity.status(403).build()
            }
            val parcels = service.listParcels(relayPointId)
            val now = Instant.now()
            val overdue = parcels
                .filter { parcel -> parcel.deadlines(now)?.let { it.storageFeeEligible || it.reviewDue } == true }
                .map { toResponse(it, references, evaluatedAt = now) }
            val response = if (includeNextDeadline) {
                OverdueQueueResponse(overdue, parcels.mapNotNull { it.nextOverdueBoundary(now) }.minOrNull(), now)
            } else overdue
            ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response)
        }

    @PostMapping("/deadlines/evaluate")
    fun evaluate(authentication: Authentication?, @RequestBody request: Map<String, String>): ResponseEntity<Any> =
        roleRequired(authentication, RoleGroups.RelayOperators) { actor ->
            val site = ApiInputPolicy.requiredIdentifier(request["relayPointId"].orEmpty(), "relayPointId")
            if (!access.permits(actor, site)) return@roleRequired ResponseEntity.status(403).build()
            ResponseEntity.ok(service.evaluateDelayed(site, Instant.now(), actor).map { toResponse(it, references) })
        }

    @PostMapping("/{parcelId}/review")
    fun review(authentication: Authentication?, @PathVariable parcelId: String, @RequestBody request: ProblemRequest): ResponseEntity<Any> =
        parcelRequired(authentication, parcelId) { actor ->
            operations.review(ApiInputPolicy.requiredIdentifier(parcelId, "parcelId"), actor, ApiInputPolicy.requiredIdentifier(request.eventId, "eventId"),
                ApiInputPolicy.requiredIdempotencyKey(request.idempotencyKey), ApiInputPolicy.requiredLongText(request.metadata, "metadata")).toResponse(references)
        }

    private fun parcelRequired(authentication: Authentication?, parcelId: String, operation: (Authentication) -> ResponseEntity<Any>): ResponseEntity<Any> =
        roleRequired(authentication, RoleGroups.RelayOperators) { actor ->
            val parcel = service.getParcel(ApiInputPolicy.requiredIdentifier(parcelId, "parcelId"))
                ?: return@roleRequired ResponseEntity.notFound().build()
            if (!access.permits(actor, parcel.relayPointId)) ResponseEntity.status(403).build()
            else operation(actor)
        }

    private fun roleRequired(authentication: Authentication?, roles: Set<RoleCode>, operation: (Authentication) -> ResponseEntity<Any>): ResponseEntity<Any> =
        if (authentication == null) ResponseEntity.status(401).build()
        else if (!authentication.hasAnyRole(roles)) ResponseEntity.status(403).build()
        else operation(authentication)

    private fun riderPickupResponse(operation: () -> Any): ResponseEntity<Any> = try {
        ResponseEntity.ok(operation())
    } catch (failure: RelayRiderPickupException) {
        ResponseEntity.status(failure.status).body(ErrorResponse(failure.code, requireNotNull(failure.message)))
    }

    data class ErrorResponse(val code: String, val message: String)
}

private fun RelayParcelServiceResult.toResponse(references: PublicReferenceRegistry? = null): ResponseEntity<Any> = when (this) {
    is RelayParcelServiceResult.Accepted -> ResponseEntity.ok(
        RelayParcelController.OperationResponse(
            parcel = toResponse(value.parcel, references),
            pickupCode = value.pickupCode?.let { RelayParcelController.PickupCredentialResponse(it.id, it.relayParcelId, it.identityCheckRequired, it.expiresAt, it.usedAt, it.attemptCount) },
            eventId = value.event?.id,
        )
    )
    is RelayParcelServiceResult.Rejected -> ResponseEntity.status(if (rejection.code == "relay_retry_conflict") 409 else 400)
        .body(RelayParcelController.ErrorResponse(rejection.code, rejection.message))
}

private fun toResponse(
    parcel: RelayParcel,
    references: PublicReferenceRegistry? = null,
    riderPickup: RelayRiderPickupView? = null,
    evaluatedAt: Instant = Instant.now(),
) = RelayParcelController.ParcelResponse(
    id = parcel.id,
    publicReference = references.referenceOrNull(PublicReferenceKind.PARCEL, parcel.id),
    orderReference = references.referenceOrNull(PublicReferenceKind.ORDER, parcel.orderId),
    deliveryReference = references.referenceOrNull(PublicReferenceKind.DELIVERY, parcel.deliveryMissionId),
    returnReference = references.referenceOrNull(PublicReferenceKind.RETURN, parcel.returnId),
    relayReference = references.referenceOrNull(PublicReferenceKind.RELAY, parcel.relayPointId),
    lockerReference = references.referenceOrNull(PublicReferenceKind.LOCKER, parcel.lockerId),
    relayPointId = parcel.relayPointId,
    lockerId = parcel.lockerId,
    orderId = parcel.orderId,
    deliveryMissionId = parcel.deliveryMissionId,
    returnId = parcel.returnId,
    category = parcel.category,
    status = parcel.status,
    depositedAt = parcel.depositedAt,
    pickedUpAt = parcel.pickedUpAt,
    collectedAt = parcel.collectedAt,
    createdAt = parcel.createdAt,
    updatedAt = parcel.updatedAt,
    custody = parcel.deadlines(evaluatedAt),
    riderPickup = riderPickup,
    history = parcel.custodyEvents.map { RelayParcelController.CustodyHistoryEntry(it.type, it.createdAt,
        it.metadata.takeIf { _ -> it.type in setOf(RelayCustodyEventType.Review, RelayCustodyEventType.ReturnDropoff, RelayCustodyEventType.Delay) },
        it.id, it.actorUserId, actorReference = references.referenceOrNull(PublicReferenceKind.USER, it.actorUserId)) },
)
