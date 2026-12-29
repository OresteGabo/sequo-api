package dev.orestegabo.sequo_api.support

import java.nio.charset.StandardCharsets
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.CoreMigrationType
import org.flywaydb.core.api.MigrationState
import org.flywaydb.core.internal.resolver.ChecksumCalculator
import org.flywaydb.core.internal.resource.classpath.ClassPathResource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest

@SpringBootTest(properties = [
    "spring.datasource.url=jdbc:h2:mem:h2_v51_compatibility;DB_CLOSE_DELAY=-1",
    "spring.flyway.enabled=true", "spring.jpa.hibernate.ddl-auto=validate",
])
class H2V51FlywayCompatibilityTest @Autowired constructor(private val flyway: Flyway, private val jdbc: JdbcTemplate) {
    @Test
    fun h2MigrationPreservesOriginalPostgresMetadataAndChecksum() {
        val versions = listOf("51", "64", "65", "66", "67", "70", "71", "72", "73", "74", "75", "76", "77", "78") +
            (79..101).map(Int::toString) + listOf("118", "119", "120")
        for (version in versions) {
            val applied = flyway.info().all().single { it.version?.version == version }
            val filename = applied.script.substringAfterLast('/')
            val source = ClassPathResource(null, "db/migration/$filename", javaClass.classLoader, StandardCharsets.UTF_8)
            assertEquals(CoreMigrationType.SQL, applied.type)
            assertEquals(MigrationState.SUCCESS, applied.state)
            assertEquals(ChecksumCalculator.calculate(source), applied.checksum)
        }
        flyway.validate()
    }

    @Test
    fun h2CatalogFixtureRetainsReviewedLinksAndDisabledPaymentProvider() {
        assertEquals(
            "Dairy",
            jdbc.queryForObject("select subcategory from products where id = ?", String::class.java, "lait-frais-1l"),
        )
        assertEquals(
            "ref-milk",
            jdbc.queryForObject("select product_reference_id from products where id = ?", String::class.java, "lait-frais-1l"),
        )
        assertEquals(
            "ref-milk",
            jdbc.queryForObject(
                "select canonical_reference_id from catalog_product_references where id = ?",
                String::class.java, "ref-custom-8f6ddf87df58dd68b804faa3a9a8aca0",
            ),
        )
        val milkAliases = jdbc.queryForObject(
            "select aliases from catalog_product_references where id = ?", String::class.java, "ref-milk",
        )
        assertEquals(setOf("Lait frais 1L", "laits", "milk"), milkAliases?.split('|')?.toSet())
        assertTrue(
            jdbc.queryForObject(
                "select essential from catalog_product_references where id = ?",
                Boolean::class.java, "ref-custom-dc6790f6fbd26ba0cc361dc8fdbda307",
            ) == true,
        )
        assertEquals(
            "ref-custom-629feb320bf5436bb3a32ec746387414",
            jdbc.queryForObject(
                "select product_reference_id from products where id = ?", String::class.java, "tomato-onion-basket",
            ),
        )
        assertEquals(
            false,
            jdbc.queryForObject(
                "select customer_checkout_enabled from payment_provider_configurations where provider_id = ?",
                Boolean::class.java, "kkiapay",
            ),
        )
    }

    @Test
    fun h2AppendOnlyTablesRejectUpdatesAndDeletes() {
        val auditedTables = mapOf(
            "activity_journal" to "action",
            "owner_directory_operations" to "action",
            "partner_onboarding_operations" to "action",
            "account_deletion_reviews" to "reason",
            "merchant_cancellation_review_resolutions" to "decision",
        )
        for ((table, column) in auditedTables) {
            assertFailsWith<DataAccessException> { jdbc.execute("update $table set $column = $column") }
            assertFailsWith<DataAccessException> { jdbc.execute("delete from $table") }
        }
    }
}
