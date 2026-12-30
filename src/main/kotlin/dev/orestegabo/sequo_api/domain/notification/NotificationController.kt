package dev.orestegabo.sequo_api.domain.notification

import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.hasAnyRole
import dev.orestegabo.sequo_api.domain.auth.hasRole
import dev.orestegabo.sequo_api.domain.auth.merchantScopeIds
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException

@RestController
@RequestMapping("/api/notifications/inbox")
class NotificationController(
    private val readService: NotificationReadService,
) {
    @GetMapping
    fun listInbox(
        authentication: Authentication?,
        @RequestParam(defaultValue = "false") includeArchived: Boolean,
        @RequestParam(defaultValue = "50") limit: Int,
        @RequestParam(required = false) merchantId: String?,
        @RequestParam(required = false) appFamily: NotificationAppFamily?,
    ): ResponseEntity<Any> {
        if (authentication == null) return ResponseEntity.status(401).build()
        val scope = merchantScope(authentication, merchantId)
        val query = NotificationInboxQuery(authentication.name, includeArchived, limit, scope, appFamily)
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(readService.listInbox(query))
    }

    @GetMapping("/{messageId}")
    fun getInboxMessage(
        authentication: Authentication?,
        @PathVariable messageId: String,
        @RequestParam(required = false) merchantId: String?,
        @RequestParam(required = false) appFamily: NotificationAppFamily?,
    ): ResponseEntity<Any> = action(authentication, merchantId) { userId, scope ->
        readService.get(userId, ApiInputPolicy.requiredIdentifier(messageId, "messageId"), scope, appFamily)
    }

    @PatchMapping("/{messageId}/read")
    fun markRead(
        authentication: Authentication?,
        @PathVariable messageId: String,
        @RequestParam(required = false) merchantId: String?,
    ): ResponseEntity<Any> = action(authentication, merchantId) { userId, scope ->
        readService.markRead(userId, messageId, merchantId = scope)
    }

    @PatchMapping("/rider/read-all")
    fun markAllRiderMessagesRead(authentication: Authentication?): ResponseEntity<Void> {
        if (authentication == null) return ResponseEntity.status(HttpStatus.UNAUTHORIZED).cacheControl(CacheControl.noStore()).build()
        if (!authentication.hasRole(RoleCode.COURIER)) return ResponseEntity.status(HttpStatus.FORBIDDEN).cacheControl(CacheControl.noStore()).build()

        readService.markAllRiderMessagesRead(authentication.name)
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build()
    }

    @PostMapping("/{messageId}/archive")
    fun archive(
        authentication: Authentication?,
        @PathVariable messageId: String,
        @RequestParam(required = false) merchantId: String?,
    ): ResponseEntity<Any> = action(authentication, merchantId) { userId, scope ->
        readService.archive(userId, messageId, merchantId = scope)
    }

    @DeleteMapping("/{messageId}/archive")
    fun unarchive(
        authentication: Authentication?,
        @PathVariable messageId: String,
        @RequestParam(required = false) merchantId: String?,
    ): ResponseEntity<Any> = action(authentication, merchantId) { userId, scope ->
        readService.unarchive(userId, messageId, merchantId = scope)
    }

    private fun action(
        authentication: Authentication?,
        requestedMerchantId: String?,
        operation: (String, String?) -> NotificationMessageSnapshot?,
    ): ResponseEntity<Any> {
        if (authentication == null) return ResponseEntity.status(401).build()
        return operation(authentication.name, merchantScope(authentication, requestedMerchantId))
            ?.let { ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(it) }
            ?: ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build()
    }

    private fun merchantScope(authentication: Authentication, requested: String?): String? {
        if (requested == null) return null
        val merchantId = ApiInputPolicy.requiredIdentifier(requested, "merchantId")
        if (!authentication.hasAnyRole(MerchantRoles) || merchantId !in authentication.merchantScopeIds()) {
            throw ResponseStatusException(HttpStatus.FORBIDDEN)
        }
        return merchantId
    }

    private companion object {
        val MerchantRoles = setOf(RoleCode.MERCHANT_OWNER, RoleCode.MERCHANT_STAFF)
    }
}
