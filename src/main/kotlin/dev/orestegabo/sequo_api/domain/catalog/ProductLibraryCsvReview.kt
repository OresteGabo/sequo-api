package dev.orestegabo.sequo_api.domain.catalog

import dev.orestegabo.sequo_api.api.ApiInputException
import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.domain.commerce.CatalogCategoryRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.Locale
import java.util.UUID

@Service
class ProductLibraryCsvReview(
    private val categories: CatalogCategoryRepository,
    private val families: ProductReferenceService,
    private val brands: ProductLibraryBrandRepository,
    private val brandNames: ProductLibraryBrandNameRepository,
    private val items: ProductLibraryItemRepository,
    private val library: ProductLibraryService,
) {
    fun template(): String = ProductLibraryCsvColumns.joinToString(",") + "\r\n"

    @Transactional(readOnly = true)
    internal fun review(csv: ByteArray): List<ProductLibraryCsvReviewedRow> {
        val table = parseProductLibraryCsv(csv)
        val rows = table.records.map { CsvInputRow(it, table.columns) }
        val categoryIds = rows.mapNotNull { it.input("category")?.lowercase(Locale.ROOT) }
            .filter { it.length <= 128 && isCsvIdentifier(it) }.distinct()
        val activeCategories = categories.findAllById(categoryIds).filter { it.active }.mapTo(mutableSetOf()) { it.key }
        val familyIds = rows.mapNotNull { it.input("family_id") }.filter { it.length <= 128 && isCsvIdentifier(it) }.distinct()
        val familyById = families.byIds(familyIds)
        val brandsByInput = resolveBrands(rows.mapNotNull { it.input("brand") }.filter { it.length <= 120 }.distinct())
        val prepared = rows.map { prepare(it, activeCategories, familyById, brandsByInput) }
        val identities = prepared.mapNotNull { it.item?.identityKey }.distinct()
        val barcodes = prepared.mapNotNull { it.barcodeKey }.distinct()
        val existingIdentities = if (identities.isEmpty()) emptyMap() else
            items.findByIdentityKeyIn(identities).associateBy { it.identityKey }
        val existingBarcodes = if (barcodes.isEmpty()) emptyMap() else
            items.findByBarcodeKeyIn(barcodes).associateBy { it.barcodeKey }
        val duplicateIdentities = prepared.filter { it.item?.identityKey != null }
            .groupBy { it.item?.identityKey }.filterValues { it.size > 1 }
        val duplicateBarcodes = prepared.filter { it.barcodeKey != null }.groupBy { it.barcodeKey }.filterValues { it.size > 1 }

        return prepared.map { row ->
            val sameIdentity = existingIdentities[row.item?.identityKey]
            val sameBarcode = existingBarcodes[row.barcodeKey]
            val repeats = duplicateBarcodes[row.barcodeKey].orEmpty()
            val samePackRows = duplicateIdentities[row.item?.identityKey].orEmpty()
            val issues = row.issues.toMutableList()
            if (samePackRows.isNotEmpty()) issues += issue(
                "DUPLICATE_IDENTITY", null, "Several rows describe the same exact package.",
                "Keep one row for this brand, form, net content, variant, and pack count.",
            )
            if (repeats.isNotEmpty()) issues += issue(
                "DUPLICATE_BARCODE", "barcode", "The same GTIN appears more than once, including equivalent leading-zero forms.",
                "Keep one row per barcode. Check the separate printed codes for singles and multipacks.",
            )
            if (repeats.mapNotNull { it.item?.identityKey }.distinct().size > 1 ||
                samePackRows.mapNotNull { it.barcodeKey }.distinct().size > 1 ||
                (sameBarcode != null && sameBarcode.id != sameIdentity?.id && row.item != null) ||
                (row.barcodeKey != null && sameIdentity?.barcodeKey != null && row.barcodeKey != sameIdentity.barcodeKey)
            ) issues += issue(
                "BARCODE_IDENTITY_CONFLICT", "barcode", "The barcode and the package details point to different identities.",
                "Check the code on the exact selling package. Review an existing catalog item separately if it needs correction.",
            )
            adjudicate(row, sameIdentity, sameBarcode, issues)
        }
    }

    private fun resolveBrands(inputs: List<String>): Map<String, ProductLibraryBrand> {
        val normalized = inputs.associateWith(::normalizeProductName)
        val aliases = brandNames.findAllById(normalized.values.filter(String::isNotBlank).distinct())
            .associate { it.normalizedName to it.brandId }
        val brandIds = inputs.associateWith { raw ->
            val uuid = runCatching { UUID.fromString(raw).toString() }.getOrNull()?.takeIf { it.equals(raw, ignoreCase = true) }
            uuid ?: aliases[normalized[raw]]
        }
        val found = brands.findAllById(brandIds.values.filterNotNull().distinct()).associateBy { it.id }
        return brandIds.mapNotNull { (name, id) -> found[id]?.let { name to it } }.toMap()
    }

    private fun prepare(
        row: CsvInputRow, activeCategories: Set<String>, families: Map<String, ProductReferenceDto>,
        brands: Map<String, ProductLibraryBrand>,
    ): CsvPreparedRow {
        if (row.record.values.size != row.columns.size) {
            row.add("COLUMN_COUNT", null, "This row does not have the same number of columns as the header.",
                "Quote descriptions or values that contain the separator. Keep empty columns in the row.")
            return row.prepared()
        }
        val name = row.text("name", ProductLibraryNameLimit, required = true)?.also {
            if (normalizeProductName(it).isBlank()) row.add("INVALID_TEXT", "name", "The name needs a letter or number.",
                "Enter the name printed on the package.")
        }
        val nameFr = row.text("name_fr", ProductLibraryNameLimit)
        val category = row.required("category")?.lowercase(Locale.ROOT)?.also {
            if (it !in activeCategories) row.add("UNKNOWN_CATEGORY", "category", "This catalog category is unknown or inactive.",
                "Use the code of an active catalog category.")
        }
        val subcategory = row.text("subcategory", 100, required = true)
        val requestedFamily = row.required("family_id")
        val family = families[requestedFamily]
        if (requestedFamily != null && family == null) row.add("UNKNOWN_FAMILY", "family_id", "This product family is unknown.",
            "Copy an existing family ID from the Product Library.")
        if (family != null && category != null && !family.category.equals(category, ignoreCase = true)) {
            row.add("CATEGORY_MISMATCH", "category", "The product family belongs to ${family.category}.",
                "Use the family’s category or select the correct existing family.")
        }

        val brandInput = row.text("brand", 120)
        val brand = brands[brandInput]
        val unbranded = row.unbranded()
        if (brandInput != null && brand == null) row.add("UNKNOWN_BRAND", "brand", "The brand does not match an existing managed name or alias.",
            "Use the brand’s managed name, alias, or ID. Create or review the brand separately first.")
        if (brandInput != null && unbranded == true) row.add("BRAND_IDENTITY_CONFLICT", "unbranded",
            "A package cannot have a brand and also be unbranded.", "Keep the brand with unbranded=false, or leave brand blank and use unbranded=true.")
        if (brandInput == null && unbranded != true && row.issues.none { it.column in setOf("brand", "unbranded") }) {
            row.add("BRAND_IDENTITY_REQUIRED", "brand", "A brand decision is required.",
                "Enter a managed brand, or leave brand blank and enter true under unbranded.")
        }

        val variant = row.text("variant", 100)?.also {
            if (normalizeProductName(it).isBlank()) row.add("INVALID_TEXT", "variant", "The variant needs a letter or number.",
                "Enter a printed formulation name or leave this optional column blank.")
        }
        val type = row.enum<ProductPackType>("pack_type", "INVALID_PACK_TYPE")
        val unit = row.enum<ProductPackUnit>("net_unit", "INVALID_NET_UNIT")
        if (family?.id == "ref-water" && unit != null && unit !in setOf(ProductPackUnit.ML, ProductPackUnit.L)) {
            row.add("INVALID_NET_UNIT", "net_unit", "Bottled water must use millilitres or litres.", "Use ML or L.")
        }
        val quantity = row.netQuantity(unit)
        val count = row.wholeNumber("pack_count", 1_000, "INVALID_PACK_COUNT", required = true)
        val barcode = row.barcode()
        val barcodeKey = barcode?.padStart(14, '0')
        val description = row.description("description")
        val descriptionFr = row.description("description_fr")
        val grossWeight = row.wholeNumber("gross_weight_grams", 1_000_000, "INVALID_GROSS_WEIGHT")
        if (row.issues.isNotEmpty()) return row.prepared(barcodeKey)

        val input = ProductLibraryItemWrite(
            name = requireNotNull(name), familyId = requireNotNull(family).id, category = category, subcategory = subcategory,
            nameFr = nameFr, brandId = brand?.id, unbranded = unbranded == true, variant = variant, packType = type,
            netQuantity = quantity, netUnit = unit, packCount = count, barcode = barcode, description = description,
            descriptionFr = descriptionFr, grossWeightGrams = grossWeight,
        )
        return try {
            row.prepared(barcodeKey, library.normalizeImportedDraft(input), input, brand?.name)
        } catch (error: ApiInputException) {
            row.add("INVALID_TEXT", null, error.publicMessage, "Correct the package details and preview the revised file.")
            row.prepared(barcodeKey)
        }
    }

    private fun adjudicate(
        row: CsvPreparedRow, sameIdentity: ProductLibraryItem?, sameBarcode: ProductLibraryItem?, issues: List<ProductLibraryCsvIssue>,
    ): ProductLibraryCsvReviewedRow {
        val incoming = row.item
        val existing = (sameIdentity ?: sameBarcode)?.let { ProductLibraryCsvExisting(it.id, it.name, it.status, it.revision) }
        val pack = incoming?.csvPack(row.brandName)
        if (issues.isNotEmpty()) return row.result(ProductLibraryCsvRowStatus.REVIEW, pack, existing, issues)
        if (sameIdentity == null) return row.result(ProductLibraryCsvRowStatus.CREATE_DRAFT, pack, null, emptyList(), row.write)
        if (sameIdentity.status != ProductLibraryStatus.DRAFT) {
            val published = sameIdentity.status == ProductLibraryStatus.PUBLISHED
            val unchanged = issue(
                if (published) "PUBLISHED_IMMUTABLE" else "RETIRED_IMMUTABLE", null,
                if (published) "This exact pack is already published." else "This exact pack has been retired.",
                "Review this item separately in the Product Library if it needs attention.",
            )
            return row.result(ProductLibraryCsvRowStatus.SKIP, pack, existing, listOf(unchanged))
        }
        val write = requireNotNull(row.write)
        val merged = write.copy(
            nameFr = write.nameFr ?: sameIdentity.nameFr,
            variant = write.variant ?: sameIdentity.variant,
            barcode = sameIdentity.barcode ?: write.barcode,
            description = write.description ?: sameIdentity.description,
            descriptionFr = write.descriptionFr ?: sameIdentity.descriptionFr,
            aliases = libraryAliasesFromText(sameIdentity.aliases),
            grossWeightGrams = write.grossWeightGrams ?: sameIdentity.grossWeightGrams,
            expectedRevision = sameIdentity.revision,
        )
        val preview = library.normalizeImportedDraft(merged).csvPack(row.brandName)
        if (preview == sameIdentity.csvPack(row.brandName)) {
            val unchanged = issue("DRAFT_UNCHANGED", null, "This draft already has the imported package details.",
                "Leave the existing draft in the library.")
            return row.result(ProductLibraryCsvRowStatus.SKIP, preview, existing, listOf(unchanged))
        }
        return row.result(ProductLibraryCsvRowStatus.UPDATE_DRAFT, preview, existing, emptyList(), merged)
    }
}

private data class CsvPreparedRow(
    val line: Int,
    val issues: List<ProductLibraryCsvIssue>,
    val barcodeKey: String?,
    val item: ProductLibraryItem?,
    val write: ProductLibraryItemWrite?,
    val brandName: String?,
) {
    fun result(
        status: ProductLibraryCsvRowStatus, pack: ProductLibraryCsvPack?, existing: ProductLibraryCsvExisting?,
        issues: List<ProductLibraryCsvIssue>, write: ProductLibraryItemWrite? = null,
    ) = ProductLibraryCsvReviewedRow(line, status, pack, existing, issues, write)
}

private class CsvInputRow(val record: ProductLibraryCsvRecord, val columns: List<String>) {
    private val fields = columns.zip(record.values).toMap()
    val issues = mutableListOf<ProductLibraryCsvIssue>()

    fun input(column: String): String? = fields[column]?.trim()?.takeIf(String::isNotBlank)

    fun required(column: String): String? = input(column).also {
        if (it == null) add("REQUIRED_VALUE", column, "This field is required.", "Supply a value in the $column column.")
    }

    fun text(column: String, maxLength: Int, required: Boolean = false): String? {
        val raw = if (required) required(column) else input(column)
        return try {
            ApiInputPolicy.optionalShortText(raw, column, maxLength)
        } catch (error: ApiInputException) {
            add("INVALID_TEXT", column, error.publicMessage, "Use valid plain text up to $maxLength characters.")
            null
        }
    }

    fun description(column: String): String? = try {
        productLibraryDescription(input(column), column)
    } catch (error: ApiInputException) {
        add("INVALID_TEXT", column, error.publicMessage, "Use valid plain text up to 2000 characters.")
        null
    }

    fun unbranded(): Boolean? = when (input("unbranded")?.lowercase(Locale.ROOT)) {
        null -> null
        "true", "yes", "oui", "1" -> true
        "false", "no", "non", "0" -> false
        else -> {
            add("INVALID_UNBRANDED", "unbranded", "The unbranded value is not recognized.",
                "Use true or false. Leave it blank when a managed brand is entered.")
            null
        }
    }

    inline fun <reified T : Enum<T>> enum(column: String, code: String): T? {
        val value = required(column)?.uppercase(Locale.ROOT) ?: return null
        return enumValues<T>().find { it.name == value }.also {
            if (it == null) add(code, column, "This value is not supported.",
                "Choose one of: ${enumValues<T>().joinToString { option -> option.name }}.")
        }
    }

    fun netQuantity(unit: ProductPackUnit?): BigDecimal? {
        val raw = required("net_quantity") ?: return null
        val numeric = raw.takeIf(CsvQuantity::matches)?.replace(',', '.')?.toBigDecimalOrNull()
        if (numeric == null) {
            add("INVALID_NET_QUANTITY", "net_quantity", "Enter a positive decimal net quantity without thousands separators.",
                "Use a value such as 0.5 or 0,5 and put the unit in net_unit.")
            return null
        }
        return try {
            libraryNetQuantity(numeric, unit)
        } catch (error: ApiInputException) {
            add("INVALID_NET_QUANTITY", "net_quantity", error.publicMessage, "Use a positive quantity compatible with the selected unit.")
            null
        }
    }

    fun wholeNumber(column: String, limit: Int, code: String, required: Boolean = false): Int? {
        val value = if (required) required(column) else input(column)
        return value?.let {
            val whole = it.takeIf { text -> text.isNotEmpty() && text.all { character -> character in '0'..'9' } }
                ?.toIntOrNull()?.takeIf { number -> number in 1..limit }
            if (whole == null) add(code, column, "Enter a positive whole number up to $limit.",
                "Use digits without a separator, decimal, or unit suffix.")
            whole
        }
    }

    fun barcode(): String? = try {
        libraryBarcode(input("barcode")).first
    } catch (error: ApiInputException) {
        add("INVALID_BARCODE", "barcode", error.publicMessage,
            "Set the spreadsheet barcode column to text and copy the full code to preserve its leading zeros.")
        null
    }

    fun add(code: String, column: String?, message: String, fix: String) {
        issues += issue(code, column, message, fix)
    }

    fun prepared(
        barcodeKey: String? = null, item: ProductLibraryItem? = null, write: ProductLibraryItemWrite? = null, brand: String? = null,
    ) = CsvPreparedRow(record.line, issues.toList(), barcodeKey, item, write, brand)
}

private fun isCsvIdentifier(value: String): Boolean =
    runCatching { ApiInputPolicy.requiredIdentifier(value, "catalog ID") }.isSuccess

private val CsvQuantity = Regex("[0-9]{1,7}(?:[.,][0-9]{1,6})?")

private fun ProductLibraryItem.csvPack(brand: String?) = ProductLibraryCsvPack(
    name, nameFr, requireNotNull(category), requireNotNull(subcategory), requireNotNull(familyId),
    brandId, brand, unbranded, variant, requireNotNull(packType), requireNotNull(netQuantity).stripTrailingZeros(),
    requireNotNull(netUnit), requireNotNull(packCount), barcode, description, descriptionFr, grossWeightGrams,
    requireNotNull(packSummary()),
)

private fun issue(code: String, column: String?, message: String, fix: String) =
    ProductLibraryCsvIssue(code, column, message, fix)
