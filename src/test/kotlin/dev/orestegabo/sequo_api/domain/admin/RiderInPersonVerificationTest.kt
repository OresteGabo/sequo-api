package dev.orestegabo.sequo_api.domain.admin

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RiderInPersonVerificationTest {
    @Test
    fun noSiteIsPromisedByDefaultAndMovedSitesRequireASelectionAgain() {
        assertTrue(RiderVerificationSites("").all().isEmpty())
        assertTrue(RiderVerificationSites("[]").all().isEmpty())
        val sites = RiderVerificationSites("""[{"id":"test","name":"Review desk","address":"Configured office","hours":"Weekdays","latitude":6.1,"longitude":1.2}]""")
        val configured = sites.all().single()
        assertEquals(configured, sites.currentSite(configured.copy(hours = "Derelict schedule")))
        assertNull(sites.currentSite(configured.copy(address = "Office relocated")))
        assertNull(sites.currentSite(configured.copy(latitude = 5.2)))
    }

    @Test
    fun malformedOrDuplicatedConfiguredSitesAreRejected() {
        val valid = """{"id":"test","name":"Review desk","address":"Configured office"}"""
        val invalid = listOf(
            "{}",
            "[$valid, $valid]",
            """[{"id":"test","name":"Review desk","address":"Configured office","latitude":6.1}]""",
            """[{"id":"test","name":"Review desk","address":"Configured office","latitude":91,"longitude":1.2}]""",
            """[{"id":"test","id":"duplicate","name":"Review desk","address":"Configured office"}]""",
            "[$valid] {}",
        )
        invalid.forEach { raw -> assertFailsWith<IllegalArgumentException> { parseRiderVerificationSites(raw) } }
    }
}
