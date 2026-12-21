package uz.signa.spike.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanExtrasTest {
    private fun parse(action: String, vararg extras: Pair<String, Any?>) =
        ScanExtras.parse(action, ScanExtras.split(linkedMapOf(*extras)))

    @Test fun urovoStringKeyFirst() {
        val r = parse("android.intent.ACTION_DECODE_DATA",
            "barcode" to "4780000000017".toByteArray(), "barcode_string" to "4780000000017", "length" to 13)!!
        assertEquals(ParsedScan("4780000000017", "urovo_dt40", "barcode_string"), r)
    }

    @Test fun urovoBytesWithLengthAndTrailingZeros() {
        val buf = ByteArray(32).also { "4780000000017".toByteArray().copyInto(it) }
        val r = parse("android.intent.ACTION_DECODE_DATA", "barcode" to buf, "length" to 13)!!
        assertEquals("4780000000017", r.raw)
        assertEquals("barcode", r.key)
        val r2 = parse("android.intent.ACTION_DECODE_DATA", "barcode" to buf)!!
        assertEquals("4780000000017", r2.raw)
    }

    @Test fun bytesKeepGs() {
        val b = byteArrayOf(0x30, 0x31, 0x1D, 0x32)
        assertEquals("01\u001D2", parse("com.honeywell.decode.intent.action.EDIT_DATA", "dataBytes" to b)!!.raw)
    }

    @Test fun idataValueKey() {
        val r = parse(IdataIntents.RESULT, "value" to "4780000000017\n", "type" to "EAN13")!!
        assertEquals(ParsedScan("4780000000017", "idata", "value"), r)
    }

    @Test fun ownActionTriesPresetKeysInOrder() {
        // OWN_ACTION — у Meferi (data, ...) и Zebra (datawedge.data_string): сначала ключи записей.
        val r = parse(Presets.OWN_ACTION, "com.symbol.datawedge.data_string" to "ABC")!!
        assertEquals("zebra", r.presetId)
        assertEquals("com.symbol.datawedge.data_string", r.key)
    }

    @Test fun knownActionWithForeignKeyFallsBackToAnyKey() {
        // Действие Newland, но код пришёл в ключе "data" (новая прошивка) — всё равно найдём.
        val r = parse("nlscan.action.SCANNER_RESULT", "data" to "123")!!
        assertEquals(ParsedScan("123", "newland", "data"), r)
    }

    @Test fun dataWedgeArrayListOfBytes() {
        val r = parse(Presets.OWN_ACTION, "com.symbol.datawedge.decode_data" to arrayListOf("XYZ".toByteArray()))!!
        assertEquals("XYZ", r.raw)
        assertEquals("zebra", r.presetId)
    }

    @Test fun unknownActionIsNull() {
        assertNull(parse("com.example.UNKNOWN", "data" to "123"))
        assertNull(ScanExtras.parse(null, ScanExtras.split(emptyMap())))
    }

    @Test fun emptyValuesSkipped() {
        val r = parse("android.intent.ACTION_DECODE_DATA", "barcode_string" to "\r\n", "value" to "777")!!
        assertEquals("777", r.raw)
        assertEquals("value", r.key)
    }

    @Test fun splitTypes() {
        val s = ScanExtras.split(mapOf("a" to arrayOf("", "x"), "n" to 13, "b" to true, "skip" to Any(), "nul" to null))
        assertEquals("x", s.strings["a"])
        assertEquals("13", s.strings["n"])
        assertEquals("true", s.strings["b"])
        assertTrue("skip" !in s.strings && "nul" !in s.strings)
    }

    @Test fun triggerKeys() {
        assertTrue(ScanExtras.isTrigger(520)) // Urovo
        assertTrue(ScanExtras.isTrigger(293))
        assertTrue(!ScanExtras.isTrigger(66)) // Enter
        assertTrue(!ScanExtras.isTrigger(8)) // '1'
    }

    @Test fun makerPreset() {
        assertEquals("urovo_dt40", Presets.byMaker("UROVO", "Urovo", "DT40")!!.id)
        assertEquals("urovo", Presets.byMaker("UBX", "Urovo", "i6310")!!.id)
        assertEquals("idata", Presets.byMaker("iData", "iData", "K6S")!!.id)
        assertEquals("mertech", Presets.byMaker("MERTECH", "", "S40")!!.id)
        assertNull(Presets.byMaker("samsung", "samsung", "SM-A515F"))
    }

    @Test fun actionsAreDistinctAndNonEmpty() {
        val a = Presets.actions()
        assertEquals(a.size, a.toSet().size)
        assertTrue(a.none { it.isEmpty() })
        assertTrue("android.intent.ACTION_DECODE_DATA" in a && IdataIntents.RESULT in a)
    }
}
