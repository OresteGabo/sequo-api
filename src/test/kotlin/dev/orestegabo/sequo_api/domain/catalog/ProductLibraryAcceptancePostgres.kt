package dev.orestegabo.sequo_api.domain.catalog

import org.springframework.test.context.DynamicPropertyRegistry

internal fun configureProductLibraryAcceptancePostgres(registry: DynamicPropertyRegistry) {
    val url = System.getenv("SEQUO_LIBRARY_ACCEPTANCE_DB_URL") ?: return
    require(url.matches(Regex("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]{1,5}/sequo_product_library_acceptance"))) {
        "Run the suite against the disposable localhost Product Library database."
    }
    registry.add("spring.datasource.url") { url }
    registry.add("spring.datasource.username") { "sequo_fixture" }
    registry.add("spring.datasource.password") { "" }
    registry.add("spring.datasource.driver-class-name") { "org.postgresql.Driver" }
    registry.add("spring.jpa.database-platform") { "org.hibernate.dialect.PostgreSQLDialect" }
    registry.add("spring.jpa.hibernate.ddl-auto") { "validate" }
    registry.add("spring.flyway.enabled") { "true" }
}
