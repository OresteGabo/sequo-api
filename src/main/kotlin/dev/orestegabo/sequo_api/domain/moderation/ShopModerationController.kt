package dev.orestegabo.sequo_api.domain.moderation

import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
class ShopModerationController(private val moderation: ShopModerationService) {
    @PostMapping("/api/shop-reports")
    fun report(actor: Authentication, @RequestBody request: CreateShopReport): ResponseEntity<ShopReportReceipt> =
        ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore()).body(moderation.report(actor, request))

    @GetMapping("/api/admin/web/shop-reports")
    fun adminQueue(
        actor: Authentication,
        @RequestParam(required = false) status: ShopReportStatus?,
        @RequestParam(defaultValue = "100") limit: Int,
        @RequestParam(defaultValue = "0") page: Int,
    ): ResponseEntity<List<AdminShopReport>> = privateResponse(moderation.adminQueue(actor, status, limit, page))

    @PostMapping("/api/admin/web/shop-reports/{id}/actions")
    fun decide(
        actor: Authentication, @PathVariable id: String, @RequestBody request: ShopReportDecision,
    ): ResponseEntity<AdminShopReport> = privateResponse(moderation.decide(actor, id, request))

    @GetMapping("/api/merchant/moderation")
    fun vendorStatus(actor: Authentication, @RequestParam merchantId: String): ResponseEntity<VendorModeration> =
        privateResponse(moderation.vendorStatus(actor, merchantId))

    @PostMapping("/api/merchant/moderation/{id}/reply")
    fun reply(
        actor: Authentication, @RequestParam merchantId: String, @PathVariable id: String, @RequestBody request: ShopReportReply,
    ): ResponseEntity<VendorModerationCase> = privateResponse(moderation.reply(actor, merchantId, id, request))

    private fun <T : Any> privateResponse(value: T): ResponseEntity<T> =
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value)
}
