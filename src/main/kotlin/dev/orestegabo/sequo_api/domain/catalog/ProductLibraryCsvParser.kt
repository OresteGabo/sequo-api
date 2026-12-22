package dev.orestegabo.sequo_api.domain.catalog

import org.springframework.http.HttpStatus
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Locale

internal const val ProductLibraryCsvMaxBytes = 256 * 1024
internal const val ProductLibraryCsvMaxRows = 100

internal val ProductLibraryCsvColumns = listOf(
    "name", "name_fr", "category", "subcategory", "family_id", "brand", "unbranded", "variant",
    "pack_type", "net_quantity", "net_unit", "pack_count", "barcode", "description", "description_fr",
    "gross_weight_grams",
)
private val RequiredCsvColumns = setOf(
    "name", "category", "subcategory", "family_id", "pack_type", "net_quantity", "net_unit", "pack_count",
)

internal data class ProductLibraryParsedCsv(val columns: List<String>, val records: List<ProductLibraryCsvRecord>)
internal data class ProductLibraryCsvRecord(val line: Int, val values: List<String>)

internal fun parseProductLibraryCsv(bytes: ByteArray): ProductLibraryParsedCsv {
    if (bytes.size > ProductLibraryCsvMaxBytes) csvFileProblem("too_large", "Choose a CSV file no larger than 256 KiB.",
        HttpStatus.CONTENT_TOO_LARGE)
    val raw = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF")
    } catch (_: CharacterCodingException) {
        csvFileProblem("encoding", "Export the spreadsheet as UTF-8 CSV and try again.")
    }
    val delimiter = catalogCsvDelimiter(raw)
    val records = catalogCsvRecords(raw, delimiter)
    val header = records.firstOrNull() ?: csvFileProblem("header", "Include the Product Library CSV column headings.")
    val columns = header.values.map { it.trim().lowercase(Locale.ROOT) }
    if (columns.distinct().size != columns.size) {
        csvFileProblem("header", "Use each Product Library column only once.")
    }
    if (columns.any { it !in ProductLibraryCsvColumns }) {
        csvFileProblem("header", "Use the column names from the Product Library CSV template.")
    }
    val missing = RequiredCsvColumns - columns.toSet()
    if (missing.isNotEmpty()) csvFileProblem("header", "Missing required columns: ${missing.joinToString()}.")
    if ("brand" !in columns && "unbranded" !in columns) {
        csvFileProblem("header", "Include the brand or unbranded column for each package.")
    }
    return ProductLibraryParsedCsv(columns, records.drop(1))
}

private fun catalogCsvDelimiter(text: String): Char {
    val header = text.lineSequence().firstOrNull { it.isNotBlank() }
        ?: csvFileProblem("header", "Include the Product Library CSV column headings.")
    val separators = mutableSetOf<Char>()
    var quoted = false
    for (character in header) {
        if (character == '"') quoted = !quoted
        else if (!quoted && (character == ',' || character == ';')) separators += character
    }
    if (separators.size != 1) {
        csvFileProblem("header", "Use either commas or semicolons throughout the CSV header.")
    }
    return separators.single()
}

private enum class CsvFieldState { START, TEXT, QUOTED, CLOSED_QUOTE }

private fun catalogCsvRecords(text: String, delimiter: Char): List<ProductLibraryCsvRecord> {
    val records = mutableListOf<ProductLibraryCsvRecord>()
    val fields = mutableListOf<String>()
    val value = StringBuilder()
    var state = CsvFieldState.START
    var line = 1
    var recordLine = 1

    fun finishField() {
        fields += value.toString()
        value.setLength(0)
        state = CsvFieldState.START
    }

    fun finishRecord() {
        finishField()
        if (fields.any(String::isNotBlank)) {
            if (records.size > ProductLibraryCsvMaxRows) {
                csvFileProblem("row_limit", "Split the CSV into files of at most $ProductLibraryCsvMaxRows data rows.")
            }
            records += ProductLibraryCsvRecord(recordLine, fields.toList())
        }
        fields.clear()
    }

    var index = 0
    while (index < text.length) {
        val character = text[index]
        val next = text.getOrNull(index + 1)
        if (character == '\r' || character == '\n') {
            if (state == CsvFieldState.QUOTED) value.append('\n') else finishRecord()
            if (character == '\r' && next == '\n') index++
            line++
            if (state != CsvFieldState.QUOTED) recordLine = line
        } else if (state == CsvFieldState.QUOTED) {
            if (character != '"') value.append(character)
            else if (next == '"') {
                value.append('"')
                index++
            } else state = CsvFieldState.CLOSED_QUOTE
        } else if (character == delimiter) {
            finishField()
        } else if (state == CsvFieldState.CLOSED_QUOTE) {
            if (character != ' ' && character != '\t') csvQuotingProblem(line)
        } else if (character == '"') {
            if (state != CsvFieldState.START) csvQuotingProblem(line)
            state = CsvFieldState.QUOTED
        } else {
            value.append(character)
            state = CsvFieldState.TEXT
        }
        index++
    }
    if (state == CsvFieldState.QUOTED) csvQuotingProblem(recordLine)
    if (fields.isNotEmpty() || value.isNotEmpty() || state == CsvFieldState.CLOSED_QUOTE) finishRecord()
    return records
}

private fun csvQuotingProblem(line: Int): Nothing =
    csvFileProblem("format", "Review the quote marks on CSV line $line. Surround fields containing separators or line breaks with double quotes.")

private fun csvFileProblem(code: String, message: String, status: HttpStatus = HttpStatus.BAD_REQUEST): Nothing =
    throw ProductLibraryProblem(status, "product_library_csv_$code", message)
