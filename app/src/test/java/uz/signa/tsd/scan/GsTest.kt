package uz.signa.tsd.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GsTest {
    private val gs = Gs.GS.toString()
    private fun n(s: String) = Gs.normalize(s).text

    // Код маркировки с замера пробника: iData K3S присылает его с GS между полями, без ведущего GS.
    private val idata = "010478000000001421yBNQButEaG3jM${gs}9107G3${gs}92d1cYEpSNWZ=1j3MsLBlN2WoKHHOyoHNX2zcUk4ZYLt0r"

    @Test fun idataMarkingUnchanged() {
        val r = Gs.normalize(idata)
        assertEquals(idata, r.text)
        assertFalse(r.gs1)
        assertNull(r.aim)
    }

    @Test fun mlKitLeadingGsRemovedAndFlagged() {
        val r = Gs.normalize(gs + idata)
        assertEquals(idata, r.text)
        assertTrue(r.gs1)
    }

    @Test fun substitutesBecomeGs() {
        assertEquals("0104600000000000215abc${gs}93dGVz", n("0104600000000000215abc<GS>93dGVz"))
        assertEquals("01${gs}21", n("01\\x1d21"))
        assertEquals("01${gs}21", n("01\\u001D21"))
        assertEquals("01${gs}21", n("01{GS}21"))
        assertEquals("01${gs}21", n("01⟨GS⟩21"))
    }

    @Test fun tildeAndPipeOnlyInGs1Strings() {
        // Как на службе: ~ и | → GS только в строке вида GS1, во внутреннем коде это обычные знаки.
        assertEquals("0104600000000000215abc${gs}93dGVz", n("0104600000000000215abc~93dGVz"))
        assertEquals("0104600000000000215abc${gs}93dGVz", n("0104600000000000215abc|93dGVz"))
        assertEquals("AB~12|34", n("AB~12|34"))
    }

    @Test fun aimPrefixRemovedAndReturned() {
        val r = Gs.normalize("]d20104600000000000215abc")
        assertEquals("0104600000000000215abc", r.text)
        assertEquals("d2", r.aim)
        assertEquals("4780000000017", n("]E04780000000017"))
    }

    @Test fun fnc1AsEgraveOnlyBeforeDigit() {
        val r = Gs.normalize("è01${gs}${gs}21")
        assertEquals("01${gs}21", r.text)
        assertTrue(r.gs1)
        assertEquals("èABC1", n("èABC1"))
    }

    @Test fun plainCodesUnchanged() {
        assertEquals("4780000000017", n("4780000000017"))
        assertEquals("SG00000001", n("SG00000001\r\n"))
    }

    @Test fun restoresGsInMarkingCodeWithCryptoTail() {
        val serial = "yBNQButEaG3jM"
        val k92 = "d1cYEpSNWZ=1j3MsLBlN2WoKHHOyoHNX2zcUk4ZYLt0r"
        assertEquals(44, k92.length)
        val lost = "0104780000000014" + "21" + serial + "91" + "07G3" + "92" + k92
        assertEquals(83, lost.length)
        assertEquals("0104780000000014" + "21" + serial + gs + "9107G3" + gs + "92" + k92, n(lost))
    }

    @Test fun restoresGsInShortCryptoTail() {
        val lost = "0104780000000014" + "21" + "ABCDEFGHIJKLM" + "93" + "dGVz"
        assertEquals("0104780000000014" + "21" + "ABCDEFGHIJKLM" + gs + "93dGVz", n(lost))
    }

    @Test fun noRestoreWhenTemplateDoesNotMatch() {
        // Есть GS — не трогаем; длина не та — не трогаем; не 21 после GTIN — не трогаем.
        assertEquals(idata, n(idata))
        val other = "0104780000000014" + "21" + "ABCDEFGHIJ" + "93" + "dGVz"
        assertEquals(other, n(other))
        val noSerial = "0104780000000014" + "10" + "LOT1234567890" + "93" + "dGVz"
        assertEquals(noSerial, n(noSerial))
        assertEquals("0104601234567893", n("0104601234567893"))
    }

    @Test fun visibleShowsControls() {
        assertEquals("a⟨GS⟩b\\r\\n\\x00", Gs.visible("a${gs}b\r\n\u0000"))
    }
}
