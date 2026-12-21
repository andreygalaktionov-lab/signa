package uz.signa.spike

import org.junit.Assert.assertEquals
import org.junit.Test
import uz.signa.spike.data.DemoData

class DemoDataTest {
    @Test fun ean13CheckDigit() {
        assertEquals("4006381333931", DemoData.ean13("400638133393"))
        assertEquals("4780000000014", DemoData.barcode(1))
    }

    @Test fun generatedLinesUniqueBarcodes() {
        val l = DemoData.generate()
        assertEquals(300, l.size)
        assertEquals(300, l.map { it.barcode }.toSet().size)
        assertEquals(true, l.all { it.plan in 1..10 && it.fact == 0 })
    }
}
