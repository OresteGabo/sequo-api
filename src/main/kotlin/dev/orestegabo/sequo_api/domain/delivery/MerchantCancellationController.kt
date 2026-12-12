package dev.orestegabo.sequo_api.domain.delivery

import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.hasAnyRole
import dev.orestegabo.sequo_api.domain.auth.hasMerchantScope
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

@RestController
@RequestMapping("/api/merchant/sub-orders/{subOrderId}/cancellation")
class MerchantCancellationController(
    private val service: MerchantCancellationService,
) {
    data class MerchantCancellationRequest(
        val merchantId: String,
        val action: MerchantCancellationAction,
        val reason: String,
        val idempotencyKey: String,
    )

    @GetMapping
    fun eligibility(
        authentication: Authentication?,
        @PathVariable subOrderId: String,
        @RequestParam merchantId: String,
    ): ResponseEntity<Any> = scoped(authentication, subOrderId, merchantId, service::eligibility)

    @GetMapping("/history")
    fun history(
        authentication: Authentication?,
        @PathVariable subOrderId: String,
        @RequestParam merchantId: String,
        @RequestParam(required = false) idempotencyKey: String?,
    ): ResponseEntity<Any> = scoped(authentication, subOrderId, merchantId) { part, shop, actor ->
        val key = ApiInputPolicy.optionalIdempotencyKey(idempotencyKey)
        val operations = service.history(part, shop, actor)
        if (key == null) operations else operations.filter { it.idempotencyKey == key }
    }

    @PostMapping
    fun submit(
        authentication: Authentication?,
        @PathVariable subOrderId: String,
        @RequestBody request: MerchantCancellationRequest,
    ): ResponseEntity<Any> = scoped(authentication, subOrderId, request.merchantId) { part, shop, actor ->
        service.submit(part, shop, actor, request.action, request.reason, request.idempotencyKey)
    }

    private fun scoped(
        authentication: Authentication?,
        subOrderId: String,
        merchantId: String,
        operation: (String, String, String) -> Any,
    ): ResponseEntity<Any> {
        if (authentication == null || !authentication.isAuthenticated) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).cacheControl(CacheControl.noStore()).build()
        }
        val shop = ApiInputPolicy.requiredIdentifier(merchantId, "merchantId")
        if (!authentication.hasAnyRole(merchantRoles) || !authentication.hasMerchantScope(shop)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).cacheControl(CacheControl.noStore()).build()
        }
        val part = ApiInputPolicy.requiredIdentifier(subOrderId, "subOrderId")
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(operation(part, shop, authentication.name))
    }

    private companion object {
        val merchantRoles = setOf(RoleCode.MERCHANT_OWNER, RoleCode.MERCHANT_STAFF)
    }
}
