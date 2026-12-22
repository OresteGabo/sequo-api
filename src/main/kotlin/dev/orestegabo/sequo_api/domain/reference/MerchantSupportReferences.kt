package dev.orestegabo.sequo_api.domain.reference

import dev.orestegabo.sequo.reference.HumanReference
import dev.orestegabo.sequo_api.domain.party.MerchantRecord
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import jakarta.persistence.UniqueConstraint
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.text.Normalizer
import java.util.Locale
import kotlin.random.Random

@Entity
@Table(
    name = "merchant_support_references",
    uniqueConstraints = [UniqueConstraint(name = "uk_merchant_support_reference", columnNames = ["support_reference"])],
)
internal class MerchantSupportReferenceRecord(
    @Id @Column(name = "merchant_id", length = 255) val merchantId: String,
    @Column(name = "support_reference", length = 17, nullable = false, updatable = false) val supportReference: String,
)

/** A permanent shop alias for support. Domain operations still use their original merchant ID and permission checks. */
@Service
class MerchantSupportReferences internal constructor(
    private val jdbc: JdbcTemplate,
    transactionManager: PlatformTransactionManager,
    private val random: Random,
) {
    @Autowired
    constructor(jdbc: JdbcTemplate, transactionManager: PlatformTransactionManager) : this(jdbc, transactionManager, Random.Default)

    private val allocation = TransactionTemplate(transactionManager).apply {
        propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
    }
    private val h2 by lazy {
        jdbc.execute(ConnectionCallback { it.metaData.databaseProductName.equals("H2", ignoreCase = true) }) == true
    }

    fun reference(merchant: MerchantRecord): String {
        find(merchant.id)?.let { return it }
        return if (TransactionSynchronizationManager.isActualTransactionActive() &&
            !TransactionSynchronizationManager.isCurrentTransactionReadOnly()
        ) {
            allocate(merchant.id, merchant.name)
        } else {
            // Existing shops can acquire their first reference on an authorized read.
            requireNotNull(allocation.execute { allocate(merchant.id, merchant.name) })
        }
    }

    /** Lookup does no allocation. Callers authorize access to the directory before resolving a reference. */
    fun resolve(input: String): String? {
        val match = lookupPattern.matchEntire(input.trim().uppercase(Locale.ROOT)) ?: return null
        val (stem, digits) = match.destructured
        return jdbc.queryForList(
            "select merchant_id from merchant_support_references where support_reference = ?",
            String::class.java, "$stem-$digits",
        ).singleOrNull()
    }

    private fun find(merchantId: String): String? = jdbc.queryForList(
        "select support_reference from merchant_support_references where merchant_id = ?",
        String::class.java, merchantId,
    ).singleOrNull()

    private fun allocate(merchantId: String, name: String): String {
        find(merchantId)?.let { return it }
        val stem = shopReferenceStem(name)
        val start = random.nextInt(10_000)
        repeat(32) { attempt ->
            // Walk from a random start to avoid repeating known collisions. For unusually crowded
            // stems, retain the first part of the name and extend it with three letters.
            val candidateStem = if (attempt < 16) stem else stem.take(9) + buildString {
                repeat(3) { append('A' + random.nextInt(26)) }
            }
            val digits = ((start + attempt) % 10_000).toString().padStart(4, '0')
            val candidate = "$candidateStem-$digits"
            // Legacy references accept alternate spacing. Reserve their normalized values too.
            if (HumanReference.isValid(candidate)) return@repeat
            insert(merchantId, candidate)
            find(merchantId)?.let { return it }
        }
        error("A shop support reference could not be allocated.")
    }

    private fun insert(merchantId: String, candidate: String) {
        if (h2) {
            try {
                jdbc.update(
                    """merge into merchant_support_references target
                        using (values (?, ?)) incoming(merchant_id, support_reference)
                        on (target.merchant_id = incoming.merchant_id or target.support_reference = incoming.support_reference)
                        when not matched then insert (merchant_id, support_reference)
                        values (incoming.merchant_id, incoming.support_reference)""".trimIndent(),
                    merchantId, candidate,
                )
            } catch (_: DuplicateKeyException) {
                // H2 keeps the transaction usable if another connection wins the race.
            }
        } else {
            jdbc.update(
                """insert into merchant_support_references (merchant_id, support_reference)
                    values (?, ?) on conflict do nothing""".trimIndent(),
                merchantId, candidate,
            )
        }
    }

    private companion object {
        val lookupPattern = Regex("([A-Z0-9]{1,12})[- ]([0-9]{4})")
    }
}

internal fun shopReferenceStem(name: String): String =
    Normalizer.normalize(name.uppercase(Locale.ROOT), Normalizer.Form.NFKD)
        .filter { it in 'A'..'Z' || it in '0'..'9' }
        .take(12)
        .ifEmpty { "SHOP" }
