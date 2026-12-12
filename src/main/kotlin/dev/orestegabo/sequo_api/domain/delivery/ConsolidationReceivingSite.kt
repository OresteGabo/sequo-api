package dev.orestegabo.sequo_api.domain.delivery

import org.springframework.core.env.Environment
import org.springframework.stereotype.Component

data class RiderConsolidationSiteSnapshot(
    val name: String,
    val streetAddress: String?,
    val city: String?,
    val neighborhood: String?,
    val landmark: String?,
    val latitude: Double?,
    val longitude: Double?,
)

data class RiderConsolidationReceiptSnapshot(
    val packageReference: String?,
    val awaitingOperationsReceipt: Boolean,
    val receivingSite: RiderConsolidationSiteSnapshot?,
)

@Component
class ConsolidationReceivingSite(private val environment: Environment) {
    fun receivingSite(): RiderConsolidationSiteSnapshot? {
        val name = property("name")
        val streetAddress = property("street-address")
        val city = property("city")
        val neighborhood = property("neighborhood")
        val landmark = property("landmark")
        val latitude = property("latitude")?.toDoubleOrNull()
        val longitude = property("longitude")?.toDoubleOrNull()
        val hasPin = latitude != null && longitude != null &&
            latitude in -90.0..90.0 && longitude in -180.0..180.0
        if (listOf(name, streetAddress, city, neighborhood, landmark).all { it == null } && !hasPin) return null
        return RiderConsolidationSiteSnapshot(
            name = name ?: "SEQUO consolidation",
            streetAddress = streetAddress,
            city = city,
            neighborhood = neighborhood,
            landmark = landmark,
            latitude = latitude.takeIf { hasPin },
            longitude = longitude.takeIf { hasPin },
        )
    }

    fun finalPickupSite(): RiderConsolidationSiteSnapshot? =
        if (property("use-for-final-pickup").equals("true", ignoreCase = true)) receivingSite() else null

    private fun property(name: String): String? =
        environment.getProperty("sequo.consolidation.receiving-site.$name")?.trim()?.takeIf(String::isNotBlank)
}
