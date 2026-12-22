package dev.orestegabo.sequo_api.domain.reference

import dev.orestegabo.sequo.reference.HumanReference
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.datasource.init.ScriptUtils
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MerchantSupportReferencesTest {
    private lateinit var jdbc: JdbcTemplate
    private lateinit var transactions: DataSourceTransactionManager
    private lateinit var references: MerchantSupportReferences

    @BeforeTest
    fun database() {
        val source = DriverManagerDataSource("jdbc:h2:mem:shop-support-${UUID.randomUUID()};DB_CLOSE_DELAY=-1", "sa", "")
        source.connection.use {
            ScriptUtils.executeSqlScript(it, ClassPathResource("db/migration/V109__merchant_support_references.sql"))
        }
        jdbc = JdbcTemplate(source)
        transactions = DataSourceTransactionManager(source)
        references = MerchantSupportReferences(jdbc, transactions, object : Random() {
            override fun nextBits(bitCount: Int) = 0
        })
    }

    @Test
    fun stemsUseShopNameAndHandleAccentsPunctuationAndNonLatinNames() {
        assertEquals("ETOILEDULOME", shopReferenceStem("Étoile du Lomé"))
        assertEquals("TOKOIN2", shopReferenceStem("Tokoin & 2"))
        assertEquals("SUPERMARCHED", shopReferenceStem("Supermarché du port"))
        assertEquals("SHOP", shopReferenceStem("商店"))
    }

    @Test
    fun duplicateNamesGetDifferentAliasesAndRenamingKeepsTheOriginalReference() {
        val firstShop = MerchantRecord("internal-id-one", name = "Tokoin")
        val secondShop = MerchantRecord("internal-id-two", name = "Tokoin")
        val first = references.reference(firstShop)
        val second = references.reference(secondShop)
        assertEquals("TOKOIN-0000", first)
        assertEquals("TOKOIN-0001", second)
        firstShop.name = "Renamed"
        assertEquals(first, MerchantSupportReferences(jdbc, transactions).reference(firstShop))
        assertEquals(firstShop.id, references.resolve(first.lowercase().replace('-', ' ')))
        assertEquals(secondShop.id, references.resolve(second))
        assertNull(references.resolve("TOKOIN-0002"))
        assertNull(references.resolve("TOKOIN"))
        assertEquals(2, count())
    }

    @Test
    fun concurrentReadsOfAnExistingShopCreateOneReference() {
        val shop = MerchantRecord("legacy-merchant", name = "Marché")
        val workers = Executors.newFixedThreadPool(3)
        val start = CountDownLatch(1)
        try {
            val calls = (1..3).map {
                workers.submit<String> { check(start.await(5, TimeUnit.SECONDS)); references.reference(shop) }
            }
            start.countDown()
            assertEquals(setOf("MARCHE-0000"), calls.map { it.get(10, TimeUnit.SECONDS) }.toSet())
            assertEquals(1, count())
        } finally {
            workers.shutdownNow()
        }
    }

    @Test
    fun allocatorSkipsValuesThatCouldShadowAnExistingReferenceFormat() {
        val candidate = "VALLY-0042"
        assertTrue(HumanReference.isValid(candidate))
        val controlled = MerchantSupportReferences(jdbc, transactions, object : Random() {
            override fun nextInt(until: Int) = 42
            override fun nextBits(bitCount: Int) = 0
        })
        assertEquals("VALLY-0043", controlled.reference(MerchantRecord("vally-shop", name = "Vally")))
        assertNull(controlled.resolve(candidate))
        assertNull(controlled.resolve("VALLY0043"))
    }

    @Test
    fun referenceCreatedDuringEnrollmentRollsBackWithTheEnrollment() {
        val shop = MerchantRecord("enrolling-merchant", name = "Tokoin")
        val reference = TransactionTemplate(transactions).execute { status ->
            references.reference(shop).also { status.setRollbackOnly() }
        }
        assertNull(references.resolve(requireNotNull(reference)))
        assertEquals(0, count())
    }

    private fun count() = jdbc.queryForObject("select count(*) from merchant_support_references", Int::class.java)
}
