package dev.orestegabo.sequo_api.domain.catalog

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.core.io.ClassPathResource
import org.springframework.core.io.Resource
import org.springframework.stereotype.Component
import tools.jackson.core.ObjectReadContext
import tools.jackson.core.StreamReadConstraints
import tools.jackson.core.StreamReadFeature
import tools.jackson.core.json.JsonFactory
import tools.jackson.databind.ObjectMapper

private const val SnapshotPath = "product-library-suggestions/snapshot.json"
private const val MaxSnapshotBytes = 32 * 1024 * 1024
private const val MaxSuggestions = 20_000
private val BrandIdPattern = Regex("^tgo-brand-[a-z0-9]+(?:-[a-z0-9]+)*$")
private val FieldNamePattern = Regex("^[a-z][A-Za-z0-9]{0,39}$")
private val IdentifierPattern = Regex("^[a-z0-9][a-z0-9-]{0,127}$")
private val LinkOrMarkup = Regex("(?i)[<>]|(?:https?|ftp|data|mailto|javascript):|www\\.|&(?:lt|gt|#0*60|#x0*3c);")
private val SnapshotLog = LoggerFactory.getLogger(ProductLibrarySuggestionSnapshot::class.java)
// The bundled resource has separate, bounded limits from HTTP request bodies.
private val SnapshotJsonFactory = JsonFactory.builder()
    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
    .streamReadConstraints(StreamReadConstraints.builder().maxDocumentLength(MaxSnapshotBytes.toLong())
        .maxNestingDepth(12).maxNameLength(60).maxStringLength(512).maxNumberLength(32)
        .maxTokenCount(MaxSuggestions * 400L).build())
    .build()

internal data class SuggestionSlice(val items: List<ProductLibrarySuggestion>, val hasMore: Boolean)

@Component
internal class ProductLibrarySuggestionSnapshot(
    json: ObjectMapper,
    enabled: Boolean,
    resource: Resource,
) {
    @Autowired
    constructor(
        json: ObjectMapper,
        @Value("\${sequo.product-library.suggestions.enabled:true}") enabled: Boolean,
    ) : this(json, enabled, ClassPathResource(SnapshotPath))

    private val index = if (enabled) loadSnapshot(json, resource) else null
    val revision: String? get() = index?.revision

    fun find(id: String): ProductLibrarySuggestion? = index?.byId?.get(id)

    fun search(
        query: String, barcode: String?, category: String?, completeness: SuggestionCompleteness?,
        page: Int, limit: Int,
    ): SuggestionSlice {
        val snapshot = index ?: return SuggestionSlice(emptyList(), false)
        val terms = normalizeProductName(query).split(' ').filter(String::isNotEmpty).distinct()
        val candidates = if (barcode == null) snapshot.rows.asSequence()
        else listOfNotNull(snapshot.byBarcode[barcode.gtin14Key()]).asSequence()
        val matches = candidates.filter { entry ->
            val row = entry.item
            (category == null || row.category == category) &&
                (completeness == null || row.completeness == completeness) &&
                terms.all { term -> term in entry.searchText }
        }.drop(page * limit).take(limit + 1).map(IndexedSuggestion::item).toList()
        return SuggestionSlice(matches.take(limit), matches.size > limit)
    }

    private fun loadSnapshot(json: ObjectMapper, resource: Resource): SuggestionIndex? {
        if (!resource.exists()) return null
        return try {
            val bytes = resource.inputStream.use { it.readNBytes(MaxSnapshotBytes + 1) }
            require(bytes.size <= MaxSnapshotBytes)
            val file = SnapshotJsonFactory.createParser(ObjectReadContext.empty(), bytes).use {
                json.readValue(it, SuggestionSnapshotFile::class.java)
            }
            require(SuggestionRevisionPattern.matches(file.revision) && file.items.size <= MaxSuggestions)
            require(file.items.all(::validSuggestion))
            val rows = file.items.map(::indexSuggestion)
                .sortedWith(compareBy({ it.sortName }, { it.item.id }))
            val byId = file.items.associateBy(ProductLibrarySuggestion::id)
            require(byId.size == rows.size)
            val coded = rows.filter { it.item.barcode != null }
            val byBarcode = coded.associateBy { requireNotNull(it.item.barcode).value.gtin14Key() }
            require(byBarcode.size == coded.size)
            SnapshotLog.info("Product Library suggestions loaded (revision={}, rows={}).", file.revision, rows.size)
            SuggestionIndex(file.revision, rows, byId, byBarcode)
        } catch (_: Exception) {
            SnapshotLog.warn("Product Library suggestion snapshot could not be loaded. Suggestions are unavailable.")
            null
        }
    }
}

private data class SuggestionSnapshotFile(val revision: String, val items: List<ProductLibrarySuggestion>)
private data class IndexedSuggestion(val item: ProductLibrarySuggestion, val sortName: String, val searchText: String)
private data class SuggestionIndex(
    val revision: String,
    val rows: List<IndexedSuggestion>,
    val byId: Map<String, ProductLibrarySuggestion>,
    val byBarcode: Map<String, IndexedSuggestion>,
)

private fun indexSuggestion(item: ProductLibrarySuggestion): IndexedSuggestion {
    val names = listOfNotNull(item.name, item.nameFr, item.nameEn, item.brand?.name) +
        item.aliases + item.brand?.aliases.orEmpty()
    return IndexedSuggestion(item, normalizeProductName(item.name), names.joinToString(" ", transform = ::normalizeProductName))
}

private fun validSuggestion(row: ProductLibrarySuggestion): Boolean {
    if (row.id.length > 100 || !SuggestionIdPattern.matches(row.id)) return false
    if (!listOfNotNull(row.name, row.nameFr, row.nameEn, row.subcategory, row.variant, row.packagingMaterial)
            .all(::safeText) || !validAliases(row.aliases)) return false
    if (!listOfNotNull(row.category, row.familyId).all(IdentifierPattern::matches)) return false
    if (row.brand != null && (row.unbranded == true || row.brand.researchId.length > 100 ||
            !BrandIdPattern.matches(row.brand.researchId) || !safeText(row.brand.name) || !validAliases(row.brand.aliases))) return false
    if (row.packCount != null && row.packCount !in 1..1_000) return false
    if (row.grossWeightGrams != null && row.grossWeightGrams !in 1..1_000_000) return false
    if (row.netQuantity != null) libraryNetQuantity(row.netQuantity, row.netUnit)
    if (row.evidence.sourceCount < 0 || row.evidence.marketSourceCount !in 0..row.evidence.sourceCount) return false
    if (!listOf(row.missingFields, row.conflictingFields, row.evidence.confirmedFields)
            .all { fields -> fields.size <= 40 && fields.all(FieldNamePattern::matches) }) return false
    val code = row.barcode ?: return true
    return code.value.validGtin() && "barcode" in row.evidence.confirmedFields &&
        row.conflictingFields.none { it in setOf("barcode", "identity") } &&
        when (code.level) {
            SuggestionBarcodeLevel.SINGLE_ITEM -> row.packCount == 1
            SuggestionBarcodeLevel.OUTER_PACK -> (row.packCount ?: 0) > 1
        }
}

private fun safeText(text: String): Boolean =
    text.isNotBlank() && text.length <= 120 && text.none(Char::isISOControl) && !LinkOrMarkup.containsMatchIn(text)

private fun validAliases(aliases: List<String>): Boolean = aliases.size <= 15 && aliases.all(::safeText)
