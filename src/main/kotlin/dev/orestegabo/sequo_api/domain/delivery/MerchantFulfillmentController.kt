package dev.orestegabo.sequo_api.domain.delivery

import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.RoleGroups
import dev.orestegabo.sequo_api.domain.auth.hasAnyRole
import dev.orestegabo.sequo_api.domain.auth.hasMerchantScope
import java.time.Instant
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode

@RestController
@RequestMapping("/api/merchant/sub-orders")
class MerchantFulfillmentController(
    private val service: MerchantFulfillmentService,
    private val cancellations: MerchantCancellationService,
    private val handoffs: MerchantHandoffService,
) {
    data class MerchantActionRequest(val merchantId: String)
    data class MarkPackedRequest(val merchantId: String, val packageCount: JsonNode? = null)
    data class RejectRequest(val merchantId: String, val reason: String)
    data class PublishSlaWarningsRequest(val evaluatedAt: Instant = Instant.now(), val limit: Int = 100)
    data class EscalateRequest(val reason: MerchantFulfillmentEscalationReason, val note: String)
    data class ErrorResponse(val code: String, val message: String)

    @PostMapping
    fun create(
        authentication: Authentication?,
        @RequestBody request: CreateMerchantSubOrderCommand,
    ): ResponseEntity<Any> = adminOnly(authentication) {
        ResponseEntity.ok(service.create(request))
    }

    @GetMapping
    fun list(
        authentication: Authentication?,
        @RequestParam merchantId: String,
        @RequestParam(required = false) status: MerchantSubOrderStatus?,
        @RequestParam(defaultValue = "false") history: Boolean = false,
    ): ResponseEntity<Any> = merchantRequired(authentication) { authenticated ->
        val safeMerchantId = ApiInputPolicy.requiredIdentifier(merchantId, "merchantId")
        if (!merchantScopeAllowed(authenticated, safeMerchantId)) {
            return@merchantRequired ResponseEntity.status(403).build()
        }
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
            service.listForMerchant(safeMerchantId, status?.let { setOf(it) }, history),
        )
    }

    @PostMapping("/sla/publish-overdue")
    fun publishOverdueSlaWarnings(
        authentication: Authentication?,
        @RequestBody request: PublishSlaWarningsRequest,
    ): ResponseEntity<Any> = adminOnly(authentication) {
        require(request.limit in 1..500) { "limit must be between 1 and 500." }
        ResponseEntity.ok(service.publishOverdueSlaWarnings(request.evaluatedAt, request.limit))
    }

    @GetMapping("/cancellation-operations")
    fun cancellationOperations(
        authentication: Authentication?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "50") limit: Int,
    ): ResponseEntity<Any> = operationsOnly(authentication) {
        require(page in 0..1000) { "page must be between 0 and 1000." }
        require(limit in 1..100) { "limit must be between 1 and 100." }
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(cancellations.recentOperations(page, limit))
    }

    @GetMapping("/cancellation-operations/{operationId}")
    fun cancellationOperation(
        authentication: Authentication?,
        @PathVariable operationId: String,
    ): ResponseEntity<Any> = operationsOnly(authentication) {
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
            cancellations.operation(ApiInputPolicy.requiredIdentifier(operationId, "operationId")),
        )
    }

    @PostMapping("/cancellation-operations/{operationId}/resolution")
    fun resolveCancellation(
        authentication: Authentication?,
        @PathVariable operationId: String,
        @RequestBody request: MerchantCancellationReviewRequest,
    ): ResponseEntity<Any> = adminOnly(authentication) { actor ->
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
            cancellations.resolve(ApiInputPolicy.requiredIdentifier(operationId, "operationId"), actor.name, request),
        )
    }

    @GetMapping("/{subOrderId}/escalations")
    fun escalations(
        authentication: Authentication?,
        @PathVariable subOrderId: String,
    ): ResponseEntity<Any> = operationsOnly(authentication) {
        ResponseEntity.ok(service.listEscalations(ApiInputPolicy.requiredIdentifier(subOrderId, "subOrderId")))
    }

    @PostMapping("/{subOrderId}/escalations")
    fun escalate(
        authentication: Authentication?,
        @PathVariable subOrderId: String,
        @RequestBody request: EscalateRequest,
    ): ResponseEntity<Any> = adminOnly(authentication) { authenticated ->
        require(request.reason != MerchantFulfillmentEscalationReason.MERCHANT_CANCELLATION_REVIEW) {
            "Cancellation review is recorded by the merchant cancellation operation."
        }
        ResponseEntity.ok(
            service.escalate(
                ApiInputPolicy.requiredIdentifier(subOrderId, "subOrderId"),
                authenticated.name,
                request.reason,
                ApiInputPolicy.requiredShortText(request.note, "note"),
            )
        )
    }

    @GetMapping("/{subOrderId}")
    fun get(
        authentication: Authentication?,
        @PathVariable subOrderId: String,
        @RequestParam(required = false) merchantId: String?,
    ): ResponseEntity<Any> = merchantRequired(authentication) { authenticated ->
        val safeSubOrderId = ApiInputPolicy.requiredIdentifier(subOrderId, "subOrderId")
        val safeMerchantId = ApiInputPolicy.optionalIdentifier(merchantId, "merchantId")
        val subOrder = service.get(safeSubOrderId) ?: return@merchantRequired ResponseEntity.notFound().build()
        readDenial(authenticated, subOrder, safeMerchantId)?.let {
            return@merchantRequired ResponseEntity.status(it).cacheControl(CacheControl.noStore()).build()
        }
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(subOrder)
    }

    @GetMapping("/{subOrderId}/sla")
    fun sla(
        authentication: Authentication?,
        @PathVariable subOrderId: String,
        @RequestParam(required = false) merchantId: String?,
    ): ResponseEntity<Any> = merchantRequired(authentication) { authenticated ->
        val safeSubOrderId = ApiInputPolicy.requiredIdentifier(subOrderId, "subOrderId")
        val safeMerchantId = ApiInputPolicy.optionalIdentifier(merchantId, "merchantId")
        val subOrder = service.get(safeSubOrderId) ?: return@merchantRequired ResponseEntity.notFound().build()
        readDenial(authenticated, subOrder, safeMerchantId)?.let {
            return@merchantRequired ResponseEntity.status(it).cacheControl(CacheControl.noStore()).build()
        }
        service.sla(safeSubOrderId)?.let { ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(it) }
            ?: ResponseEntity.notFound().build()
    }

    @PostMapping("/{subOrderId}/accept")
    fun accept(
        authentication: Authentication?,
        @PathVariable subOrderId: String,
        @RequestBody request: MerchantActionRequest,
    ): ResponseEntity<Any> = merchantRequired(authentication) { authenticated ->
        val safeSubOrderId = ApiInputPolicy.requiredIdentifier(subOrderId, "subOrderId")
        val safeMerchantId = ApiInputPolicy.requiredIdentifier(request.merchantId, "merchantId")
        if (!merchantScopeAllowed(authenticated, safeMerchantId)) {
            return@merchantRequired ResponseEntity.status(403).build()
        }
        service.accept(safeSubOrderId, safeMerchantId).toResponse(decision = true)
    }

    @PostMapping("/{subOrderId}/start-preparation")
    fun startPreparation(
        authentication: Authentication?,
        @PathVariable subOrderId: String,
        @RequestBody request: MerchantActionRequest,
    ): ResponseEntity<Any> = merchantRequired(authentication) { authenticated ->
        val safeSubOrderId = ApiInputPolicy.requiredIdentifier(subOrderId, "subOrderId")
        val safeMerchantId = ApiInputPolicy.requiredIdentifier(request.merchantId, "merchantId")
        if (!merchantScopeAllowed(authenticated, safeMerchantId)) {
            return@merchantRequired ResponseEntity.status(403).build()
        }
        service.startPreparation(safeSubOrderId, safeMerchantId).toResponse()
    }

    @PostMapping("/{subOrderId}/mark-packed")
    fun markPacked(
        authentication: Authentication?,
        @PathVariable subOrderId: String,
        @RequestBody request: MarkPackedRequest,
    ): ResponseEntity<Any> = merchantRequired(authentication) { authenticated ->
        val safeSubOrderId = ApiInputPolicy.requiredIdentifier(subOrderId, "subOrderId")
        val safeMerchantId = ApiInputPolicy.requiredIdentifier(request.merchantId, "merchantId")
        if (!merchantScopeAllowed(authenticated, safeMerchantId)) {
            return@merchantRequired ResponseEntity.status(403).build()
        }
        val packageCount = request.packageCount?.takeIf { it.isIntegralNumber && it.canConvertToInt() }?.intValue()
        if (packageCount == null || packageCount <= 0) {
            return@merchantRequired ResponseEntity.badRequest().cacheControl(CacheControl.noStore())
                .body(ErrorResponse("invalid_merchant_package_count", "A positive whole package count is required."))
        }
        service.markPacked(safeSubOrderId, safeMerchantId, packageCount).toResponse()
    }

    @GetMapping("/{subOrderId}/handoff")
    fun handoffStatus(
        authentication: Authentication?,
        @PathVariable subOrderId: String,
        @RequestParam merchantId: String,
    ): ResponseEntity<Any> = merchantRequired(authentication) { authenticated ->
        val safeSubOrderId = ApiInputPolicy.requiredIdentifier(subOrderId, "subOrderId")
        val safeMerchantId = ApiInputPolicy.requiredIdentifier(merchantId, "merchantId")
        if (!merchantScopeAllowed(authenticated, safeMerchantId)) {
            return@merchantRequired ResponseEntity.status(HttpStatus.FORBIDDEN).cacheControl(CacheControl.noStore()).build()
        }
        when (val result = handoffs.get(safeSubOrderId, safeMerchantId)) {
            is MerchantHandoffLookup.Found -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result.snapshot)
            MerchantHandoffLookup.NotFound -> ResponseEntity.status(HttpStatus.NOT_FOUND).cacheControl(CacheControl.noStore()).build()
            MerchantHandoffLookup.Forbidden -> ResponseEntity.status(HttpStatus.FORBIDDEN).cacheControl(CacheControl.noStore()).build()
        }
    }

    @PostMapping("/{subOrderId}/handoff")
    fun handoff(
        authentication: Authentication?,
        @PathVariable subOrderId: String,
        @RequestBody request: MerchantActionRequest,
    ): ResponseEntity<Any> = merchantRequired(authentication) { authenticated ->
        val safeSubOrderId = ApiInputPolicy.requiredIdentifier(subOrderId, "subOrderId")
        val safeMerchantId = ApiInputPolicy.requiredIdentifier(request.merchantId, "merchantId")
        if (!merchantScopeAllowed(authenticated, safeMerchantId)) {
            return@merchantRequired ResponseEntity.status(403).build()
        }
        when (val result = service.confirmCourierHandoff(safeSubOrderId, safeMerchantId)) {
            is MerchantFulfillmentServiceResult.Success -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result.subOrder)
            is MerchantFulfillmentServiceResult.Rejected -> {
                val status = when (result.code) {
                    "merchant_scope_mismatch" -> HttpStatus.FORBIDDEN
                    "merchant_sub_order_not_found" -> HttpStatus.NOT_FOUND
                    else -> HttpStatus.CONFLICT
                }
                ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(ErrorResponse(result.code, result.message))
            }
        }
    }

    @PostMapping("/{subOrderId}/reject")
    fun reject(
        authentication: Authentication?,
        @PathVariable subOrderId: String,
        @RequestBody request: RejectRequest,
    ): ResponseEntity<Any> = merchantRequired(authentication) { authenticated ->
        val safeSubOrderId = ApiInputPolicy.requiredIdentifier(subOrderId, "subOrderId")
        val safeMerchantId = ApiInputPolicy.requiredIdentifier(request.merchantId, "merchantId")
        if (!merchantScopeAllowed(authenticated, safeMerchantId)) {
            return@merchantRequired ResponseEntity.status(403).build()
        }
        service.reject(
            safeSubOrderId,
            safeMerchantId,
            ApiInputPolicy.requiredShortText(request.reason, "reason"),
            actorUserId = authenticated.name,
        ).toResponse(decision = true)
    }

    private fun adminOnly(
        authentication: Authentication?,
        operation: (Authentication) -> ResponseEntity<Any>,
    ): ResponseEntity<Any> =
        authenticated(authentication, RoleGroups.AdminOnly, operation)

    private fun operationsOnly(
        authentication: Authentication?,
        operation: (Authentication) -> ResponseEntity<Any>,
    ): ResponseEntity<Any> =
        authenticated(authentication, RoleGroups.AdminReaders, operation)

    private fun merchantRequired(
        authentication: Authentication?,
        operation: (Authentication) -> ResponseEntity<Any>,
    ): ResponseEntity<Any> =
        authenticated(authentication, RoleGroups.MerchantOperators, operation)

    private fun merchantScopeAllowed(authentication: Authentication, merchantId: String): Boolean =
        authentication.hasAnyRole(RoleGroups.AdminOnly) || authentication.hasMerchantScope(merchantId)

    private fun readDenial(
        authentication: Authentication,
        subOrder: MerchantSubOrderSnapshot,
        requestedMerchantId: String?,
    ): HttpStatus? = when {
        authentication.hasAnyRole(RoleGroups.AdminOnly) -> null
        requestedMerchantId != null && requestedMerchantId != subOrder.merchantId -> HttpStatus.FORBIDDEN
        !merchantScopeAllowed(authentication, subOrder.merchantId) -> HttpStatus.FORBIDDEN
        !merchantCanReadPayment(subOrder.orderPaymentStatus, subOrder.status, history = true) -> HttpStatus.NOT_FOUND
        else -> null
    }

    private fun authenticated(
        authentication: Authentication?,
        roles: Set<RoleCode>,
        operation: (Authentication) -> ResponseEntity<Any>,
    ): ResponseEntity<Any> =
        if (authentication == null) {
            ResponseEntity.status(401).build()
        } else if (!authentication.hasAnyRole(roles)) {
            ResponseEntity.status(403).build()
        } else operation(authentication)
}

private fun MerchantFulfillmentServiceResult.toResponse(decision: Boolean = false): ResponseEntity<Any> =
    when (this) {
        is MerchantFulfillmentServiceResult.Success -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(subOrder)
        is MerchantFulfillmentServiceResult.Rejected -> {
            val status = when {
                !decision -> HttpStatus.BAD_REQUEST
                code == "merchant_scope_mismatch" -> HttpStatus.FORBIDDEN
                code == "merchant_sub_order_not_found" -> HttpStatus.NOT_FOUND
                code == "merchant_response_conflict" -> HttpStatus.CONFLICT
                else -> HttpStatus.BAD_REQUEST
            }
            ResponseEntity.status(status).cacheControl(CacheControl.noStore())
                .body(MerchantFulfillmentController.ErrorResponse(code, message))
        }
    }
