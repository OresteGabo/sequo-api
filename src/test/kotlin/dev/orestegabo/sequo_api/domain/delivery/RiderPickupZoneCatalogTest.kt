package dev.orestegabo.sequo_api.domain.delivery

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RiderPickupZoneCatalogTest {
    private val catalog = RiderPickupZoneCatalog()

    @Test
    fun namedPickupCorridorsUseApprovedAliasesAfterNormalization() {
        assertEquals(6, catalog.zones.size)
        assertEquals(6, catalog.zoneIds.size)
        assertEquals("tokoin-universite", catalog.resolve(city = " LOME ", neighborhood = "BÈ - KLIKAMÉ"))
        assertEquals("dekon-centre-ville", catalog.resolve(merchantArea = "LoMé · Dékon"))
        assertEquals("dekon-centre-ville", catalog.resolve(merchantArea = "Grand Marché, Lomé, Togo"))
        assertEquals("nyekonakpoe-kodjoviakope", catalog.resolve(merchantArea = "Kodjoviakopé"))
        assertEquals("agoe-nyive", catalog.resolve(city = "Agoè-Nyivé", neighborhood = "Cacaveli"))
        assertEquals("amoutive-be", catalog.resolve(merchantArea = "AKODÉSSEWA"))
        assertEquals("baguida-port", catalog.resolve(merchantArea = "Bagida"))
        assertEquals("baguida-port", catalog.resolve(merchantArea = "Lomé · Zone industrielle"))
    }

    @Test
    fun unknownAndAmbiguousPickupLabelsNeverGuessAZone() {
        assertNull(catalog.resolve(city = "Kara", neighborhood = "Tokoin"))
        assertNull(catalog.resolve(merchantArea = "Kara · Tokoin"))
        assertNull(catalog.resolve(merchantArea = "près de Tokoin"))
        assertNull(catalog.resolve(merchantArea = "Zone industrielle"))
        assertNull(catalog.resolve(neighborhood = "Frontière"))
        assertNull(catalog.resolve(city = "Lomé"))
        assertNull(catalog.resolve(city = "Lomé", neighborhood = "Inconnu", merchantArea = "Wuiti"))
        assertNull(catalog.resolve())
    }
}
