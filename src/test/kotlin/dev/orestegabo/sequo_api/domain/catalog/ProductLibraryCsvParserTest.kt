package dev.orestegabo.sequo_api.domain.catalog

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ProductLibraryCsvParserTest {
    private val header = ProductLibraryCsvColumns.joinToString(",")

    @Test
    fun utf8BomQuotedSeparatorsEscapesAndNewlinesKeepPhysicalLineNumbers() {
        val raw = "\uFEFF\r\n" + header + "\r\n" +
            "\"Eau, source\",Émeraude,grocery,beverages,ref-water,Brand,false,Original,BOTTLE,\"0,5\",L,1,036000291452," +
            "\"Mention \"\"Label\"\".\r\nSeconde ligne\",,500\r\n" +
            "\r\n" +
            "Second,,grocery,beverages,ref-water,,true,,BOTTLE,500,ML,12,,,,600\r\n"
        val table = parseProductLibraryCsv(raw.toByteArray(Charsets.UTF_8))
        assertEquals(ProductLibraryCsvColumns, table.columns)
        assertEquals(listOf(3, 6), table.records.map { it.line })
        val first = table.records.first().values
        assertEquals("Eau, source", first[0])
        assertEquals("Émeraude", first[1])
        assertEquals("0,5", first[9])
        assertEquals("036000291452", first[12])
        assertEquals("Mention \"Label\".\nSeconde ligne", first[13])
    }

    @Test
    fun semicolonHeaderPreservesAPlainCommaDecimalAndQuotedSemicolon() {
        val semicolonHeader = ProductLibraryCsvColumns.joinToString(";") { "\"$it\"" }
        val row = "Eau;;grocery;beverages;ref-water;;true;;BOTTLE;0,5;L;1;;\"Text; more\";;"
        val table = parseProductLibraryCsv((semicolonHeader + "\n" + row).toByteArray(Charsets.UTF_8))
        assertEquals("0,5", table.records.single().values[9])
        assertEquals("Text; more", table.records.single().values[13])
    }

    @Test
    fun malformedEncodingHeaderAndQuotedDataHaveActionableFileErrors() {
        errorCode("product_library_csv_encoding", byteArrayOf(0xC3.toByte(), 0x28))
        errorCode("product_library_csv_header", header.replace("name_fr", "unexpected").toByteArray())
        errorCode("product_library_csv_header", header.replaceFirst(",", ";").toByteArray())
        errorCode("product_library_csv_header", header.replace("name_fr", "name").toByteArray())
        errorCode("product_library_csv_format", (header + "\n\"Unclosed\n").toByteArray())
        errorCode("product_library_csv_format", (header + "\nInvalid\"quote\n").toByteArray())
    }

    @Test
    fun byteAndRowBoundsIgnoreBlankRows() {
        errorCode("product_library_csv_too_large", ByteArray(ProductLibraryCsvMaxBytes + 1))
        val data = "Eau,,grocery,beverages,ref-water,,true,,BOTTLE,500,ML,1,,,,\r\n\r\n"
        val content = header + "\r\n" + data.repeat(ProductLibraryCsvMaxRows)
        assertEquals(ProductLibraryCsvMaxRows, parseProductLibraryCsv(content.toByteArray()).records.size)
        errorCode("product_library_csv_row_limit", (content + data).toByteArray())
    }

    private fun errorCode(expected: String, data: ByteArray) {
        assertEquals(expected, assertFailsWith<ProductLibraryProblem> { parseProductLibraryCsv(data) }.code)
    }
}
