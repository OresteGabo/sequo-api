package dev.orestegabo.sequo_api.domain.delivery

import org.springframework.stereotype.Component
import java.text.Normalizer
import java.util.Locale

data class RiderPickupZoneView(val id: String, val name: String, val neighborhoods: List<String>)

@Component
class RiderPickupZoneCatalog {
    val zones = listOf(
        RiderPickupZoneView("tokoin-universite", "Tokoin / Université", listOf("Tokoin", "Wuiti", "Bè-Klikamé")),
        RiderPickupZoneView("dekon-centre-ville", "Dékon / Centre-ville", listOf("Dékon", "Grand Marché", "Assivito")),
        RiderPickupZoneView("nyekonakpoe-kodjoviakope", "Nyékonakpoé / Kodjoviakopé", listOf("Frontière", "Marina", "Nyékonakpoé")),
        RiderPickupZoneView("agoe-nyive", "Agoè-Nyivé", listOf("Agoè Assiyéyé", "Cacavéli", "Atégou")),
        RiderPickupZoneView("amoutive-be", "Amoutivé / Bè", listOf("Amoutivé", "Bè-Plage", "Akodésséwa")),
        RiderPickupZoneView("baguida-port", "Bagida / Port", listOf("Zone industrielle", "Baguida", "Avepozo")),
    )

    val zoneIds: Set<String> = zones.mapTo(linkedSetOf(), RiderPickupZoneView::id)

    private val zoneAliases = mapOf(
        "tokoin-universite" to listOf("Université", "Université de Lomé"),
        "dekon-centre-ville" to listOf("Centre-ville"),
        "nyekonakpoe-kodjoviakope" to listOf("Kodjoviakopé"),
        "agoe-nyive" to listOf("Agoè"),
        "amoutive-be" to listOf("Bè"),
        "baguida-port" to listOf("Bagida", "Port"),
    )

    private val lomeLocations = listOf("Lomé", "Grand Lomé", "Lomé, Togo", "Agoè-Nyivé", "Golfe").mapTo(linkedSetOf(), ::normalized)
    private val aliasesNeedingLomeContext = listOf(
        "Université", "Centre-ville", "Grand Marché", "Frontière", "Marina", "Bè", "Zone industrielle", "Port",
    ).mapTo(hashSetOf(), ::normalized)

    private val aliases = buildMap {
        for (zone in zones) {
            for (name in zone.neighborhoods + zone.name + zoneAliases[zone.id].orEmpty()) {
                val old = put(normalized(name), zone.id)
                check(old == null || old == zone.id) { "A Rider pickup alias is configured for more than one zone." }
            }
        }
    }

    fun resolve(city: String? = null, neighborhood: String? = null, merchantArea: String? = null): String? {
        val cityKey = city?.let(::normalized).orEmpty()
        if (cityKey.isNotEmpty() && cityKey !in lomeLocations) return null
        val neighborhoodKey = neighborhood?.let(::normalized).orEmpty()
        if (neighborhoodKey.isNotEmpty()) return resolveAlias(neighborhoodKey, inLome = cityKey.isNotEmpty())
        val area = merchantArea?.let(::normalized)?.takeIf(String::isNotEmpty) ?: return null
        resolveAlias(area, inLome = cityKey.isNotEmpty())?.let { return it }

        // Merchant enrollment builds composite labels such as “Lomé · Tokoin”.
        // Treat an exact city qualifier as context, while rejecting partial neighborhood matches.
        val matches = lomeLocations.flatMap { location ->
            listOfNotNull(
                area.removePrefix("$location ").takeIf { it != area },
                area.removeSuffix(" $location").takeIf { it != area },
            ).mapNotNull { resolveAlias(it, inLome = true) }
        }.distinct()
        return matches.singleOrNull()
    }

    private fun resolveAlias(key: String, inLome: Boolean): String? =
        aliases[key]?.takeIf { inLome || key !in aliasesNeedingLomeContext }

    private companion object {
        val marks = Regex("\\p{M}+")
        val separators = Regex("[^\\p{L}\\p{N}]+")

        fun normalized(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFD)
            .replace(marks, "").lowercase(Locale.ROOT).replace(separators, " ").trim()
    }
}
