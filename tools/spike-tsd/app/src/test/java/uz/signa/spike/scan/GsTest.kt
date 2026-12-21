package uz.signa.spike.scan

import org.junit.Assert.assertEquals
import org.junit.Test

class GsTest {
    private val gs = Gs.GS.toString()

    @Test fun substitutesBecomeGs() {
        assertEquals("0104600000000000215abc${gs}93dGVz", Gs.normalize("0104600000000000215abc<GS>93dGVz"))
        assertEquals("01${gs}21", Gs.normalize("01\\x1d21"))
        assertEquals("01${gs}21", Gs.normalize("01\\u001D21"))
        assertEquals("01${gs}21", Gs.normalize("01{GS}21"))
        assertEquals("01${gs}21", Gs.normalize("01⟨GS⟩21"))
        assertEquals("01${gs}21", Gs.normalize("01~21"))
    }

    @Test fun aimPrefixRemoved() {
        assertEquals("0104600000000000215abc", Gs.normalize("]d20104600000000000215abc"))
        assertEquals("4780000000017", Gs.normalize("]E04780000000017"))
    }

    @Test fun fnc1AsEgraveAndDoubleGs() {
        assertEquals("01${gs}21", Gs.normalize("è01${gs}${gs}21"))
    }

    @Test fun plainEanUnchanged() {
        assertEquals("4780000000017", Gs.normalize("4780000000017"))
    }

    @Test fun visibleShowsControls() {
        assertEquals("a⟨GS⟩b\\r\\n\\x00", Gs.visible("a${gs}b\r\n\u0000"))
    }
}
