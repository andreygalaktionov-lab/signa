package uz.signa.spike.metrics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HistogramTest {
    @Test fun empty() = assertNull(Histogram().summary())

    @Test fun percentilesNearestRank() {
        val h = Histogram()
        for (i in 100 downTo 1) h.add(i * 1_000_000L) // 1..100 мс, в обратном порядке; рост массива за 256
        for (i in 1..200) h.add(0)
        val s = h.summary()!!
        assertEquals(300, s.count)
        assertEquals(0L, s.p50)
        assertEquals(85_000_000L, s.p95) // ранг ceil(0.95*300)=285 → 285-200 = 85 мс
        assertEquals(100_000_000L, s.max)
        assertEquals("85.0", s.ms(s.p95))
    }
}
