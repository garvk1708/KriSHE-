/*
 * CsvExporterTest.kt  --  KriSHE Carbon Android app v2.0.0
 *
 * Unit tests verifying RFC 4180 CSV escaping, quoting, and line breaks.
 * Uses fixed VECTOR values.
 *
 * File: app/src/test/java/com/krishe/carbon/CsvExporterTest.kt
 */

package com.krishe.carbon

import com.krishe.carbon.util.CsvExporter
import org.junit.Assert.assertEquals
import org.junit.Test

class CsvExporterTest {

    @Test
    fun testEscapeCsv_SimpleString_VECTOR() {
        val input = "ACTIVE"
        val expected = "ACTIVE"
        assertEquals(expected, CsvExporter.escapeCsv(input))
    }

    @Test
    fun testEscapeCsv_StringWithComma_EnclosedInQuotes_VECTOR() {
        val input = "Error, sensor fault"
        val expected = "\"Error, sensor fault\""
        assertEquals(expected, CsvExporter.escapeCsv(input))
    }

    @Test
    fun testEscapeCsv_StringWithQuotes_DoublesQuotesAndEncloses_VECTOR() {
        val input = "Batch \"Alpha\""
        val expected = "\"Batch \"\"Alpha\"\"\""
        assertEquals(expected, CsvExporter.escapeCsv(input))
    }

    @Test
    fun testEscapeCsv_StringWithNewline_EnclosedInQuotes_VECTOR() {
        val input = "Line1\nLine2"
        val expected = "\"Line1\nLine2\""
        assertEquals(expected, CsvExporter.escapeCsv(input))
    }

    @Test
    fun testEscapeCsv_StringWithCRLF_EnclosedInQuotes_VECTOR() {
        val input = "Line1\r\nLine2"
        val expected = "\"Line1\r\nLine2\""
        assertEquals(expected, CsvExporter.escapeCsv(input))
    }
}
