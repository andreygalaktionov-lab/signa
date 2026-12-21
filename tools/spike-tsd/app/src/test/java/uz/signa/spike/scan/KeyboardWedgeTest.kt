package uz.signa.spike.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyboardWedgeTest {
    private val out = mutableListOf<WedgeCode>()
    private val wedge = KeyboardWedge { out += it }

    private fun type(s: String, start: Long, stepMs: Long = 5): Long {
        var t = start
        for (c in s) { wedge.key(WedgeKey.Text(c), t); t += stepMs }
        return t
    }

    @Test fun enterEndsFastCode() {
        val t = type("4780000000017", 1000)
        assertTrue(wedge.key(WedgeKey.Enter, t))
        assertEquals(1, out.size)
        assertEquals("4780000000017", out[0].raw)
        assertEquals(WedgeEnd.ENTER, out[0].end)
        assertTrue(out[0].fast)
        assertEquals(t, out[0].lastKeyAt)
    }

    @Test fun enterOnEmptyBufferNotConsumed() {
        assertFalse(wedge.key(WedgeKey.Enter, 0))
        assertTrue(out.isEmpty())
    }

    @Test fun tabEnds() {
        val t = type("12345678", 0)
        wedge.key(WedgeKey.Tab, t)
        assertEquals(WedgeEnd.TAB, out.single().end)
    }

    @Test fun ctrlBracketBecomesGs() {
        var t = type("0104600000000000215abc", 0)
        wedge.key(WedgeKey.Gs, t); t += 5
        t = type("93dGVz", t)
        wedge.key(WedgeKey.Enter, t)
        val c = out.single()
        assertEquals("0104600000000000215abc${Gs.GS}93dGVz", c.raw)
        assertTrue(c.ctrlGs)
    }

    @Test fun pauseEndsCodeWithoutSuffix() {
        val last = type("4780000000017", 0) - 5
        wedge.tick(last + 50)
        wedge.tick(last + 100)
        assertTrue(out.isEmpty())
        wedge.tick(last + 150)
        wedge.tick(last + 200)
        val c = out.single()
        assertEquals(WedgeEnd.PAUSE, c.end)
        assertEquals(last, c.lastKeyAt)
    }

    @Test fun lateTickDoesNotCutCode() {
        // Главный поток был занят: первая проверка паузы пришла через 400 мс — тишина не засчитывается.
        val last = type("47800000", 0) - 5
        wedge.tick(last + 50) // вовремя: тишина 50 мс
        wedge.tick(last + 450) // опоздала: засчитывается только до прошлой проверки
        assertTrue(out.isEmpty())
        // Нажатия, ждавшие в очереди, дописывают код.
        val t = type("00017", last + 5)
        wedge.key(WedgeKey.Enter, t)
        assertEquals("4780000000017", out.single().raw)
    }

    @Test fun shortFastInputIsNotCodeByPause() {
        val last = type("123", 0) - 5
        for (i in 1..10) wedge.tick(last + i * 50L)
        assertTrue(out.isEmpty())
        assertEquals("123", wedge.pending)
    }

    @Test fun slowTypingIsResetAfterSilence() {
        var t = 0L
        for (c in "123456789") { wedge.key(WedgeKey.Text(c), t); t += 200 }
        var now = t
        while (now < t + 3500) { wedge.tick(now); now += 50 }
        assertTrue(out.isEmpty())
        assertEquals("", wedge.pending)
    }

    @Test fun slowTypingWithEnterIsMarkedNotFast() {
        var t = 0L
        for (c in "123456") { wedge.key(WedgeKey.Text(c), t); t += 200 }
        wedge.key(WedgeKey.Enter, t)
        assertFalse(out.single().fast)
    }

    @Test fun textChunkWithNewline() {
        wedge.text("4780000000017\n", 10)
        assertEquals("4780000000017", out.single().raw)
        assertEquals(WedgeEnd.ENTER, out.single().end)
    }

    @Test fun doubleScanGuard() {
        val g = DoubleScanGuard(300)
        assertTrue(g.accept("A", 1000))
        assertFalse(g.accept("A", 1299))
        assertTrue(g.accept("B", 1299))
        assertTrue(g.accept("B", 1700))
        assertTrue(g.accept("A", 1750))
    }
}
