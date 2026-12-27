package dev.orestegabo.sequo_api.domain.catalog

import dev.orestegabo.sequo_api.config.ApiInputConfiguration
import org.springframework.core.io.ByteArrayResource
import org.springframework.core.io.ClassPathResource
import tools.jackson.core.json.JsonFactory
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.measureTime

class ProductLibrarySuggestionSnapshotTest {
    private val apiRules = ApiInputConfiguration()
    private val apiFactory = JsonFactory.builder().also { apiRules.apiJsonFactoryLimits().customize(it) }.build()
    private val json = JsonMapper.builder(apiFactory).findAndAddModules()
        .also { apiRules.apiJsonValueRules().customize(it) }.build()

    @Test
    fun missingDisabledAndUnapprovedDataStayEmpty() {
        val unsafe = entry(1).copy(name = "Nom <avec une balise>")
        val instances = listOf(
            ProductLibrarySuggestionSnapshot(json, true, ClassPathResource("missing-suggestions-for-test.json")),
            ProductLibrarySuggestionSnapshot(json, true, ByteArrayResource("{bad JSON}".toByteArray())),
            snapshot(listOf(unsafe)),
            snapshot(listOf(entry(1)), enabled = false),
        )
        for (index in instances) {
            assertNull(index.revision)
            assertNull(index.find("tgo-pack-research-test-1"))
            assertEquals(SuggestionSlice(emptyList(), false), index.search("", null, null, null, 0, 24))
        }
    }

    @Test
    fun repeatedQueriesAndPagingWorkAcrossTwelveThousandPacks() {
        val entries = (1..12_050).map(::entry)
        val index = snapshot(entries)
        assertEquals("synthetic-v1", index.revision)
        val first = index.search("creme source", null, "grocery", SuggestionCompleteness.INCOMPLETE, 0, 50)
        val second = index.search("crème source", null, "grocery", SuggestionCompleteness.INCOMPLETE, 1, 50)
        assertTrue(first.hasMore && second.hasMore)
        assertTrue(first.items.none { it in second.items })
        val last = index.search("", null, null, null, 240, 50)
        assertEquals(50, last.items.size)
        assertFalse(last.hasMore)
        assertEquals(entries.last(), index.find(entries.last().id))
        val elapsed = measureTime {
            repeat(100) {
                assertEquals(1, index.search("12050", null, "grocery", null, 0, 50).items.size)
            }
        }
        println("100 in-memory searches over ${entries.size} synthetic packs took $elapsed.")
    }

    private fun snapshot(entries: List<ProductLibrarySuggestion>, enabled: Boolean = true): ProductLibrarySuggestionSnapshot {
        val bytes = json.writeValueAsBytes(mapOf("revision" to "synthetic-v1", "items" to entries))
        return ProductLibrarySuggestionSnapshot(json, enabled, ByteArrayResource(bytes))
    }

    private fun entry(number: Int) = ProductLibrarySuggestion(
        id = "tgo-pack-research-test-$number",
        name = "Produit $number",
        aliases = listOf("Crème"),
        brand = SuggestionBrand("tgo-brand-source-test", "Source"),
        category = "grocery",
        netQuantity = BigDecimal("0.5"),
        netUnit = ProductPackUnit.L,
        completeness = SuggestionCompleteness.INCOMPLETE,
        evidence = SuggestionEvidence(SuggestionIdentityStatus.LEAD, SuggestionMarketStatus.NOT_CHECKED,
            marketSourceCount = 0, sourceCount = 0),
    )
}
