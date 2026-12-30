package dev.orestegabo.sequo_api.database

import org.flywaydb.core.Flyway
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@EnabledIfEnvironmentVariable(named = "SEQUO_CATALOG_MIGRATION_TEST_URL", matches = ".+")
class CatalogPlacementMigrationTest {
    @Test
    fun updatesReviewedPlacementsOnAnExistingCatalog() {
        val url = requireNotNull(System.getenv("SEQUO_CATALOG_MIGRATION_TEST_URL"))
        require(url.matches(Regex("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/sequo_catalog_upgrade_[a-z0-9_]+"))) {
            "Use a fresh disposable loopback database for catalog migration verification."
        }
        val dataSource = DriverManagerDataSource(url, "sequo_fixture", "")
        val jdbc = JdbcTemplate(dataSource)
        val previousRelease = Flyway.configure().dataSource(dataSource).target("117").load()
        assertTrue(previousRelease.info().applied().isEmpty())
        previousRelease.migrate()

        jdbc.update("""
            insert into catalog_categories (category_key, title, support_label, accent_hex, sort_order)
            values ('accessories', 'Accessories', 'Personal accessories', '#2F7576', 45)
        """.trimIndent())
        jdbc.update("""
            insert into merchants (id, name, status, commission_rate_bps)
            values ('demo-v1-shop-essentiels', 'Fixture essentials shop', 'ACTIVE', 1500),
                   ('demo-v1-shop-bistro', 'Fixture bistro', 'ACTIVE', 1500),
                   ('demo-v1-shop-tech', 'Fixture tech shop', 'ACTIVE', 1500),
                   ('merchant-dce63d97-70ab-45d7-bf48-4d82a926c3f0', 'Fixture electronics shop', 'ACTIVE', 1500)
        """.trimIndent())
        val umbrellaReference = "ref-custom-f6b1639bf0319d0988c29f953e96a1ab"
        jdbc.update(
            "insert into catalog_product_references (id, name, category, aliases) values (?, 'Parapluie compact', 'home', '')",
            umbrellaReference,
        )
        jdbc.update("""
            insert into catalog_product_references (id, name, category, aliases)
            values ('ref-custom-fixture-cotton-shirt', 'Chemise coton', 'fashion', ''),
                   ('ref-custom-fixture-trousers', 'Pantalon droit', 'fashion', ''),
                   ('ref-custom-fixture-same-name', 'Chemise coton', 'other', '')
        """.trimIndent())
        jdbc.update("""
            insert into products (id, merchant_id, name, category, subcategory, kind, status, base_price_cfa)
            select fixture.*, 'SellerSpecific', 'ACTIVE', 2500
            from (values
                ('demo-v1-essentiels-05', 'demo-v1-shop-essentiels', 'Parapluie compact', 'home', 'Quotidien et bureau'),
                ('demo-v1-bistro-10', 'demo-v1-shop-bistro', 'Salade fraiche', 'food', 'Repas chauds'),
                ('76a84728-a550-30cb-b326-c82d09dc6adb', 'merchant-dce63d97-70ab-45d7-bf48-4d82a926c3f0', 'macbook pro m4', 'electronics', 'Laptop'),
                ('99ca0572-fcab-3b2c-a7df-ab078cebf3a1', 'merchant-dce63d97-70ab-45d7-bf48-4d82a926c3f0', 'honor', 'electronics', 'telephone'),
                ('demo-v1-tech-24', 'demo-v1-shop-tech', 'Lampe de bureau LED réglable', 'electronics', 'Périphériques'),
                ('unreviewed-umbrella', 'demo-v1-shop-tech', 'Parapluie compact', 'home', 'Quotidien et bureau'),
                ('existing-shirt-offer', 'demo-v1-shop-essentiels', 'Chemise coton', 'fashion', 'Vêtements adultes')
            ) as fixture
        """.trimIndent())
        jdbc.update("update products set product_reference_id = ? where id = 'demo-v1-essentiels-05'", umbrellaReference)
        jdbc.update("update products set product_reference_id = 'ref-custom-fixture-cotton-shirt' where id = 'existing-shirt-offer'")
        jdbc.update("update merchant_storefronts set eta = 'Vendor estimate', rating = '4.9' where merchant_id = 'merchant-chez-ramatou'")
        jdbc.update("update products set base_price_cfa = 17750 where id = 'pagne-wax-6-yards'")

        Flyway.configure().dataSource(dataSource).load().migrate()

        val placements = mapOf(
            "demo-v1-essentiels-05" to "accessories/Parapluies",
            "lait-frais-1l" to "grocery/Dairy",
            "demo-v1-bistro-10" to "food/Salads",
            "76a84728-a550-30cb-b326-c82d09dc6adb" to "electronics/Laptops",
            "99ca0572-fcab-3b2c-a7df-ab078cebf3a1" to "electronics/Phones",
            "demo-v1-tech-24" to "electronics/Lighting",
            "unreviewed-umbrella" to "home/Quotidien et bureau",
            "tomato-onion-basket" to "grocery/Produce",
            "existing-shirt-offer" to "fashion/Vêtements adultes",
        )
        placements.forEach { (id, expected) ->
            assertEquals(expected, jdbc.queryForObject("select category || '/' || subcategory from products where id = ?", String::class.java, id), id)
        }
        assertEquals(umbrellaReference, jdbc.queryForObject("select product_reference_id from products where id = 'demo-v1-essentiels-05'", String::class.java))
        assertEquals("accessories", jdbc.queryForObject("select category from catalog_product_references where id = ?", String::class.java, umbrellaReference))
        assertEquals(2500, jdbc.queryForObject("select base_price_cfa from products where id = 'demo-v1-essentiels-05'", Int::class.java))
        fun suggestedSubtype(id: String) = jdbc.queryForObject(
            "select suggested_subcategory from catalog_product_references where id = ?", String::class.java, id,
        )
        assertEquals("Clothing", suggestedSubtype("ref-shirt"))
        assertEquals("Clothing", suggestedSubtype("ref-custom-fixture-cotton-shirt"))
        assertEquals("Clothing", suggestedSubtype("ref-trousers"))
        assertEquals("Clothing", suggestedSubtype("ref-custom-fixture-trousers"))
        assertEquals("Shoes", suggestedSubtype("ref-sandals"))
        assertEquals("Audio", suggestedSubtype("ref-headphones"))
        assertNull(suggestedSubtype("ref-custom-fixture-same-name"))
        val existingAvailability = jdbc.queryForMap(
            "select merchant_paused, estimated_restock_date, pause_reason from products where id = ?",
            "existing-shirt-offer",
        )
        assertEquals(false, existingAvailability["merchant_paused"])
        assertNull(existingAvailability["estimated_restock_date"])
        assertNull(existingAvailability["pause_reason"])

        val storefront = jdbc.queryForMap(
            "select distance_km, eta, rating, open_status from merchant_storefronts where merchant_id = 'merchant-chez-ramatou'",
        )
        assertNull(storefront["distance_km"])
        assertNull(storefront["open_status"])
        assertEquals("Vendor estimate", storefront["eta"])
        assertEquals("4.9", storefront["rating"])
        assertEquals(false, jdbc.queryForObject("select active from catalog_promotions where id = 'promo-fresh-grocery'", Boolean::class.java))
        val seedMedia = jdbc.queryForMap("select camera_verified, captured_at_label from products where id = 'lait-frais-1l'")
        assertEquals(false, seedMedia["camera_verified"])
        assertNull(seedMedia["captured_at_label"])
        assertEquals("INACTIVE", jdbc.queryForObject("select status from products where id = 'tomato-onion-basket'", String::class.java))
        assertEquals("ACTIVE", jdbc.queryForObject("select status from products where id = 'pagne-wax-6-yards'", String::class.java))
    }
}
