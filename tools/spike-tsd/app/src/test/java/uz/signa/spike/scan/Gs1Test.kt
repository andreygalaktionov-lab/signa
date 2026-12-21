package uz.signa.spike.scan

import org.junit.Assert.assertEquals
import org.junit.Test

class Gs1Test {
    private val gs = Gs.GS
    private val tail92 = "abcdefghijABCDEFGHIJ0123456789+/abcdefghij=="

    @Test fun markingWithGs() {
        val e = Gs1.parse("0104780000000014" + "21" + "Ab12345678901" + gs + "91" + "EE07" + gs + "92" + tail92)
        assertEquals(listOf("01", "21", "91", "92"), e.map { it.ai })
        assertEquals("04780000000014", Gs1.value(e, "01"))
        assertEquals("Ab12345678901", Gs1.value(e, "21"))
        assertEquals("EE07", Gs1.value(e, "91"))
        assertEquals(tail92, Gs1.value(e, "92"))
    }

    @Test fun markingWithoutGsUsesMarkingLengths() {
        val e = Gs1.parse("0104780000000014" + "21" + "Ab12345678901" + "91" + "EE07" + "92" + tail92)
        assertEquals("Ab12345678901", Gs1.value(e, "21"))
        assertEquals("EE07", Gs1.value(e, "91"))
        assertEquals(tail92, Gs1.value(e, "92"))
    }

    @Test fun batchAndExpiry() {
        val e = Gs1.parse("0104780000000014" + "17" + "271231" + "10" + "LOT-7" + gs + "21" + "XYZ")
        assertEquals("271231", Gs1.value(e, "17"))
        assertEquals("LOT-7", Gs1.value(e, "10"))
        assertEquals("XYZ", Gs1.value(e, "21"))
    }

    @Test fun aimPrefixAndSubstitutesViaNormalize() {
        val e = Gs1.parse(Gs.normalize("]d20104780000000014" + "21" + "SER<GS>91EE07"))
        assertEquals("SER", Gs1.value(e, "21"))
        assertEquals("EE07", Gs1.value(e, "91"))
    }

    @Test fun hriForm() {
        val e = Gs1.parse("(01)04780000000014(21)ABC(91)EE07")
        assertEquals(listOf("01", "21", "91"), e.map { it.ai })
        assertEquals("ABC", Gs1.value(e, "21"))
    }

    @Test fun unknownAiStops() {
        val e = Gs1.parse("0104780000000014" + "XX123")
        assertEquals("?", e.last().ai)
        assertEquals("XX123", e.last().value)
    }
}
