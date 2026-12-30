package dev.orestegabo.sequo_api.support

import java.io.StringReader
import org.flywaydb.core.api.CoreMigrationType
import org.flywaydb.core.api.ResourceProvider
import org.flywaydb.core.api.migration.JavaMigration
import org.flywaydb.core.api.resolver.MigrationResolver
import org.flywaydb.core.api.resource.LoadableResource
import org.flywaydb.core.internal.resolver.ChecksumCalculator
import org.flywaydb.core.internal.resolver.ResolvedMigrationImpl
import org.flywaydb.core.internal.resolver.sql.SqlMigrationExecutor
import org.flywaydb.core.internal.resource.ResourceNameParser
import org.flywaydb.core.internal.scanner.Scanner
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration
import org.springframework.boot.flyway.autoconfigure.FlywayConfigurationCustomizer
import org.springframework.context.annotation.Bean

private const val V51 = "V51__durable_payment_reconciliation.sql"
private const val V66 = "V66__partner_applications_and_onboarding.sql"
private const val V70 = "V70__shared_product_references.sql"
private const val V71 = "V71__essential_product_catalog.sql"
private const val V72 = "V72__link_existing_offers_to_shared_essentials.sql"
private const val V73 = "V73__kkiapay_checkout_sessions.sql"
private const val V74 = "V74__catalog_delivery_profiles.sql"
private const val V76 = "V76__customer_loyalty_points.sql"
private const val V81 = "V81__merchant_storefront_public_profile.sql"
private const val V82 = "V82__storefront_image_payloads.sql"
private const val V113 = "V113__product_library.sql"
private const val V118 = "V118__correct_reviewed_catalog_placements.sql"
private val h2CompatibilityScripts = setOf(
    V51, "V64__persistent_activity_journal.sql", "V65__owner_directory_operations.sql",
    V66, V70, V71, V72, V73, V74, V76, V81, V82,
    "V95__account_deletion_review.sql",
    "V96__merchant_cancellation_review_resolutions.sql",
    V113, V118,
)

/** Test classpath only: adapt PostgreSQL syntax while retaining original migration checksums.
 * H2 has no TRUNCATE trigger; production append-only enforcement remains in PostgreSQL.
 */
@AutoConfiguration(before = [FlywayAutoConfiguration::class])
class H2V51FlywayCompatibility {
    @Bean
    fun h2V51FlywayCustomizer() = FlywayConfigurationCustomizer { configuration ->
        if (configuration.dataSource.connection.use { it.metaData.databaseProductName } != "H2") {
            return@FlywayConfigurationCustomizer
        }
        val original = configuration.resourceProvider
            ?: Scanner(JavaMigration::class.java, configuration, configuration.locations)
        configuration.resourceProvider(object : ResourceProvider {
            override fun getResource(name: String): LoadableResource? = original.getResource(name)
            override fun getResources(prefix: String, suffixes: Array<out String>): Collection<LoadableResource> =
                original.getResources(prefix, suffixes).filterNot { it.filename in h2CompatibilityScripts }
        })
        configuration.resolvers(*configuration.resolvers, MigrationResolver { context ->
            h2CompatibilityScripts.mapNotNull { filename ->
                val source = context.resourceProvider.getResource(filename) ?: return@mapNotNull null
                val name = ResourceNameParser(context.configuration).parse(source.filename)
                if (!name.isValid || name.prefix != context.configuration.sqlMigrationPrefix) {
                    return@mapNotNull null
                }
                val sql = source.read().use { it.readText() }
                val h2Sql = when (filename) {
                    V70 -> adaptH2V70(sql)
                    V71 -> adaptH2V71(sql)
                    V72 -> adaptH2V72(sql)
                    V73 -> adaptH2V73(sql)
                    V51 -> adaptH2AddColumns(sql, "payment_webhook_events", expectedSeparators = 2)
                    V66 -> adaptH2PartnerOnboarding(sql)
                    V74 -> adaptH2AddColumns(sql, "products", expectedSeparators = 1)
                    V76 -> adaptH2AddColumns(sql, "delivery_benefit_applications", expectedSeparators = 1)
                    V81 -> adaptH2AddColumns(sql, "merchant_storefronts", expectedSeparators = 4)
                    V82 -> sql.replace("created_at timestamptz not null", "created_at timestamp with time zone not null")
                    V113 -> adaptH2ProductLibrary(sql)
                    V118 -> adaptH2CatalogPlacements(sql)
                    else -> adaptH2AppendOnlyJournal(filename, sql)
                }
                val executable = object : LoadableResource() {
                    override fun read() = StringReader(h2Sql)
                    override fun getAbsolutePath(): String = source.absolutePath
                    override fun getAbsolutePathOnDisk(): String = source.absolutePathOnDisk
                    override fun getFilename(): String = source.filename
                    override fun getRelativePath(): String = source.relativePath
                }
                val script = context.sqlScriptFactory.createSqlScript(executable,
                    context.configuration.isMixed, context.resourceProvider)
                ResolvedMigrationImpl(name.version, name.description, source.relativePath,
                    ChecksumCalculator.calculate(source), null, CoreMigrationType.SQL, source.absolutePathOnDisk,
                    SqlMigrationExecutor(context.sqlScriptExecutorFactory, script, false, context.configuration.isBatch))
            }
        })
    }
}

private fun adaptH2AddColumns(sql: String, table: String, expectedSeparators: Int): String {
    val additions = Regex(",\\s*add column\\s+", RegexOption.IGNORE_CASE)
    check(additions.findAll(sql).count() == expectedSeparators) {
        "Expected the original multi-column ALTER for $table."
    }
    return sql.replace(additions, ";\nalter table $table add column ")
}

private fun adaptH2AppendOnlyJournal(filename: String, sql: String): String {
    val function = Regex("create function reject_activity_journal_mutation\\(\\).*?\\$\\$;", RegexOption.DOT_MATCHES_ALL)
    val trigger = Regex("create trigger (\\w+) before update or delete or truncate on (\\w+)\\s+for each statement execute function reject_activity_journal_mutation\\(\\);", RegexOption.IGNORE_CASE)
    check(trigger.findAll(sql).count() == 1) { "Expected one append-only PostgreSQL trigger in $filename." }
    return sql.replace(function, "").replace(trigger) { match ->
        "create trigger ${match.groupValues[1]} before update, delete on ${match.groupValues[2]} for each statement call \"dev.orestegabo.sequo_api.support.H2AppendOnlyTrigger\";"
    }
}

private fun adaptH2PartnerOnboarding(sql: String): String {
    val original = "check(action in ('SUBMIT','REGISTER','APPROVE','REJECT'))"
    check(original in sql) { "Expected V66's action check." }
    // Match PostgreSQL's constraint name so V125 can replace it in either database.
    return adaptH2AppendOnlyJournal(V66, sql.replace(original, "constraint partner_onboarding_operations_action_check $original"))
}

private fun adaptH2ProductLibrary(sql: String): String {
    val index = Regex("create index ix_products_library_item on products \\(product_library_item_id\\) where product_library_item_id is not null;")
    val unique = Regex(
        "create unique index uq_products_merchant_library_item on products \\(merchant_id,\\s*product_library_item_id\\)\\s*" +
            "where product_library_item_id is not null and status <> 'ARCHIVED';",
    )
    check(index.findAll(sql).count() == 1 && unique.findAll(sql).count() == 1) {
        "Expected V113's PostgreSQL Product Library indexes."
    }
    return sql.replace(index, "create index ix_products_library_item on products (product_library_item_id);")
        .replace(unique, """
            alter table products add column current_product_library_item_id varchar(36)
                generated always as (case when status <> 'ARCHIVED' then product_library_item_id else null end);
            create unique index uq_products_merchant_library_item on products (merchant_id, current_product_library_item_id);
        """.trimIndent())
}

private fun adaptH2CatalogPlacements(sql: String): String {
    check("('lait-frais-1l', 'merchant-ablogame-grocery', 'Lait frais 1L', 'grocery', 'Pantry', 'Dairy')" in sql)
    // Milk is the only V118 offer seeded by Flyway. The imported offers and the shared
    // umbrella family update are exercised by CatalogPlacementMigrationTest on PostgreSQL.
    return """
        update products
        set subcategory = 'Dairy', updated_at = current_timestamp, version = version + 1
        where id = 'lait-frais-1l' and merchant_id = 'merchant-ablogame-grocery'
          and name = 'Lait frais 1L' and category = 'grocery' and subcategory = 'Pantry'
          and status = 'ACTIVE' and product_library_item_id is null;
    """.trimIndent()
}
