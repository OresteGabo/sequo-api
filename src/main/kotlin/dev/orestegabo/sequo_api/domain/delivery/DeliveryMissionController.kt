package dev.orestegabo.sequo_api.domain.delivery

import dev.orestegabo.sequo_api.api.ApiInputException
import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.api.requireApiInput
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.RoleGroups
import dev.orestegabo.sequo_api.domain.auth.hasAnyRole
import dev.orestegabo.sequo_api.domain.auth.hasRole
import dev.orestegabo.sequo_api.domain.order.OrderDeliveryLifecycleService
import java.time.Duration
import java.time.Instant
import org.springframework.http.CacheControl
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.transaction.annotation.Transactional
import org.springframework.security.core.Authentication
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RequestPart
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.multipart.MultipartFile

@RestController
@RequestMapping("/api/delivery/missions")
class DeliveryMissionController(
    private val service: DeliveryMissionService,
    private val pinService: DeliveryPinService,
    private val dispatchService: DeliveryReadinessDispatchService,
    private val orderLifecycle: OrderDeliveryLifecycleService,
    private val courierAvailability: CourierAvailabilityService,
    private val relayFulfillment: dev.orestegabo.sequo_api.domain.relay.RelayFulfillmentService,
    private val relayPickup: dev.orestegabo.sequo_api.domain.relay.RelayPickupOperations,
    private val assignments: GuardedDeliveryAssignmentService,
    private val administrativeAudit: DeliveryAdminAudit,
    private val directProof: DirectDeliveryProofService,
) {
    data class AssignCourierRequest(val courierId: String, val reason: String? = null, val idempotencyKey: String? = null)
    data class ProofRequest(
        val proofMetadata: String? = null,
        val deliveryPin: String? = null,
        val idempotencyKey: String? = null,
        val relayPointId: String? = null,
        val lockerCode: String? = null,
        val expectedAssignmentAt: Instant? = null,
    )
    data class RelayReleaseRequest(val pickupCodeValidated: Boolean, val identityValidated: Boolean, val proofMetadata: String? = null, val idempotencyKey: String? = null)
    data class ProblemRequest(val reason: String, val idempotencyKey: String? = null)
    data class CreateDeliveryPinRequest(val rawPin: String, val expiresAt: Instant)
    data class PauseCourierRequest(
        val courierId: String,
        val reason: String,
        val pausedUntil: Instant? = null,
        val idempotencyKey: String? = null,
    )
    data class UnpauseCourierRequest(val courierId: String, val reason: String? = null, val idempotencyKey: String? = null)
    data class ResolveProblemRequest(
        val action: DeliveryProblemResolutionAction,
        val reason: String,
        val replacementCourierId: String? = null,
    )
    data class ExpireStaleMissionsRequest(
        val evaluatedAt: Instant = Instant.now(),
        val offerTimeoutMinutes: Long = 20,
        val pickupTimeoutMinutes: Long = 45,
        val limit: Int = 100,
    )
    data class ErrorResponse(val code: String, val message: String)

    @PostMapping
    fun create(
        authentication: Authentication?,
        @RequestBody request: CreateDeliveryMissionCommand,
    ): ResponseEntity<Any> = adminOnly(authentication) {
        ResponseEntity.ok(service.createManually(request.validatedManualMission()))
    }

    @PostMapping("/dispatch-ready")
    fun dispatchReady(
        authentication: Authentication?,
        @RequestParam(defaultValue = "50") limit: Int,
    ): ResponseEntity<Any> = adminOnly(authentication) {
        ResponseEntity.ok(dispatchService.dispatchReadySubOrders(limit))
    }

    @PostMapping("/expire-stale")
    fun expireStale(
        authentication: Authentication?,
        @RequestBody request: ExpireStaleMissionsRequest,
    ): ResponseEntity<Any> = adminOnly(authentication) {
        val maxTimeoutMinutes = Duration.ofDays(30).toMinutes()
        requireApiInput(request.offerTimeoutMinutes in 1..maxTimeoutMinutes && request.pickupTimeoutMinutes in 1..maxTimeoutMinutes) {
            "Offer and pickup timeouts must be between one minute and 30 days."
        }
        ResponseEntity.ok(
            service.expireStaleMissions(
                evaluatedAt = ApiInputPolicy.evaluationTime(request.evaluatedAt),
                offerTimeout = Duration.ofMinutes(request.offerTimeoutMinutes),
                pickupTimeout = Duration.ofMinutes(request.pickupTimeoutMinutes),
                limit = request.limit,
            )
        )
    }

    @PostMapping("/couriers/pause")
    fun pauseCourier(
        authentication: Authentication?,
        @RequestBody request: PauseCourierRequest,
    ): ResponseEntity<Any> = adminOnly(authentication) { authenticated ->
        ResponseEntity.ok(
            assignments.pause(
                courierId = request.courierId,
                actor = authenticated.name,
                reason = request.reason,
                pausedUntil = request.pausedUntil,
                key = request.idempotencyKey,
            )
        )
    }

    @PostMapping("/couriers/unpause")
    fun unpauseCourier(
        authentication: Authentication?,
        @RequestBody request: UnpauseCourierRequest,
    ): ResponseEntity<Any> = adminOnly(authentication) { authenticated ->
        ResponseEntity.ok(assignments.unpause(request.courierId, authenticated.name, request.reason, request.idempotencyKey))
    }

    @GetMapping("/couriers/{courierId}/availability")
    fun getCourierAvailability(
        authentication: Authentication?,
        @PathVariable courierId: String,
    ): ResponseEntity<Any> = adminOnly(authentication) {
        ResponseEntity.ok(courierAvailability.get(courierId))
    }

    @GetMapping
    fun list(
        authentication: Authentication?,
        @AuthenticationPrincipal userId: String?,
        @RequestParam(required = false) courierId: String?,
        @RequestParam(required = false) status: DeliveryMissionRecordStatus?,
    ): ResponseEntity<Any> = missionReadRequired(authentication, userId, courierId) { visibleCourierId ->
        val statuses = status?.let { setOf(it) } ?: DeliveryMissionService.activeOperationalStatuses
        val missions = if (visibleCourierId == null) {
            service.listOperational(statuses)
        } else {
            service.listForCourier(visibleCourierId, statuses)
        }
        val actor = requireNotNull(authentication)
        val visible = if (!actor.hasAnyRole(RoleGroups.AdminReaders)) {
            missions.filter { service.canReadAsRider(it, userId ?: actor.name) }
                .map { service.riderReadSnapshot(it, summary = true) }
        } else missions
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(visible)
    }

    @GetMapping("/{missionId}")
    fun get(
        authentication: Authentication?,
        @AuthenticationPrincipal userId: String?,
        @PathVariable missionId: String,
    ): ResponseEntity<Any> = missionReadRequired(authentication, userId) {
        val actor = requireNotNull(authentication)
        val adminRead = actor.hasAnyRole(RoleGroups.AdminReaders)
        val mission = (
            if (adminRead) service.adminDetail(missionId, includeIncidentPhotoEvidence = actor.hasAnyRole(RoleGroups.AdminOnly))
            else service.get(missionId)
        )
            ?: return@missionReadRequired ResponseEntity.notFound().build()
        if (!canReadMission(actor, userId ?: actor.name, mission)) {
            return@missionReadRequired ResponseEntity.status(403).build()
        }
        val visible = if (adminRead) mission else service.riderReadSnapshot(mission, summary = false)
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(visible)
    }

    @GetMapping("/{missionId}/incident-photo/{photoId}")
    fun incidentPhoto(
        authentication: Authentication?,
        @PathVariable missionId: String,
        @PathVariable photoId: String,
    ): ResponseEntity<Any> = adminOnly(authentication) {
        val photo = service.adminIncidentPhoto(missionId, photoId)
            ?: return@adminOnly ResponseEntity.notFound().build()
        ResponseEntity.ok()
            .cacheControl(CacheControl.noStore())
            .contentType(MediaType.IMAGE_JPEG)
            .contentLength(photo.byteSize.toLong())
            .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.inline().filename("incident-photo.jpg").build().toString())
            .header("X-Content-Type-Options", "nosniff")
            .body(photo.bytes as Any)
    }

    @PostMapping("/{missionId}/assign")
    fun assign(
        authentication: Authentication?,
        @PathVariable missionId: String,
        @RequestBody request: AssignCourierRequest,
    ): ResponseEntity<Any> = adminOnly(authentication) { actor ->
        assignments.assign(missionId, request.courierId, actor.name, request.reason, request.idempotencyKey).toResponse()
    }

    @PostMapping("/{missionId}/reassign")
    fun reassign(
        authentication: Authentication?,
        @PathVariable missionId: String,
        @RequestBody request: AssignCourierRequest,
    ): ResponseEntity<Any> = adminOnly(authentication) { actor ->
        assignments.assign(missionId, request.courierId, actor.name, request.reason, request.idempotencyKey, reassign = true).toResponse()
    }

    @PostMapping("/{missionId}/offer")
    fun offer(
        authentication: Authentication?,
        @PathVariable missionId: String,
        @RequestBody(required = false) request: DeliveryAdminReasonRequest? = null,
    ): ResponseEntity<Any> = adminOnly(authentication) { authenticated ->
        assignments.offer(missionId, authenticated.name, request?.reason, request?.idempotencyKey).toResponse()
    }

    @GetMapping("/{missionId}/admin-actions")
    fun administrativeHistory(authentication: Authentication?, @PathVariable missionId: String): ResponseEntity<Any> = adminOnly(authentication) {
        ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore()).body(administrativeAudit.history("DELIVERY_MISSION", missionId))
    }

    @GetMapping("/couriers/{courierId}/admin-actions")
    fun courierAdministrativeHistory(authentication: Authentication?, @PathVariable courierId: String): ResponseEntity<Any> = adminOnly(authentication) {
        ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore()).body(administrativeAudit.history("COURIER_AVAILABILITY", courierId))
    }

    @Transactional
    @PostMapping("/{missionId}/delivery-pin")
    fun createDeliveryPin(
        authentication: Authentication?,
        @PathVariable missionId: String,
        @RequestBody request: CreateDeliveryPinRequest,
    ): ResponseEntity<Any> = adminOnly(authentication) {
        val mission = service.lockMissionForCustomerProof(missionId) ?: return@adminOnly ResponseEntity.notFound().build()
        if (mission.destinationType != DeliveryMissionRecordDestination.CUSTOMER_ADDRESS) {
            return@adminOnly ResponseEntity.badRequest().body(
                ErrorResponse(
                    code = "pin_not_allowed_for_destination",
                    message = "Delivery PINs are only created for direct customer-address missions.",
                )
            )
        }
        if (mission.deliveredAt != null || mission.status == DeliveryMissionRecordStatus.DELIVERED_TO_CUSTOMER ||
            mission.status == DeliveryMissionRecordStatus.CANCELLED
        ) return@adminOnly ResponseEntity.status(409).body(
            ErrorResponse("delivery_pin_not_available", "This mission cannot receive a new delivery PIN.")
        )
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
            pinService.create(
                CreateDeliveryPinCommand(
                    deliveryMissionId = missionId,
                    rawPin = request.rawPin,
                    expiresAt = request.expiresAt,
                )
            )
        )
    }

    @PostMapping("/{missionId}/cancel")
    fun cancel(
        authentication: Authentication?,
        @PathVariable missionId: String,
        @RequestBody request: ProblemRequest,
    ): ResponseEntity<Any> = adminOnly(authentication) { authenticated ->
        service.cancel(missionId, authenticated.name, request.reason).toResponse()
    }

    @PostMapping("/{missionId}/force-problem")
    fun forceProblem(
        authentication: Authentication?,
        @PathVariable missionId: String,
        @RequestBody request: ProblemRequest,
    ): ResponseEntity<Any> = adminOnly(authentication) { authenticated ->
        service.forceProblem(missionId, authenticated.name, request.reason).toResponse()
    }

    @PostMapping("/{missionId}/resolve-problem")
    fun resolveProblem(
        authentication: Authentication?,
        @PathVariable missionId: String,
        @RequestBody request: ResolveProblemRequest,
    ): ResponseEntity<Any> = adminOnly(authentication) { authenticated ->
        assignments.resolve(
            missionId = missionId,
            actor = authenticated.name,
            action = request.action,
            reason = request.reason,
            replacement = request.replacementCourierId,
        ).toResponse()
    }

    @GetMapping("/{missionId}/problem-resolutions")
    fun problemResolutions(
        authentication: Authentication?,
        @PathVariable missionId: String,
    ): ResponseEntity<Any> = adminOnly(authentication) {
        ResponseEntity.ok(service.listProblemResolutions(missionId))
    }

    @PostMapping("/{missionId}/accept")
    fun accept(
        authentication: Authentication?,
        @AuthenticationPrincipal userId: String?,
        @PathVariable missionId: String,
    ): ResponseEntity<Any> = roleActorRequired(authentication, userId, setOf(RoleCode.COURIER)) {
        service.acceptForCourier(missionId, it, allowOpenOffer = false).toResponse()
    }

    @PostMapping("/{missionId}/pickup")
    fun pickup(
        authentication: Authentication?,
        @AuthenticationPrincipal userId: String?,
        @PathVariable missionId: String,
        @RequestBody request: ProofRequest,
    ): ResponseEntity<Any> = roleActorRequired(authentication, userId, setOf(RoleCode.COURIER)) {
        service.transitionIdempotent(
            missionId = missionId,
            actorId = it,
            event = DeliveryMissionEvent.CourierPicksUpFromSeller,
            idempotencyKey = request.idempotencyKey,
            proof = request.proofMetadata,
            expectedAssignmentAt = request.expectedAssignmentAt,
        ).toResponse()
    }

    @PostMapping("/{missionId}/deliver")
    fun deliver(
        authentication: Authentication?,
        @AuthenticationPrincipal userId: String?,
        @PathVariable missionId: String,
        @RequestBody request: ProofRequest,
    ): ResponseEntity<Any> = roleActorRequired(authentication, userId, setOf(RoleCode.COURIER)) {
        directProof.complete(missionId, it, request.deliveryPin, request.proofMetadata, request.idempotencyKey).toResponse()
    }

    @PostMapping("/{missionId}/relay-deposit")
    fun relayDeposit(
        authentication: Authentication?,
        @AuthenticationPrincipal userId: String?,
        @PathVariable missionId: String,
        @RequestBody request: ProofRequest,
    ): ResponseEntity<Any> = roleActorRequired(authentication, userId, setOf(RoleCode.COURIER)) {
        relayFulfillment.deposit(missionId, it, request.relayPointId, request.lockerCode, request.proofMetadata, request.idempotencyKey).toResponse()
    }

    @PostMapping("/{missionId}/relay-release")
    fun relayRelease(
        authentication: Authentication?,
        @AuthenticationPrincipal userId: String?,
        @PathVariable missionId: String,
        @RequestBody request: RelayReleaseRequest,
    ): ResponseEntity<Any> = roleActorRequired(authentication, userId, RoleGroups.RelayOperators) {
        relayPickup.mutateMissionAsCurrentOperator(missionId, requireNotNull(authentication), requiresCustomerHandoff = true) {
            service.transitionIdempotent(
                missionId = missionId,
                actorId = it,
                event = DeliveryMissionEvent.RelayReleasesToCustomer,
                idempotencyKey = request.idempotencyKey,
                proof = request.proofMetadata,
                relayPickupValidated = request.pickupCodeValidated,
                identityValidated = request.identityValidated,
            ).markOrderDelivered(actorUserId = it).toResponse()
        }
    }

    @PostMapping("/{missionId}/problem")
    fun reportProblem(
        authentication: Authentication?,
        @AuthenticationPrincipal userId: String?,
        @PathVariable missionId: String,
        @RequestBody request: ProblemRequest,
    ): ResponseEntity<Any> = roleActorRequired(authentication, userId, RoleGroups.DeliveryProblemReporters) {
        val actor = requireNotNull(authentication)
        val isAdmin = actor.hasAnyRole(RoleGroups.AdminOnly)
        val report = {
            if (actor.hasRole(RoleCode.COURIER) && !isAdmin) {
                service.reportRiderProblem(
                    missionId, it, RiderDeliveryIncidentRequest(reason = request.reason, idempotencyKey = request.idempotencyKey),
                ).toResponse()
            } else {
                service.transitionIdempotent(
                    missionId = missionId,
                    actorId = it,
                    event = DeliveryMissionEvent.ReportProblem,
                    idempotencyKey = request.idempotencyKey,
                    problemReason = request.reason,
                ).toResponse()
            }
        }
        if (actor.hasRole(RoleCode.RELAY_PARTNER) && !isAdmin)
            relayPickup.mutateMissionAsCurrentOperator(missionId, actor, action = report)
        else report()
    }

    private fun adminOnly(authentication: Authentication?, operation: (Authentication) -> ResponseEntity<Any>): ResponseEntity<Any> =
        if (authentication == null) ResponseEntity.status(401).build()
        else if (!authentication.hasAnyRole(RoleGroups.AdminOnly)) ResponseEntity.status(403).build()
        else operation(authentication)

    private fun roleActorRequired(
        authentication: Authentication?,
        userId: String?,
        roles: Set<RoleCode>,
        operation: (String) -> ResponseEntity<Any>,
    ): ResponseEntity<Any> =
        if (authentication == null) ResponseEntity.status(401).build()
        else if (!authentication.hasAnyRole(roles)) ResponseEntity.status(403).build()
        else operation(userId ?: authentication.name)

    private fun missionReadRequired(
        authentication: Authentication?,
        userId: String?,
        requestedCourierId: String? = null,
        operation: (String?) -> ResponseEntity<Any>,
    ): ResponseEntity<Any> {
        if (authentication == null) return ResponseEntity.status(401).build()
        if (!authentication.hasAnyRole(RoleGroups.DeliveryMissionReaders)) return ResponseEntity.status(403).build()
        val actorId = userId ?: authentication.name
        return if (authentication.hasRole(RoleCode.COURIER) && !authentication.hasAnyRole(RoleGroups.AdminReaders)) {
            val courierId = service.courierIdForActor(actorId) ?: return ResponseEntity.status(403).build()
            val visibleCourierId = requestedCourierId ?: courierId
            if (visibleCourierId != courierId && visibleCourierId != actorId) {
                ResponseEntity.status(403).build()
            } else {
                operation(courierId)
            }
        } else {
            operation(requestedCourierId)
        }
    }

    private fun canReadMission(
        authentication: Authentication,
        actorId: String,
        mission: DeliveryMissionSnapshot,
    ): Boolean =
        authentication.hasAnyRole(RoleGroups.AdminReaders) ||
            (authentication.hasRole(RoleCode.COURIER) && mission.courierId != null && service.canReadAsRider(mission, actorId))

    private fun DeliveryMissionServiceResult.markOrderDelivered(actorUserId: String): DeliveryMissionServiceResult {
        if (this is DeliveryMissionServiceResult.Success) {
            orderLifecycle.markDeliveredFromMission(mission, actorUserId)
        }
        return this
    }
}

@RestController
@RequestMapping("/api/rider/missions")
class RiderMissionController(
    private val service: DeliveryMissionService,
    private val relayFulfillment: dev.orestegabo.sequo_api.domain.relay.RelayFulfillmentService,
    private val directProof: DirectDeliveryProofService,
) {
    data class RiderAcceptRequest(val offerAttempt: Long? = null)
    data class RiderDeclineRequest(val offerAttempt: Long)
    data class RiderReleaseRequest(val reason: String? = null, val assignmentAttempt: Long? = null)
    data class RiderAvailabilityRequest(val availableForOffers: Boolean? = null)

    data class RiderActionRequest(
        val proofMetadata: String? = null,
        val deliveryPin: String? = null,
        val reason: String? = null,
        val idempotencyKey: String? = null,
        val relayPointId: String? = null,
        val lockerCode: String? = null,
        val receivedPackageCount: Int? = null,
        val expectedAssignmentAt: Instant? = null,
    )

    @GetMapping
    fun list(
        authentication: Authentication?,
        @AuthenticationPrincipal userId: String?,
        @RequestParam(defaultValue = "false") summary: Boolean = false,
    ): ResponseEntity<Any> = riderOnly(authentication, userId) { riderId ->
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.listForRider(riderId, summary))
    }

    @GetMapping("/availability")
    fun availability(
        authentication: Authentication?,
        @AuthenticationPrincipal userId: String?,
    ): ResponseEntity<Any> = riderOnly(authentication, userId) { riderId ->
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.riderWorkAvailability(riderId))
    }

    @PutMapping("/availability")
    fun updateAvailability(
        authentication: Authentication?,
        @AuthenticationPrincipal userId: String?,
        @RequestBody request: RiderAvailabilityRequest,
    ): ResponseEntity<Any> = riderOnly(authentication, userId) { riderId ->
        val available = request.availableForOffers ?: throw ApiInputException("availableForOffers must be a boolean.")
        ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(service.updateRiderWorkAvailability(riderId, available))
    }

    @GetMapping("/{missionId}")
    fun get(
        authentication: Authentication?,
        @AuthenticationPrincipal userId: String?,
        @PathVariable missionId: String,
    ): ResponseEntity<Any> = riderOnly(authentication, userId) { riderId ->
        val mission = service.get(missionId) ?: return@riderOnly ResponseEntity.notFound().build()
        if (!service.canReadAsRider(mission, riderId)) {
            return@riderOnly ResponseEntity.status(403).build()
        }
        ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(service.riderRoute(mission, riderId, includePickupContact = true, includeOfferMap = true))
    }

    @PostMapping("/{missionId}/accept")
    fun accept(
        authentication: Authentication?,
        @AuthenticationPrincipal userId: String?,
        @PathVariable missionId: String,
        @RequestBody(required = false) request: RiderAcceptRequest? = null,
    ): ResponseEntity<Any> = riderOnly(authentication, userId) { riderId ->
        val attempt = request?.offerAttempt
        requireApiInput(attempt == null || attempt > 0) { "offerAttempt must be positive." }
        when (val result = service.acceptForCourier(missionId, riderId, expectedOfferAttempt = attempt)) {
            is DeliveryMissionServiceResult.Rejected -> {
                if (result.code in setOf("offer_unavailable", "offer_expired", "courier_pickup_zone_disabled")) {
                    ResponseEntity.status(409).body(DeliveryMissionController.ErrorResponse(result.code, result.message))
                } else result.toResponse()
            }
            is DeliveryMissionServiceResult.Success -> result.toResponse()
        }
    }

    @PostMapping("/{missionId}/decline")
    fun decline(
        authentication: Authentication?,
        @AuthenticationPrincipal userId: String?,
        @PathVariable missionId: String,
        @RequestBody request: RiderDeclineRequest,
    ): ResponseEntity<Any> = riderOnly(authentication, userId) { riderId ->
        if (service.declineForCourier(missionId, riderId, request.offerAttempt)) {
            ResponseEntity.noContent().build()
        } else {
            ResponseEntity.status(409).body(DeliveryMissionController.ErrorResponse("offer_unavailable", "This offer is no longer available."))
        }
    }

    @PostMapping("/{missionId}/cancel")
    fun cancel(
        authentication: Authentication?,
        @AuthenticationPrincipal userId: String?,
        @PathVariable missionId: String,
        @RequestBody request: RiderReleaseRequest,
    ): ResponseEntity<Any> = riderOnly(authentication, userId) { riderId ->
        val reason = requireNotNull(request.reason) { "reason is required." }
        val attempt = requireNotNull(request.assignmentAttempt) { "assignmentAttempt is required." }
        if (service.releaseForRider(missionId, riderId, attempt, reason)) {
            ResponseEntity.noContent().build()
        } else {
            ResponseEntity.status(409).body(
                DeliveryMissionController.ErrorResponse("release_unavailable", "This assignment cannot be released.")
            )
        }
    }

    @GetMapping("/{missionId}/cancel")
    fun cancellationReceipt(
        authentication: Authentication?,
        @AuthenticationPrincipal userId: String?,
        @PathVariable missionId: String,
        @RequestParam assignmentAttempt: Long,
    ): ResponseEntity<Any> = riderOnly(authentication, userId) { riderId ->
        val status = if (service.hasRiderReleaseReceipt(missionId, riderId, assignmentAttempt)) 204 else 404
        ResponseEntity.status(status).cacheControl(CacheControl.noStore()).build()
    }

    @PostMapping("/{missionId}/pickup/start")
    fun startPickup(
        authentication: Authentication?,
        @AuthenticationPrincipal userId: String?,
        @PathVariable missionId: String,
    ): ResponseEntity<Any> = riderOnly(authentication, userId) { riderId ->
        requireRiderMissionState(missionId, riderId, setOf(DeliveryMissionRecordStatus.ACCEPTED_BY_COURIER))
    }

    @PostMapping("/{missionId}/pickup/complete")
    fun completePickup(
        authentication: Authentication?,
        @AuthenticationPrincipal userId: String?,
        @PathVariable missionId: String,
        @RequestBody request: RiderActionRequest,
    ): ResponseEntity<Any> = riderOnly(authentication, userId) { riderId ->
        service.transitionIdempotent(
            missionId = missionId,
            actorId = riderId,
            event = DeliveryMissionEvent.CourierPicksUpFromSeller,
            idempotencyKey = request.idempotencyKey,
            proof = request.proofMetadata,
            receivedPackageCount = request.receivedPackageCount,
            expectedAssignmentAt = request.expectedAssignmentAt,
        ).toResponse()
    }

    @PostMapping("/{missionId}/delivery/start")
    fun startDelivery(
        authentication: Authentication?,
        @AuthenticationPrincipal userId: String?,
        @PathVariable missionId: String,
    ): ResponseEntity<Any> = riderOnly(authentication, userId) { riderId ->
        requireRiderMissionState(missionId, riderId, setOf(DeliveryMissionRecordStatus.PICKED_UP_FROM_SELLER))
    }

    @PostMapping("/{missionId}/delivery/complete")
    fun completeDelivery(
        authentication: Authentication?,
        @AuthenticationPrincipal userId: String?,
        @PathVariable missionId: String,
        @RequestBody request: RiderActionRequest,
    ): ResponseEntity<Any> = riderOnly(authentication, userId) { riderId ->
        directProof.complete(missionId, riderId, request.deliveryPin, request.proofMetadata, request.idempotencyKey).toResponse()
    }

    @PostMapping("/{missionId}/relay-deposit")
    fun relayDeposit(
        authentication: Authentication?,
        @AuthenticationPrincipal userId: String?,
        @PathVariable missionId: String,
        @RequestBody request: RiderActionRequest,
    ): ResponseEntity<Any> = riderOnly(authentication, userId) { riderId ->
        relayFulfillment.deposit(missionId, riderId, request.relayPointId, request.lockerCode, request.proofMetadata, request.idempotencyKey).toResponse()
    }

    @PostMapping(value = ["/{missionId}/problem"], consumes = ["!multipart/form-data"])
    fun reportProblem(
        authentication: Authentication?,
        @AuthenticationPrincipal userId: String?,
        @PathVariable missionId: String,
        @RequestBody request: RiderDeliveryIncidentRequest,
    ): ResponseEntity<Any> = riderOnly(authentication, userId) { riderId ->
        service.reportRiderProblem(missionId, riderId, request).toResponse()
    }

    @PostMapping(value = ["/{missionId}/problem"], consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    fun reportProblemWithPhoto(
        authentication: Authentication?,
        @AuthenticationPrincipal userId: String?,
        @PathVariable missionId: String,
        @RequestPart("report") request: RiderDeliveryIncidentRequest,
        @RequestParam evidenceSource: String,
        @RequestParam("photo") photos: List<MultipartFile>,
    ): ResponseEntity<Any> = riderOnly(authentication, userId) { riderId ->
        service.reportRiderProblemWithPhoto(missionId, riderId, request, photos, evidenceSource).toResponse()
    }

    @GetMapping("/{missionId}/problem")
    fun problemReceipt(
        authentication: Authentication?,
        @AuthenticationPrincipal userId: String?,
        @PathVariable missionId: String,
        @RequestParam(required = false) idempotencyKey: String?,
    ): ResponseEntity<Any> = riderOnly(authentication, userId) { riderId ->
        val receipt = service.riderIncidentReceipt(missionId, riderId, idempotencyKey)
            ?: return@riderOnly ResponseEntity.notFound().build()
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(receipt)
    }

    private fun riderOnly(
        authentication: Authentication?,
        userId: String?,
        operation: (String) -> ResponseEntity<Any>,
    ): ResponseEntity<Any> =
        if (authentication == null) ResponseEntity.status(401).build()
        else if (!authentication.hasRole(RoleCode.COURIER)) ResponseEntity.status(403).build()
        else operation(userId ?: authentication.name)

    private fun requireRiderMissionState(
        missionId: String,
        riderId: String,
        allowedStatuses: Set<DeliveryMissionRecordStatus>,
    ): ResponseEntity<Any> {
        val mission = service.get(missionId) ?: return ResponseEntity.notFound().build()
        if (mission.courierId == null || mission.courierId != service.courierIdForActor(riderId)) return ResponseEntity.status(403).build()
        if (mission.status !in allowedStatuses) {
            return DeliveryMissionServiceResult.Rejected(
                code = "invalid_mission_state",
                message = "Mission is not ready for this rider action.",
            ).toResponse()
        }
        return ResponseEntity.ok(mission)
    }
}

private fun CreateDeliveryMissionCommand.validatedManualMission(): CreateDeliveryMissionCommand = copy(
    deliveryCode = ApiInputPolicy.requiredShortText(deliveryCode, "deliveryCode", 64),
    orderId = ApiInputPolicy.requiredIdentifier(orderId, "orderId"),
    merchantSubOrderId = merchantSubOrderId?.let { ApiInputPolicy.requiredIdentifier(it, "merchantSubOrderId") },
    assignmentReason = ApiInputPolicy.optionalLongText(assignmentReason, "assignmentReason", 1_000),
    relayDestination = relayDestination?.let { destination ->
        requireApiInput(destination.latitude in -90.0..90.0 && destination.longitude in -180.0..180.0) {
            "Invalid relay coordinates."
        }
        destination.copy(
            id = ApiInputPolicy.requiredIdentifier(destination.id, "relayPointId"),
            name = ApiInputPolicy.requiredShortText(destination.name, "relayName", 120),
            city = ApiInputPolicy.optionalShortText(destination.city, "city", 128),
            neighborhood = ApiInputPolicy.optionalShortText(destination.neighborhood, "neighborhood", 128),
            landmark = ApiInputPolicy.optionalShortText(destination.landmark, "landmark", 500),
        )
    },
    deliveryOption = deliveryOption?.let { option ->
        requireApiInput(option.etaMinMinutes >= 0 && option.etaMaxMinutes >= option.etaMinMinutes && option.deliveryFeeCfa >= 0) {
            "Invalid delivery option time or fee."
        }
        val pricing = option.scheduledPricing?.let { pricing ->
            requireApiInput(pricing.distanceBaseFeeCfa >= 0 && pricing.distanceFeeCfa >= 0 && pricing.weightFeeCfa >= 0 &&
                pricing.standardWeightGrams >= 0 && pricing.chargedWeightGrams >= 0 && pricing.specialItems.size <= 100) {
                "Invalid scheduled delivery pricing."
            }
            pricing.copy(specialItems = pricing.specialItems.map { item ->
                requireApiInput(item.quantity > 0 && item.unitFeeCfa >= 0) { "Invalid scheduled delivery item." }
                item.copy(cartItemId = ApiInputPolicy.requiredIdentifier(item.cartItemId, "cartItemId"),
                    productId = ApiInputPolicy.requiredIdentifier(item.productId, "productId"))
            })
        }
        option.copy(zoneId = ApiInputPolicy.requiredIdentifier(option.zoneId, "zoneId"), scheduledPricing = pricing)
    },
)

private fun DeliveryMissionServiceResult.toResponse(): ResponseEntity<Any> =
    when (this) {
        is DeliveryMissionServiceResult.Success -> ResponseEntity.ok(mission)
        is DeliveryMissionServiceResult.Rejected -> ResponseEntity.badRequest().body(DeliveryMissionController.ErrorResponse(code, message))
    }
