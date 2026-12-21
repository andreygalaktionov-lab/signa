package uz.signa.spike.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import uz.signa.spike.data.DemoData

class ScanLookupTest {
    private val index = LineIndex(DemoData.generate().map { LineIndex.Entry(it.id, it.barcode, it.code128) })

    @Test fun ean13() {
        val r = index.resolve(DemoData.barcode(7))
        assertEquals(CodeType.EAN13, r.type)
        assertEquals(7, r.lineId)
    }

    @Test fun code128() {
        val r = index.resolve("SG00000042")
        assertEquals(CodeType.CODE128, r.type)
        assertEquals(42, r.lineId)
        assertEquals("SG00000042", DemoData.code128(42))
    }

    @Test fun dataMatrixWithGs() {
        val code = DemoData.marking(15, "Ab12345678901")
        assertEquals(true, code.contains(Gs.GS))
        val r = index.resolve(Gs.normalize(code))
        assertEquals(CodeType.DATAMATRIX, r.type)
        assertEquals(15, r.lineId)
        assertEquals("0" + DemoData.barcode(15), r.gtin)
        assertEquals("Ab12345678901", r.serial)
    }

    @Test fun dataMatrixWithAimPrefix() {
        val r = index.resolve(Gs.normalize("]d2" + DemoData.marking(3, "Zz00000000001")))
        assertEquals(3, r.lineId)
        assertEquals("Zz00000000001", r.serial)
    }

    @Test fun dataMatrixWithoutGs() {
        val noGs = DemoData.marking(299, "Q1w2E3r4T5y6U").replace(Gs.GS.toString(), "")
        val r = index.resolve(Gs.normalize(noGs))
        assertEquals(CodeType.DATAMATRIX, r.type)
        assertEquals(299, r.lineId)
        assertEquals("Q1w2E3r4T5y6U", r.serial)
    }

    @Test fun unknownCodes() {
        assertNull(index.resolve("4600000000000").lineId)
        assertEquals(CodeType.EAN13, index.resolve("4600000000000").type)
        assertEquals(CodeType.UNKNOWN, index.resolve("HELLO").type)
        // GTIN чужого товара (не «0» + EAN-13 строки)
        val r = index.resolve("0114780000000014" + "21" + "ABC")
        assertEquals(CodeType.DATAMATRIX, r.type)
        assertNull(r.lineId)
    }

    @Test fun burstSerialsUniqueAnd13Chars() {
        val s = (0 until 2000).map { DemoData.serial(1_766_000_000L, it) }
        assertEquals(2000, s.toSet().size)
        assertEquals(true, s.all { it.length == 13 })
    }
}
