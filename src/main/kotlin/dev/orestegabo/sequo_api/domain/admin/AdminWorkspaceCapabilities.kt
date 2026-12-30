package dev.orestegabo.sequo_api.domain.admin

import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

@RestController
class AdminWorkspaceCapabilitiesController {
    @GetMapping("/api/admin/web/workspace-capabilities")
    fun capabilities(authentication: Authentication?): ResponseEntity<Any> =
        adminControlRead(authentication) {
            ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(mapOf("features" to features))
        }

    private companion object {
        val features = listOf("rider-monitor", "live-map", "incidents", "kyc-verification", "settlements", "rider-payout-accounts")
    }
}
